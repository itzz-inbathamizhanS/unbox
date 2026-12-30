package dev.unbox.core.preflight;

import dev.unbox.core.archive.SplitSeekableChannel;
import dev.unbox.core.fs.InPlaceShrinkChannel;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongUnaryOperator;

/**
 * Evaluates free disk space vs estimated extracted payload and picks the safest shrink strategy.
 */
public final class PreflightAnalyzer {
    private static final long SAFETY_BUFFER_BYTES = 128L * 1024L * 1024L; // 128 MB OS breathing room

    private static final long FS_BLOCK_BYTES = 4096L;
    private static final long BTRFS_MAX_EXTENT_BYTES = 128L * 1024L * 1024L;

    private PreflightAnalyzer() {
    }

    public static long getUsableSpace(Path dir) throws IOException {
        Path existing = dir.toAbsolutePath().normalize();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            existing = Path.of(".").toAbsolutePath().normalize();
        }
        FileStore store = Files.getFileStore(existing);
        return store.getUsableSpace();
    }

    /** Conservative guesses used only when the archive has no index we can read. */
    static double unknownSizeMultiplier(ArchiveFormat format) {
        return switch (format) {
            case TAR -> 1.0;
            case TAR_GZ -> 4.0;
            case TAR_BZ2 -> 5.0;
            case TAR_XZ -> 6.0;
            case TAR_ZST -> 5.0;
            case SEVEN_Z, SPLIT_SEVEN_Z -> 4.0;
            default -> 3.0;
        };
    }

    private static Path nearestExisting(Path p) {
        Path existing = p.toAbsolutePath().normalize();
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        return existing != null ? existing : Path.of(".").toAbsolutePath().normalize();
    }

    /** False when unsure (conservative: no credit for freed archive bytes). */
    static boolean sameFileStore(Path a, Path b) {
        try {
            return Files.getFileStore(nearestExisting(a)).equals(Files.getFileStore(nearestExisting(b)));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Space a filesystem may take for itself while an archive is unpacked in place. Btrfs reports unallocated space as
     * free but hands it out in large chunks, and a chunk set aside for metadata (stored twice) no longer takes file
     * data. Chunks grow with the disk, up to 1 GB. Btrfs also releases a freed range only once the whole extent it
     * belongs to is unused.
     */
    static long fileSystemReserveBytes(String fsType, long totalBytes, boolean freesInsideFile) {
        if (!fsType.toLowerCase(java.util.Locale.ROOT).contains("btrfs")) {
            return 0L;
        }
        long metadata = Math.min(totalBytes / 4, 2L * 1024L * 1024L * 1024L);
        return metadata + (freesInsideFile ? BTRFS_MAX_EXTENT_BYTES : 0L);
    }

    /** What files occupy beyond their size because space is handed out in blocks. Adds up with many small files. */
    private static long blockRoundingBytes(List<ArchiveEntryInfo> entries) {
        long extra = 0;
        for (ArchiveEntryInfo e : entries) {
            extra += (FS_BLOCK_BYTES - e.safeUncompressedSize() % FS_BLOCK_BYTES) % FS_BLOCK_BYTES;
        }
        return extra;
    }

    private static boolean isRar5(Path archivePath) {
        try (java.io.InputStream in = Files.newInputStream(archivePath)) {
            byte[] h = in.readNBytes(8);
            return h.length >= 8 && h[0] == 'R' && h[1] == 'a' && h[2] == 'r' && h[3] == '!'
                    && (h[4] & 0xFF) == 0x1A && (h[5] & 0xFF) == 0x07 && (h[6] & 0xFF) == 0x01 && (h[7] & 0xFF) == 0x00;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Highest extra disk usage while entries are unpacked from the tail of the archive to the front, each one cut
     * off once written. With mid-entry punching the worst case is an entry whose compressible data comes first:
     * output then runs ahead of what can be freed by (size - compressed size), plus the punching lag.
     */
    private static long zipPeakBytes(List<ArchiveEntryInfo> entries, long archiveSize, boolean punching, long chunkBytes) {
        long lag = chunkBytes + 2L * 1024L * 1024L + 64L * 1024L;
        List<ArchiveEntryInfo> tailFirst = new ArrayList<>(entries);
        tailFirst.sort(Comparator.comparingLong(ArchiveEntryInfo::dataOffset).reversed()); // local header offset
        long net = 0;
        long peak = 0;
        long end = archiveSize;
        for (ArchiveEntryInfo e : tailFirst) {
            long size = e.safeUncompressedSize();
            long within = size;
            if (punching && e.safeCompressedSize() >= chunkBytes) {
                within = Math.min(size, Math.max(0L, size - e.safeCompressedSize()) + lag);
            }
            peak = Math.max(peak, net + within);
            net += size;
            if (e.dataOffset() >= 0 && e.dataOffset() < end) {
                net -= end - e.dataOffset();
                end = e.dataOffset();
            }
        }
        return peak;
    }

    /**
     * Highest extra disk usage while entries of a split ZIP are unpacked front to back: a volume goes only once the
     * next entry starts far enough past its end, and the last ones only after verification.
     */
    private static long splitZipPeakBytes(List<ArchiveEntryInfo> entries, List<Long> volumeSizes) {
        List<ArchiveEntryInfo> frontFirst = new ArrayList<>(entries);
        frontFirst.sort(Comparator.comparingLong(ArchiveEntryInfo::dataOffset));
        long written = 0;
        long freed = 0;
        long peak = 0;
        for (ArchiveEntryInfo e : frontFirst) {
            // The volumes passed when this entry's header was reached are already gone
            freed = Math.max(freed, volumesPassed(volumeSizes, e.dataOffset()));
            written += e.safeUncompressedSize();
            peak = Math.max(peak, written - freed);
        }
        return peak;
    }

    private static long volumesPassed(List<Long> volumeSizes, long position) {
        long end = 0;
        long passed = 0;
        for (long size : volumeSizes) {
            end += size;
            if (position >= end + SplitSeekableChannel.CLEANUP_MARGIN_BYTES) {
                passed += size;
            }
        }
        return passed;
    }

    /**
     * Upper bound on the extra disk usage while a 7z archive is extracted. Entry offsets are not known, so the read
     * position after an entry is bounded from below by what is left: the entries still to come cannot occupy much more
     * compressed space than their own size. Something is freed only between entries.
     *
     * @param freedAt bytes certainly freed once the read position has reached the given offset
     */
    private static long sevenZipPeakBytes(List<ArchiveEntryInfo> entries, long archiveSize, LongUnaryOperator freedAt) {
        // The header at the end of the archive holds the names and per-file fields, but no entry data
        long header = 1024L * 1024L;
        long remaining = 0;
        for (ArchiveEntryInfo e : entries) {
            header += 128L + 2L * e.name().length();
            remaining += e.safeUncompressedSize();
        }
        long written = 0;
        long freed = 0;
        long peak = 0;
        for (ArchiveEntryInfo e : entries) {
            long size = e.safeUncompressedSize();
            written += size;
            remaining -= size;
            peak = Math.max(peak, written - freed);
            if (size > 0) {
                // 1/32 is well above what LZMA, BZip2 or Deflate add to data they cannot compress
                long left = remaining + remaining / 32 + 32L * entries.size();
                freed = Math.max(freed, freedAt.applyAsLong(Math.max(0L, archiveSize - header - left)));
            }
        }
        return peak;
    }

    /** The size the 7z start header gives for the archive, so that appended data is not counted as freeable. */
    private static long sevenZipLength(Path archivePath, long archiveSize) {
        try (java.io.InputStream in = Files.newInputStream(archivePath)) {
            byte[] h = in.readNBytes(32);
            if (h.length == 32 && h[0] == '7' && h[1] == 'z') {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                long end = 32L + b.getLong(12) + b.getLong(20);
                if (end > 32L && end < archiveSize) {
                    return end;
                }
            }
        } catch (IOException ignored) {
            // the size on disk is used
        }
        return archiveSize;
    }

    public static PreflightReport analyzeLocal(
            Path archivePath,
            Path outputDir,
            ArchiveFormat format,
            long archiveSizeBytes,
            List<ArchiveEntryInfo> entries,
            boolean keepArchive
    ) throws IOException {
        return analyzeLocal(archivePath, outputDir, format, archiveSizeBytes, entries, keepArchive,
                true, UnboxOptions.DEFAULT_HOLE_PUNCH_BYTES);
    }

    /**
     * @param midEntryFreeing whether a ZIP entry's own data can be freed while it is extracted (not with a password)
     * @param chunkBytes      the hole-punch chunk size the extraction will use
     */
    public static PreflightReport analyzeLocal(
            Path archivePath,
            Path outputDir,
            ArchiveFormat format,
            long archiveSizeBytes,
            List<ArchiveEntryInfo> entries,
            boolean keepArchive,
            boolean midEntryFreeing,
            long chunkBytes
    ) throws IOException {
        return analyzeLocal(archivePath, outputDir, format, archiveSizeBytes, entries, keepArchive,
                midEntryFreeing, chunkBytes, List.of(), false);
    }

    /**
     * @param volumeSizes sizes of a split set's volumes in order; without them no space is assumed to be freed while a
     *                    split archive is being extracted
     * @param sharedData  whether other files or snapshots use the archive's data too, so that freeing it gains nothing
     */
    public static PreflightReport analyzeLocal(
            Path archivePath,
            Path outputDir,
            ArchiveFormat format,
            long archiveSizeBytes,
            List<ArchiveEntryInfo> entries,
            boolean keepArchive,
            boolean midEntryFreeing,
            long chunkBytes,
            List<Long> volumeSizes,
            boolean sharedData
    ) throws IOException {
        FileStore outputStore = Files.getFileStore(nearestExisting(outputDir));
        long freeSpace = outputStore.getUsableSpace();
        long totalOutput = entries.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
        long largest = entries.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).max().orElse(0L);

        // If the format didn't provide entry sizes upfront (e.g. raw .tar.gz) we can only guess. A guess that is too
        // low is dangerous here: running out of disk mid-shrink leaves a half-consumed archive, so lean high.
        boolean unknownSizes = entries.isEmpty() || totalOutput == 0;
        double multiplier = unknownSizeMultiplier(format);
        long estimatedOutput = unknownSizes ? Math.round(archiveSizeBytes * multiplier) : totalOutput;

        // Freed archive bytes only help the output drive if the archive lives on that same drive
        boolean sameVolume = sameFileStore(archivePath, outputDir);
        boolean freeingHelps = sameVolume && !sharedData;

        // Only for runs that free the archive as they go: one that runs out of space halfway cannot be repeated
        long fsReserve = fileSystemReserveBytes(outputStore.type(), outputStore.getTotalSpace(), !format.isSplit());
        long reserve = fsReserve + blockRoundingBytes(entries);

        List<String> warnings = new ArrayList<>();
        PreflightReport.ShrinkStrategy strategy;
        long extraNeeded;
        boolean feasible;

        boolean sparseCapable = NtfsSparseSupport.isSparseSupported(archivePath);

        if (keepArchive) {
            strategy = PreflightReport.ShrinkStrategy.KEEP_ORIGINAL;
            extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
        } else if (format == ArchiveFormat.RAR || format == ArchiveFormat.SPLIT_RAR) {
            strategy = PreflightReport.ShrinkStrategy.DELETE_AFTER_VERIFY;
            extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
            warnings.add(isRar5(archivePath)
                    ? "RAR5 archives are extracted by an external tool whose output cannot be verified, so the archive "
                    + "is kept; full output free space is required."
                    : "RAR volumes are only deleted after everything has been extracted and verified; full output "
                    + "free space is required.");
        } else if (format.isSplit()) {
            strategy = PreflightReport.ShrinkStrategy.SPLIT_PART_CLEANUP;
            long peak = estimatedOutput;
            if (freeingHelps && !unknownSizes && !volumeSizes.isEmpty()) {
                if (format == ArchiveFormat.SPLIT_SEVEN_Z) {
                    peak = sevenZipPeakBytes(entries, sevenZipLength(archivePath, archiveSizeBytes),
                            position -> volumesPassed(volumeSizes, position));
                } else if (entries.stream().allMatch(e -> e.dataOffset() >= 0)) {
                    peak = splitZipPeakBytes(entries, volumeSizes);
                }
            }
            extraNeeded = peak + SAFETY_BUFFER_BYTES + reserve;
            feasible = freeSpace >= extraNeeded;
        } else if (format == ArchiveFormat.ZIP) {
            strategy = PreflightReport.ShrinkStrategy.REVERSE_TRUNCATE;
            boolean punching = sparseCapable && midEntryFreeing
                    && entries.stream().noneMatch(ArchiveEntryInfo::encrypted);
            long peak = freeingHelps && !unknownSizes
                    ? zipPeakBytes(entries, archiveSizeBytes, punching, chunkBytes)
                    : estimatedOutput;
            extraNeeded = Math.max(0L, peak) + SAFETY_BUFFER_BYTES + reserve;
            feasible = freeSpace >= extraNeeded;
            if (largest > freeSpace && !punching) {
                warnings.add("Largest file inside ZIP (" + UnboxUtils.formatBytes(largest)
                        + ") exceeds current free space and it cannot be freed while it is being extracted (no sparse "
                        + "hole-punching on this filesystem, or an encrypted archive).");
            }
        } else {
            strategy = PreflightReport.ShrinkStrategy.NTFS_SPARSE_HOLE_PUNCH;
            long peak = estimatedOutput;
            if (!sparseCapable) {
                warnings.add("Sparse hole-punching requires NTFS/ReFS (Windows) or ext4/xfs/btrfs (Linux); full output free space required on this drive.");
            } else if (freeingHelps && format.isTarFamily()) {
                // Freed continuously while reading, and a compressed stream is no larger than what it decodes to, so
                // output is never further ahead of freeing than its final difference plus the punching lag
                long lag = chunkBytes + 2L * 1024L * 1024L + 64L * 1024L;
                peak = Math.min(estimatedOutput, Math.max(0L, estimatedOutput - archiveSizeBytes) + lag);
            } else if (freeingHelps && format == ArchiveFormat.SEVEN_Z && !unknownSizes) {
                // Punched between entries, a chunk at a time, always staying behind the read position
                long lag = InPlaceShrinkChannel.READ_BEHIND_MARGIN_BYTES + chunkBytes + 128L * 1024L;
                peak = sevenZipPeakBytes(entries, sevenZipLength(archivePath, archiveSizeBytes),
                        position -> Math.max(0L, position - lag));
            }
            extraNeeded = peak + SAFETY_BUFFER_BYTES + reserve;
            feasible = freeSpace >= extraNeeded;
        }

        if (fsReserve > 0 && strategy != PreflightReport.ShrinkStrategy.KEEP_ORIGINAL
                && strategy != PreflightReport.ShrinkStrategy.DELETE_AFTER_VERIFY) {
            warnings.add("Btrfs can set aside free space for itself while files are written, so "
                    + UnboxUtils.formatBytes(fsReserve) + " more free space is required on this drive.");
        }
        if (!keepArchive && sameVolume && sharedData) {
            warnings.add("The archive shares its data with a copy or a snapshot, so freeing it does not create room for "
                    + "the output: free space for the full output is required.");
        }
        if (!keepArchive && !sameVolume) {
            warnings.add("The output folder is on a different drive than the archive, so freeing the archive does not "
                    + "create room for the output: free space for the full output is required.");
        }
        if (unknownSizes) {
            warnings.add(String.format("Extracted size is only estimated (%.1fx the archive size) because this format has "
                    + "no index; real compression ratios vary widely.", multiplier));
        }
        if (!keepArchive) {
            warnings.add("In-place shrinking cannot be resumed once archive data has been freed: if the run is interrupted "
                    + "(cancel, crash, power loss, out of disk) the not-yet-extracted remainder may be unrecoverable. "
                    + "Keep the original if you cannot re-download it.");
        }
        if (!feasible) {
            warnings.add("Insufficient free space: need ~" + UnboxUtils.formatBytes(extraNeeded)
                    + " more free space, found " + UnboxUtils.formatBytes(freeSpace));
        }

        String summary = String.format(
                "Archive: %s | Est. Output: %s | Free Space: %s | Strategy: %s | Feasible: %s",
                UnboxUtils.formatBytes(archiveSizeBytes),
                UnboxUtils.formatBytes(estimatedOutput),
                UnboxUtils.formatBytes(freeSpace),
                strategy,
                feasible ? "YES" : "NO"
        );

        return new PreflightReport(
                archivePath.toString(),
                format,
                archiveSizeBytes,
                estimatedOutput,
                freeSpace,
                largest,
                extraNeeded,
                feasible,
                strategy,
                List.copyOf(warnings),
                summary
        );
    }
}

package dev.unbox.core.preflight;

import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Evaluates free disk space vs estimated extracted payload and picks the safest shrink strategy.
 */
public final class PreflightAnalyzer {
    private static final long SAFETY_BUFFER_BYTES = 128L * 1024L * 1024L; // 128 MB OS breathing room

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

    private static boolean isRar5(Path archivePath) {
        try (java.io.InputStream in = Files.newInputStream(archivePath)) {
            byte[] h = in.readNBytes(8);
            return h.length >= 8 && h[0] == 'R' && h[1] == 'a' && h[2] == 'r' && h[3] == '!'
                    && (h[4] & 0xFF) == 0x1A && (h[5] & 0xFF) == 0x07 && (h[6] & 0xFF) == 0x01 && (h[7] & 0xFF) == 0x00;
        } catch (IOException e) {
            return false;
        }
    }

    public static PreflightReport analyzeLocal(
            Path archivePath,
            Path outputDir,
            ArchiveFormat format,
            long archiveSizeBytes,
            List<ArchiveEntryInfo> entries,
            boolean keepArchive
    ) throws IOException {
        long freeSpace = getUsableSpace(outputDir);
        long totalOutput = entries.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
        long largest = entries.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).max().orElse(0L);

        // If the format didn't provide entry sizes upfront (e.g. raw .tar.gz) we can only guess. A guess that is too
        // low is dangerous here: running out of disk mid-shrink leaves a half-consumed archive, so lean high.
        boolean unknownSizes = entries.isEmpty() || totalOutput == 0;
        double multiplier = unknownSizeMultiplier(format);
        long estimatedOutput = unknownSizes ? Math.round(archiveSizeBytes * multiplier) : totalOutput;

        // Freed archive bytes only help the output drive if the archive lives on that same drive
        boolean sameVolume = sameFileStore(archivePath, outputDir);
        long credit = sameVolume ? archiveSizeBytes : 0L;

        List<String> warnings = new ArrayList<>();
        PreflightReport.ShrinkStrategy strategy;
        long extraNeeded;
        boolean feasible;

        boolean sparseCapable = NtfsSparseSupport.isSparseSupported(archivePath);

        if (keepArchive) {
            strategy = PreflightReport.ShrinkStrategy.KEEP_ORIGINAL;
            extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
        } else if (format.isSplit()) {
            strategy = PreflightReport.ShrinkStrategy.SPLIT_PART_CLEANUP;
            extraNeeded = Math.max(0L, estimatedOutput - credit) + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
        } else if (format == ArchiveFormat.ZIP) {
            strategy = PreflightReport.ShrinkStrategy.REVERSE_TRUNCATE;
            extraNeeded = Math.max(0L, estimatedOutput - credit) + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
            if (largest > freeSpace && !sparseCapable) {
                warnings.add("Largest file inside ZIP (" + UnboxUtils.formatBytes(largest)
                        + ") exceeds current free space and sparse hole-punching is not supported on this filesystem.");
            }
        } else {
            strategy = PreflightReport.ShrinkStrategy.NTFS_SPARSE_HOLE_PUNCH;
            extraNeeded = Math.max(0L, estimatedOutput - credit) + SAFETY_BUFFER_BYTES;
            if (isRar5(archivePath)) {
                // RAR5 is extracted by an external 7-Zip/UnRAR process that cannot free the archive as it goes
                extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
                warnings.add("RAR5 archives are extracted by an external tool that cannot shrink the archive in place; "
                        + "full output free space is required.");
            } else if (!sparseCapable) {
                extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
                warnings.add("Sparse hole-punching requires NTFS/ReFS (Windows) or ext4/xfs/btrfs (Linux); full output free space required on this drive.");
            }
            feasible = freeSpace >= extraNeeded;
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

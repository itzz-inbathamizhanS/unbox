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

        // If format didn't provide entry sizes upfront (e.g. raw .tar.gz), estimate conservatively at 1.5x archive size
        boolean unknownSizes = entries.isEmpty() || totalOutput == 0;
        long estimatedOutput = unknownSizes ? Math.round(archiveSizeBytes * 1.5) : totalOutput;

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
            extraNeeded = Math.max(0L, estimatedOutput - archiveSizeBytes) + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
        } else if (format == ArchiveFormat.ZIP) {
            strategy = PreflightReport.ShrinkStrategy.REVERSE_TRUNCATE;
            extraNeeded = Math.max(0L, estimatedOutput - archiveSizeBytes) + SAFETY_BUFFER_BYTES;
            feasible = freeSpace >= extraNeeded;
            if (largest > freeSpace && !sparseCapable) {
                warnings.add("Largest file inside ZIP (" + UnboxUtils.formatBytes(largest)
                        + ") exceeds current free space and sparse hole-punching is not supported on this filesystem.");
            }
        } else {
            strategy = PreflightReport.ShrinkStrategy.NTFS_SPARSE_HOLE_PUNCH;
            extraNeeded = Math.max(0L, estimatedOutput - archiveSizeBytes) + SAFETY_BUFFER_BYTES;
            if (!sparseCapable) {
                extraNeeded = estimatedOutput + SAFETY_BUFFER_BYTES;
                warnings.add("Sparse hole-punching requires NTFS/ReFS (Windows) or ext4/xfs/btrfs (Linux); full output free space required on this drive.");
            }
            feasible = freeSpace >= extraNeeded;
        }

        if (unknownSizes) {
            warnings.add("Compressed stream size is estimated (1.5x) because this format stores headers sequentially.");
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

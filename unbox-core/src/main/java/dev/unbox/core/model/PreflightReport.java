package dev.unbox.core.model;

import java.util.List;

/**
 * Result of preflight storage verification before extracting.
 */
public record PreflightReport(
        String sourceLabel,
        ArchiveFormat format,
        long archiveSizeBytes,
        long estimatedOutputBytes,
        long freeSpaceBytes,
        long largestSingleEntryBytes,
        long extraSpaceNeededBytes,
        boolean feasible,
        ShrinkStrategy strategy,
        List<String> warnings,
        String summary
) {
    public enum ShrinkStrategy {
        REMOTE_STREAM_ZERO_ARCHIVE,
        REVERSE_TRUNCATE,
        NTFS_SPARSE_HOLE_PUNCH,
        SPLIT_PART_CLEANUP,
        KEEP_ORIGINAL,
        DELETE_AFTER_VERIFY
    }
}

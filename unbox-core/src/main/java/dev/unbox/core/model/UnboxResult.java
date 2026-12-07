package dev.unbox.core.model;

import java.nio.file.Path;

/**
 * Final summary returned after an extraction or download-unpack job finishes.
 */
public record UnboxResult(
        boolean success,
        Path outputDir,
        int entriesExtracted,
        long bytesExtracted,
        long archiveBytesFreedOrSaved,
        long elapsedMillis,
        boolean archiveDeleted,
        String message
) {
}

package dev.unbox.core.model;

import java.nio.file.Path;
import java.util.List;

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
        String message,
        List<String> warnings
) {
    public UnboxResult(boolean success, Path outputDir, int entriesExtracted, long bytesExtracted,
                       long archiveBytesFreedOrSaved, long elapsedMillis, boolean archiveDeleted, String message) {
        this(success, outputDir, entriesExtracted, bytesExtracted, archiveBytesFreedOrSaved, elapsedMillis,
                archiveDeleted, message, List.of());
    }
}

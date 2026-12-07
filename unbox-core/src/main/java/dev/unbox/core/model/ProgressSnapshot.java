package dev.unbox.core.model;

/**
 * Live progress event emitted by Unbox core engines.
 */
public record ProgressSnapshot(
        Phase phase,
        String currentEntry,
        long bytesExtracted,
        long totalBytesExpected,
        long archiveBytesFreedOrSkipped,
        int entriesDone,
        int totalEntries,
        long bytesPerSecond,
        String message
) {
    public enum Phase {
        PROBING,
        INDEXING,
        EXTRACTING,
        SHRINKING,
        VERIFYING,
        PAUSED,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    public double percent() {
        if (totalBytesExpected <= 0) {
            return totalEntries > 0 ? (entriesDone * 100.0) / totalEntries : 0.0;
        }
        return Math.min(100.0, (bytesExtracted * 100.0) / totalBytesExpected);
    }

    @FunctionalInterface
    public interface Listener {
        void onProgress(ProgressSnapshot snapshot);

        static Listener noop() {
            return snapshot -> {};
        }
    }
}

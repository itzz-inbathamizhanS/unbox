package dev.unbox.core.archive;

import dev.unbox.core.journal.JournalStore;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

/**
 * Shared copy, filter, progress throttling, and journal-save utilities across archive handlers.
 */
final class ExtractionSupport {
    private static final int BUFFER_SIZE = 256 * 1024; // 256 KB stream buffer

    private ExtractionSupport() {
    }

    static boolean isSelected(String entryName, Set<String> selected) {
        if (selected == null || selected.isEmpty()) {
            return true;
        }
        String norm = normalizeName(entryName);
        if (selected.contains(norm) || selected.contains(entryName)) {
            return true;
        }
        for (String s : selected) {
            String ns = normalizeName(s);
            if (ns.endsWith("/") && norm.startsWith(ns)) {
                return true;
            }
            if (!ns.endsWith("/") && norm.startsWith(ns + "/")) {
                return true;
            }
        }
        return false;
    }

    static String normalizeName(String name) {
        String s = name.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    @FunctionalInterface
    interface ByteProgressCallback {
        void onChunk(long totalEntryBytesRead) throws IOException;
    }

    static long copyStream(
            InputStream in,
            Path target,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        return copyStreamVerified(in, target, -1L, control, chunkCallback, reporter, entryName);
    }

    /**
     * Streams entry bytes into a temporary .unbox-part file, verifies CRC32 if provided (>= 0),
     * and atomically promotes to target only after verification succeeds.
     */
    static long copyStreamVerified(
            InputStream in,
            Path target,
            long expectedCrc32,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path part = target.resolveSibling(target.getFileName() + ".unbox-part");
        byte[] buffer = new byte[BUFFER_SIZE];
        long entryBytes = 0;
        CRC32 crc = expectedCrc32 >= 0 ? new CRC32() : null;
        boolean completed = false;
        try {
            try (OutputStream out = Files.newOutputStream(part)) {
                int n;
                while ((n = in.read(buffer)) != -1) {
                    if (control != null) {
                        control.checkpoint();
                    }
                    out.write(buffer, 0, n);
                    if (crc != null) {
                        crc.update(buffer, 0, n);
                    }
                    entryBytes += n;
                    if (chunkCallback != null) {
                        chunkCallback.onChunk(entryBytes);
                    }
                    if (reporter != null) {
                        reporter.addBytes(n, entryName);
                    }
                }
                out.flush();
            }
            if (crc != null && (crc.getValue() & 0xFFFFFFFFL) != (expectedCrc32 & 0xFFFFFFFFL)) {
                throw new IOException(String.format(
                        "CRC32 integrity check failed for '%s': expected %08x, got %08x",
                        entryName, expectedCrc32 & 0xFFFFFFFFL, crc.getValue() & 0xFFFFFFFFL));
            }
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            completed = true;
            return entryBytes;
        } finally {
            if (!completed) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException ignored) {
                }
            }
        }
    }

    static void recordEntryDone(Path journalPath, UnboxJournal journal, String entryName, long bytesFreed) throws IOException {
        if (journal == null || journalPath == null) {
            return;
        }
        synchronized (journal) {
            journal.completedEntries.add(entryName);
            journal.completedChunks.remove(entryName);
            journal.archiveBytesFreed = bytesFreed;
            JournalStore.saveAtomic(journalPath, journal);
        }
    }

    static void recordChunkDone(Path journalPath, UnboxJournal journal, String entryName, int chunkIndex, long bytesExtracted) throws IOException {
        if (journal == null || journalPath == null) {
            return;
        }
        synchronized (journal) {
            journal.completedChunks
                    .computeIfAbsent(entryName, k -> new java.util.LinkedHashSet<>())
                    .add(chunkIndex);
            journal.bytesExtracted = bytesExtracted;
            JournalStore.saveAtomic(journalPath, journal);
        }
    }

    static final class ProgressReporter {
        private final ProgressSnapshot.Listener listener;
        private final long startNanos = System.nanoTime();
        private final AtomicLong bytesExtracted = new AtomicLong();
        private final AtomicInteger entriesDone = new AtomicInteger();
        private volatile long totalBytesExpected;
        private volatile int totalEntries;
        private volatile long archiveBytesFreedOrSkipped;
        private volatile ProgressSnapshot.Phase phase = ProgressSnapshot.Phase.EXTRACTING;
        private volatile long lastEmitNanos = 0;
        private volatile long windowStartNanos = System.nanoTime();
        private volatile long windowStartBytes = 0;
        private volatile long lastSpeedBps = 0;

        ProgressReporter(ProgressSnapshot.Listener listener, long totalBytesExpected, int totalEntries) {
            this.listener = listener == null ? ProgressSnapshot.Listener.noop() : listener;
            this.totalBytesExpected = totalBytesExpected;
            this.totalEntries = totalEntries;
        }

        void setPhase(ProgressSnapshot.Phase phase) {
            this.phase = phase;
        }

        void setTotals(long totalBytesExpected, int totalEntries) {
            this.totalBytesExpected = totalBytesExpected;
            this.totalEntries = totalEntries;
        }

        void setArchiveBytesFreedOrSkipped(long bytes) {
            this.archiveBytesFreedOrSkipped = bytes;
        }

        void addBytes(long delta, String currentEntry) {
            long total = bytesExtracted.addAndGet(delta);
            long now = System.nanoTime();
            if (now - lastEmitNanos >= 150_000_000L) { // ~6-7 UI/CLI updates/sec
                lastEmitNanos = now;
                emit(currentEntry, total, "Extracting " + currentEntry);
            }
        }

        void incrementEntriesDone(String currentEntry, String message) {
            entriesDone.incrementAndGet();
            emit(currentEntry, bytesExtracted.get(), message);
        }

        void emitNow(String currentEntry, String message) {
            emit(currentEntry, bytesExtracted.get(), message);
        }

        long getBytesExtracted() {
            return bytesExtracted.get();
        }

        int getEntriesDone() {
            return entriesDone.get();
        }

        private void emit(String currentEntry, long extracted, String message) {
            long now = System.nanoTime();
            long windowElapsedNanos = now - windowStartNanos;
            if (windowElapsedNanos >= 1_000_000_000L) {
                long deltaBytes = Math.max(0L, extracted - windowStartBytes);
                lastSpeedBps = (long) (deltaBytes / (windowElapsedNanos / 1_000_000_000.0));
                if (windowElapsedNanos >= 3_000_000_000L) {
                    windowStartNanos = now;
                    windowStartBytes = extracted;
                }
            } else if (lastSpeedBps == 0 && extracted > 0) {
                double secs = Math.max(0.05, (now - startNanos) / 1_000_000_000.0);
                lastSpeedBps = (long) (extracted / secs);
            }
            listener.onProgress(new ProgressSnapshot(
                    phase,
                    currentEntry,
                    extracted,
                    totalBytesExpected,
                    archiveBytesFreedOrSkipped,
                    entriesDone.get(),
                    totalEntries,
                    lastSpeedBps,
                    message
            ));
        }
    }
}

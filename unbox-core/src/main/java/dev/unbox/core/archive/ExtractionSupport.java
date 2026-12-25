package dev.unbox.core.archive;

import dev.unbox.core.journal.JournalStore;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;

import java.io.Closeable;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    /** Produces the bytes of one entry, for decoders that push (junrar) rather than expose a stream. */
    @FunctionalInterface
    interface ContentWriter {
        void writeTo(OutputStream out) throws IOException;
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

    static long copyStreamVerified(
            InputStream in,
            Path target,
            long expectedCrc32,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        return copyStreamVerified(in, target, expectedCrc32, -1L, control, chunkCallback, reporter, entryName);
    }

    /**
     * Streams entry bytes into a temporary .unbox-part file, verifies CRC32 and size if provided (>= 0),
     * and atomically promotes to target only after verification succeeds.
     */
    static long copyStreamVerified(
            InputStream in,
            Path target,
            long expectedCrc32,
            long expectedSize,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        return writeVerified(out -> pump(in, out), target, expectedCrc32, expectedSize,
                control, chunkCallback, reporter, entryName);
    }

    static long writeVerified(
            ContentWriter writer,
            Path target,
            long expectedCrc32,
            long expectedSize,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        try (StagedFile staged = stage(writer, target, control, chunkCallback, reporter, entryName)) {
            staged.verifyAndPromote(expectedCrc32, expectedSize);
            return staged.size();
        }
    }

    private static void pump(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER_SIZE];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
    }

    /**
     * Writes an entry to its .unbox-part file without promoting it. Closing the result without a successful
     * {@link StagedFile#verifyAndPromote} discards the part file, unless source data was freed while it was being
     * written, in which case it is the only copy of those bytes and is kept.
     */
    static StagedFile stage(
            ContentWriter writer,
            Path target,
            JobControl control,
            ByteProgressCallback chunkCallback,
            ProgressReporter reporter,
            String entryName
    ) throws IOException {
        // When the source archive is being shrunk, the extracted bytes must be on stable storage before any of the
        // source is truncated/punched, otherwise a power loss can destroy both copies.
        boolean durable = reporter != null && reporter.isDurableOutputs();
        if (reporter != null) {
            reporter.refuseToOverwriteSource(target);
        }
        if (target.getParent() != null) {
            createDirectories(target.getParent(), durable);
        }
        Path part = target.resolveSibling(target.getFileName() + ".unbox-part");
        if (Files.isSymbolicLink(part)) {
            Files.delete(part);
        } else if (durable && Files.isRegularFile(part) && Files.size(part) > 0) {
            // Left over from an interrupted shrink: it may hold data that no longer exists anywhere else
            preservePartial(part, target);
        }
        StagedFile staged = new StagedFile(part, target, entryName, reporter, durable);
        boolean written = false;
        try (FileOutputStream file = new FileOutputStream(part.toFile())) {
            if (reporter != null) {
                reporter.openOutput(file, target.getParent());
            }
            OutputStream counting = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[]{(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    if (control != null) {
                        control.checkpoint();
                    }
                    file.write(b, off, len);
                    staged.crc.update(b, off, len);
                    staged.bytes += len;
                    if (chunkCallback != null) {
                        chunkCallback.onChunk(staged.bytes);
                    }
                    if (reporter != null) {
                        reporter.addBytes(len, entryName);
                    }
                }
            };
            writer.writeTo(counting);
            file.flush();
            if (durable) {
                file.getFD().sync();
            }
            written = true;
            return staged;
        } catch (IOException e) {
            Path kept = staged.discard();
            written = true;
            if (kept != null) {
                throw new IOException(e.getMessage() + " (part of the archive had already been freed, so the incomplete "
                        + "output was kept at " + kept + ")", e);
            }
            throw e;
        } finally {
            if (!written) {
                staged.discard();
            }
            if (reporter != null) {
                reporter.closeOutput();
            }
        }
    }

    static final class StagedFile implements Closeable {
        private final Path part;
        private final Path target;
        private final String entryName;
        private final ProgressReporter reporter;
        private final boolean durable;
        private final CRC32 crc = new CRC32();
        private long bytes;
        private boolean exposed;
        private boolean done;

        private StagedFile(Path part, Path target, String entryName, ProgressReporter reporter, boolean durable) {
            this.part = part;
            this.target = target;
            this.entryName = entryName;
            this.reporter = reporter;
            this.durable = durable;
        }

        long size() {
            return bytes;
        }

        void verifyAndPromote(long expectedCrc32, long expectedSize) throws IOException {
            String problem = null;
            if (expectedCrc32 >= 0 && (crc.getValue() & 0xFFFFFFFFL) != (expectedCrc32 & 0xFFFFFFFFL)) {
                problem = String.format("CRC32 integrity check failed for '%s': expected %08x, got %08x",
                        entryName, expectedCrc32 & 0xFFFFFFFFL, crc.getValue() & 0xFFFFFFFFL);
            } else if (expectedSize >= 0 && bytes != expectedSize) {
                problem = "Size check failed for '" + entryName + "': expected " + expectedSize + " bytes, got " + bytes;
            }
            if (problem != null) {
                Path kept = discard();
                throw new IOException(kept == null ? problem : problem
                        + " (part of the archive had already been freed, so the unverified output was kept at " + kept + ")");
            }
            Path written = target;
            if (reporter != null) {
                written = reporter.promote(part, target, entryName);
            } else {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            }
            done = true;
            if (durable) {
                syncDirectoryQuietly(written.getParent());
            }
        }

        /** Returns where the partial output was preserved, or null if it was simply deleted. */
        private Path discard() {
            if (done) {
                return null;
            }
            done = true;
            exposed |= reporter != null && reporter.isOutputExposed();
            try {
                if (exposed && Files.exists(part)) {
                    return preservePartial(part, target);
                }
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                return exposed ? part : null;
            }
            return null;
        }

        /** Must be called while the reporter still knows whether source data was freed during this entry. */
        @Override
        public void close() {
            discard();
        }
    }

    private static Path preservePartial(Path part, Path target) throws IOException {
        Path kept = target.resolveSibling(target.getFileName() + ".unbox-partial");
        for (int i = 1; Files.exists(kept, LinkOption.NOFOLLOW_LINKS); i++) {
            kept = target.resolveSibling(target.getFileName() + ".unbox-partial." + i);
        }
        Files.move(part, kept);
        return kept;
    }

    /** createDirectories that, while shrinking, also makes the new directory entries durable. */
    static void createDirectories(Path dir, boolean durable) throws IOException {
        Path existing = dir;
        while (durable && existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        Files.createDirectories(dir);
        if (durable) {
            for (Path p = dir; p != null && existing != null && !p.equals(existing); p = p.getParent()) {
                syncDirectoryQuietly(p.getParent());
            }
        }
    }

    /** True if a resumed job may skip this entry: finished earlier and the file is still there with the right size. */
    static boolean alreadyExtracted(Set<String> completed, String name, Path target, boolean directory, long size) {
        if (!completed.contains(name)) {
            return false;
        }
        if (directory) {
            return Files.isDirectory(target);
        }
        try {
            return Files.isRegularFile(target) && (size < 0 || Files.size(target) == size);
        } catch (IOException e) {
            return false;
        }
    }

    /** Names finished by earlier runs. A snapshot, so that a name appearing twice in one run is written both times. */
    static Set<String> completedBefore(UnboxJournal journal) {
        return journal == null ? Set.of() : new HashSet<>(journal.completedEntries);
    }

    /** Best-effort directory fsync so the rename above survives a crash (not possible on every OS; failures are ignored). */
    static void syncDirectoryQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // e.g. Windows refuses to open a directory as a channel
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
            JournalStore.recordEntry(journalPath, journal, entryName);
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
            JournalStore.recordChunk(journalPath, journal, entryName, chunkIndex);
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
        private volatile boolean durableOutputs;
        // The fields below are only used by local (single-threaded) extraction
        private final List<String> warnings = new ArrayList<>();
        private boolean sourceMustBeKept;
        private List<Path> sources = List.of();
        private Path journalPath;
        private UnboxJournal journal;
        private FileOutputStream currentOutput;
        private Path currentOutputDir;
        private boolean outputExposed;
        private final Map<String, Path> promoted = new HashMap<>();

        ProgressReporter(ProgressSnapshot.Listener listener, long totalBytesExpected, int totalEntries) {
            this.listener = listener == null ? ProgressSnapshot.Listener.noop() : listener;
            this.totalBytesExpected = totalBytesExpected;
            this.totalEntries = totalEntries;
        }

        /** When true, every extracted file is fsynced before it is promoted (used while shrinking the source archive). */
        void setDurableOutputs(boolean durable) {
            this.durableOutputs = durable;
        }

        boolean isDurableOutputs() {
            return durableOutputs;
        }

        void bindSource(List<Path> sourceVolumes, Path journalPath, UnboxJournal journal) {
            this.sources = sourceVolumes;
            this.journalPath = journalPath;
            this.journal = journal;
        }

        void refuseToOverwriteSource(Path target) throws IOException {
            if (!Files.exists(target)) {
                return;
            }
            for (Path source : sources) {
                if (Files.exists(source) && Files.isSameFile(source, target)) {
                    throw new IOException("An archive entry would overwrite the source archive itself (" + target
                            + "); choose a different output folder.");
                }
            }
        }

        /**
         * Moves a verified file into place. On a file system that ignores letter case (the default on macOS and
         * Windows) two entries such as "A.txt" and "a.txt" name the same file; the later one is then written under a
         * numbered name, so that neither is lost when the source is deleted.
         */
        synchronized Path promote(Path part, Path target, String entryName) throws IOException {
            Path written = target;
            if (collides(target)) {
                String file = target.getFileName().toString();
                int dot = file.lastIndexOf('.');
                String stem = dot > 0 ? file.substring(0, dot) : file;
                String extension = dot > 0 ? file.substring(dot) : "";
                for (int i = 2; Files.exists(written, LinkOption.NOFOLLOW_LINKS); i++) {
                    written = target.resolveSibling(stem + " (" + i + ")" + extension);
                }
                warn(entryName, "'" + entryName + "' differs only in letter case from another entry and was saved as "
                        + written.getFileName());
            }
            Files.move(part, written, StandardCopyOption.REPLACE_EXISTING);
            promoted.put(foldName(written), written);
            return written;
        }

        /** True if target is, on disk, a file this run already wrote for a differently spelled entry name. */
        synchronized boolean collides(Path target) throws IOException {
            Path previous = promoted.get(foldName(target));
            return previous != null && !previous.toString().equals(target.toString())
                    && Files.exists(previous, LinkOption.NOFOLLOW_LINKS)
                    && Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && Files.isSameFile(previous, target);
        }

        private static String foldName(Path path) {
            return Normalizer.normalize(path.toString(), Normalizer.Form.NFC)
                    .toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
        }

        private synchronized void openOutput(FileOutputStream out, Path dir) {
            currentOutput = out;
            currentOutputDir = dir;
            outputExposed = false;
        }

        private synchronized void closeOutput() {
            currentOutput = null;
        }

        private synchronized boolean isOutputExposed() {
            return outputExposed;
        }

        /**
         * Must be called before any source byte is punched, truncated or deleted. Makes the output written so far
         * durable and records that the source is no longer intact, so the job is never resumed wrongly.
         */
        void beforeSourceFree() throws IOException {
            synchronized (this) {
                if (currentOutput != null) {
                    currentOutput.flush();
                    currentOutput.getFD().sync();
                    syncDirectoryQuietly(currentOutputDir);
                    outputExposed = true;
                }
            }
            if (journal != null && journalPath != null) {
                synchronized (journal) {
                    if (!journal.sourceConsumed || journal.unsavedLinks) {
                        journal.sourceConsumed = true;
                        journal.unsavedLinks = false;
                        JournalStore.saveAtomic(journalPath, journal);
                    }
                }
            }
        }

        synchronized void warn(String entry, String message) {
            warnings.add(message);
            emit(entry, bytesExtracted.get(), message);
        }

        /** Something in the archive could not be reproduced on disk, so the source must not be deleted. */
        void keepSource(String entry, String message) {
            sourceMustBeKept = true;
            warn(entry, message);
        }

        boolean sourceMustBeKept() {
            return sourceMustBeKept;
        }

        List<String> warnings() {
            return List.copyOf(warnings);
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

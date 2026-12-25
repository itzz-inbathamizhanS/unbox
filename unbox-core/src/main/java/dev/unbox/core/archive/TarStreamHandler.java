package dev.unbox.core.archive;

import dev.unbox.core.fs.ForwardHolePunchingInputStream;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Streaming TAR and compressed TAR (.tar.gz, .tar.zst, .tar.xz, .tar.bz2) extractor.
 */
final class TarStreamHandler {
    private TarStreamHandler() {
    }

    static InputStream wrapDecompressor(InputStream raw, ArchiveFormat format) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(raw, 256 * 1024);
        return switch (format) {
            case TAR -> buffered;
            case TAR_GZ -> new GzipCompressorInputStream(buffered, true);
            case TAR_ZST -> new ZstdCompressorInputStream(buffered);
            case TAR_XZ -> new XZCompressorInputStream(buffered, true);
            case TAR_BZ2 -> new BZip2CompressorInputStream(buffered, true);
            default -> throw new IOException("Unsupported tar format: " + format);
        };
    }

    static List<ArchiveEntryInfo> listEntries(InputStream raw, ArchiveFormat format, int maxEntries) throws IOException {
        List<ArchiveEntryInfo> entries = new ArrayList<>();
        try (InputStream decompressed = wrapDecompressor(raw, format);
             TarArchiveInputStream tarIn = new TarArchiveInputStream(decompressed)) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
                entries.add(new ArchiveEntryInfo(
                        entry.getName(),
                        entry.getSize(),
                        -1L,
                        entry.isDirectory(),
                        -1L,
                        -1L,
                        false
                ));
                if (maxEntries > 0 && entries.size() >= maxEntries) {
                    break;
                }
            }
        }
        return entries;
    }

    static void extract(
            InputStream raw,
            ArchiveFormat format,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            ForwardHolePunchingInputStream holePunchStream
    ) throws IOException {
        if (holePunchStream != null) {
            holePunchStream.onBeforePunch(reporter::beforeSourceFree);
        }
        Set<String> resumed = ExtractionSupport.completedBefore(journal);
        Path root = options.outputDir().toAbsolutePath().normalize();
        Deferred deferred = new Deferred(root, reporter, journalPath, journal, holePunchStream);

        try (MarkerWatchingStream decompressed = new MarkerWatchingStream(wrapDecompressor(raw, format));
             TarArchiveInputStream tarIn = new TarArchiveInputStream(decompressed) {
                 @Override
                 protected boolean isEOFRecord(byte[] record) {
                     boolean end = super.isEOFRecord(record);
                     if (end && record != null) {
                         decompressed.markerSeen = true;
                     }
                     return end;
                 }
             }) {
            try {
                TarArchiveEntry entry;
                while ((entry = tarIn.getNextEntry()) != null) {
                    if (control != null) {
                        control.checkpoint();
                    }
                    extractEntry(tarIn, entry, options, root, resumed, reporter, control, journalPath, journal,
                            holePunchStream, deferred);
                }
            } catch (IOException | RuntimeException failed) {
                // The archive may be partly gone already, so the links read so far only exist here
                if (holePunchStream != null && holePunchStream.getBytesFreed() > 0) {
                    try {
                        deferred.create();
                    } catch (IOException suppressed) {
                        failed.addSuppressed(suppressed);
                    }
                }
                throw failed;
            }

            if (!decompressed.markerSeen) {
                long freed = holePunchStream != null ? holePunchStream.getBytesFreed() : 0L;
                if (freed > 0) {
                    deferred.create();
                }
                throw new IOException("Truncated tar archive: the end-of-archive marker is missing, so entries may be lost. "
                        + (holePunchStream == null ? "" : freed == 0 ? "The source archive was not modified."
                        : "The source archive was not deleted, but " + UnboxUtils.formatBytes(freed)
                        + " of it had already been freed."));
            }

            // Read to the very end: this verifies the compressed stream's trailer and finds data a delete would lose
            if (holePunchStream != null) {
                holePunchStream.stopPunching();
            }
            try {
                decompressed.drain();
                if (decompressed.dataAfterMarker) {
                    reporter.keepSource("", "The archive has data after its end-of-archive marker that was not extracted");
                }
            } catch (IOException e) {
                if (e.getMessage() == null || !e.getMessage().contains("Garbage after")) {
                    throw new IOException("Compressed tar is truncated or corrupt: " + e.getMessage(), e);
                }
                reporter.keepSource("", "The archive has unrecognised data after its compressed stream");
            }
            deferred.create();
        }
    }

    private static void extractEntry(
            TarArchiveInputStream tarIn,
            TarArchiveEntry entry,
            UnboxOptions options,
            Path root,
            Set<String> resumed,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            ForwardHolePunchingInputStream holePunchStream,
            Deferred deferred
    ) throws IOException {
        String name = entry.getName();
        if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
            return;
        }

        if (entry.isSymbolicLink()) {
            deferred.symlink(name, UnboxUtils.safeResolve(root, name), entry.getLinkName());
            return;
        }
        if (entry.isLink()) {
            deferred.hardLink(name, UnboxUtils.safeResolve(root, name), entry.getLinkName());
            return;
        }
        if (entry.isCharacterDevice() || entry.isBlockDevice() || entry.isFIFO() || !tarIn.canReadEntryData(entry)) {
            deferred.cannotRecreate(name, "Could not recreate special entry " + name + " (device, pipe or unsupported type)");
            return;
        }

        Path target = UnboxUtils.safeResolve(root, name);
        if (ExtractionSupport.alreadyExtracted(resumed, name, target, entry.isDirectory(), entry.getRealSize())) {
            deferred.pending.remove(target);
            return;
        }
        TarLinks.requireParentInside(root, target);

        if (entry.isDirectory()) {
            if (Files.isSymbolicLink(target) && !TarLinks.resolvesInside(root, target)) {
                throw new IOException("Blocked unsafe archive entry path (leads outside the output folder through a link): " + name);
            }
            ExtractionSupport.createDirectories(target, reporter.isDurableOutputs());
            if (!target.equals(root)) {
                deferred.directoryModes.put(target, entry.getMode());
            }
        } else {
            reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
            ExtractionSupport.copyStream(tarIn, target, control, null, reporter, name);
            try {
                Files.setLastModifiedTime(target, entry.getLastModifiedTime());
            } catch (IOException | RuntimeException ignored) {
                // timestamps are best-effort
            }
            applyMode(target, entry.getMode(), 0);
        }
        deferred.pending.remove(target); // a later entry replaces an earlier link of the same name
        recordDone(name, reporter, journalPath, journal, holePunchStream);
    }

    private static void recordDone(
            String name,
            ExtractionSupport.ProgressReporter reporter,
            Path journalPath,
            UnboxJournal journal,
            ForwardHolePunchingInputStream holePunchStream
    ) throws IOException {
        long freed = holePunchStream != null ? holePunchStream.getBytesFreed() : 0L;
        if (holePunchStream != null) {
            reporter.setArchiveBytesFreedOrSkipped(freed);
        }
        if (journal != null) {
            journal.bytesExtracted = reporter.getBytesExtracted();
        }
        ExtractionSupport.recordEntryDone(journalPath, journal, name, freed);
        reporter.incrementEntriesDone(name, "Extracted " + name);
    }

    /** Restores the rwx bits (never setuid, setgid or sticky) on POSIX file systems. */
    private static void applyMode(Path target, int mode, int alwaysSet) {
        int bits = mode & 0777;
        if (bits == 0) {
            return;
        }
        bits |= alwaysSet;
        PosixFilePermission[] order = PosixFilePermission.values(); // OWNER_READ (0400) down to OTHERS_EXECUTE (0001)
        Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
        for (int i = 0; i < order.length; i++) {
            if ((bits & (0400 >> i)) != 0) {
                permissions.add(order[i]);
            }
        }
        try {
            Files.setPosixFilePermissions(target, permissions);
        } catch (IOException | UnsupportedOperationException ignored) {
            // not a POSIX file system
        }
    }

    /** Symlinks, hard links whose target is not there yet, and directory modes: all applied after the files. */
    private static final class Deferred {
        private record Link(String name, String linkText, boolean symbolic) {
        }

        private final Path root;
        private final ExtractionSupport.ProgressReporter reporter;
        private final Path journalPath;
        private final UnboxJournal journal;
        private final ForwardHolePunchingInputStream holePunchStream;
        final Map<Path, Link> pending = new LinkedHashMap<>();
        final Map<Path, Integer> directoryModes = new LinkedHashMap<>();
        private Boolean symlinksSupported;

        Deferred(Path root, ExtractionSupport.ProgressReporter reporter, Path journalPath, UnboxJournal journal,
                 ForwardHolePunchingInputStream holePunchStream) {
            this.root = root;
            this.reporter = reporter;
            this.journalPath = journalPath;
            this.journal = journal;
            this.holePunchStream = holePunchStream;
        }

        /**
         * The source is destroyed progressively while punching, so it can only still be "kept" whole if this is
         * reported before the first punch; in that case punching stops for good.
         */
        void cannotRecreate(String name, String message) {
            if (holePunchStream != null && holePunchStream.getBytesFreed() == 0) {
                holePunchStream.stopPunching();
            }
            reporter.keepSource(name, message);
        }

        void symlink(String name, Path target, String linkText) throws IOException {
            if (!TarLinks.looksSafe(root, target, linkText)) {
                cannotRecreate(name, "Skipped unsafe symlink " + name + " -> " + linkText + " (points outside the output folder)");
                return;
            }
            if (symlinksSupported == null) {
                Files.createDirectories(root);
                symlinksSupported = TarLinks.symlinksSupported(root);
            }
            if (!symlinksSupported) {
                cannotRecreate(name, "Could not create symlink " + name + " -> " + linkText
                        + " (not permitted on this system; on Windows enable Developer Mode or run as administrator)");
                return;
            }
            pending.put(target, new Link(name, linkText, true));
            if (journal != null) {
                journal.pendingLinks.put(name, linkText);
                journal.unsavedLinks = true;
            }
        }

        void hardLink(String name, Path target, String linkText) throws IOException {
            Link link = new Link(name, linkText, false);
            pending.remove(target);
            if (createHardLink(target, link) != null) {
                pending.put(target, link);
            }
        }

        /** Null on success, otherwise why not. */
        private String createHardLink(Path target, Link link) throws IOException {
            try {
                Path existing = UnboxUtils.safeResolve(root, link.linkText());
                TarLinks.requireParentInside(root, existing);
                TarLinks.requireParentInside(root, target);
                if (!Files.isRegularFile(existing, LinkOption.NOFOLLOW_LINKS)) {
                    return "its target is not an extracted file";
                }
                if (reporter.collides(target)) {
                    return "another entry differs from it only in letter case";
                }
                if (!(Files.exists(target) && Files.isSameFile(existing, target))) {
                    reporter.refuseToOverwriteSource(target);
                    ExtractionSupport.createDirectories(target.getParent(), reporter.isDurableOutputs());
                    Files.deleteIfExists(target);
                    Files.createLink(target, existing);
                }
            } catch (IOException | UnsupportedOperationException e) {
                return e.getMessage();
            }
            done(target, link);
            return null;
        }

        private void done(Path target, Link link) throws IOException {
            if (journal != null) {
                journal.pendingLinks.remove(link.name());
            }
            if (reporter.isDurableOutputs()) {
                ExtractionSupport.syncDirectoryQuietly(target.getParent());
            }
            recordDone(link.name(), reporter, journalPath, journal, holePunchStream);
        }

        void create() throws IOException {
            List<Map.Entry<Path, Link>> links = new ArrayList<>(pending.entrySet());
            pending.clear();
            for (Map.Entry<Path, Link> e : links) {
                if (!e.getValue().symbolic()) {
                    String problem = createHardLink(e.getKey(), e.getValue());
                    if (problem != null) {
                        cannotRecreate(e.getValue().name(), "Could not create hard link " + e.getValue().name()
                                + " -> " + e.getValue().linkText() + ": " + problem);
                    }
                }
            }
            Map<Path, Link> created = new LinkedHashMap<>();
            for (Map.Entry<Path, Link> e : links) {
                Path target = e.getKey();
                Link link = e.getValue();
                if (!link.symbolic()) {
                    continue;
                }
                try {
                    TarLinks.requireParentInside(root, target);
                    reporter.refuseToOverwriteSource(target);
                    Files.createDirectories(target.getParent());
                    if (reporter.collides(target)) {
                        throw new IOException("another entry differs from it only in letter case");
                    }
                    Files.deleteIfExists(target); // fails, and is reported, for a non-empty directory
                    Files.createSymbolicLink(target, target.getFileSystem().getPath(link.linkText()));
                    created.put(target, link);
                } catch (IOException | RuntimeException ex) {
                    cannotRecreate(link.name(), "Could not create symlink " + link.name() + " -> " + link.linkText()
                            + ": " + ex.getMessage());
                }
            }
            // Only now that all of them exist can chains of links be resolved; removing one can change another
            boolean removed = true;
            while (removed) {
                removed = false;
                for (var it = created.entrySet().iterator(); it.hasNext(); ) {
                    var e = it.next();
                    if (!TarLinks.symlinkStaysInside(root, e.getKey())) {
                        Files.delete(e.getKey());
                        it.remove();
                        removed = true;
                        cannotRecreate(e.getValue().name(), "Skipped unsafe symlink " + e.getValue().name() + " -> "
                                + e.getValue().linkText() + " (resolves outside the output folder)");
                    }
                }
            }
            for (Map.Entry<Path, Link> e : created.entrySet()) {
                done(e.getKey(), e.getValue());
            }
            // Deepest first; the owner keeps full access so the tree can still be managed
            List<Path> directories = new ArrayList<>(directoryModes.keySet());
            directories.sort(Comparator.comparingInt(Path::getNameCount).reversed());
            for (Path dir : directories) {
                if (!Files.isSymbolicLink(dir)) {
                    applyMode(dir, directoryModes.get(dir), 0700);
                }
            }
        }
    }

    /** Remembers whether anything other than zeros follows the end-of-archive marker. */
    private static final class MarkerWatchingStream extends FilterInputStream {
        boolean markerSeen;
        boolean dataAfterMarker;

        MarkerWatchingStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (markerSeen && b > 0) {
                dataAfterMarker = true;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            for (int i = 0; markerSeen && !dataAfterMarker && i < n; i++) {
                dataAfterMarker = b[off + i] != 0;
            }
            return n;
        }

        // No skip or mark, so that every byte passes through read() exactly once
        @Override
        public long skip(long n) throws IOException {
            int got = n <= 0 ? 0 : read(new byte[(int) Math.min(n, 8192)]);
            return Math.max(0, got);
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        void drain() throws IOException {
            byte[] buffer = new byte[64 * 1024];
            while (read(buffer, 0, buffer.length) != -1) {
                // checked in read()
            }
        }
    }
}

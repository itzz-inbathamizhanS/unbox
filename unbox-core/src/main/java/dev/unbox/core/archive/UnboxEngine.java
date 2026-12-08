package dev.unbox.core.archive;

import dev.unbox.core.fs.ForwardHolePunchingInputStream;
import dev.unbox.core.fs.InPlaceShrinkChannel;
import dev.unbox.core.http.HttpProbeResult;
import dev.unbox.core.http.HttpRangeClient;
import dev.unbox.core.http.HttpRangeSeekableChannel;
import dev.unbox.core.journal.JournalStore;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.preflight.PreflightAnalyzer;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Main Unbox engine facade used independently by both unbox-cli and unbox-desktop.
 */
public class UnboxEngine {
    private final HttpRangeClient httpClient;

    public UnboxEngine() {
        this.httpClient = new HttpRangeClient();
    }

    public UnboxEngine(HttpRangeClient httpClient) {
        this.httpClient = httpClient;
    }

    /**
     * Probes a remote URL and lists archive entries (using Range requests for ZIP/7z when supported).
     */
    public RemoteArchivePreview listRemote(URI uri, UnboxOptions options) throws IOException, InterruptedException {
        HttpProbeResult probe = httpClient.probe(uri, options.headers());
        // From here on talk to the post-redirect host with credentials stripped if it is a different origin
        options = options.withHeaders(probe.effectiveHeaders(options.headers()));
        ArchiveFormat format = ArchiveFormat.detectFromName(probe.fileName());
        if (format == ArchiveFormat.UNKNOWN) {
            format = ArchiveFormat.detectFromName(uri.toString());
        }
        if (format == ArchiveFormat.UNKNOWN && probe.supportsRandomAccess()) {
            byte[] magic = httpClient.readRange(probe.finalUri(), options.headers(), 0, 16);
            format = ArchiveFormat.detectFromMagic(magic);
        }

        if (format == ArchiveFormat.ZIP && probe.supportsRandomAccess()) {
            try (HttpRangeSeekableChannel ch = new HttpRangeSeekableChannel(httpClient, probe.finalUri(), options.headers(), probe.contentLength())) {
                List<ArchiveEntryInfo> entries = ZipHandler.listSeekable(ch);
                return new RemoteArchivePreview(probe, format, entries, true,
                        "Indexed via HTTP Range (" + UnboxUtils.formatBytes(ch.getNetworkBytesFetched()) + " read)");
            }
        }

        if (format == ArchiveFormat.SEVEN_Z && probe.supportsRandomAccess()) {
            try (HttpRangeSeekableChannel ch = new HttpRangeSeekableChannel(httpClient, probe.finalUri(), options.headers(), probe.contentLength())) {
                List<ArchiveEntryInfo> entries = SevenZipHandler.listEntries(ch, options.password());
                return new RemoteArchivePreview(probe, format, entries, true,
                        "Indexed 7z via HTTP Range (" + UnboxUtils.formatBytes(ch.getNetworkBytesFetched()) + " read)");
            }
        }

        if (format.isTarFamily()) {
            try (InputStream stream = httpClient.openStream(probe.finalUri(), options.headers(), 0)) {
                InputStream capped = limitStream(stream, 2L * 1024L * 1024L);
                List<ArchiveEntryInfo> partial;
                try {
                    partial = TarStreamHandler.listEntries(capped, format, 100);
                } catch (IOException truncated) {
                    partial = List.of();
                }
                return new RemoteArchivePreview(probe, format, partial, false,
                        partial.isEmpty()
                                ? "TAR archives stream sequentially from start — click 'Unbox Now' to extract live without saving."
                                : "Previewed first " + partial.size() + " entries from initial 2 MB (TAR streams live without Range).");
            }
        }

        return new RemoteArchivePreview(probe, format, List.of(), false,
                probe.supportsRandomAccess()
                        ? "Format " + format + " cannot preview remotely without downloading."
                        : "Server does not support HTTP Range requests; will stream sequentially if supported.");
    }

    /**
     * Streams a remote archive directly to extracted files on disk with zero archive file stored.
     */
    public UnboxResult extractRemote(
            URI uri,
            UnboxOptions options,
            ProgressSnapshot.Listener listener,
            JobControl control
    ) throws IOException, InterruptedException {
        long startMs = System.currentTimeMillis();
        Files.createDirectories(options.outputDir());

        var reporter = new ExtractionSupport.ProgressReporter(listener, -1L, 0);
        reporter.setPhase(ProgressSnapshot.Phase.PROBING);
        reporter.emitNow("", "Probing remote archive...");

        HttpProbeResult probe = httpClient.probe(uri, options.headers());
        // From here on talk to the post-redirect host with credentials stripped if it is a different origin,
        // and send If-Range so a file that changed since the probe is rejected instead of silently mixed in.
        options = options.withHeaders(probe.effectiveHeaders(options.headers()));
        ArchiveFormat format = ArchiveFormat.detectFromName(probe.fileName());
        if (format == ArchiveFormat.UNKNOWN) {
            format = ArchiveFormat.detectFromName(uri.toString());
        }
        if (format == ArchiveFormat.UNKNOWN && probe.supportsRandomAccess()) {
            byte[] magic = httpClient.readRange(probe.finalUri(), options.headers(), 0, 16);
            format = ArchiveFormat.detectFromMagic(magic);
        }

        Path journalPath = JournalStore.journalPathFor(options.outputDir(), uri.toString());
        UnboxJournal journal = loadOrCreateJournal(journalPath, uri.toString(), options, "REMOTE_STREAM",
                probe.validator(), reporter);

        try {
            if (format == ArchiveFormat.ZIP) {
                if (probe.supportsRandomAccess()) {
                    ZipHandler.extractRemoteIndexed(
                            httpClient, probe.finalUri(), probe.contentLength(),
                            options, reporter, control, journalPath, journal
                    );
                } else {
                    try (InputStream stream = httpClient.openStream(probe.finalUri(), options.headers(), 0)) {
                        ZipHandler.extractRemoteSequential(
                                stream, probe.contentLength(), options, reporter, control, journalPath, journal
                        );
                    }
                }
            } else if (format.isTarFamily()) {
                try (InputStream stream = httpClient.openStream(probe.finalUri(), options.headers(), 0)) {
                    TarStreamHandler.extract(stream, format, options, reporter, control, journalPath, journal, null);
                }
            } else if (format == ArchiveFormat.SEVEN_Z) {
                if (!probe.supportsRandomAccess()) {
                    throw new IOException("Server does not support HTTP Range requests, which are required to stream .7z without saving to disk.");
                }
                try (HttpRangeSeekableChannel ch = new HttpRangeSeekableChannel(httpClient, probe.finalUri(), options.headers(), probe.contentLength())) {
                    SevenZipHandler.extract(ch, options, reporter, control, journalPath, journal);
                }
            } else if (format == ArchiveFormat.RAR) {
                try (InputStream stream = httpClient.openStream(probe.finalUri(), options.headers(), 0)) {
                    RarHandler.extractStream(stream, options, reporter, control, journalPath, journal, null);
                }
            } else {
                throw new IOException("Unsupported remote archive format for " + probe.fileName());
            }

            journal.completed = true;
            JournalStore.deleteQuietly(journalPath);
            reporter.setPhase(ProgressSnapshot.Phase.COMPLETED);
            reporter.emitNow("", "Completed streaming extraction!");

            return new UnboxResult(
                    true,
                    options.outputDir(),
                    reporter.getEntriesDone(),
                    reporter.getBytesExtracted(),
                    probe.contentLength() > 0 ? probe.contentLength() : reporter.getBytesExtracted(),
                    System.currentTimeMillis() - startMs,
                    true,
                    "Stream-extracted directly to " + options.outputDir() + " (0 bytes archive saved)"
            );
        } catch (Exception ex) {
            boolean wasCancelled = (ex instanceof java.util.concurrent.CancellationException)
                    || (control != null && control.isCancelled());
            reporter.setPhase(wasCancelled ? ProgressSnapshot.Phase.CANCELLED : ProgressSnapshot.Phase.FAILED);
            reporter.emitNow("", wasCancelled ? "Cancelled by user" : ex.getMessage());
            throw ex;
        }
    }

    /**
     * Runs a preflight space check for a local archive without modifying any files.
     */
    public PreflightReport checkLocal(Path archivePath, Path outputDir, String password) throws IOException {
        Path abs = archivePath.toAbsolutePath().normalize();
        if (!Files.exists(abs)) {
            throw new IOException("Archive does not exist: " + abs);
        }
        ArchiveFormat format = detectLocalFormat(abs);
        long totalArchiveSize = computeTotalLocalArchiveSize(abs, format);
        List<ArchiveEntryInfo> entries = listLocalSafe(abs, format, password);
        return PreflightAnalyzer.analyzeLocal(abs, outputDir, format, totalArchiveSize, entries, false);
    }

    public List<ArchiveEntryInfo> listLocal(Path archivePath, String password) throws IOException {
        Path abs = archivePath.toAbsolutePath().normalize();
        ArchiveFormat format = detectLocalFormat(abs);
        return listLocalSafe(abs, format, password);
    }

    /**
     * Extracts an already-downloaded archive in place, shrinking it as it goes.
     */
    public UnboxResult extractLocalInPlace(
            Path archivePath,
            UnboxOptions options,
            ProgressSnapshot.Listener listener,
            JobControl control
    ) throws IOException {
        long startMs = System.currentTimeMillis();
        Path abs = archivePath.toAbsolutePath().normalize();
        if (!Files.exists(abs)) {
            throw new IOException("Archive not found: " + abs);
        }

        refuseToResumeDestroyedArchive(abs, options);

        ArchiveFormat format = detectLocalFormat(abs);
        long totalArchiveSize = computeTotalLocalArchiveSize(abs, format);
        List<ArchiveEntryInfo> entries = listLocalSafe(abs, format, options.password());

        PreflightReport preflight = PreflightAnalyzer.analyzeLocal(
                abs, options.outputDir(), format, totalArchiveSize, entries, options.keepArchive()
        );
        if (!preflight.feasible()) {
            throw new IOException("Preflight check failed: " + preflight.summary());
        }
        if (!options.keepArchive() && !options.confirmShrinkInPlace()) {
            throw new IllegalStateException("In-place shrinking modifies and deletes the source archive. Pass confirmShrinkInPlace=true (or --yes in CLI).");
        }

        Files.createDirectories(options.outputDir());
        Path journalPath = JournalStore.journalPathFor(options.outputDir(), abs.toString());
        UnboxJournal journal = loadOrCreateJournal(journalPath, abs.toString(), options, "LOCAL_SHRINK");

        var reporter = new ExtractionSupport.ProgressReporter(listener, preflight.estimatedOutputBytes(), entries.size());
        // fsync every extracted file before the matching part of the source is freed
        reporter.setDurableOutputs(!options.keepArchive());
        reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
        reporter.emitNow("", "Starting in-place extraction (" + preflight.strategy() + ")...");

        boolean deletedSource = false;
        long bytesFreed = 0L;
        List<Path> splitPartsToCleanup = format.isSplit() ? SplitVolumeResolver.resolveParts(abs) : List.of(abs);

        try {
            if (format == ArchiveFormat.ZIP) {
                ZipHandler.extractLocalReverseTruncate(abs, options, reporter, control, journalPath, journal);
                bytesFreed = journal.archiveBytesFreed;
            } else if (format.isTarFamily()) {
                try (InPlaceShrinkChannel ch = new InPlaceShrinkChannel(abs, options.keepArchive());
                     ForwardHolePunchingInputStream hp = new ForwardHolePunchingInputStream(ch, options.holePunchChunkBytes())) {
                    TarStreamHandler.extract(hp, format, options, reporter, control, journalPath, journal,
                            options.keepArchive() ? null : hp);
                    bytesFreed = ch.getBytesFreed();
                }
            } else if (format == ArchiveFormat.SEVEN_Z) {
                try (InPlaceShrinkChannel ch = new InPlaceShrinkChannel(abs, options.keepArchive())) {
                    SevenZipHandler.extract(ch, options, reporter, control, journalPath, journal);
                    bytesFreed = ch.getBytesFreed();
                }
            } else if (format == ArchiveFormat.SPLIT_ZIP) {
                List<Path> parts = SplitVolumeResolver.resolveParts(abs);
                try (SplitSeekableChannel ch = new SplitSeekableChannel(parts, !options.keepArchive());
                     var zipFile = org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(ch).get()) {
                    List<org.apache.commons.compress.archivers.zip.ZipArchiveEntry> splitEntries = new java.util.ArrayList<>();
                    var en = zipFile.getEntries();
                    while (en.hasMoreElements()) {
                        splitEntries.add(en.nextElement());
                    }
                    // Process front-to-back so completed leading .001/.002 parts can be safely deleted in order
                    splitEntries.sort(java.util.Comparator.comparingLong(org.apache.commons.compress.archivers.zip.ZipArchiveEntry::getLocalHeaderOffset));
                    for (int i = 0; i < splitEntries.size(); i++) {
                        if (control != null) control.checkpoint();
                        var ze = splitEntries.get(i);
                        if (!ExtractionSupport.isSelected(ze.getName(), options.selectedEntries())) continue;
                        if (journal.completedEntries.contains(ze.getName())) continue;
                        Path target = UnboxUtils.safeResolve(options.outputDir(), ze.getName());
                        if (ze.isDirectory()) {
                            Files.createDirectories(target);
                        } else {
                            try (InputStream in = zipFile.getInputStream(ze)) {
                                ExtractionSupport.copyStreamVerified(in, target, ze.getCrc(), control, null, reporter, ze.getName());
                            }
                        }
                        if (options.selectedEntries() == null && i + 1 < splitEntries.size()) {
                            long nextHeaderOffset = splitEntries.get(i + 1).getLocalHeaderOffset();
                            ch.markSequentialCursorAndCleanup(nextHeaderOffset);
                        }
                        ExtractionSupport.recordEntryDone(journalPath, journal, ze.getName(), ch.getBytesFreed());
                        reporter.incrementEntriesDone(ze.getName(), "Extracted " + ze.getName());
                    }
                    bytesFreed = ch.getBytesFreed();
                }
            } else if (format == ArchiveFormat.SPLIT_SEVEN_Z) {
                List<Path> parts = SplitVolumeResolver.resolveParts(abs);
                try (SplitSeekableChannel ch = new SplitSeekableChannel(parts, !options.keepArchive())) {
                    SevenZipHandler.extract(ch, options, reporter, control, journalPath, journal);
                    bytesFreed = ch.getBytesFreed();
                }
            } else if (format == ArchiveFormat.RAR || format == ArchiveFormat.SPLIT_RAR) {
                byte[] magic = RarHandler.readHead(abs);
                if (RarHandler.isRar5(magic)) {
                    if (options.selectedEntries() != null) {
                        throw new IOException("Selective extraction is not supported for RAR5 archives: the external "
                                + "7-Zip/UnRAR fallback always extracts everything.");
                    }
                    RarHandler.extractRar5WithSystemTool(abs, options.outputDir(), options.password());
                } else {
                    try (InPlaceShrinkChannel ch = new InPlaceShrinkChannel(abs, options.keepArchive());
                         ForwardHolePunchingInputStream hp = new ForwardHolePunchingInputStream(ch, options.holePunchChunkBytes())) {
                        RarHandler.extractStream(hp, options, reporter, control, journalPath, journal,
                                options.keepArchive() ? null : hp);
                        bytesFreed = ch.getBytesFreed();
                    }
                }
            } else {
                throw new IOException("Unsupported local archive format: " + abs.getFileName());
            }

            if (!options.keepArchive() && options.selectedEntries() == null) {
                reporter.setPhase(ProgressSnapshot.Phase.VERIFYING);
                reporter.emitNow("", "Verifying extracted files against the archive index...");
                ManifestVerifier.verify(entries, options.outputDir());
                deletedSource = cleanupPathsAfterVerification(splitPartsToCleanup);
                bytesFreed = Math.max(bytesFreed, totalArchiveSize);
            }

            journal.completed = true;
            JournalStore.deleteQuietly(journalPath);
            reporter.setPhase(ProgressSnapshot.Phase.COMPLETED);
            reporter.setArchiveBytesFreedOrSkipped(bytesFreed);
            reporter.emitNow("", "Extraction complete!");

            return new UnboxResult(
                    true,
                    options.outputDir(),
                    reporter.getEntriesDone(),
                    reporter.getBytesExtracted(),
                    bytesFreed,
                    System.currentTimeMillis() - startMs,
                    deletedSource,
                    "Extracted " + reporter.getEntriesDone() + " entries (" + UnboxUtils.formatBytes(reporter.getBytesExtracted()) + ")"
            );
        } catch (Exception ex) {
            boolean wasCancelled = (ex instanceof java.util.concurrent.CancellationException)
                    || (control != null && control.isCancelled());
            reporter.setPhase(wasCancelled ? ProgressSnapshot.Phase.CANCELLED : ProgressSnapshot.Phase.FAILED);
            reporter.emitNow("", wasCancelled ? "Cancelled by user" : ex.getMessage());
            throw ex;
        }
    }

    private static ArchiveFormat detectLocalFormat(Path path) throws IOException {
        ArchiveFormat format = ArchiveFormat.detectFromName(path.getFileName().toString());
        if (format != ArchiveFormat.UNKNOWN) {
            return format;
        }
        return ArchiveFormat.detectFromMagic(RarHandler.readHead(path));
    }

    private static long computeTotalLocalArchiveSize(Path abs, ArchiveFormat format) throws IOException {
        if (format.isSplit()) {
            long sum = 0;
            for (Path p : SplitVolumeResolver.resolveParts(abs)) {
                sum += Files.size(p);
            }
            return sum;
        }
        return Files.size(abs);
    }

    private static List<ArchiveEntryInfo> listLocalSafe(Path abs, ArchiveFormat format, String password) throws IOException {
        try {
            return switch (format) {
                case ZIP -> ZipHandler.listLocalWithFallback(abs, password);
                case SEVEN_Z -> {
                    try (InPlaceShrinkChannel ch = new InPlaceShrinkChannel(abs, true)) {
                        yield SevenZipHandler.listEntries(ch, password);
                    }
                }
                case SPLIT_ZIP -> {
                    try (SplitSeekableChannel ch = new SplitSeekableChannel(SplitVolumeResolver.resolveParts(abs), false)) {
                        yield ZipHandler.listSeekable(ch);
                    }
                }
                case SPLIT_SEVEN_Z -> {
                    try (SplitSeekableChannel ch = new SplitSeekableChannel(SplitVolumeResolver.resolveParts(abs), false)) {
                        yield SevenZipHandler.listEntries(ch, password);
                    }
                }
                case RAR, SPLIT_RAR -> RarHandler.listLocal(abs, password);
                default -> List.of();
            };
        } catch (IOException ignored) {
            // Sequential formats like .tar.gz or RAR5 without external tool fall back to size estimation
            return List.of();
        }
    }

    private static boolean cleanupPathsAfterVerification(List<Path> paths) throws IOException {
        boolean allDeleted = true;
        for (Path p : paths) {
            allDeleted &= Files.deleteIfExists(p) || !Files.exists(p);
        }
        return allDeleted;
    }

    private static InputStream limitStream(InputStream in, long maxBytes) {
        return new InputStream() {
            private long remaining = maxBytes;

            @Override
            public int read() throws IOException {
                if (remaining <= 0) return -1;
                int b = in.read();
                if (b != -1) remaining--;
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (remaining <= 0) return -1;
                int toRead = (int) Math.min(len, remaining);
                int n = in.read(b, off, toRead);
                if (n > 0) remaining -= n;
                return n;
            }
        };
    }

    private static UnboxJournal loadOrCreateJournal(Path journalPath, String source, UnboxOptions options, String mode) throws IOException {
        return loadOrCreateJournal(journalPath, source, options, mode, null, null);
    }

    /**
     * Local in-place shrinking frees archive bytes as it goes. If such a job was interrupted, the archive is no
     * longer a valid archive (ZIP lost its central directory, tar.* lost its stream header, ...), so "resuming"
     * would fail in confusing ways or worse. Say so clearly before touching anything.
     */
    private static void refuseToResumeDestroyedArchive(Path archive, UnboxOptions options) {
        if (!options.resume() || options.keepArchive()) {
            return;
        }
        Path journalPath = JournalStore.journalPathFor(options.outputDir(), archive.toString());
        UnboxJournal previous;
        try {
            previous = JournalStore.load(journalPath).orElse(null);
        } catch (IOException unreadable) {
            return;
        }
        if (previous != null && !previous.completed && "LOCAL_SHRINK".equals(previous.mode) && previous.archiveBytesFreed > 0) {
            throw new IllegalStateException("A previous in-place shrink of '" + archive.getFileName() + "' was interrupted after "
                    + UnboxUtils.formatBytes(previous.archiveBytesFreed) + " of the archive had already been freed, so it "
                    + "is no longer an intact archive and cannot be resumed automatically. Files extracted before the "
                    + "interruption are in '" + options.outputDir() + "'. If you want to try anyway, delete '"
                    + journalPath.getFileName() + "' from that folder and run again.");
        }
    }

    private static UnboxJournal loadOrCreateJournal(
            Path journalPath, String source, UnboxOptions options, String mode,
            String remoteValidator, ExtractionSupport.ProgressReporter reporter
    ) throws IOException {
        if (options.resume()) {
            var existing = JournalStore.load(journalPath);
            if (existing.isPresent() && !existing.get().completed) {
                UnboxJournal prior = existing.get();
                boolean remoteChanged = remoteValidator != null && prior.remoteValidator != null
                        && !remoteValidator.equals(prior.remoteValidator);
                if (!remoteChanged) {
                    if (prior.remoteValidator == null) {
                        prior.remoteValidator = remoteValidator;
                    }
                    return prior;
                }
                if (reporter != null) {
                    reporter.emitNow("", "The remote file changed since the previous run - restarting from scratch");
                }
            }
        }
        UnboxJournal fresh = new UnboxJournal();
        fresh.jobId = UUID.randomUUID().toString();
        fresh.source = UnboxUtils.redactUrl(source);
        fresh.remoteValidator = remoteValidator;
        fresh.outputDir = options.outputDir().toAbsolutePath().normalize().toString();
        fresh.mode = mode;
        return fresh;
    }
}

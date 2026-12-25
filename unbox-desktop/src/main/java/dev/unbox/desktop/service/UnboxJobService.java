package dev.unbox.desktop.service;

import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.preflight.PreflightAnalyzer;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-process Spring Boot job queue & worker manager embedded inside the standalone Desktop App.
 */
@Service
public class UnboxJobService {
    private final UnboxEngine engine = new UnboxEngine();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<UnboxJob> jobs = new CopyOnWriteArrayList<>();
    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    public static final class UnboxJob {
        public final String id = UUID.randomUUID().toString();
        public final String title;
        public final String source;
        public final boolean remote;
        public final Path outputDir;
        /** Size of a local archive when the job started; 0 when unknown or remote. */
        public final long archiveBytes;
        /** True when the source archive is left as it is. */
        public final boolean keepArchive;
        public final JobControl control = new JobControl();
        public volatile ProgressSnapshot progress = new ProgressSnapshot(
                ProgressSnapshot.Phase.PROBING, "", 0, -1, 0, 0, 0, 0, "Queued..."
        );
        public volatile java.util.concurrent.Future<?> future;
        public volatile UnboxResult result;
        public volatile String error;

        UnboxJob(String title, String source, boolean remote, Path outputDir) {
            this(title, source, remote, outputDir, 0L, false);
        }

        UnboxJob(String title, String source, boolean remote, Path outputDir, long archiveBytes, boolean keepArchive) {
            this.archiveBytes = archiveBytes;
            this.keepArchive = keepArchive;
            this.title = title;
            this.source = source;
            this.remote = remote;
            this.outputDir = outputDir;
        }
    }

    /** A local archive's space report, computed for the given keep choice, with its listing. */
    public record LocalCheck(PreflightReport report, List<ArchiveEntryInfo> entries) {
        public boolean encrypted() {
            return entries.stream().anyMatch(e -> !e.directory() && e.encrypted());
        }
    }

    public void addDisplayJobForTest(String title, String source, boolean remote, Path outputDir, ProgressSnapshot snapshot) {
        addDisplayJobForTest(title, source, remote, outputDir, snapshot, 0L, false);
    }

    public void addDisplayJobForTest(String title, String source, boolean remote, Path outputDir, ProgressSnapshot snapshot,
                                     long archiveBytes, boolean keepArchive) {
        UnboxJob job = new UnboxJob(title, source, remote, outputDir, archiveBytes, keepArchive);
        job.progress = snapshot;
        jobs.add(0, job);
        notifyChanged();
    }

    public void addChangeListener(Runnable listener) {
        changeListeners.add(listener);
    }

    private void notifyChanged() {
        for (Runnable r : changeListeners) {
            r.run();
        }
    }

    public List<UnboxJob> getJobs() {
        return List.copyOf(jobs);
    }

    public RemoteArchivePreview previewRemote(URI uri, UnboxOptions options) throws IOException, InterruptedException {
        return engine.listRemote(uri, options);
    }

    public List<ArchiveEntryInfo> previewLocal(Path archive, String password) throws IOException {
        return engine.listLocal(archive, password);
    }

    public PreflightReport checkLocal(Path archive, Path outDir, String password) throws IOException {
        return engine.checkLocal(archive, outDir, password);
    }

    public LocalCheck checkLocal(Path archive, Path outDir, String password, boolean keepArchive) throws IOException {
        PreflightReport report = engine.checkLocal(archive, outDir, password);
        List<ArchiveEntryInfo> entries;
        try {
            entries = engine.listLocal(archive, password);
        } catch (IOException unlisted) {
            entries = List.of();
        }
        if (keepArchive) {
            report = PreflightAnalyzer.analyzeLocal(archive.toAbsolutePath().normalize(), outDir, report.format(),
                    report.archiveSizeBytes(), entries, true);
        }
        return new LocalCheck(report, entries);
    }

    public UnboxJob submitRemote(URI uri, UnboxOptions options) {
        String path = uri.getPath() == null ? "" : uri.getPath().replaceAll("/+$", "");
        String name = path.isBlank() ? uri.toString() : path.substring(path.lastIndexOf('/') + 1);
        UnboxJob job = new UnboxJob("Stream: " + name, uri.toString(), true, options.outputDir());
        jobs.add(0, job);
        notifyChanged();

        job.future = executor.submit(() -> {
            try {
                job.result = engine.extractRemote(uri, options, snap -> {
                    job.progress = snap;
                    notifyChanged();
                }, job.control);
            } catch (Exception e) {
                boolean cancelled = job.control.isCancelled() || e instanceof java.util.concurrent.CancellationException;
                job.error = cancelled ? null : reason(e);
                job.progress = new ProgressSnapshot(
                        cancelled ? ProgressSnapshot.Phase.CANCELLED : ProgressSnapshot.Phase.FAILED,
                        job.progress.currentEntry(),
                        job.progress.bytesExtracted(),
                        job.progress.totalBytesExpected(),
                        job.progress.archiveBytesFreedOrSkipped(),
                        job.progress.entriesDone(),
                        job.progress.totalEntries(),
                        0,
                        cancelled ? "Cancelled" : job.error
                );
            } finally {
                notifyChanged();
            }
        });
        return job;
    }

    public UnboxJob submitLocal(Path archive, UnboxOptions options) {
        long size;
        try {
            size = Files.size(archive);
        } catch (IOException e) {
            size = 0L;
        }
        return submitLocal(archive, options, size);
    }

    /** @param archiveBytes total size of the archive, including every part of a split one */
    public UnboxJob submitLocal(Path archive, UnboxOptions options, long archiveBytes) {
        UnboxJob job = new UnboxJob("Shrink & Unpack: " + archive.getFileName(), archive.toString(), false,
                options.outputDir(), archiveBytes, options.keepArchive());
        jobs.add(0, job);
        notifyChanged();

        job.future = executor.submit(() -> {
            try {
                job.result = engine.extractLocalInPlace(archive, options, snap -> {
                    job.progress = snap;
                    notifyChanged();
                }, job.control);
            } catch (Exception e) {
                boolean cancelled = job.control.isCancelled() || e instanceof java.util.concurrent.CancellationException;
                job.error = cancelled ? null : reason(e);
                job.progress = new ProgressSnapshot(
                        cancelled ? ProgressSnapshot.Phase.CANCELLED : ProgressSnapshot.Phase.FAILED,
                        job.progress.currentEntry(),
                        job.progress.bytesExtracted(),
                        job.progress.totalBytesExpected(),
                        job.progress.archiveBytesFreedOrSkipped(),
                        job.progress.entriesDone(),
                        job.progress.totalEntries(),
                        0,
                        cancelled ? "Cancelled" : job.error
                );
            } finally {
                notifyChanged();
            }
        });
        return job;
    }

    private static String reason(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank()
                ? "Unpacking stopped unexpectedly (" + e.getClass().getSimpleName() + ")." : message;
    }

    public void togglePause(UnboxJob job) {
        if (job.control.isPaused()) {
            job.control.resume();
            job.progress = new ProgressSnapshot(
                    ProgressSnapshot.Phase.EXTRACTING,
                    job.progress.currentEntry(),
                    job.progress.bytesExtracted(),
                    job.progress.totalBytesExpected(),
                    job.progress.archiveBytesFreedOrSkipped(),
                    job.progress.entriesDone(),
                    job.progress.totalEntries(),
                    job.progress.bytesPerSecond(),
                    "Resuming..."
            );
        } else {
            job.control.pause();
            job.progress = new ProgressSnapshot(
                    ProgressSnapshot.Phase.PAUSED,
                    job.progress.currentEntry(),
                    job.progress.bytesExtracted(),
                    job.progress.totalBytesExpected(),
                    job.progress.archiveBytesFreedOrSkipped(),
                    job.progress.entriesDone(),
                    job.progress.totalEntries(),
                    0,
                    "Paused"
            );
        }
        notifyChanged();
    }

    public void clearFinished() {
        jobs.removeIf(j -> j.progress.phase() == ProgressSnapshot.Phase.COMPLETED
                || j.progress.phase() == ProgressSnapshot.Phase.FAILED
                || j.progress.phase() == ProgressSnapshot.Phase.CANCELLED);
        notifyChanged();
    }

    public void cancel(UnboxJob job) {
        job.control.cancel();
        if (job.future != null) {
            job.future.cancel(true);
        }
        job.progress = new ProgressSnapshot(
                ProgressSnapshot.Phase.CANCELLED,
                job.progress.currentEntry(),
                job.progress.bytesExtracted(),
                job.progress.totalBytesExpected(),
                job.progress.archiveBytesFreedOrSkipped(),
                job.progress.entriesDone(),
                job.progress.totalEntries(),
                0,
                "Cancelled"
        );
        notifyChanged();
    }

    public boolean hasActiveJobs() {
        return jobs.stream().anyMatch(j -> {
            ProgressSnapshot.Phase ph = j.progress.phase();
            return ph != ProgressSnapshot.Phase.COMPLETED
                    && ph != ProgressSnapshot.Phase.FAILED
                    && ph != ProgressSnapshot.Phase.CANCELLED;
        });
    }

    public void cancelAllAndShutdown() {
        for (UnboxJob job : jobs) {
            ProgressSnapshot.Phase ph = job.progress.phase();
            if (ph != ProgressSnapshot.Phase.COMPLETED
                    && ph != ProgressSnapshot.Phase.FAILED
                    && ph != ProgressSnapshot.Phase.CANCELLED) {
                cancel(job);
            }
        }
        executor.shutdownNow();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}

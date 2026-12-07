package dev.unbox.core.archive;

import dev.unbox.core.fs.InPlaceShrinkChannel;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.http.HttpRangeClient;
import dev.unbox.core.http.HttpRangeSeekableChannel;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;
import net.lingala.zip4j.model.FileHeader;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Handles ZIP archives for both remote HTTP Range streaming (including parallel Virtual Threads
 * and sequential non-Range fallback) and local in-place reverse-truncation + sparse hole punching.
 */
final class ZipHandler {
    private ZipHandler() {
    }

    static List<ArchiveEntryInfo> listSeekable(SeekableByteChannel channel) throws IOException {
        List<ArchiveEntryInfo> entries = new ArrayList<>();
        try (ZipFile zipFile = ZipFile.builder()
                .setSeekableByteChannel(channel)
                .setIgnoreLocalFileHeader(true)
                .get()) {
            Enumeration<ZipArchiveEntry> en = zipFile.getEntries();
            while (en.hasMoreElements()) {
                ZipArchiveEntry e = en.nextElement();
                entries.add(toEntryInfo(e));
            }
        }
        return entries;
    }

    static List<ArchiveEntryInfo> listLocalWithFallback(Path zipPath, String password) throws IOException {
        try (InPlaceShrinkChannel ch = new InPlaceShrinkChannel(zipPath, true)) {
            return listSeekable(ch);
        } catch (IOException e) {
            if (password != null && !password.isEmpty()) {
                try (net.lingala.zip4j.ZipFile z4j = new net.lingala.zip4j.ZipFile(zipPath.toFile(), password.toCharArray())) {
                    List<ArchiveEntryInfo> entries = new ArrayList<>();
                    for (FileHeader fh : z4j.getFileHeaders()) {
                        entries.add(new ArchiveEntryInfo(
                                fh.getFileName(),
                                fh.getUncompressedSize(),
                                fh.getCompressedSize(),
                                fh.isDirectory(),
                                fh.getOffsetLocalHeader(),
                                fh.getCrc(),
                                fh.isEncrypted()
                        ));
                    }
                    return entries;
                }
            }
            throw e;
        }
    }

    static void extractRemoteIndexed(
            HttpRangeClient client,
            URI uri,
            long contentLength,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        List<ArchiveEntryInfo> allEntries;
        try (HttpRangeSeekableChannel indexChannel = new HttpRangeSeekableChannel(client, uri, options.headers(), contentLength)) {
            allEntries = listSeekable(indexChannel);
        }

        List<ArchiveEntryInfo> targets = allEntries.stream()
                .filter(e -> ExtractionSupport.isSelected(e.name(), options.selectedEntries()))
                .filter(e -> journal == null || !journal.completedEntries.contains(e.name()))
                .toList();

        long expectedBytes = targets.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
        reporter.setTotals(expectedBytes, targets.size());
        if (journal != null) {
            journal.totalBytesExpected = expectedBytes;
        }

        // First create any directories
        for (ArchiveEntryInfo e : targets) {
            if (e.directory()) {
                Files.createDirectories(UnboxUtils.safeResolve(options.outputDir(), e.name()));
                ExtractionSupport.recordEntryDone(journalPath, journal, e.name(), 0L);
                reporter.incrementEntriesDone(e.name(), "Created directory " + e.name());
            }
        }

        List<ArchiveEntryInfo> fileTargets = targets.stream().filter(e -> !e.directory()).toList();
        int threads = Math.min(options.threads(), Math.max(1, fileTargets.size()));

        if (threads <= 1) {
            try (HttpRangeSeekableChannel dataChannel = new HttpRangeSeekableChannel(client, uri, options.headers(), contentLength, 1024 * 1024, 16);
                 ZipFile zipFile = ZipFile.builder().setSeekableByteChannel(dataChannel).setIgnoreLocalFileHeader(true).get()) {
                for (ArchiveEntryInfo info : fileTargets) {
                    extractOneRemoteEntry(zipFile, info, options, reporter, control, journalPath, journal, contentLength);
                }
            }
            return;
        }

        // Parallel Virtual-Thread extraction: each worker gets its own lightweight Range channel
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var semaphore = new java.util.concurrent.Semaphore(threads);
            List<Future<?>> futures = new ArrayList<>();
            for (ArchiveEntryInfo info : fileTargets) {
                futures.add(pool.submit(() -> {
                    semaphore.acquire();
                    try (HttpRangeSeekableChannel workerChannel = new HttpRangeSeekableChannel(client, uri, options.headers(), contentLength, 1024 * 1024, 8);
                         ZipFile zipFile = ZipFile.builder().setSeekableByteChannel(workerChannel).setIgnoreLocalFileHeader(true).get()) {
                        extractOneRemoteEntry(zipFile, info, options, reporter, control, journalPath, journal, contentLength);
                    } finally {
                        semaphore.release();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ex) {
                    failure.compareAndSet(null, ex.getCause() != null ? ex.getCause() : ex);
                }
            }
        }
        if (failure.get() != null) {
            if (failure.get() instanceof IOException io) {
                throw io;
            }
            throw new IOException("Parallel ZIP stream extraction failed", failure.get());
        }
    }

    private static void extractOneRemoteEntry(
            ZipFile zipFile,
            ArchiveEntryInfo info,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            long archiveSize
    ) throws IOException {
        if (control != null) {
            control.checkpoint();
        }
        ZipArchiveEntry entry = zipFile.getEntry(info.name());
        if (entry == null) {
            return;
        }
        if (entry.getGeneralPurposeBit().usesEncryption()) {
            throw new IOException("Encrypted remote ZIP entry '" + info.name() + "' requires password-capable local mode or non-encrypted stream.");
        }
        Path target = UnboxUtils.safeResolve(options.outputDir(), entry.getName());
        reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
        try (InputStream in = zipFile.getInputStream(entry)) {
            ExtractionSupport.copyStream(in, target, control, null, reporter, entry.getName());
        }
        reporter.setArchiveBytesFreedOrSkipped(archiveSize);
        if (journal != null) {
            journal.bytesExtracted = reporter.getBytesExtracted();
        }
        ExtractionSupport.recordEntryDone(journalPath, journal, entry.getName(), archiveSize);
        reporter.incrementEntriesDone(entry.getName(), "Streamed " + entry.getName());
    }

    static void extractRemoteSequential(
            InputStream rawStream,
            long archiveSize,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        try (ZipArchiveInputStream zin = new ZipArchiveInputStream(rawStream)) {
            ZipArchiveEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = entry.getName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                if (journal != null && journal.completedEntries.contains(name)) {
                    continue;
                }
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    ExtractionSupport.copyStream(zin, target, control, null, reporter, name);
                }
                long saved = archiveSize > 0 ? archiveSize : reporter.getBytesExtracted();
                reporter.setArchiveBytesFreedOrSkipped(saved);
                if (journal != null) {
                    journal.bytesExtracted = reporter.getBytesExtracted();
                }
                ExtractionSupport.recordEntryDone(journalPath, journal, name, saved);
                reporter.incrementEntriesDone(name, "Streamed " + name);
            }
        }
    }

    static void extractLocalReverseTruncate(
            Path zipPath,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        if (options.password() != null && !options.password().isEmpty()) {
            extractLocalEncryptedZip4j(zipPath, options, reporter, control, journalPath, journal);
            return;
        }

        try (InPlaceShrinkChannel channel = new InPlaceShrinkChannel(zipPath, options.keepArchive());
             ZipFile zipFile = ZipFile.builder().setSeekableByteChannel(channel).get()) {

            List<ZipArchiveEntry> entries = new ArrayList<>();
            Enumeration<ZipArchiveEntry> en = zipFile.getEntries();
            while (en.hasMoreElements()) {
                entries.add(en.nextElement());
            }

            // Sort from TAIL to FRONT by Local Header Offset so each finished entry can be truncated off the end!
            entries.sort(Comparator.comparingLong(ZipArchiveEntry::getLocalHeaderOffset).reversed());

            List<ZipArchiveEntry> targets = entries.stream()
                    .filter(e -> ExtractionSupport.isSelected(e.getName(), options.selectedEntries()))
                    .toList();

            long totalExpected = targets.stream()
                    .filter(e -> !e.isDirectory())
                    .mapToLong(e -> Math.max(0L, e.getSize()))
                    .sum();
            reporter.setTotals(totalExpected, targets.size());
            if (journal != null) {
                journal.totalBytesExpected = totalExpected;
            }

            for (ZipArchiveEntry entry : targets) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = entry.getName();
                if (journal != null && journal.completedEntries.contains(name)) {
                    continue;
                }

                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    if (entry.getGeneralPurposeBit().usesEncryption()) {
                        throw new IOException("Encrypted ZIP detected — provide --password to extract.");
                    }
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    long entryDataStart = Math.max(0L, entry.getDataOffset());
                    long entryCompressed = Math.max(0L, entry.getCompressedSize());
                    final long[] punchedEnd = {entryDataStart};

                    try (InputStream in = zipFile.getInputStream(entry)) {
                        ExtractionSupport.copyStream(
                                in,
                                target,
                                control,
                                written -> {
                                    // Mid-file NTFS sparse hole punch for huge single entries when low on free space
                                    if (!options.keepArchive() && entryCompressed >= options.holePunchChunkBytes() && entry.getSize() > 0) {
                                        double ratio = Math.min(1.0, (double) written / entry.getSize());
                                        long approxArchiveCursor = entryDataStart + (long) (entryCompressed * ratio) - (2L * 1024L * 1024L);
                                        if (approxArchiveCursor - punchedEnd[0] >= options.holePunchChunkBytes()) {
                                            long delta = channel.punchHole(punchedEnd[0], approxArchiveCursor);
                                            if (delta > 0) {
                                                punchedEnd[0] = NtfsSparseSupport.alignDown(approxArchiveCursor);
                                                reporter.setArchiveBytesFreedOrSkipped(channel.getBytesFreed());
                                            }
                                        }
                                    }
                                },
                                reporter,
                                name
                        );
                    }
                }

                if (!options.keepArchive() && options.selectedEntries() == null) {
                    reporter.setPhase(ProgressSnapshot.Phase.SHRINKING);
                    long cutOffset = entry.getLocalHeaderOffset();
                    if (cutOffset >= 0) {
                        channel.truncateTail(cutOffset);
                        if (journal != null) {
                            journal.tailTruncatedTo = cutOffset;
                        }
                    }
                }

                long freed = channel.getBytesFreed();
                reporter.setArchiveBytesFreedOrSkipped(freed);
                if (journal != null) {
                    journal.bytesExtracted = reporter.getBytesExtracted();
                }
                ExtractionSupport.recordEntryDone(journalPath, journal, name, freed);
                reporter.incrementEntriesDone(name, "Unpacked & shrunk " + name);
            }
        }
    }

    private static void extractLocalEncryptedZip4j(
            Path zipPath,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        try (net.lingala.zip4j.ZipFile z4j = new net.lingala.zip4j.ZipFile(zipPath.toFile(), options.password().toCharArray())) {
            List<FileHeader> headers = new ArrayList<>(z4j.getFileHeaders());
            headers.sort(Comparator.comparingLong(FileHeader::getOffsetLocalHeader).reversed());
            long totalExpected = headers.stream()
                    .filter(fh -> !fh.isDirectory() && ExtractionSupport.isSelected(fh.getFileName(), options.selectedEntries()))
                    .mapToLong(fh -> Math.max(0L, fh.getUncompressedSize()))
                    .sum();
            reporter.setTotals(totalExpected, headers.size());

            for (FileHeader fh : headers) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = fh.getFileName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                if (journal != null && journal.completedEntries.contains(name)) {
                    continue;
                }
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (fh.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    try (InputStream in = z4j.getInputStream(fh)) {
                        ExtractionSupport.copyStream(in, target, control, null, reporter, name);
                    }
                }
                ExtractionSupport.recordEntryDone(journalPath, journal, name, 0L);
                reporter.incrementEntriesDone(name, "Extracted " + name);
            }
        }
    }

    private static ArchiveEntryInfo toEntryInfo(ZipArchiveEntry e) {
        return new ArchiveEntryInfo(
                e.getName(),
                e.getSize(),
                e.getCompressedSize(),
                e.isDirectory(),
                e.getLocalHeaderOffset(),
                e.getCrc(),
                e.getGeneralPurposeBit().usesEncryption()
        );
    }
}

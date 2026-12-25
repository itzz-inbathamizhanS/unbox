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

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;

/**
 * Handles ZIP archives for both remote HTTP Range streaming (including parallel Virtual Threads
 * and sequential non-Range fallback) and local in-place reverse-truncation + sparse hole punching.
 */
final class ZipHandler {
    /** Compressed bytes kept intact behind the read position during mid-entry punching. */
    static final long MID_ENTRY_SAFETY_BYTES = 2L * 1024L * 1024L;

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

    private record RemoteZipEntryPlan(
            String name,
            long uncompressedSize,
            long compressedSize,
            int method,
            boolean directory,
            boolean encrypted,
            long localHeaderOffset,
            long crc32
    ) {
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
        List<RemoteZipEntryPlan> plans = new ArrayList<>();
        try (HttpRangeSeekableChannel indexChannel = new HttpRangeSeekableChannel(client, uri, options.headers(), contentLength);
             ZipFile zipFile = ZipFile.builder().setSeekableByteChannel(indexChannel).setIgnoreLocalFileHeader(true).get()) {
            Enumeration<ZipArchiveEntry> en = zipFile.getEntries();
            while (en.hasMoreElements()) {
                ZipArchiveEntry e = en.nextElement();
                if (!ExtractionSupport.isSelected(e.getName(), options.selectedEntries())) {
                    continue;
                }
                if (journal != null && ExtractionSupport.alreadyExtracted(journal.completedEntries, e.getName(),
                        UnboxUtils.safeResolve(options.outputDir(), e.getName()), e.isDirectory(), e.getSize())) {
                    continue;
                }
                plans.add(new RemoteZipEntryPlan(
                        e.getName(),
                        Math.max(0L, e.getSize()),
                        Math.max(0L, e.getCompressedSize()),
                        e.getMethod(),
                        e.isDirectory(),
                        e.getGeneralPurposeBit().usesEncryption(),
                        e.getLocalHeaderOffset(),
                        e.getCrc()
                ));
            }
        }

        long expectedBytes = plans.stream().filter(p -> !p.directory()).mapToLong(RemoteZipEntryPlan::uncompressedSize).sum();
        reporter.setTotals(expectedBytes, plans.size());
        if (journal != null) {
            journal.totalBytesExpected = expectedBytes;
        }

        // First create any directories
        for (RemoteZipEntryPlan p : plans) {
            if (control != null) control.checkpoint();
            if (p.directory()) {
                Files.createDirectories(UnboxUtils.safeResolve(options.outputDir(), p.name()));
                ExtractionSupport.recordEntryDone(journalPath, journal, p.name(), 0L);
                reporter.incrementEntriesDone(p.name(), "Created directory " + p.name());
            }
        }

        List<RemoteZipEntryPlan> fileTargets = plans.stream().filter(p -> !p.directory()).toList();
        if (fileTargets.isEmpty()) {
            return;
        }

        int threads = Math.max(1, options.threads());
        // Split into large STORED entries (which use multi-connection chunk streaming on their own) and normal entries
        long multiChunkThreshold = 32L * 1024L * 1024L;

        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Future<?>> futures = new ArrayList<>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var semaphore = new java.util.concurrent.Semaphore(threads);
            for (RemoteZipEntryPlan plan : fileTargets) {
                if (control != null && control.isCancelled()) {
                    throw new CancellationException("Job cancelled by user");
                }
                if (!plan.encrypted() && plan.method() == ZipEntry.STORED && plan.compressedSize() >= multiChunkThreshold) {
                    // Stream large STORED files using resumable 16 MB Range chunks directly into .unbox-part FileChannel
                    try {
                        streamLargeStoredEntryParallel(client, uri, plan, threads, options, reporter, control, journalPath, journal, contentLength);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        if (control != null && control.isCancelled()) {
                            throw new CancellationException("Job cancelled by user");
                        }
                        throw new IOException("Interrupted during parallel stream", ie);
                    }
                } else {
                    futures.add(pool.submit(() -> {
                        semaphore.acquire();
                        try (Closeable threadReg = control != null ? control.registerThread() : () -> {}) {
                            if (control != null) control.checkpoint();
                            streamSingleRemoteEntry(client, uri, plan, options, reporter, control, journalPath, journal, contentLength);
                        } finally {
                            semaphore.release();
                        }
                        return null;
                    }));
                }
            }

            for (Future<?> f : futures) {
                if (control != null && control.isCancelled()) {
                    for (Future<?> rem : futures) rem.cancel(true);
                    throw new CancellationException("Job cancelled by user");
                }
                try {
                    f.get();
                } catch (CancellationException ce) {
                    for (Future<?> rem : futures) rem.cancel(true);
                    throw ce;
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    failure.compareAndSet(null, cause);
                    for (Future<?> rem : futures) rem.cancel(true);
                    break;
                }
            }
        }

        if (control != null && control.isCancelled()) {
            throw new CancellationException("Job cancelled by user");
        }
        if (failure.get() != null) {
            if (failure.get() instanceof CancellationException ce) throw ce;
            if (failure.get() instanceof IOException io) throw io;
            throw new IOException("Remote ZIP stream extraction failed: " + failure.get().getMessage(), failure.get());
        }
    }

    private static long resolveRemoteDataOffset(
            HttpRangeClient client,
            URI uri,
            Map<String, String> headers,
            long localHeaderOffset
    ) throws IOException, InterruptedException {
        byte[] lfh = client.readRange(uri, headers, localHeaderOffset, 30);
        if (lfh.length < 30 || lfh[0] != 'P' || lfh[1] != 'K' || lfh[2] != 3 || lfh[3] != 4) {
            throw new IOException("Invalid ZIP Local File Header at offset " + localHeaderOffset);
        }
        ByteBuffer bb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN);
        int fileNameLen = Short.toUnsignedInt(bb.getShort(26));
        int extraLen = Short.toUnsignedInt(bb.getShort(28));
        return localHeaderOffset + 30L + fileNameLen + extraLen;
    }

    private static void streamSingleRemoteEntry(
            HttpRangeClient client,
            URI uri,
            RemoteZipEntryPlan plan,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            long archiveSize
    ) throws IOException, InterruptedException {
        if (control != null) control.checkpoint();
        Path target = UnboxUtils.safeResolve(options.outputDir(), plan.name());
        if (plan.encrypted()) {
            streamEncryptedRemoteEntry(client, uri, plan, options, reporter, control, journalPath, journal, archiveSize, target);
            return;
        }
        if (plan.compressedSize() == 0) {
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            Files.write(target, new byte[0]);
            recordRemoteEntryCompleted(archiveSize, plan.name(), reporter, journalPath, journal);
            return;
        }

        long dataOffset = resolveRemoteDataOffset(client, uri, options.headers(), plan.localHeaderOffset());
        reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);

        if (plan.method() == ZipEntry.STORED) {
            try (InputStream raw = client.openStreamRange(uri, options.headers(), dataOffset, plan.compressedSize());
                 Closeable reg = control != null ? control.registerStream(raw) : () -> {}) {
                ExtractionSupport.copyStreamVerified(raw, target, plan.crc32(), control, null, reporter, plan.name());
            }
        } else if (plan.method() == ZipEntry.DEFLATED) {
            Inflater inflater = new Inflater(true);
            try (InputStream raw = client.openStreamRange(uri, options.headers(), dataOffset, plan.compressedSize());
                 Closeable reg = control != null ? control.registerStream(raw) : () -> {};
                 InputStream inf = new InflaterInputStream(new BufferedInputStream(raw, 256 * 1024), inflater, 256 * 1024)) {
                ExtractionSupport.copyStreamVerified(inf, target, plan.crc32(), control, null, reporter, plan.name());
            } finally {
                inflater.end();
            }
        } else {
            // Fallback for rare ZIP methods (e.g. BZIP2, LZMA, Deflate64)
            try (HttpRangeSeekableChannel ch = new HttpRangeSeekableChannel(client, uri, options.headers(), archiveSize, 1024 * 1024, 16);
                 ZipFile zf = ZipFile.builder().setSeekableByteChannel(ch).setIgnoreLocalFileHeader(true).get();
                 InputStream in = zf.getInputStream(zf.getEntry(plan.name()));
                 Closeable reg = control != null ? control.registerStream(in) : () -> {}) {
                ExtractionSupport.copyStreamVerified(in, target, plan.crc32(), control, null, reporter, plan.name());
            }
        }

        recordRemoteEntryCompleted(archiveSize, plan.name(), reporter, journalPath, journal);
    }

    private static void streamEncryptedRemoteEntry(
            HttpRangeClient client,
            URI uri,
            RemoteZipEntryPlan plan,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            long archiveSize,
            Path target
    ) throws IOException, InterruptedException {
        String password = options.password();
        if (password == null || password.isEmpty()) {
            throw new IOException("Password required for encrypted entry '" + plan.name() + "' — enter Password and retry.");
        }
        long dataOffset = resolveRemoteDataOffset(client, uri, options.headers(), plan.localHeaderOffset());
        long headerBytes = dataOffset - plan.localHeaderOffset();
        // Extra 64 B covers trailing AES HMAC tag (10 B) and optional Data Descriptor (16-24 B)
        long rawNeeded = headerBytes + Math.max(0L, plan.compressedSize()) + 64L;
        long span = archiveSize > plan.localHeaderOffset()
                ? Math.min(archiveSize - plan.localHeaderOffset(), rawNeeded)
                : rawNeeded;

        FileHeader fh = new FileHeader();
        fh.setFileName(plan.name());
        fh.setCrc(plan.crc32());
        fh.setCompressedSize(plan.compressedSize());
        fh.setUncompressedSize(plan.uncompressedSize());
        fh.setDirectory(false);

        reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
        try (InputStream raw = client.openStreamRange(uri, options.headers(), plan.localHeaderOffset(), span);
             Closeable reg = control != null ? control.registerStream(raw) : () -> {};
             net.lingala.zip4j.io.inputstream.ZipInputStream zin = new net.lingala.zip4j.io.inputstream.ZipInputStream(
                     new BufferedInputStream(raw, 256 * 1024), password.toCharArray())) {
            net.lingala.zip4j.model.LocalFileHeader lfh = zin.getNextEntry(fh, false);
            if (lfh == null) {
                throw new IOException("Failed to read encrypted ZIP header for '" + plan.name() + "'");
            }
            ExtractionSupport.copyStream(zin, target, control, null, reporter, plan.name());
        }
        recordRemoteEntryCompleted(archiveSize, plan.name(), reporter, journalPath, journal);
    }

    private static void recordRemoteEntryCompleted(
            long savedBytes,
            String entryName,
            ExtractionSupport.ProgressReporter reporter,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        reporter.setArchiveBytesFreedOrSkipped(savedBytes);
        if (journal != null) {
            journal.bytesExtracted = reporter.getBytesExtracted();
        }
        ExtractionSupport.recordEntryDone(journalPath, journal, entryName, savedBytes);
        reporter.incrementEntriesDone(entryName, "Streamed " + entryName);
    }

    private static void streamLargeStoredEntryParallel(
            HttpRangeClient client,
            URI uri,
            RemoteZipEntryPlan plan,
            int threads,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            long archiveSize
    ) throws IOException, InterruptedException {
        if (control != null) control.checkpoint();
        long dataOffset = resolveRemoteDataOffset(client, uri, options.headers(), plan.localHeaderOffset());
        Path target = UnboxUtils.safeResolve(options.outputDir(), plan.name());
        if (target.getParent() != null) Files.createDirectories(target.getParent());

        long totalLen = plan.compressedSize();
        long chunkSize = 16L * 1024L * 1024L; // Fixed 16 MB chunks allow exact byte-level resume across pauses/drops
        List<long[]> ranges = new ArrayList<>();
        for (long off = 0; off < totalLen; off += chunkSize) {
            ranges.add(new long[]{off, Math.min(chunkSize, totalLen - off)});
        }

        Path partPath = target.resolveSibling(target.getFileName() + ".unbox-part");
        Set<Integer> doneChunks = journal != null && journal.completedChunks != null
                ? Set.copyOf(journal.completedChunks.getOrDefault(plan.name(), Set.of()))
                : Set.of();
        boolean resumingPart = options.resume() && Files.exists(partPath) && !doneChunks.isEmpty();

        reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
        try (FileChannel outChannel = resumingPart
                ? FileChannel.open(partPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                : FileChannel.open(partPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var semaphore = new java.util.concurrent.Semaphore(threads);
            List<Future<?>> chunkFutures = new ArrayList<>();
            for (int i = 0; i < ranges.size(); i++) {
                final int chunkIdx = i;
                long relOffset = ranges.get(i)[0];
                long len = ranges.get(i)[1];
                if (resumingPart && doneChunks.contains(chunkIdx)) {
                    reporter.addBytes(len, plan.name());
                    continue;
                }
                chunkFutures.add(pool.submit(() -> {
                    semaphore.acquire();
                    try (Closeable threadReg = control != null ? control.registerThread() : () -> {};
                         InputStream raw = client.openStreamRange(uri, options.headers(), dataOffset + relOffset, len);
                         Closeable streamReg = control != null ? control.registerStream(raw) : () -> {}) {
                        byte[] buf = new byte[256 * 1024];
                        long pos = relOffset;
                        long remaining = len;
                        int n;
                        while (remaining > 0 && (n = raw.read(buf, 0, (int) Math.min(buf.length, remaining))) != -1) {
                            if (control != null) control.checkpoint();
                            ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                            while (bb.hasRemaining()) {
                                pos += outChannel.write(bb, pos);
                            }
                            remaining -= n;
                            reporter.addBytes(n, plan.name());
                        }
                        if (remaining != 0) {
                            throw new IOException("Truncated chunk " + chunkIdx + " for " + plan.name());
                        }
                        ExtractionSupport.recordChunkDone(journalPath, journal, plan.name(), chunkIdx, reporter.getBytesExtracted());
                    } finally {
                        semaphore.release();
                    }
                    return null;
                }));
            }
            for (Future<?> f : chunkFutures) {
                if (control != null && control.isCancelled()) {
                    for (Future<?> rem : chunkFutures) rem.cancel(true);
                    throw new CancellationException("Job cancelled by user");
                }
                try {
                    f.get();
                } catch (CancellationException ce) {
                    for (Future<?> rem : chunkFutures) rem.cancel(true);
                    throw ce;
                } catch (Exception ex) {
                    for (Future<?> rem : chunkFutures) rem.cancel(true);
                    Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                    if (cause instanceof IOException io) throw io;
                    throw new IOException("Parallel chunk stream failed: " + cause.getMessage(), cause);
                }
            }
            outChannel.force(false);
        }

        if (plan.crc32() >= 0) {
            reporter.setPhase(ProgressSnapshot.Phase.VERIFYING);
            reporter.emitNow(plan.name(), "Verifying CRC32 for " + plan.name() + "...");
            verifyFileCrc32(partPath, plan.crc32(), plan.name(), control);
        }
        Files.move(partPath, target, StandardCopyOption.REPLACE_EXISTING);

        reporter.setArchiveBytesFreedOrSkipped(archiveSize);
        if (journal != null) {
            journal.bytesExtracted = reporter.getBytesExtracted();
        }
        ExtractionSupport.recordEntryDone(journalPath, journal, plan.name(), archiveSize);
        reporter.incrementEntriesDone(plan.name(), "Streamed & verified " + plan.name());
    }

    private static void verifyFileCrc32(Path file, long expectedCrc32, String entryName, JobControl control) throws IOException {
        CRC32 crc = new CRC32();
        byte[] buf = new byte[1024 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (control != null) control.checkpoint();
                crc.update(buf, 0, n);
            }
        }
        if ((crc.getValue() & 0xFFFFFFFFL) != (expectedCrc32 & 0xFFFFFFFFL)) {
            Files.deleteIfExists(file);
            throw new IOException(String.format(
                    "CRC32 integrity check failed for '%s': expected %08x, got %08x",
                    entryName, expectedCrc32 & 0xFFFFFFFFL, crc.getValue() & 0xFFFFFFFFL));
        }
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
        String password = options.password();
        if (password != null && !password.isEmpty()) {
            extractRemoteSequentialEncrypted(rawStream, archiveSize, password, options, reporter, control, journalPath, journal);
            return;
        }
        Set<String> resumed = ExtractionSupport.completedBefore(journal);
        ExtractionSupport.StagedFile pending = null;
        ZipArchiveEntry pendingEntry = null;
        try (ZipArchiveInputStream zin = new ZipArchiveInputStream(rawStream)) {
            while (true) {
                ZipArchiveEntry entry = null;
                IOException nextFailure = null;
                try {
                    // For streamed ZIPs the CRC and size follow the data: moving on is what reads them
                    entry = zin.getNextEntry();
                } catch (IOException e) {
                    nextFailure = e;
                }
                if (pending != null) {
                    if (pendingEntry.getCrc() >= 0 && pendingEntry.getSize() >= 0) {
                        pending.verifyAndPromote(pendingEntry.getCrc(), pendingEntry.getSize());
                        long saved = archiveSize > 0 ? archiveSize : reporter.getBytesExtracted();
                        recordRemoteEntryCompleted(saved, pendingEntry.getName(), reporter, journalPath, journal);
                        pending = null;
                    } else if (nextFailure == null) {
                        throw new IOException("No CRC32 found for '" + pendingEntry.getName() + "'; cannot verify it");
                    }
                }
                if (nextFailure != null) {
                    throw nextFailure;
                }
                if (entry == null) {
                    break;
                }
                if (control != null) {
                    control.checkpoint();
                }
                String name = entry.getName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (ExtractionSupport.alreadyExtracted(resumed, name, target, entry.isDirectory(), entry.getSize())) {
                    continue;
                }
                if (!entry.isDirectory() && entry.getGeneralPurposeBit().usesEncryption()) {
                    throw new IOException("Password required for encrypted entry '" + name + "' — enter Password and retry.");
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    long saved = archiveSize > 0 ? archiveSize : reporter.getBytesExtracted();
                    recordRemoteEntryCompleted(saved, name, reporter, journalPath, journal);
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    pendingEntry = entry;
                    pending = ExtractionSupport.stage(zin::transferTo, target, control, null, reporter, name);
                }
            }
        } finally {
            if (pending != null) {
                pending.close();
            }
        }
    }

    private static void extractRemoteSequentialEncrypted(
            InputStream rawStream,
            long archiveSize,
            String password,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        try (net.lingala.zip4j.io.inputstream.ZipInputStream zin = new net.lingala.zip4j.io.inputstream.ZipInputStream(
                new BufferedInputStream(rawStream, 256 * 1024), password.toCharArray())) {
            Set<String> resumed = ExtractionSupport.completedBefore(journal);
            net.lingala.zip4j.model.LocalFileHeader lfh;
            while ((lfh = zin.getNextEntry()) != null) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = lfh.getFileName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                // Streamed entries may not carry their size up front
                long size = lfh.isDataDescriptorExists() ? -1L : lfh.getUncompressedSize();
                if (ExtractionSupport.alreadyExtracted(resumed, name, target, lfh.isDirectory(), size)) {
                    continue;
                }
                if (lfh.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    ExtractionSupport.copyStream(zin, target, control, null, reporter, name);
                }
                long saved = archiveSize > 0 ? archiveSize : reporter.getBytesExtracted();
                recordRemoteEntryCompleted(saved, name, reporter, journalPath, journal);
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

            if (!options.keepArchive()) {
                requireReadable(zipFile, targets);
            }
            boolean sparseCapable = NtfsSparseSupport.isSparseSupported(zipPath);
            Set<String> handled = new HashSet<>();
            for (ZipArchiveEntry entry : targets) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = entry.getName();
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                // Entries run tail to front, so an older duplicate must not replace the newer one just written
                if (!handled.add(name)) {
                    continue;
                }
                if (journal != null && ExtractionSupport.alreadyExtracted(journal.completedEntries, name, target,
                        entry.isDirectory(), entry.getSize())) {
                    continue;
                }

                if (entry.isDirectory()) {
                    ExtractionSupport.createDirectories(target, reporter.isDurableOutputs());
                } else {
                    if (entry.getGeneralPurposeBit().usesEncryption()) {
                        throw new IOException("Encrypted ZIP detected — provide --password to extract.");
                    }
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    long dataStart = entry.getDataOffset();
                    long compressed = Math.max(0L, entry.getCompressedSize());
                    // Mid-entry punching frees a huge entry's own data while it is still being extracted
                    boolean punch = sparseCapable && !options.keepArchive() && dataStart > 0
                            && compressed >= options.holePunchChunkBytes();
                    channel.trackReads(dataStart, dataStart + compressed);
                    final long[] punchedEnd = {dataStart};

                    try (InputStream in = zipFile.getInputStream(entry);
                         Closeable reg = control != null ? control.registerStream(in) : () -> {}) {
                        ExtractionSupport.copyStreamVerified(
                                in,
                                target,
                                entry.getCrc(),
                                entry.getSize(),
                                control,
                                written -> {
                                    // Only what the decompressor has really read may go, never a guess from the
                                    // output position: compression is not uniform across a file
                                    long safeEnd = channel.readHighWater() - MID_ENTRY_SAFETY_BYTES;
                                    if (punch && safeEnd - punchedEnd[0] >= options.holePunchChunkBytes()
                                            && NtfsSparseSupport.alignDown(safeEnd) > NtfsSparseSupport.alignUp(punchedEnd[0])) {
                                        reporter.beforeSourceFree();
                                        if (channel.punchHole(punchedEnd[0], safeEnd) > 0) {
                                            punchedEnd[0] = NtfsSparseSupport.alignDown(safeEnd);
                                            reporter.setArchiveBytesFreedOrSkipped(channel.getBytesFreed());
                                            reporter.emitNow(name, "Freeing space inside " + name);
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
                        reporter.beforeSourceFree();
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

    /** Fails before anything is freed if an entry could not be extracted later on. */
    static void requireReadable(ZipFile zipFile, List<ZipArchiveEntry> entries) throws IOException {
        for (ZipArchiveEntry entry : entries) {
            if (entry.isDirectory()) {
                continue;
            }
            if (entry.getGeneralPurposeBit().usesEncryption()) {
                throw new IOException("Encrypted ZIP detected — provide --password to extract.");
            }
            if (!zipFile.canReadEntryData(entry)) {
                throw new IOException("'" + entry.getName() + "' uses a compression method that is not supported ("
                        + entry.getMethod() + "). Nothing was erased from the archive.");
            }
        }
    }

    private static void requireReadable(net.lingala.zip4j.ZipFile zipFile, List<FileHeader> headers) throws IOException {
        for (FileHeader fh : headers) {
            if (fh.isDirectory()) {
                continue;
            }
            try (InputStream in = zipFile.getInputStream(fh)) {
                // opening it checks the password and the compression method
            } catch (IOException e) {
                throw new IOException("'" + fh.getFileName() + "' cannot be extracted (" + e.getMessage()
                        + "). Nothing was erased from the archive.", e);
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

            // Entries are processed tail-to-front, so once one is verified the file can be cut off at its header.
            boolean shrink = !options.keepArchive() && options.selectedEntries() == null;
            long freed = 0L;
            Set<String> handled = new HashSet<>();
            if (shrink) {
                requireReadable(z4j, headers);
            }

            for (FileHeader fh : headers) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = fh.getFileName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (!handled.add(name)) {
                    continue; // an older duplicate of an entry already written
                }
                if (journal != null && ExtractionSupport.alreadyExtracted(journal.completedEntries, name, target,
                        fh.isDirectory(), fh.getUncompressedSize())) {
                    continue;
                }
                if (fh.isDirectory()) {
                    ExtractionSupport.createDirectories(target, reporter.isDurableOutputs());
                } else {
                    // ZipCrypto and unencrypted entries carry a CRC32 in the central directory. WinZip-AES entries do
                    // not (AE-2), but zip4j authenticates them with the HMAC and throws on mismatch.
                    boolean crcApplies = !fh.isEncrypted()
                            || fh.getEncryptionMethod() == net.lingala.zip4j.model.enums.EncryptionMethod.ZIP_STANDARD;
                    try (InputStream in = z4j.getInputStream(fh)) {
                        ExtractionSupport.copyStreamVerified(in, target, crcApplies ? fh.getCrc() : -1L,
                                fh.getUncompressedSize(), control, null, reporter, name);
                    }
                }
                if (shrink && fh.getOffsetLocalHeader() >= 0) {
                    reporter.setPhase(ProgressSnapshot.Phase.SHRINKING);
                    reporter.beforeSourceFree();
                    try (FileChannel cut = FileChannel.open(zipPath, StandardOpenOption.WRITE)) {
                        long before = cut.size();
                        if (fh.getOffsetLocalHeader() < before) {
                            cut.truncate(fh.getOffsetLocalHeader());
                            freed += before - fh.getOffsetLocalHeader();
                        }
                    }
                    if (journal != null) {
                        journal.tailTruncatedTo = fh.getOffsetLocalHeader();
                    }
                    reporter.setArchiveBytesFreedOrSkipped(freed);
                }
                ExtractionSupport.recordEntryDone(journalPath, journal, name, freed);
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

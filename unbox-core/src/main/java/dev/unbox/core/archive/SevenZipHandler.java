package dev.unbox.core.archive;

import dev.unbox.core.fs.InPlaceShrinkChannel;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * SeekableByteChannel-backed 7z extractor supporting remote HTTP Range streaming
 * and local NTFS sparse hole-punching / split part cleanup.
 */
final class SevenZipHandler {
    private SevenZipHandler() {
    }

    static List<ArchiveEntryInfo> listEntries(SeekableByteChannel channel, String password) throws IOException {
        SevenZFile.Builder builder = SevenZFile.builder().setSeekableByteChannel(channel);
        if (password != null && !password.isEmpty()) {
            builder.setPassword(password.toCharArray());
        }
        List<ArchiveEntryInfo> list = new ArrayList<>();
        try (SevenZFile sevenZ = builder.get()) {
            for (SevenZArchiveEntry entry : sevenZ.getEntries()) {
                list.add(new ArchiveEntryInfo(
                        entry.getName(),
                        entry.getSize(),
                        -1L,
                        entry.isDirectory(),
                        -1L,
                        entry.getHasCrc() ? entry.getCrcValue() : -1L,
                        false
                ));
            }
        }
        return list;
    }

    /**
     * Opens every compressed block without reading its content, so that an unsupported method (BCJ2, for example)
     * fails here and not after earlier blocks have been freed.
     */
    private static void requireDecodable(SeekableByteChannel channel, SevenZFile.Builder builder) throws IOException {
        channel.position(0);
        SevenZFile probe = builder.get(); // not closed: that would close the channel
        try {
            while (probe.getNextEntry() != null) {
                // opening the entry is the check
            }
        } catch (IOException e) {
            throw new IOException("This 7z archive cannot be fully extracted (" + e.getMessage()
                    + "). Nothing was erased from it.", e);
        }
        channel.position(0);
    }

    /**
     * The content of the entry getNextEntry() returned last. SevenZFile.getInputStream(entry) must not be used while
     * the archive is being freed: it can go back to the start of a solid block for each file in it.
     */
    private static InputStream currentEntry(SevenZFile sevenZ) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                return sevenZ.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return sevenZ.read(b, off, len);
            }
        };
    }

    static void extract(
            SeekableByteChannel channel,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        SevenZFile.Builder builder = SevenZFile.builder().setSeekableByteChannel(channel);
        if (options.password() != null && !options.password().isEmpty()) {
            builder.setPassword(options.password().toCharArray());
        }

        if (!options.keepArchive()) {
            requireDecodable(channel, builder);
        }

        try (SevenZFile sevenZ = builder.get()) {
            List<SevenZArchiveEntry> all = new ArrayList<>();
            long totalExpected = 0;
            for (SevenZArchiveEntry e : sevenZ.getEntries()) {
                all.add(e);
                if (!e.isDirectory() && ExtractionSupport.isSelected(e.getName(), options.selectedEntries())) {
                    totalExpected += Math.max(0L, e.getSize());
                }
            }
            reporter.setTotals(totalExpected, all.size());
            if (journal != null) {
                journal.totalBytesExpected = totalExpected;
            }

            long lastPunchedPos = 32L; // Preserve 7z 32-byte start signature while scanning
            Set<String> resumed = ExtractionSupport.completedBefore(journal);
            boolean dataReached = false;
            SevenZArchiveEntry entry;
            while ((entry = sevenZ.getNextEntry()) != null) {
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
                if (entry.isDirectory()) {
                    ExtractionSupport.createDirectories(target, reporter.isDurableOutputs());
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    ExtractionSupport.copyStreamVerified(currentEntry(sevenZ), target, -1L, entry.getSize(),
                            control, null, reporter, name);
                }

                long freed = 0L;
                // Until a data stream has been read the position is still at the header at the end of the archive, so
                // a leading directory or empty file must not free anything
                dataReached |= entry.hasStream();
                if (!dataReached) {
                    // nothing behind the cursor is safe to free yet
                } else if (channel instanceof InPlaceShrinkChannel shrinkChannel && !options.keepArchive()) {
                    long currentPos = shrinkChannel.position();
                    long safeEnd = currentPos - InPlaceShrinkChannel.READ_BEHIND_MARGIN_BYTES;
                    if (safeEnd - lastPunchedPos >= options.holePunchChunkBytes()) {
                        reporter.beforeSourceFree();
                        long delta = shrinkChannel.punchHole(lastPunchedPos, safeEnd);
                        if (delta > 0) {
                            lastPunchedPos = NtfsSparseSupport.alignDown(safeEnd);
                        }
                    }
                    freed = shrinkChannel.getBytesFreed();
                    reporter.setArchiveBytesFreedOrSkipped(freed);
                } else if (channel instanceof SplitSeekableChannel splitChannel) {
                    if (splitChannel.wouldDelete(splitChannel.position())) {
                        reporter.beforeSourceFree();
                    }
                    splitChannel.markSequentialCursorAndCleanup(splitChannel.position());
                    freed = splitChannel.getBytesFreed();
                    reporter.setArchiveBytesFreedOrSkipped(freed);
                }

                if (journal != null) {
                    journal.bytesExtracted = reporter.getBytesExtracted();
                }
                ExtractionSupport.recordEntryDone(journalPath, journal, name, freed);
                reporter.incrementEntriesDone(name, "Extracted " + name);
            }
        }
    }
}

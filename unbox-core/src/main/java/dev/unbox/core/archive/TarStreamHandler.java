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
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
            case TAR_XZ -> new XZCompressorInputStream(buffered);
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
        try (InputStream decompressed = wrapDecompressor(raw, format);
             TarArchiveInputStream tarIn = new TarArchiveInputStream(decompressed)) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextEntry()) != null) {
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

                if (entry.isSymbolicLink() || entry.isLink()) {
                    // Links are not recreated (a symlink could point outside the output folder), and writing an
                    // empty regular file in its place would silently corrupt the result, so skip and say so.
                    reporter.emitNow(name, "Skipped " + (entry.isSymbolicLink() ? "symlink " : "hard link ")
                            + name + " -> " + entry.getLinkName());
                    continue;
                }

                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    ExtractionSupport.copyStream(tarIn, target, control, null, reporter, name);
                    try {
                        Files.setLastModifiedTime(target, entry.getLastModifiedTime());
                    } catch (IOException | RuntimeException ignored) {
                        // timestamps are best-effort
                    }
                }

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
        }
    }
}

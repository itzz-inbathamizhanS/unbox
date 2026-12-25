package dev.unbox.core;

import dev.unbox.core.archive.SplitVolumeResolver;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.preflight.PreflightAnalyzer;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class PreflightPeakTest {
    private static final int MB = 1024 * 1024;

    @TempDir
    Path tempDir;

    @Test
    void sevenZipStartingWithADirectoryIsNotFreedBeforeItIsRead() throws Exception {
        byte[] data = random(16 * MB, 1);
        for (boolean split : new boolean[]{false, true}) {
            Path archive = tempDir.resolve("dir-first-" + split + ".7z");
            try (SevenZOutputFile out = new SevenZOutputFile(archive.toFile())) {
                SevenZArchiveEntry dir = new SevenZArchiveEntry();
                dir.setName("folder");
                dir.setDirectory(true);
                out.putArchiveEntry(dir);
                out.closeArchiveEntry();
                add(out, "folder/data.bin", data);
            }
            if (split) {
                archive = split(archive, 4 * MB);
            }
            Path target = tempDir.resolve("out-" + split);
            new UnboxEngine().extractLocalInPlace(archive,
                    UnboxOptions.builder(target).confirmShrinkInPlace(true).holePunchChunkBytes(MB).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());
            assertArrayEquals(data, Files.readAllBytes(target.resolve("folder/data.bin")));
        }
    }

    // ---- calculation ---------------------------------------------------------------------------------------------

    private static final long BUFFER = 128L * MB;

    /** Predicted peak without the safety buffer. */
    private long peak(ArchiveFormat format, long archiveSize, List<ArchiveEntryInfo> entries, List<Long> volumes)
            throws IOException {
        Path archive = tempDir.resolve("synthetic");
        if (!Files.exists(archive)) {
            Files.createFile(archive);
        }
        return PreflightAnalyzer.analyzeLocal(archive, tempDir.resolve("out"), format, archiveSize, entries, false,
                false, MB, volumes).extraSpaceNeededBytes() - BUFFER;
    }

    private static ArchiveEntryInfo entry(long size, long offset) {
        return new ArchiveEntryInfo("e" + offset, size, size, false, offset, 0L, false);
    }

    private static List<Long> volumes(int count, long size) {
        return Collections.nCopies(count, size);
    }

    @Test
    void splitZipWithUnevenEntries() throws Exception {
        // Entry 2 starts 3 MB in: nothing is gone. Entry 3 starts 23 MB in: two 10 MB volumes are gone.
        List<ArchiveEntryInfo> entries = List.of(entry(3L * MB, 0), entry(20L * MB, 3L * MB), entry(7L * MB, 23L * MB));
        assertEquals(23L * MB, peak(ArchiveFormat.SPLIT_ZIP, 30L * MB, entries, volumes(3, 10L * MB)));
    }

    @Test
    void splitZipEntrySpanningAllVolumesGetsNoCredit() throws Exception {
        assertEquals(40L * MB, peak(ArchiveFormat.SPLIT_ZIP, 40L * MB, List.of(entry(40L * MB, 0)),
                volumes(4, 10L * MB)));
    }

    @Test
    void splitZipWithManySmallEntriesPeaksAtAboutOneVolumeAndTheMargin() throws Exception {
        List<ArchiveEntryInfo> entries = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            entries.add(entry(MB, i * (long) MB));
        }
        // A volume goes when an entry starts 2 MB past its end, so up to 12 MB of output has nothing freed for it
        assertEquals(12L * MB, peak(ArchiveFormat.SPLIT_ZIP, 100L * MB, entries, volumes(10, 10L * MB)));
    }

    @Test
    void splitZipWithACompressibleFirstEntry() throws Exception {
        List<ArchiveEntryInfo> entries = List.of(entry(100L * MB, 0), entry(10L * MB, MB), entry(10L * MB, 11L * MB));
        assertEquals(120L * MB, peak(ArchiveFormat.SPLIT_ZIP, 21L * MB, entries, List.of(10L * MB, 11L * MB)));
    }

    @Test
    void splitSetWithoutVolumeSizesGetsNoCredit() throws Exception {
        List<ArchiveEntryInfo> entries = List.of(entry(10L * MB, 0), entry(10L * MB, 10L * MB));
        for (ArchiveFormat format : List.of(ArchiveFormat.SPLIT_ZIP, ArchiveFormat.SPLIT_SEVEN_Z)) {
            assertEquals(20L * MB, peak(format, 20L * MB, entries, List.of()), format.toString());
        }
    }

    @Test
    void sevenZipBounds() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        // A single solid entry: nothing can be freed until it is finished
        assertEquals(50L * MB, peak(ArchiveFormat.SEVEN_Z, 50L * MB, List.of(entry(50L * MB, -1)), List.of()));
        List<ArchiveEntryInfo> even = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            even.add(entry(MB, i));
        }
        long bounded = peak(ArchiveFormat.SEVEN_Z, 100L * MB, even, List.of());
        assertTrue(bounded > 5L * MB && bounded < 16L * MB, "lag, not zero and not everything: " + bounded);
        // Output that runs far ahead of the compressed data it came from
        List<ArchiveEntryInfo> compressible = List.of(entry(100L * MB, 0), entry(10L * MB, 1), entry(10L * MB, 2));
        long runAhead = peak(ArchiveFormat.SEVEN_Z, 21L * MB, compressible, List.of());
        assertTrue(runAhead >= 110L * MB && runAhead <= 120L * MB, "measured from the output, not the archive: " + runAhead);
    }

    @Test
    void tarIncludesThePunchingLag() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        long lag = 3L * MB + 64 * 1024;
        assertEquals(lag, peak(ArchiveFormat.TAR, 100L * MB, List.of(), List.of()));
        assertEquals(300L * MB + lag, peak(ArchiveFormat.TAR_GZ, 100L * MB, List.of(), List.of()));
    }

    // ---- measured ------------------------------------------------------------------------------------------------

    @Test
    void measuredSplitZipPeakStaysWithinThePrediction() throws Exception {
        Path zip = tempDir.resolve("data.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.setLevel(Deflater.BEST_SPEED);
            zos.putNextEntry(new ZipEntry("zeros.bin"));
            zos.write(new byte[12 * MB]);
            int[] sizes = {1, 5, 2, 7, 3, 3, 6};
            for (int i = 0; i < sizes.length; i++) {
                zos.putNextEntry(new ZipEntry("e" + i));
                zos.write(random(sizes[i] * MB, i));
            }
        }
        assertMeasuredWithinPrediction(split(zip, 6 * MB));
    }

    @Test
    void measuredSevenZipPeakStaysWithinThePrediction() throws Exception {
        assumeTrue(punchingReleasesBlocks(), "needs sparse files");
        assertMeasuredWithinPrediction(sevenZip("plain.7z"));
    }

    @Test
    void measuredSplitSevenZipPeakStaysWithinThePrediction() throws Exception {
        assertMeasuredWithinPrediction(split(sevenZip("split.7z"), 6 * MB));
    }

    private Path sevenZip(String name) throws IOException {
        Path archive = tempDir.resolve(name);
        try (SevenZOutputFile out = new SevenZOutputFile(archive.toFile())) {
            add(out, "zeros.bin", new byte[12 * MB]);
            for (int i = 0; i < 8; i++) {
                add(out, "e" + i, random(4 * MB, i));
            }
        }
        return archive;
    }

    private boolean punchingReleasesBlocks() throws IOException {
        if (!NtfsSparseSupport.isSparseSupported(tempDir)) {
            return false;
        }
        Path probe = Files.write(tempDir.resolve("probe"), random(4 * MB, 99));
        NtfsSparseSupport.punchHole(probe, 0, 4 * MB);
        boolean released = NtfsSparseSupport.getAllocatedBytesOnDisk(probe) < 2 * MB;
        Files.delete(probe);
        return released;
    }

    /**
     * Extracts in place, sampling archive and output usage at every progress event.
     */
    private void assertMeasuredWithinPrediction(Path archive) throws Exception {
        Path out = tempDir.resolve("measured");
        UnboxEngine engine = new UnboxEngine();
        List<Path> parts = new ArrayList<>();
        if (archive.toString().endsWith(".001")) {
            parts.addAll(SplitVolumeResolver.resolveParts(archive));
        } else {
            parts.add(archive);
        }
        List<Long> sizes = new ArrayList<>();
        for (Path p : parts) {
            sizes.add(Files.size(p));
        }
        long total = sizes.stream().mapToLong(Long::longValue).sum();
        // checkLocal assumes the default 64 MB punch chunk, which would hide everything in archives this small
        PreflightReport report = engine.checkLocal(archive, out, null);
        long predicted = PreflightAnalyzer.analyzeLocal(archive, out, report.format(), total,
                engine.listLocal(archive, null), false, true, MB, sizes).extraSpaceNeededBytes() - BUFFER;

        boolean split = parts.size() > 1;
        long initial = onDisk(parts, split);
        long[] highest = {0};
        long[] archiveBefore = {initial};
        engine.extractLocalInPlace(archive,
                UnboxOptions.builder(out).confirmShrinkInPlace(true).holePunchChunkBytes(MB).build(),
                snap -> {
                    // Later phases report the deletion after verification, which is past the peak
                    if (snap.phase() != ProgressSnapshot.Phase.EXTRACTING) {
                        return;
                    }
                    // Freeing happens between events, so the archive as last seen plus the output as it is now is the
                    // usage just before anything was freed
                    highest[0] = Math.max(highest[0], archiveBefore[0] + sizeOf(out) - initial);
                    archiveBefore[0] = onDisk(parts, split);
                }, new JobControl());

        assertTrue(archiveBefore[0] < initial, "the test must exercise freeing");
        assertTrue(highest[0] > 0 && highest[0] <= predicted, "measured " + highest[0] + " > predicted " + predicted);
        System.out.println("PEAK " + archive.getFileName() + " measured=" + highest[0] + " predicted=" + predicted
                + " total=" + sizeOf(out) + " archive=" + total);
    }

    private static long onDisk(List<Path> parts, boolean split) {
        try {
            long sum = 0;
            for (Path p : parts) {
                if (Files.exists(p)) {
                    sum += split ? Files.size(p) : NtfsSparseSupport.getAllocatedBytesOnDisk(p);
                }
            }
            return sum;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static long sizeOf(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(p -> Files.isRegularFile(p) && !p.toString().contains("journal"))
                    .mapToLong(p -> p.toFile().length()).sum();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void add(SevenZOutputFile out, String name, byte[] data) throws IOException {
        SevenZArchiveEntry e = new SevenZArchiveEntry();
        e.setName(name);
        out.putArchiveEntry(e);
        out.write(data);
        out.closeArchiveEntry();
    }

    private static byte[] random(int size, long seed) {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        return b;
    }

    private static Path split(Path archive, int volume) throws IOException {
        byte[] all = Files.readAllBytes(archive);
        Path first = null;
        for (int i = 0, from = 0; from < all.length; i++, from += volume) {
            Path part = archive.resolveSibling(archive.getFileName() + String.format(".%03d", i + 1));
            Files.write(part, Arrays.copyOfRange(all, from, Math.min(all.length, from + volume)));
            first = first == null ? part : first;
        }
        Files.delete(archive);
        return first;
    }
}

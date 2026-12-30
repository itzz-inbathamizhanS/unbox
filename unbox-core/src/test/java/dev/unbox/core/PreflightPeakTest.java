package dev.unbox.core;

import dev.unbox.core.archive.SplitVolumeResolver;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.fs.InPlaceShrinkChannel;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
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

    /** All files share one block, so what lies behind the read position may be needed again. */
    @Test
    void solidSevenZipIsNotFreedWhileItsBlockIsStillNeeded() throws Exception {
        List<byte[]> files = List.of(random(7 * MB, 1), random(7 * MB, 2), random(7 * MB, 3));
        for (boolean folder : new boolean[]{false, true}) {
            for (boolean split : new boolean[]{false, true}) {
                String name = "solid-" + folder + "-" + split;
                Path archive = solidSevenZip(name + ".7z", folder, 0, files);
                if (split) {
                    archive = split(archive, 2 * MB);
                }
                Path target = tempDir.resolve(name);
                assertTrue(shrink(archive, target).archiveDeleted());
                for (int i = 0; i < files.size(); i++) {
                    assertArrayEquals(files.get(i), Files.readAllBytes(target.resolve("f" + i)), name + " f" + i);
                }
            }
        }
    }

    @Test
    void archivesThatCannotBeFullyReadAreLeftUntouched() throws Exception {
        Path sevenZip = solidSevenZip("method.7z", false, 0x7F, List.of(random(MB, 1)));
        Path zip = tempDir.resolve("method.zip");
        byte[] first = random(4 * MB, 2);
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.setMethod(ZipOutputStream.DEFLATED);
            for (String name : new String[]{"a", "b"}) { // extracted from the tail, so "b" would be cut off first
                out.putNextEntry(new ZipEntry(name));
                out.write(first);
                out.closeEntry();
            }
        }
        byte[] bytes = Files.readAllBytes(zip);
        int directory = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(bytes.length - 6);
        bytes[8] = 98; // PPMd for "a", in its local header and in the central directory
        bytes[directory + 10] = 98;
        Files.write(zip, bytes);

        for (Path archive : List.of(sevenZip, zip)) {
            byte[] before = Files.readAllBytes(archive);
            assertThrows(IOException.class, () -> shrink(archive, tempDir.resolve("unreadable")));
            assertArrayEquals(before, Files.readAllBytes(archive), archive.toString());
        }
    }

    private static UnboxResult shrink(Path archive, Path target) throws Exception {
        return new UnboxEngine().extractLocalInPlace(archive,
                UnboxOptions.builder(target).confirmShrinkInPlace(true).holePunchChunkBytes(MB).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
    }

    /** A 7z archive with one block for all files (method 0 stores them), which SevenZOutputFile cannot write. */
    private Path solidSevenZip(String name, boolean folder, int method, List<byte[]> files) throws IOException {
        long total = files.stream().mapToLong(f -> f.length).sum();
        int count = files.size();
        var h = new java.io.ByteArrayOutputStream();
        h.writeBytes(new byte[]{0x01, 0x04, 0x06});
        number(h, 0);
        number(h, 1);
        h.write(0x09);
        number(h, total);
        h.writeBytes(new byte[]{0x00, 0x07, 0x0B, 0x01, 0x00, 0x01, 0x01, (byte) method, 0x0C});
        number(h, total);
        h.writeBytes(new byte[]{0x00, 0x08, 0x0D});
        number(h, count);
        h.write(0x09);
        for (int i = 0; i < count - 1; i++) {
            number(h, files.get(i).length);
        }
        h.writeBytes(new byte[]{0x0A, 0x01});
        for (byte[] file : files) {
            h.writeBytes(littleEndian(4, crc(file)));
        }
        h.writeBytes(new byte[]{0x00, 0x00, 0x05});
        number(h, count + (folder ? 1 : 0));
        if (folder) {
            h.writeBytes(new byte[]{0x0E, 0x01, (byte) 0x80}); // the first entry has no data
        }
        var names = new java.io.ByteArrayOutputStream();
        names.write(0);
        for (int i = folder ? -1 : 0; i < count; i++) {
            names.writeBytes(((i < 0 ? "folder" : "f" + i) + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        }
        h.write(0x11);
        number(h, names.size());
        h.writeBytes(names.toByteArray());
        h.writeBytes(new byte[]{0x00, 0x00});

        byte[] header = h.toByteArray();
        var start = new java.io.ByteArrayOutputStream();
        start.writeBytes(littleEndian(8, total));
        start.writeBytes(littleEndian(8, header.length));
        start.writeBytes(littleEndian(4, crc(header)));
        Path archive = tempDir.resolve(name);
        try (var out = Files.newOutputStream(archive)) {
            out.write(new byte[]{'7', 'z', (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C, 0, 4});
            out.write(littleEndian(4, crc(start.toByteArray())));
            out.write(start.toByteArray());
            for (byte[] file : files) {
                out.write(file);
            }
            out.write(header);
        }
        return archive;
    }

    private static void number(java.io.ByteArrayOutputStream out, long value) {
        out.write(0xFF);
        out.writeBytes(littleEndian(8, value));
    }

    private static byte[] littleEndian(int bytes, long value) {
        return Arrays.copyOf(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(value).array(), bytes);
    }

    private static long crc(byte[] data) {
        var crc = new java.util.zip.CRC32();
        crc.update(data);
        return crc.getValue();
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
                false, MB, volumes, false).extraSpaceNeededBytes() - BUFFER;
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

    @Test
    void sharedArchiveDataGetsNoCredit() throws Exception {
        Path archive = Files.createFile(tempDir.resolve("shared"));
        List<ArchiveEntryInfo> entries = List.of(entry(10L * MB, 0), entry(10L * MB, 10L * MB));
        for (ArchiveFormat format : List.of(ArchiveFormat.ZIP, ArchiveFormat.SEVEN_Z, ArchiveFormat.TAR,
                ArchiveFormat.SPLIT_ZIP, ArchiveFormat.SPLIT_SEVEN_Z)) {
            PreflightReport report = PreflightAnalyzer.analyzeLocal(archive, tempDir, format, 20L * MB, entries, false,
                    true, MB, volumes(4, 5L * MB), true);
            assertTrue(report.extraSpaceNeededBytes() >= 20L * MB + BUFFER, format.toString());
            assertTrue(report.warnings().stream().anyMatch(w -> w.contains("shares its data")), format.toString());
        }
        assertFalse(NtfsSparseSupport.sharesData(Files.write(archive, random(MB, 1))));
    }

    @Test
    void manySmallFilesCountWithTheBlocksTheyOccupy() throws Exception {
        List<ArchiveEntryInfo> entries = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            entries.add(entry(1, i));
        }
        assertEquals(1000L * 4096, peak(ArchiveFormat.SPLIT_ZIP, 1000, entries, List.of()));
    }

    @Test
    void freedBytesAreNotCountedAgainWhenThePunchedTailIsCutOff() throws Exception {
        Path file = Files.write(tempDir.resolve("freed"), random(8 * MB, 1));
        try (InPlaceShrinkChannel channel = new InPlaceShrinkChannel(file, false)) {
            channel.punchHole(3L * MB, 5L * MB);
            channel.punchHole(5L * MB, 7L * MB);
            channel.truncateTail(4L * MB); // through the middle of the first hole
            assertEquals(NtfsSparseSupport.isSparseSupported(tempDir) ? 5L * MB : 4L * MB, channel.getBytesFreed());
            channel.truncateTail(0);
            assertEquals(8L * MB, channel.getBytesFreed());
        }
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
                engine.listLocal(archive, null), false, true, MB, sizes, false).extraSpaceNeededBytes() - BUFFER;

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

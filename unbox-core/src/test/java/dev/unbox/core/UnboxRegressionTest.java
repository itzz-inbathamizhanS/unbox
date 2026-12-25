package dev.unbox.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.journal.JournalStore;
import dev.unbox.core.journal.UnboxJournal;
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
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** One or more tests per review finding; each protects the rule "never lose source data that is not safely written". */
class UnboxRegressionTest {

    private static final int MB = 1024 * 1024;

    @TempDir
    Path tempDir;

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(s -> s.stop(0));
    }

    // ---- 1. mid-entry punching -------------------------------------------------------------------------------

    @Test
    void unevenlyCompressedZipEntrySurvivesMidEntryPunching() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        byte[] data = new byte[36 * MB]; // 24 MB of zeros, then 12 MB of noise
        System.arraycopy(random(12 * MB, 1), 0, data, 24 * MB, 12 * MB);
        Path zip = tempDir.resolve("uneven.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            zos.setLevel(Deflater.BEST_SPEED);
            put(zos, "disk.img", data);
        }

        Path out = tempDir.resolve("out");
        long[] freedMidEntry = {0};
        UnboxResult res = new UnboxEngine().extractLocalInPlace(zip, shrink(out).holePunchChunkBytes(MB).build(),
                snap -> {
                    if (snap.entriesDone() == 0) {
                        freedMidEntry[0] = Math.max(freedMidEntry[0], snap.archiveBytesFreedOrSkipped());
                    }
                }, new JobControl());

        assertArrayEquals(data, Files.readAllBytes(out.resolve("disk.img")));
        assertTrue(res.archiveDeleted());
        assertTrue(freedMidEntry[0] > 0, "the test must actually exercise mid-entry punching");
    }

    @Test
    void failureAfterMidEntryPunchingKeepsThePartialOutputAndRefusesToResume() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        byte[] data = random(12 * MB, 2);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytes)) {
            putStored(zos, "big.bin", data);
        }
        byte[] zipBytes = bytes.toByteArray();
        zipBytes[11 * MB] ^= 1; // corruption found only after most of the entry has been punched away
        Path zip = tempDir.resolve("bad.zip");
        Files.write(zip, zipBytes);
        Path out = tempDir.resolve("out");
        UnboxOptions options = shrink(out).holePunchChunkBytes(MB).build();

        IOException ex = assertThrows(IOException.class, () ->
                new UnboxEngine().extractLocalInPlace(zip, options, ProgressSnapshot.Listener.noop(), new JobControl()));
        assertTrue(ex.getMessage().contains("CRC32"), ex.getMessage());
        assertFalse(Files.exists(out.resolve("big.bin")));
        assertEquals(data.length, Files.size(out.resolve("big.bin.unbox-partial")), "it is the only copy left");

        assertThrows(IllegalStateException.class, () ->
                new UnboxEngine().extractLocalInPlace(zip, options, ProgressSnapshot.Listener.noop(), new JobControl()));
    }

    // ---- 2. tar links ----------------------------------------------------------------------------------------

    @Test
    void safeTarLinksAndPermissionBitsAreRestored() throws Exception {
        Path tar = tar("links.tar.gz", t -> {
            link(t, "app/early.txt", "real.txt", TarConstants.LF_SYMLINK); // before its target
            file(t, "app/real.txt", "hello".getBytes(), 0644);
            file(t, "app/run.sh", "#!/bin/sh\n".getBytes(), 04755); // setuid must not survive
            link(t, "app/hard.txt", "app/real.txt", TarConstants.LF_LINK);
        });
        Path out = tempDir.resolve("out");
        UnboxResult res = unpack(tar, out);

        assertTrue(res.warnings().isEmpty(), res.warnings().toString());
        assertTrue(res.archiveDeleted());
        assertTrue(Files.isSymbolicLink(out.resolve("app/early.txt")));
        assertEquals("hello", Files.readString(out.resolve("app/early.txt")));
        assertTrue(Files.isSameFile(out.resolve("app/real.txt"), out.resolve("app/hard.txt")));
        if (tempDir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(out.resolve("app/run.sh"))));
            assertFalse((((Integer) Files.getAttribute(out.resolve("app/run.sh"), "unix:mode")) & 04000) != 0);
        }
    }

    @Test
    void unsafeAndSpecialTarEntriesKeepTheSourceAndSayWhy() throws Exception {
        Path tar = tar("unsafe.tar.gz", t -> {
            file(t, "ok.txt", "ok".getBytes(), 0644);
            link(t, "abs", "/etc/passwd", TarConstants.LF_SYMLINK);
            // Each looks harmless on its own; together "escape" resolves to the parent of the output folder
            link(t, "here", ".", TarConstants.LF_SYMLINK);
            link(t, "escape", "here/..", TarConstants.LF_SYMLINK);
            link(t, "pipe", "", TarConstants.LF_FIFO);
        });
        byte[] before = Files.readAllBytes(tar);
        Path out = tempDir.resolve("out");
        UnboxResult res = unpack(tar, out);

        assertFalse(res.archiveDeleted());
        assertArrayEquals(before, Files.readAllBytes(tar));
        assertFalse(Files.exists(out.resolve("abs"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(out.resolve("escape"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        String all = String.join("\n", res.warnings());
        assertTrue(all.contains("abs") && all.contains("escape") && all.contains("pipe"), all);
        assertTrue(all.contains("is unchanged"), all);
    }

    @Test
    void aSkippedLinkFoundAfterPunchingIsReportedTruthfully() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        Path tar = tar("late.tar", t -> {
            file(t, "big.bin", random(6 * MB, 3), 0644);
            link(t, "abs", "/etc/passwd", TarConstants.LF_SYMLINK);
        });
        UnboxResult res = new UnboxEngine().extractLocalInPlace(tar,
                shrink(tempDir.resolve("out")).holePunchChunkBytes(MB).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());

        assertFalse(res.archiveDeleted());
        assertTrue(Files.exists(tar));
        assertTrue(String.join(" ", res.warnings()).contains("no longer a usable archive"), res.warnings().toString());
    }

    @Test
    void tarCannotWriteThroughALinkThatLeavesTheOutputFolder() throws Exception {
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path out = Files.createDirectories(tempDir.resolve("out"));
        Files.createSymbolicLink(out.resolve("dir"), outside);
        Path tar = tar("through.tar", t -> file(t, "dir/evil.txt", "x".getBytes(), 0644));

        IOException ex = assertThrows(IOException.class, () -> unpack(tar, out));
        assertTrue(ex.getMessage().contains("unsafe"), ex.getMessage());
        assertFalse(Files.exists(outside.resolve("evil.txt")));
        assertTrue(Files.exists(tar));
    }

    @Test
    void theLaterOfTwoTarEntriesWithOneNameWins() throws Exception {
        Path tar = tar("twice.tar", t -> {
            file(t, "a.txt", "old".getBytes(), 0644);
            file(t, "a.txt", "newer".getBytes(), 0644);
        });
        Path out = tempDir.resolve("out");
        assertTrue(unpack(tar, out).archiveDeleted());
        assertEquals("newer", Files.readString(out.resolve("a.txt")));
    }

    @Test
    void theLaterOfTwoZipEntriesWithOneNameWins() throws Exception {
        Path zip = tempDir.resolve("twice.zip");
        try (var zos = new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(zip.toFile())) {
            for (String body : new String[]{"old", "newer"}) {
                zos.putArchiveEntry(new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("a.txt"));
                zos.write(body.getBytes());
                zos.closeArchiveEntry();
            }
        }
        Path out = tempDir.resolve("out");
        assertTrue(unpack(zip, out).archiveDeleted());
        assertEquals("newer", Files.readString(out.resolve("a.txt")));
    }

    @Test
    void entriesThatDifferOnlyInLetterCaseAreBothKept() throws Exception {
        Path tar = tar("case.tar", t -> {
            file(t, "Notes.txt", "upper".getBytes(), 0644);
            file(t, "notes.txt", "lower".getBytes(), 0644);
        });
        Path out = tempDir.resolve("out");
        UnboxResult res = unpack(tar, out);

        assertTrue(res.archiveDeleted(), res.warnings().toString());
        List<String> contents = new ArrayList<>();
        try (var files = Files.list(out)) {
            for (Path p : files.filter(p -> !p.getFileName().toString().startsWith(".")).toList()) {
                contents.add(Files.readString(p));
            }
        }
        assertEquals(List.of("lower", "upper"), contents.stream().sorted().toList());
    }

    // ---- 3. end-of-archive marker ----------------------------------------------------------------------------

    @Test
    void truncatedTarsFailAndAreNotDeleted() throws Exception {
        byte[] whole = Files.readAllBytes(tar("whole.tar", t -> {
            for (int i = 0; i < 3; i++) {
                file(t, "f" + i, random(512, i), 0644);
            }
        }));
        byte[] cut = Arrays.copyOf(whole, 1024); // exactly after the first entry
        Path plain = tempDir.resolve("cut.tar");
        Files.write(plain, cut);
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream g = new GzipCompressorOutputStream(gz)) {
            g.write(cut); // a complete gzip stream around an incomplete tar
        }
        Path compressed = tempDir.resolve("cut.tar.gz");
        Files.write(compressed, gz.toByteArray());

        for (Path archive : List.of(plain, compressed)) {
            IOException ex = assertThrows(IOException.class, () -> unpack(archive, tempDir.resolve("out-" + archive.getFileName())));
            assertTrue(ex.getMessage().contains("Truncated tar"), ex.getMessage());
            assertTrue(Files.exists(archive));
        }
    }

    @Test
    void oneZeroBlockIsAcceptedButDataAfterTheMarkerKeepsTheArchive() throws Exception {
        byte[] whole = Files.readAllBytes(tar("whole.tar", t -> file(t, "f", random(512, 1), 0644)));
        Path lone = tempDir.resolve("lone.tar");
        Files.write(lone, Arrays.copyOf(whole, 1536)); // header, data, one zero block
        assertTrue(unpack(lone, tempDir.resolve("o1")).archiveDeleted());

        byte[] doubled = Arrays.copyOf(whole, whole.length * 2);
        System.arraycopy(whole, 0, doubled, whole.length, whole.length);
        Path concatenated = tempDir.resolve("two.tar");
        Files.write(concatenated, doubled);
        UnboxResult res = unpack(concatenated, tempDir.resolve("o2"));
        assertFalse(res.archiveDeleted());
        assertTrue(Files.exists(concatenated));
    }

    // ---- 4. multi-volume RAR4 (fixtures made with rar 5.5 -ma4 from random text) ------------------------------

    @Test
    void multiVolumeRar4SetsAreExtractedCompletelyThenDeleted() throws Exception {
        String[][] sets = {
                {"new.part1.rar", "new.part2.rar", "new.part3.rar"},
                {"old.rar", "old.r00", "old.r01"},
                {"solid.part1.rar", "solid.part2.rar", "solid.part3.rar"},
                {"stored.part1.rar", "stored.part2.rar"}};
        for (String[] set : sets) {
            Path dir = Files.createDirectories(tempDir.resolve(set[0]));
            for (String volume : set) {
                fixture(volume, dir);
            }
            Path out = dir.resolve("out");
            UnboxResult res = new UnboxEngine().extractLocalInPlace(dir.resolve(set[0]), shrink(out).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());

            assertTrue(res.archiveDeleted(), set[0]);
            for (String name : set[0].startsWith("stored") ? new String[]{"a.txt", "b.txt"} : new String[]{"a.txt", "b.txt", "c.txt"}) {
                assertArrayEquals(resource(name), Files.readAllBytes(out.resolve(name)), set[0] + " " + name);
            }
            for (String volume : set) {
                assertFalse(Files.exists(dir.resolve(volume)), volume);
            }
        }
    }

    @Test
    void aMissingRarVolumeFailsBeforeAnythingIsTouched() throws Exception {
        for (String[] set : new String[][]{{"new.part1.rar", "new.part2.rar"}, {"old.rar", "old.r00"}}) {
            Path dir = Files.createDirectories(tempDir.resolve(set[0]));
            for (String volume : set) {
                fixture(volume, dir);
            }
            Path out = dir.resolve("out");
            IOException ex = assertThrows(IOException.class, () -> new UnboxEngine().extractLocalInPlace(
                    dir.resolve(set[0]), shrink(out).build(), ProgressSnapshot.Listener.noop(), new JobControl()));
            assertTrue(ex.getMessage().contains("Missing RAR volume"), ex.getMessage());
            assertFalse(Files.exists(out));
            for (String volume : set) {
                assertArrayEquals(resource(volume), Files.readAllBytes(dir.resolve(volume)));
            }
        }
    }

    @Test
    void aDamagedRarVolumeDeletesNothing() throws Exception {
        for (String volume : new String[]{"new.part1.rar", "new.part2.rar", "new.part3.rar"}) {
            fixture(volume, tempDir);
        }
        byte[] damaged = resource("new.part2.rar");
        damaged[2000] ^= 1;
        Files.write(tempDir.resolve("new.part2.rar"), damaged);

        assertThrows(IOException.class, () -> new UnboxEngine().extractLocalInPlace(tempDir.resolve("new.part1.rar"),
                shrink(tempDir.resolve("out")).build(), ProgressSnapshot.Listener.noop(), new JobControl()));
        assertTrue(Files.exists(tempDir.resolve("new.part1.rar")));
        assertTrue(Files.exists(tempDir.resolve("new.part3.rar")));
    }

    // ---- 5. selective extraction ------------------------------------------------------------------------------

    @Test
    void selectiveExtractionNeverModifiesTheSource() throws Exception {
        Path tgz = tar("two.tar.gz", t -> {
            file(t, "wanted", "w".getBytes(), 0644);
            file(t, "other", random(4 * MB, 4), 0644);
        });
        Path sevenZ = tempDir.resolve("two.7z");
        try (SevenZOutputFile sz = new SevenZOutputFile(sevenZ.toFile())) {
            for (String name : new String[]{"wanted", "other"}) {
                SevenZArchiveEntry e = new SevenZArchiveEntry();
                e.setName(name);
                sz.putArchiveEntry(e);
                sz.write(random(6 * MB, name.length()));
                sz.closeArchiveEntry();
            }
        }
        for (Path archive : List.of(tgz, sevenZ)) {
            byte[] before = Files.readAllBytes(archive);
            UnboxResult res = new UnboxEngine().extractLocalInPlace(archive,
                    shrink(tempDir.resolve("out-" + archive.getFileName())).holePunchChunkBytes(MB)
                            .selectedEntries(Set.of("wanted")).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());
            assertFalse(res.archiveDeleted());
            assertArrayEquals(before, Files.readAllBytes(archive), archive.toString());
        }
    }

    // ---- 6. preflight ------------------------------------------------------------------------------------------

    @Test
    void preflightDoesNotCreditFreeingThatCannotHappenMidEntry() throws Exception {
        long free = PreflightAnalyzer.getUsableSpace(tempDir);
        // One stored entry as large as the free space, in an archive of the same size
        List<ArchiveEntryInfo> entries = List.of(new ArchiveEntryInfo("big", free, free, false, 0L, 0L, false));
        Path zip = Files.createFile(tempDir.resolve("a.zip"));

        PreflightReport noPunch = PreflightAnalyzer.analyzeLocal(zip, tempDir, ArchiveFormat.ZIP, free, entries,
                false, false, UnboxOptions.DEFAULT_HOLE_PUNCH_BYTES);
        assertFalse(noPunch.feasible(), "password, or no sparse support: the whole entry must fit");

        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        assumeTrue(free > 512L * MB);
        PreflightReport punch = PreflightAnalyzer.analyzeLocal(zip, tempDir, ArchiveFormat.ZIP, free, entries,
                false, true, UnboxOptions.DEFAULT_HOLE_PUNCH_BYTES);
        assertTrue(punch.feasible(), punch.summary());
    }

    // ---- 7. streamed ZIP without Range -------------------------------------------------------------------------

    @Test
    void streamedZipIsCheckedAgainstItsDataDescriptor() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytes)) {
            zos.setLevel(Deflater.NO_COMPRESSION);
            put(zos, "first.txt", "fine".getBytes());
            put(zos, "data.txt", "A".repeat(50_000).getBytes());
        }
        byte[] zip = bytes.toByteArray();
        zip[2000] = 'B';
        HttpServer server = serve(exchange -> respond(exchange, 200, zip, zip.length));
        Path out = tempDir.resolve("out");

        IOException ex = assertThrows(IOException.class, () -> get(server, "dd.zip", out));
        assertTrue(ex.getMessage().contains("CRC32"), ex.getMessage());
        assertEquals("fine", Files.readString(out.resolve("first.txt")));
        assertFalse(Files.exists(out.resolve("data.txt")));
        assertFalse(Files.exists(out.resolve("data.txt.unbox-part")));
    }

    // ---- 8. dropped connections --------------------------------------------------------------------------------

    @Test
    void droppedDownloadResumesFromTheLastByte() throws Exception {
        byte[] payload = random(9 * MB, 8);
        byte[] zip = zipOf("big.bin", payload);
        List<String> ranges = new ArrayList<>();
        AtomicInteger drops = new AtomicInteger(2);
        HttpServer server = serve(rangeHandler(zip, ranges, drops, n -> "\"v1\""));
        Path out = tempDir.resolve("out");

        get(server, "drop.zip", out);
        assertArrayEquals(payload, Files.readAllBytes(out.resolve("big.bin")));
        assertEquals(0, drops.get());
        assertEquals(3, ranges.size(), "two resumes: " + ranges);
        assertTrue(start(ranges.get(1)) > start(ranges.get(0)) && start(ranges.get(2)) > start(ranges.get(1)), ranges.toString());
    }

    @Test
    void aChangedOrUnvalidatedFileIsNeverSpliced() throws Exception {
        byte[] zip = zipOf("big.bin", random(3 * MB, 9));
        // The validator changes after the first body: the server's 206 must not be appended
        HttpServer changed = serve(rangeHandler(zip, new ArrayList<>(), new AtomicInteger(1),
                n -> n > 1 ? "\"v2\"" : "\"v1\""));
        IOException ex = assertThrows(IOException.class, () -> get(changed, "drop.zip", tempDir.resolve("o1")));
        assertTrue(ex.getMessage().contains("changed"), ex.getMessage());
        assertFalse(Files.exists(tempDir.resolve("o1/big.bin")));

        List<String> ranges = new ArrayList<>();
        HttpServer noValidator = serve(rangeHandler(zip, ranges, new AtomicInteger(1), n -> null));
        assertThrows(IOException.class, () -> get(noValidator, "drop.zip", tempDir.resolve("o2")));
        assertFalse(Files.exists(tempDir.resolve("o2/big.bin")));
    }

    // ---- 9. journal ---------------------------------------------------------------------------------------------

    @Test
    void journalAppendsToleratesATornTailAndReadsTheOldFormat() throws Exception {
        Path path = tempDir.resolve("j.unbox-journal");
        UnboxJournal journal = new UnboxJournal();
        journal.mode = "REMOTE_STREAM";
        journal.completedEntries.add("first");
        JournalStore.recordEntry(path, journal, "first");
        String snapshot = Files.readString(path);
        journal.completedEntries.add("second");
        JournalStore.recordEntry(path, journal, "second");
        assertTrue(Files.readString(path).startsWith(snapshot), "later entries are appended, not rewritten");

        Files.writeString(path, "{\"e\":\"thi", StandardOpenOption.APPEND);
        assertEquals(Set.of("first", "second"), JournalStore.load(path).orElseThrow().completedEntries);

        Files.writeString(path, "{\n  \"mode\" : \"LOCAL_SHRINK\",\n  \"archiveBytesFreed\" : 7,\n"
                + "  \"completedEntries\" : [ \"old\" ]\n}");
        UnboxJournal old = JournalStore.load(path).orElseThrow();
        assertEquals(Set.of("old"), old.completedEntries);
        assertEquals(7, old.archiveBytesFreed);
    }

    // ---- 10. resume and disk usage ------------------------------------------------------------------------------

    @Test
    void resumeExtractsAgainWhatIsMissingOrHasTheWrongSize() throws Exception {
        Path zip = tempDir.resolve("a.zip");
        Files.write(zip, zipOf("a.txt", "alpha".getBytes(), "b.txt", "bravo".getBytes(), "c.txt", "charlie".getBytes()));
        Path out = Files.createDirectories(tempDir.resolve("out"));
        UnboxJournal journal = new UnboxJournal();
        journal.mode = "LOCAL_SHRINK";
        journal.completedEntries.addAll(List.of("a.txt", "b.txt", "c.txt"));
        JournalStore.saveAtomic(JournalStore.journalPathFor(out, zip.toAbsolutePath().normalize().toString()), journal);
        Files.writeString(out.resolve("b.txt"), "br"); // short; a.txt is missing
        Files.writeString(out.resolve("c.txt"), "CHARLIE"); // right size: left alone

        new UnboxEngine().extractLocalInPlace(zip, UnboxOptions.builder(out).keepArchive(true).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
        assertEquals("alpha", Files.readString(out.resolve("a.txt")));
        assertEquals("bravo", Files.readString(out.resolve("b.txt")));
        assertEquals("CHARLIE", Files.readString(out.resolve("c.txt")));
    }

    @Test
    void allocatedBytesReflectPunchedHoles() throws Exception {
        assumeTrue(NtfsSparseSupport.isSparseSupported(tempDir));
        Path file = tempDir.resolve("f");
        Files.write(file, random(4 * MB, 10));
        NtfsSparseSupport.punchHole(file, 0, 3 * MB);
        assertTrue(NtfsSparseSupport.getAllocatedBytesOnDisk(file) < 2 * MB);
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private static UnboxOptions.Builder shrink(Path out) {
        return UnboxOptions.builder(out).confirmShrinkInPlace(true);
    }

    private static UnboxResult unpack(Path archive, Path out) throws IOException {
        return new UnboxEngine().extractLocalInPlace(archive, shrink(out).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
    }

    private static byte[] random(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static void put(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static void putStored(ZipOutputStream zos, String name, byte[] data) throws IOException {
        ZipEntry e = new ZipEntry(name);
        CRC32 crc = new CRC32();
        crc.update(data);
        e.setMethod(ZipEntry.STORED);
        e.setSize(data.length);
        e.setCrc(crc.getValue());
        zos.putNextEntry(e);
        zos.write(data);
        zos.closeEntry();
    }

    private static byte[] zipOf(Object... namesAndBytes) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytes)) {
            for (int i = 0; i < namesAndBytes.length; i += 2) {
                put(zos, (String) namesAndBytes[i], (byte[]) namesAndBytes[i + 1]);
            }
        }
        return bytes.toByteArray();
    }

    private interface TarContent {
        void write(TarArchiveOutputStream tar) throws IOException;
    }

    private Path tar(String name, TarContent content) throws IOException {
        Path path = tempDir.resolve(name);
        OutputStream file = Files.newOutputStream(path);
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(
                name.endsWith(".gz") ? new GzipCompressorOutputStream(file) : file)) {
            content.write(tar);
        }
        return path;
    }

    private static void file(TarArchiveOutputStream tar, String name, byte[] data, int mode) throws IOException {
        TarArchiveEntry e = new TarArchiveEntry(name);
        e.setSize(data.length);
        e.setMode(mode);
        tar.putArchiveEntry(e);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    private static void link(TarArchiveOutputStream tar, String name, String target, byte type) throws IOException {
        TarArchiveEntry e = new TarArchiveEntry(name, type);
        e.setLinkName(target);
        tar.putArchiveEntry(e);
        tar.closeArchiveEntry();
    }

    private static byte[] resource(String name) throws IOException {
        try (var in = UnboxRegressionTest.class.getResourceAsStream("/rar/" + name)) {
            return in.readAllBytes();
        }
    }

    private static void fixture(String name, Path dir) throws IOException {
        Files.write(dir.resolve(name), resource(name));
    }

    private HttpServer serve(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        servers.add(server);
        return server;
    }

    private static void get(HttpServer server, String name, Path out) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/" + name);
        new UnboxEngine().extractRemote(uri, UnboxOptions.builder(out).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
    }

    private static long start(String range) {
        return Long.parseLong(range.substring("bytes=".length()).split("-")[0]);
    }

    private static void respond(HttpExchange ex, int status, byte[] body, int send) throws IOException {
        if ("HEAD".equals(ex.getRequestMethod())) {
            ex.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
            ex.sendResponseHeaders(status, -1);
        } else {
            ex.sendResponseHeaders(status, body.length);
            OutputStream os = ex.getResponseBody();
            os.write(body, 0, send);
            os.flush(); // closing with bytes still owed drops the connection
        }
        ex.close();
    }

    /** Range server that cuts the first {@code drops} large bodies in half. */
    private static HttpHandler rangeHandler(byte[] data, List<String> ranges, AtomicInteger drops,
                                            java.util.function.IntFunction<String> etag) {
        AtomicInteger large = new AtomicInteger();
        return ex -> {
            String range = ex.getRequestHeaders().getFirst("Range");
            int start = 0;
            int end = data.length - 1;
            if (range != null) {
                String[] parts = range.substring("bytes=".length()).split("-");
                start = Integer.parseInt(parts[0]);
                end = parts.length > 1 ? Math.min(end, Integer.parseInt(parts[1])) : end;
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            }
            byte[] body = Arrays.copyOfRange(data, start, end + 1);
            boolean isBody = "GET".equals(ex.getRequestMethod()) && body.length > MB;
            String tag = etag.apply(isBody ? large.incrementAndGet() : 0);
            if (tag != null) {
                ex.getResponseHeaders().set("ETag", tag);
            }
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (isBody) {
                ranges.add(range);
            }
            int send = isBody && drops.getAndUpdate(d -> Math.max(0, d - 1)) > 0 ? body.length / 2 : body.length;
            respond(ex, range == null ? 200 : 206, body, send);
        };
    }
}

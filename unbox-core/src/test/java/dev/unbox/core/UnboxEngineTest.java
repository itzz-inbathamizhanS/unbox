package dev.unbox.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.util.UnboxUtils;
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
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
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class UnboxEngineTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsFormatsAndBlocksZipSlip() {
        assertEquals(ArchiveFormat.ZIP, ArchiveFormat.detectFromName("https://example.com/data.zip?token=123"));
        assertEquals(ArchiveFormat.TAR_ZST, ArchiveFormat.detectFromName("model.tar.zst"));
        assertEquals(ArchiveFormat.SPLIT_ZIP, ArchiveFormat.detectFromName("game.zip.001"));
        assertEquals(ArchiveFormat.SPLIT_RAR, ArchiveFormat.detectFromName("pack.part01.rar"));

        Path out = tempDir.resolve("out");
        assertThrows(IOException.class, () -> UnboxUtils.safeResolve(out, "../../etc/passwd"));
    }

    @Test
    void streamsRemoteZipWithRangeAndSelectiveFilter() throws Exception {
        byte[] zipBytes = buildSampleZip(
                "docs/readme.txt", "Hello Unbox!".repeat(200),
                "assets/big.bin", "0123456789ABCDEF".repeat(2000)
        );

        HttpServer server = startRangeServer("/bundle.zip", zipBytes, true);
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/bundle.zip");
            UnboxEngine engine = new UnboxEngine();

            RemoteArchivePreview preview = engine.listRemote(uri, UnboxOptions.builder(tempDir).build());
            assertEquals(ArchiveFormat.ZIP, preview.format());
            assertTrue(preview.previewComplete());
            assertEquals(2, preview.entries().size());

            // Selective extraction: only docs/readme.txt
            Path selectiveOut = tempDir.resolve("selective");
            UnboxResult res1 = engine.extractRemote(
                    uri,
                    UnboxOptions.builder(selectiveOut).selectedEntries(Set.of("docs/readme.txt")).build(),
                    ProgressSnapshot.Listener.noop(),
                    new JobControl()
            );
            assertTrue(res1.success());
            assertTrue(Files.exists(selectiveOut.resolve("docs/readme.txt")));
            assertFalse(Files.exists(selectiveOut.resolve("assets/big.bin")));
            assertEquals("Hello Unbox!".repeat(200), Files.readString(selectiveOut.resolve("docs/readme.txt")));

            // Full parallel extraction
            Path fullOut = tempDir.resolve("full");
            UnboxResult res2 = engine.extractRemote(
                    uri,
                    UnboxOptions.builder(fullOut).threads(2).build(),
                    ProgressSnapshot.Listener.noop(),
                    new JobControl()
            );
            assertTrue(res2.success());
            assertEquals("0123456789ABCDEF".repeat(2000), Files.readString(fullOut.resolve("assets/big.bin")));
            assertFalse(Files.exists(fullOut.resolve("bundle.zip")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsRemoteTarGzWithoutRange() throws Exception {
        byte[] tarGzBytes = buildSampleTarGz("folder/note.txt", "Tar streaming works!");
        HttpServer server = startRangeServer("/pack.tar.gz", tarGzBytes, false);
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/pack.tar.gz");
            UnboxEngine engine = new UnboxEngine();
            Path out = tempDir.resolve("tar-out");
            UnboxResult res = engine.extractRemote(uri, UnboxOptions.builder(out).build(), ProgressSnapshot.Listener.noop(), new JobControl());
            assertTrue(res.success());
            assertEquals("Tar streaming works!", Files.readString(out.resolve("folder/note.txt")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractsLocalZipInPlaceAndDeletesSource() throws Exception {
        byte[] zipBytes = buildSampleZip(
                "a.txt", "Alpha ".repeat(500),
                "sub/b.txt", "Beta ".repeat(500)
        );
        Path zipPath = tempDir.resolve("local.zip");
        Files.write(zipPath, zipBytes);

        Path out = tempDir.resolve("local-out");
        UnboxEngine engine = new UnboxEngine();

        PreflightReport report = engine.checkLocal(zipPath, out, null);
        assertTrue(report.feasible());
        assertEquals(PreflightReport.ShrinkStrategy.REVERSE_TRUNCATE, report.strategy());

        // Requires explicit confirmation
        assertThrows(IllegalStateException.class, () ->
                engine.extractLocalInPlace(zipPath, UnboxOptions.builder(out).confirmShrinkInPlace(false).build(),
                        ProgressSnapshot.Listener.noop(), new JobControl()));

        UnboxResult res = engine.extractLocalInPlace(
                zipPath,
                UnboxOptions.builder(out).confirmShrinkInPlace(true).build(),
                ProgressSnapshot.Listener.noop(),
                new JobControl()
        );
        assertTrue(res.success());
        assertTrue(res.archiveDeleted());
        assertFalse(Files.exists(zipPath));
        assertEquals("Alpha ".repeat(500), Files.readString(out.resolve("a.txt")));
        assertEquals("Beta ".repeat(500), Files.readString(out.resolve("sub/b.txt")));
    }

    @Test
    void extractsLocal7zAndSplitZipInPlace() throws Exception {
        // 1. Local 7z
        Path sevenZPath = tempDir.resolve("data.7z");
        try (SevenZOutputFile sz = new SevenZOutputFile(sevenZPath.toFile())) {
            byte[] payload = "SevenZipPayload".getBytes(StandardCharsets.UTF_8);
            SevenZArchiveEntry entry = new SevenZArchiveEntry();
            entry.setName("inner/hello.txt");
            entry.setSize(payload.length);
            sz.putArchiveEntry(entry);
            sz.write(payload);
            sz.closeArchiveEntry();
        }
        Path out7z = tempDir.resolve("out-7z");
        UnboxEngine engine = new UnboxEngine();
        UnboxResult r7z = engine.extractLocalInPlace(sevenZPath, UnboxOptions.builder(out7z).confirmShrinkInPlace(true).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
        assertTrue(r7z.success());
        assertFalse(Files.exists(sevenZPath));
        assertEquals("SevenZipPayload", Files.readString(out7z.resolve("inner/hello.txt")));

        // 2. Split .zip.001 + .zip.002
        byte[] zipBytes = buildSampleZip("part1.txt", "First".repeat(500), "part2.txt", "Second".repeat(500));
        int mid = zipBytes.length / 2;
        Path p1 = tempDir.resolve("split.zip.001");
        Path p2 = tempDir.resolve("split.zip.002");
        Files.write(p1, Arrays.copyOfRange(zipBytes, 0, mid));
        Files.write(p2, Arrays.copyOfRange(zipBytes, mid, zipBytes.length));

        Path outSplit = tempDir.resolve("out-split");
        UnboxResult rSplit = engine.extractLocalInPlace(p1, UnboxOptions.builder(outSplit).confirmShrinkInPlace(true).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());
        assertTrue(rSplit.success());
        assertFalse(Files.exists(p1));
        assertFalse(Files.exists(p2));
        assertEquals("Second".repeat(500), Files.readString(outSplit.resolve("part2.txt")));
    }

    @Test
    void streamsStoredRemoteZipAndCancelsImmediately() throws Exception {
        byte[] payload = "STORED-DATA-1234567890".repeat(2500).getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(payload);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            ZipEntry entry = new ZipEntry("stored/big.dat");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(payload.length);
            entry.setCompressedSize(payload.length);
            entry.setCrc(crc.getValue());
            zos.putNextEntry(entry);
            zos.write(payload);
            zos.closeEntry();
        }

        HttpServer server = startRangeServer("/stored.zip", baos.toByteArray(), true);
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/stored.zip");
            UnboxEngine engine = new UnboxEngine();
            Path out = tempDir.resolve("stored-out");

            UnboxResult res = engine.extractRemote(uri, UnboxOptions.builder(out).threads(4).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());
            assertTrue(res.success());
            assertArrayEquals(payload, Files.readAllBytes(out.resolve("stored/big.dat")));

            // Pre-cancelled / mid-flight cancel must abort immediately with CancellationException
            JobControl cancelControl = new JobControl();
            cancelControl.cancel();
            assertThrows(CancellationException.class, () ->
                    engine.extractRemote(uri, UnboxOptions.builder(tempDir.resolve("cancel-out")).build(),
                            ProgressSnapshot.Listener.noop(), cancelControl));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void detectsCrc32CorruptionAndSupportsMultiChunkResume() throws Exception {
        // 1. Corrupted CRC32 must fail and clean up partial staging file
        byte[] good = "IntegrityCheckData".repeat(100).getBytes(StandardCharsets.UTF_8);
        CRC32 crc = new CRC32();
        crc.update(good);

        ByteArrayOutputStream badZipBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(badZipBaos)) {
            ZipEntry entry = new ZipEntry("corrupt.bin");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(good.length);
            entry.setCompressedSize(good.length);
            entry.setCrc(crc.getValue());
            zos.putNextEntry(entry);
            zos.write(good);
            zos.closeEntry();
        }
        byte[] corruptedZip = badZipBaos.toByteArray();
        // Flip one byte inside the stored payload to simulate bit-rot / transit corruption
        corruptedZip[50] ^= 0xFF;
        HttpServer badServer = startRangeServer("/bad.zip", corruptedZip, true);
        try {
            URI uri = URI.create("http://127.0.0.1:" + badServer.getAddress().getPort() + "/bad.zip");
            Path badOut = tempDir.resolve("bad-out");
            IOException ex = assertThrows(IOException.class, () ->
                    new UnboxEngine().extractRemote(uri, UnboxOptions.builder(badOut).build(),
                            ProgressSnapshot.Listener.noop(), new JobControl()));
            assertTrue(ex.getMessage().contains("CRC32"));
            assertFalse(Files.exists(badOut.resolve("corrupt.bin")));
            assertFalse(Files.exists(badOut.resolve("corrupt.bin.unbox-part")));
        } finally {
            badServer.stop(0);
        }

        // 2. 33 MB STORED entry tests parallel 16 MB chunking + CRC32 verification
        byte[] bigStored = new byte[33 * 1024 * 1024];
        Arrays.fill(bigStored, (byte) 0x5A);
        CRC32 bigCrc = new CRC32();
        bigCrc.update(bigStored);

        ByteArrayOutputStream bigZipBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bigZipBaos)) {
            ZipEntry entry = new ZipEntry("large/model.bin");
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bigStored.length);
            entry.setCompressedSize(bigStored.length);
            entry.setCrc(bigCrc.getValue());
            zos.putNextEntry(entry);
            zos.write(bigStored);
            zos.closeEntry();
        }
        HttpServer bigServer = startRangeServer("/big.zip", bigZipBaos.toByteArray(), true);
        try {
            URI uri = URI.create("http://127.0.0.1:" + bigServer.getAddress().getPort() + "/big.zip");
            Path bigOut = tempDir.resolve("big-out");
            UnboxResult res = new UnboxEngine().extractRemote(uri,
                    UnboxOptions.builder(bigOut).threads(4).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());
            assertTrue(res.success());
            assertEquals(bigStored.length, Files.size(bigOut.resolve("large/model.bin")));
            assertTrue(dev.unbox.core.fs.NtfsSparseSupport.isSparseSupported(bigOut));
        } finally {
            bigServer.stop(0);
        }
    }

    private static byte[] buildSampleZip(String name1, String body1, String name2, String body2) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry(name1));
            zos.write(body1.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry(name2));
            zos.write(body2.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static byte[] buildSampleTarGz(String name, String body) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(baos);
             TarArchiveOutputStream tos = new TarArchiveOutputStream(gz)) {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry entry = new TarArchiveEntry(name);
            entry.setSize(data.length);
            tos.putArchiveEntry(entry);
            tos.write(data);
            tos.closeArchiveEntry();
        }
        return baos.toByteArray();
    }

    private static HttpServer startRangeServer(String path, byte[] data, boolean supportRange) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, (HttpExchange ex) -> {
            String method = ex.getRequestMethod();
            String range = ex.getRequestHeaders().getFirst("Range");
            if (supportRange) {
                ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            }
            if ("HEAD".equalsIgnoreCase(method)) {
                ex.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if (supportRange && range != null && range.startsWith("bytes=")) {
                String[] parts = range.substring("bytes=".length()).split("-");
                int start = Integer.parseInt(parts[0]);
                int end = parts.length > 1 && !parts[1].isEmpty() ? Math.min(data.length - 1, Integer.parseInt(parts[1])) : data.length - 1;
                int len = end - start + 1;
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(data, start, len);
                }
                return;
            }
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(data);
            }
        });
        server.start();
        return server;
    }
}

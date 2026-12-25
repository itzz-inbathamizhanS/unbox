package dev.unbox.core;

import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.journal.JournalStore;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.preflight.PreflightAnalyzer;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.model.enums.CompressionMethod;
import net.lingala.zip4j.model.enums.EncryptionMethod;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Safety-net tests for the in-place (destructive) modes.
 */
class UnboxSafetyTest {

    @TempDir
    Path tempDir;

    @Test
    void refusesToResumeAnArchiveThatAlreadyLostData() throws Exception {
        Path zip = tempDir.resolve("half-eaten.zip");
        Files.write(zip, new byte[]{'P', 'K', 5, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        Path out = tempDir.resolve("out");
        Files.createDirectories(out);

        UnboxJournal journal = new UnboxJournal();
        journal.jobId = "test";
        journal.mode = "LOCAL_SHRINK";
        journal.source = zip.toString();
        journal.archiveBytesFreed = 4096;
        JournalStore.saveAtomic(JournalStore.journalPathFor(out, zip.toAbsolutePath().normalize().toString()), journal);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                new UnboxEngine().extractLocalInPlace(zip,
                        UnboxOptions.builder(out).confirmShrinkInPlace(true).build(),
                        ProgressSnapshot.Listener.noop(), new JobControl()));
        assertTrue(ex.getMessage().contains("interrupted"), ex.getMessage());
        assertTrue(ex.getMessage().contains("cannot be resumed"), ex.getMessage());
        assertTrue(Files.exists(zip), "the guard must not touch the archive");
    }

    @Test
    void unknownSizeEstimateIsConservativeAndShrinkWarnsAboutResume() throws Exception {
        Path archive = tempDir.resolve("data.tar.gz");
        Files.write(archive, new byte[1024 * 1024]);
        PreflightReport report = PreflightAnalyzer.analyzeLocal(
                archive, tempDir.resolve("out"), ArchiveFormat.TAR_GZ, Files.size(archive), List.of(), false);

        assertTrue(report.estimatedOutputBytes() >= 4L * Files.size(archive),
                "gzip ratios are often 4x or more; 1.5x would green-light runs that die half way");
        assertTrue(report.warnings().stream().anyMatch(w -> w.contains("cannot be resumed")), report.warnings().toString());

        PreflightReport keep = PreflightAnalyzer.analyzeLocal(
                archive, tempDir.resolve("out"), ArchiveFormat.TAR_GZ, Files.size(archive), List.of(), true);
        assertFalse(keep.warnings().stream().anyMatch(w -> w.contains("cannot be resumed")),
                "no resume warning when the original is kept");
    }

    @Test
    void encryptedLocalZipIsExtractedVerifiedAndConsumed() throws Exception {
        String password = "pa55word!";
        for (EncryptionMethod method : new EncryptionMethod[]{EncryptionMethod.ZIP_STANDARD, EncryptionMethod.AES}) {
            Path zipPath = tempDir.resolve("enc-" + method + ".zip");
            byte[] a = "alpha ".repeat(2000).getBytes(StandardCharsets.UTF_8);
            byte[] b = "beta! ".repeat(3000).getBytes(StandardCharsets.UTF_8);
            try (net.lingala.zip4j.ZipFile zf = new net.lingala.zip4j.ZipFile(zipPath.toFile(), password.toCharArray())) {
                ZipParameters p = new ZipParameters();
                p.setEncryptFiles(true);
                p.setEncryptionMethod(method);
                if (method == EncryptionMethod.AES) {
                    p.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
                }
                p.setCompressionMethod(CompressionMethod.DEFLATE);
                p.setFileNameInZip("a.txt");
                zf.addStream(new ByteArrayInputStream(a), p);
                ZipParameters p2 = new ZipParameters(p);
                p2.setFileNameInZip("dir/b.txt");
                zf.addStream(new ByteArrayInputStream(b), p2);
            }

            Path out = tempDir.resolve("out-" + method);
            UnboxResult res = new UnboxEngine().extractLocalInPlace(zipPath,
                    UnboxOptions.builder(out).password(password).confirmShrinkInPlace(true).build(),
                    ProgressSnapshot.Listener.noop(), new JobControl());

            assertTrue(res.success(), method.toString());
            assertTrue(res.archiveDeleted(), method.toString());
            assertFalse(Files.exists(zipPath), method.toString());
            assertArrayEquals(a, Files.readAllBytes(out.resolve("a.txt")));
            assertArrayEquals(b, Files.readAllBytes(out.resolve("dir/b.txt")));
        }
    }

    @Test
    void tarLinksAreRecreatedNotFakedAsEmptyFiles() throws Exception {
        Path tgz = tempDir.resolve("links.tar.gz");
        try (var gz = new GzipCompressorOutputStream(Files.newOutputStream(tgz));
             var tos = new TarArchiveOutputStream(gz)) {
            byte[] data = "real file".getBytes(StandardCharsets.UTF_8);
            TarArchiveEntry file = new TarArchiveEntry("real.txt");
            file.setSize(data.length);
            tos.putArchiveEntry(file);
            tos.write(data);
            tos.closeArchiveEntry();

            TarArchiveEntry link = new TarArchiveEntry("link.txt", TarConstants.LF_SYMLINK);
            link.setLinkName("real.txt");
            tos.putArchiveEntry(link);
            tos.closeArchiveEntry();
        }

        Path out = tempDir.resolve("links-out");
        UnboxResult res = new UnboxEngine().extractLocalInPlace(tgz,
                UnboxOptions.builder(out).keepArchive(true).confirmShrinkInPlace(true).build(),
                ProgressSnapshot.Listener.noop(), new JobControl());

        assertTrue(res.success());
        assertEquals("real file", Files.readString(out.resolve("real.txt")));
        assertTrue(Files.isSymbolicLink(out.resolve("link.txt")), "a link must not be faked as a regular file");
        assertEquals("real file", Files.readString(out.resolve("link.txt")));
    }
}

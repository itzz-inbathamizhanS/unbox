package dev.unbox.core;

import dev.unbox.core.archive.ManifestVerifier;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.util.UnboxUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ManifestAndUtilsTest {

    private static ArchiveEntryInfo file(String name, long size) {
        return new ArchiveEntryInfo(name, size, size, false, -1L, -1L, false);
    }

    @Test
    void manifestPassesWhenEverythingIsPresent() throws Exception {
        Path out = Files.createTempDirectory("unbox-manifest-ok");
        Files.createDirectories(out.resolve("d"));
        Files.write(out.resolve("a.txt"), new byte[10]);
        Files.write(out.resolve("d/b.bin"), new byte[5]);
        ManifestVerifier.verify(List.of(
                file("a.txt", 10), file("d/b.bin", 5),
                new ArchiveEntryInfo("d/", 0, 0, true, -1L, -1L, false)), out);
    }

    @Test
    void manifestRejectsMissingAndWrongSizedFiles() throws Exception {
        Path out = Files.createTempDirectory("unbox-manifest-bad");
        Files.write(out.resolve("a.txt"), new byte[10]);
        Files.write(out.resolve("short.bin"), new byte[3]);
        IOException ex = assertThrows(IOException.class, () -> ManifestVerifier.verify(List.of(
                file("a.txt", 10), file("short.bin", 99), file("volume2/only-in-part2.bin", 7)), out));
        assertTrue(ex.getMessage().contains("NOT deleted"), ex.getMessage());
        assertTrue(ex.getMessage().contains("short.bin"), ex.getMessage());
        assertTrue(ex.getMessage().contains("volume2/only-in-part2.bin"), ex.getMessage());
        assertFalse(ex.getMessage().contains("a.txt"), "files that are fine must not be reported");
    }

    @Test
    void manifestIgnoresUnknownSizesDuplicatesAndEmptyIndex() throws Exception {
        Path out = Files.createTempDirectory("unbox-manifest-skip");
        Files.write(out.resolve("dup.txt"), new byte[4]);
        ManifestVerifier.verify(List.of(), out);   // formats without an index (tar.*) cannot be checked
        ManifestVerifier.verify(null, out);
        ManifestVerifier.verify(List.of(file("unknown.bin", -1), file("dup.txt", 1), file("dup.txt", 2)), out);
    }

    @Test
    void redactUrlRemovesSecretsButKeepsLocalPaths() {
        assertEquals("https://host.example:8443/pack.zip",
                UnboxUtils.redactUrl("https://user:pw@host.example:8443/pack.zip?X-Amz-Signature=abc&token=t#frag"));
        assertEquals("https://cdn.example/a/b.tar.gz", UnboxUtils.redactUrl("https://cdn.example/a/b.tar.gz?sig=1"));
        assertEquals("D:\\Downloads\\archive.zip", UnboxUtils.redactUrl("D:\\Downloads\\archive.zip"));
        assertNull(UnboxUtils.redactUrl(null));
    }
}

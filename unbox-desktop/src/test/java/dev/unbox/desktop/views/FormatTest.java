package dev.unbox.desktop.views;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FormatTest {
    @Test
    void sizesHaveThreeSignificantDigits() {
        assertEquals("208 GB", Format.size(208L << 30));
        assertEquals("11.4 MB", Format.size(11_950_000L));
        assertEquals("4.02 KB", Format.size(4_120L));
        assertEquals("80 GB", Format.size(80L << 30));
        assertEquals("0 B", Format.size(0));
        assertEquals("999 B", Format.size(999));
        assertEquals("0.977 KB", Format.size(1000));
        assertEquals("1 GB", Format.size((1L << 30) - 1));
        assertEquals("8190 PB", Format.size(Long.MAX_VALUE));
        assertEquals("unknown", Format.size(-1));
    }

    @Test
    void timeLeftIsRounded() {
        assertEquals("less than a minute left", Format.timeLeft(12));
        assertEquals("about 4 min left", Format.timeLeft(240));
        assertEquals("about 35 min left", Format.timeLeft(33 * 60));
        assertEquals("about 1 h left", Format.timeLeft(59 * 60));
        assertEquals("about 1 h 50 min left", Format.timeLeft(108 * 60));
    }

    @Test
    void fileNamesComeFromPathsAndLinks() {
        assertEquals("a b.zip", Format.fileName("https://x.org/d/a%20b.zip?sig=1/2"));
        assertEquals("s.tar.gz", Format.fileName("D:\\Archives\\s.tar.gz"));
        assertEquals("s.7z", Format.fileName("/home/u/s.7z"));
        assertEquals("x.org", Format.fileName("https://x.org/"));
        assertEquals("1 file", Format.count(1, "file"));
    }

    @Test
    void ellipsisKeepsTheExtensionAndWholeCharacters() {
        String cut = Format.middleEllipsis("a-very-long-archive-name-indeed.tar.gz", 20, String::length);
        assertEquals(20, cut.length());
        assertTrue(cut.startsWith("a-very"));
        assertTrue(cut.endsWith(".gz"));
        assertEquals("short.zip", Format.middleEllipsis("short.zip", 20, String::length));
        String box = "\uD83D\uDCE6".repeat(30);
        String emoji = Format.middleEllipsis(box, 11, String::length);
        assertTrue(emoji.codePoints().noneMatch(c -> c >= 0xD800 && c <= 0xDFFF));
        assertEquals("\u2026", Format.middleEllipsis("abcdef", 0, String::length));
    }
}

package dev.unbox.core.preflight;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileSystemReserveTest {
    private static final long MB = 1024L * 1024L;

    @Test
    void onlyBtrfsNeedsAReserve() {
        for (String type : new String[]{"ext4", "xfs", "NTFS", "apfs", "tmpfs"}) {
            assertEquals(0, PreflightAnalyzer.fileSystemReserveBytes(type, 1000L * 1024 * MB, true), type);
        }
    }

    @Test
    void btrfsReserveGrowsWithTheDriveUpToALimit() {
        // Measured on a 2150 MB drive: metadata grew by 2 x 224 MB during one run
        assertTrue(PreflightAnalyzer.fileSystemReserveBytes("btrfs", 2150 * MB, false) >= 448 * MB);
        assertEquals(2048 * MB, PreflightAnalyzer.fileSystemReserveBytes("btrfs", 1000L * 1024 * MB, false));
        assertEquals(2176 * MB, PreflightAnalyzer.fileSystemReserveBytes("btrfs", 1000L * 1024 * MB, true));
    }
}

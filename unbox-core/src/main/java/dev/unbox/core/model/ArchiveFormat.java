package dev.unbox.core.model;

import java.util.Locale;

/**
 * Supported archive and compression formats detected by filename or magic bytes.
 */
public enum ArchiveFormat {
    ZIP("zip", true),
    TAR("tar", false),
    TAR_GZ("tar.gz", false),
    TAR_ZST("tar.zst", false),
    TAR_XZ("tar.xz", false),
    TAR_BZ2("tar.bz2", false),
    SEVEN_Z("7z", true),
    RAR("rar", true),
    SPLIT_ZIP("zip.001", true),
    SPLIT_SEVEN_Z("7z.001", true),
    SPLIT_RAR("part1.rar", true),
    UNKNOWN("unknown", false);

    private final String extensionLabel;
    private final boolean seekableIndex;

    ArchiveFormat(String extensionLabel, boolean seekableIndex) {
        this.extensionLabel = extensionLabel;
        this.seekableIndex = seekableIndex;
    }

    public String extensionLabel() {
        return extensionLabel;
    }

    public boolean isSeekableIndex() {
        return seekableIndex;
    }

    public boolean isTarFamily() {
        return this == TAR || this == TAR_GZ || this == TAR_ZST || this == TAR_XZ || this == TAR_BZ2;
    }

    public boolean isSplit() {
        return this == SPLIT_ZIP || this == SPLIT_SEVEN_Z || this == SPLIT_RAR;
    }

    public static ArchiveFormat detectFromName(String nameOrUrl) {
        if (nameOrUrl == null || nameOrUrl.isBlank()) {
            return UNKNOWN;
        }
        String clean = nameOrUrl.toLowerCase(Locale.ROOT);
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        int hash = clean.indexOf('#');
        if (hash >= 0) {
            clean = clean.substring(0, hash);
        }

        if (clean.endsWith(".zip.001") || clean.endsWith(".z01")) {
            return SPLIT_ZIP;
        }
        if (clean.endsWith(".7z.001")) {
            return SPLIT_SEVEN_Z;
        }
        if (clean.matches(".*\\.part0*1\\.rar$")) {
            return SPLIT_RAR;
        }
        if (clean.endsWith(".tar.gz") || clean.endsWith(".tgz")) {
            return TAR_GZ;
        }
        if (clean.endsWith(".tar.zst") || clean.endsWith(".tzst")) {
            return TAR_ZST;
        }
        if (clean.endsWith(".tar.xz") || clean.endsWith(".txz")) {
            return TAR_XZ;
        }
        if (clean.endsWith(".tar.bz2") || clean.endsWith(".tbz2") || clean.endsWith(".tbz")) {
            return TAR_BZ2;
        }
        if (clean.endsWith(".tar")) {
            return TAR;
        }
        if (clean.endsWith(".zip")) {
            return ZIP;
        }
        if (clean.endsWith(".7z")) {
            return SEVEN_Z;
        }
        if (clean.endsWith(".rar")) {
            return RAR;
        }
        return UNKNOWN;
    }

    public static ArchiveFormat detectFromMagic(byte[] header) {
        if (header == null || header.length < 4) {
            return UNKNOWN;
        }
        // ZIP: PK\x03\x04 or PK\x05\x06
        if (header[0] == 'P' && header[1] == 'K' && (header[2] == 3 || header[2] == 5)) {
            return ZIP;
        }
        // 7z: 37 7A BC AF 27 1C
        if (header.length >= 6
                && (header[0] & 0xFF) == 0x37 && (header[1] & 0xFF) == 0x7A
                && (header[2] & 0xFF) == 0xBC && (header[3] & 0xFF) == 0xAF
                && (header[4] & 0xFF) == 0x27 && (header[5] & 0xFF) == 0x1C) {
            return SEVEN_Z;
        }
        // RAR: Rar!\x1A\x07
        if (header.length >= 6
                && header[0] == 'R' && header[1] == 'a' && header[2] == 'r' && header[3] == '!'
                && (header[4] & 0xFF) == 0x1A && (header[5] & 0xFF) == 0x07) {
            return RAR;
        }
        // GZIP: 1F 8B
        if ((header[0] & 0xFF) == 0x1F && (header[1] & 0xFF) == 0x8B) {
            return TAR_GZ;
        }
        // ZSTD: 28 B5 2F FD
        if ((header[0] & 0xFF) == 0x28 && (header[1] & 0xFF) == 0xB5
                && (header[2] & 0xFF) == 0x2F && (header[3] & 0xFF) == 0xFD) {
            return TAR_ZST;
        }
        // XZ: FD 37 7A 58 5A 00
        if (header.length >= 6
                && (header[0] & 0xFF) == 0xFD && header[1] == '7' && header[2] == 'z'
                && header[3] == 'X' && header[4] == 'Z' && header[5] == 0x00) {
            return TAR_XZ;
        }
        // BZIP2: BZh
        if (header[0] == 'B' && header[1] == 'Z' && header[2] == 'h') {
            return TAR_BZ2;
        }
        return UNKNOWN;
    }
}

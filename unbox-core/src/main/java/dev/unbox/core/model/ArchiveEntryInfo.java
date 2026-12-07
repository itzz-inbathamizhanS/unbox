package dev.unbox.core.model;

/**
 * Metadata for a single entry inside an archive.
 */
public record ArchiveEntryInfo(
        String name,
        long uncompressedSize,
        long compressedSize,
        boolean directory,
        long dataOffset,
        long crc32,
        boolean encrypted
) {
    public long safeUncompressedSize() {
        return Math.max(0L, uncompressedSize);
    }

    public long safeCompressedSize() {
        return Math.max(0L, compressedSize);
    }
}

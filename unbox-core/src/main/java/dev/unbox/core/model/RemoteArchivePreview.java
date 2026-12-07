package dev.unbox.core.model;

import dev.unbox.core.http.HttpProbeResult;

import java.util.List;

/**
 * Preview result for a remote archive URL before downloading its payload.
 */
public record RemoteArchivePreview(
        HttpProbeResult probe,
        ArchiveFormat format,
        List<ArchiveEntryInfo> entries,
        boolean previewComplete,
        String note
) {
    public long totalUncompressedBytes() {
        return entries.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
    }
}

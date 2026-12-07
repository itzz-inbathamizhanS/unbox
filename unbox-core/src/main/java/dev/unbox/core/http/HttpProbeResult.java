package dev.unbox.core.http;

import java.net.URI;

/**
 * Result of probing a remote HTTP resource for size, filename, and Range support.
 */
public record HttpProbeResult(
        URI finalUri,
        long contentLength,
        boolean acceptRanges,
        String fileName
) {
    public boolean supportsRandomAccess() {
        return acceptRanges && contentLength > 0;
    }
}

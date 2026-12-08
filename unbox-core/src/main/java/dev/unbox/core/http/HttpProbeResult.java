package dev.unbox.core.http;

import java.net.URI;
import java.util.Map;

/**
 * Result of probing a remote HTTP resource for size, filename, and Range support.
 *
 * @param requestHeaders headers that are safe to send to {@code finalUri}: the caller's headers with
 *                       credentials removed when a redirect crossed origins, plus an {@code If-Range}
 *                       validator when the server offered a strong ETag / Last-Modified. May be null
 *                       (meaning "use the caller's headers unchanged").
 * @param validator      strong ETag, else Last-Modified, else null. Used to detect that the remote
 *                       file changed between a pause and a resume.
 */
public record HttpProbeResult(
        URI finalUri,
        long contentLength,
        boolean acceptRanges,
        String fileName,
        Map<String, String> requestHeaders,
        String validator
) {
    public HttpProbeResult(URI finalUri, long contentLength, boolean acceptRanges, String fileName) {
        this(finalUri, contentLength, acceptRanges, fileName, null, null);
    }

    public boolean supportsRandomAccess() {
        return acceptRanges && contentLength > 0;
    }

    /** Headers to use for every request after the probe (to {@link #finalUri()}). */
    public Map<String, String> effectiveHeaders(Map<String, String> callerHeaders) {
        return requestHeaders != null ? requestHeaders : (callerHeaders == null ? Map.of() : callerHeaders);
    }
}

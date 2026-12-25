package dev.unbox.core.http;

import dev.unbox.core.util.UnboxVersion;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight HTTP/2 client supporting HEAD + 1-byte Range probing and byte-range fetches.
 */
public class HttpRangeClient {
    private static final Pattern CONTENT_RANGE_TOTAL = Pattern.compile("bytes\\s+\\d+-\\d+/(\\d+|\\*)");
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");
    private static final Pattern DISPOSITION_FILENAME = Pattern.compile("filename\\*?=(?:UTF-8''|\"?)([^\";]+)\"?", Pattern.CASE_INSENSITIVE);

    /** Header names (case-insensitive substrings) that must never be sent to a different origin after a redirect. */
    private static final String[] SENSITIVE_HEADER_MARKERS = {"authorization", "cookie", "token", "secret", "api-key", "apikey", "x-api", "session", "credential"};
    private static final long DEFAULT_STALL_TIMEOUT_MILLIS =
            Long.getLong("unbox.http.stallTimeoutSeconds", 60L) * 1000L;

    private volatile long stallTimeoutMillis = DEFAULT_STALL_TIMEOUT_MILLIS;

    private final HttpClient httpClient;
    /**
     * Client with redirect-following disabled, used only for the probe so that credentials can be dropped
     * hop by hop. Null when the caller supplied its own HttpClient (its redirect policy is then respected).
     */
    private final HttpClient probeClient;

    public HttpRangeClient() {
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        this.probeClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    public HttpRangeClient(HttpClient httpClient) {
        this.httpClient = httpClient;
        this.probeClient = null;
    }

    /** Maximum time a read on an open response body may block without receiving any data. Default 60 s. */
    public HttpRangeClient stallTimeout(Duration timeout) {
        this.stallTimeoutMillis = Math.max(1L, timeout.toMillis());
        return this;
    }

    private record Exchange<T>(HttpResponse<T> response, URI uri, Map<String, String> headers) {
    }

    /**
     * Sends one probe request, following redirects manually (when possible) and dropping sensitive headers
     * as soon as a hop leaves the original origin. The JDK client already drops Authorization and Cookie on
     * such hops but forwards custom headers such as X-Api-Key, which this closes.
     */
    private <T> Exchange<T> exchange(String method, URI start, Map<String, String> headers, String range,
                                     HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        Map<String, String> current = headers == null ? Map.of() : headers;
        URI uri = start;
        for (int hop = 0; hop < 10; hop++) {
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20));
            if ("HEAD".equals(method)) {
                rb.method("HEAD", HttpRequest.BodyPublishers.noBody());
            } else {
                rb.GET();
            }
            if (range != null) {
                rb.header("Range", range);
            }
            applyHeaders(rb, current);

            if (probeClient == null) {
                HttpResponse<T> resp = httpClient.send(rb.build(), handler);
                return new Exchange<>(resp, resp.uri(), headersForFinalUri(start, resp.uri(), headers, null));
            }

            HttpResponse<T> resp = probeClient.send(rb.build(), handler);
            int code = resp.statusCode();
            Optional<String> location = resp.headers().firstValue("Location");
            if (code >= 300 && code < 400 && code != 304 && location.isPresent()) {
                if (resp.body() instanceof InputStream body) {
                    try {
                        body.close();
                    } catch (IOException ignored) {
                        // redirect body is irrelevant
                    }
                }
                URI next = uri.resolve(location.get());
                if (!sameOrigin(uri, next)) {
                    current = headersForFinalUri(uri, next, current, null);
                }
                uri = next;
                continue;
            }
            return new Exchange<>(resp, uri, current);
        }
        throw new IOException("Too many redirects while probing " + start);
    }

    public HttpProbeResult probe(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        Exchange<Void> head = exchange("HEAD", uri, headers, null, HttpResponse.BodyHandlers.discarding());
        HttpResponse<Void> headResp = head.response();
        URI finalUri = head.uri();
        Map<String, String> finalHeaders = head.headers();
        String validator = extractValidator(headResp.headers());
        long contentLength = parseContentLength(headResp.headers());
        boolean acceptRanges = isAcceptRangesBytes(headResp.headers());
        String fileName = extractFileName(headResp.headers(), finalUri);

        // Fallback: probe with a 1-byte GET Range request when HEAD omits range support or size
        if (!acceptRanges || contentLength <= 0 || headResp.statusCode() >= 400) {
            Exchange<InputStream> ranged = exchange("GET", uri, headers, "bytes=0-0", HttpResponse.BodyHandlers.ofInputStream());
            HttpResponse<InputStream> rangeResp = ranged.response();
            try (InputStream ignored = rangeResp.body()) {
                finalUri = ranged.uri();
                finalHeaders = ranged.headers();
                if (validator == null) {
                    validator = extractValidator(rangeResp.headers());
                }
                if (fileName == null || fileName.isBlank()) {
                    fileName = extractFileName(rangeResp.headers(), finalUri);
                }
                if (rangeResp.statusCode() == 206) {
                    acceptRanges = true;
                    long total = parseTotalFromContentRange(rangeResp.headers());
                    if (total > 0) {
                        contentLength = total;
                    }
                } else if (rangeResp.statusCode() >= 200 && rangeResp.statusCode() < 300) {
                    long len = parseContentLength(rangeResp.headers());
                    if (len > 0) {
                        contentLength = len;
                    }
                } else if (headResp.statusCode() >= 400) {
                    throw new IOException("HTTP probe failed with status " + rangeResp.statusCode() + " for " + uri);
                }
            }
        }

        // Headers already stripped hop-by-hop; add the If-Range validator for every later request.
        Map<String, String> effective = headersForFinalUri(finalUri, finalUri, finalHeaders, validator);
        return new HttpProbeResult(finalUri, contentLength, acceptRanges, fileName, effective, validator);
    }

    /**
     * Builds the header set used for all requests to the post-redirect URI: credentials are dropped when the
     * redirect crossed origins (otherwise a bearer token leaks to a CDN / breaks presigned URLs), and an
     * If-Range validator is added so a changed remote file is detected instead of silently mixed in.
     */
    static Map<String, String> headersForFinalUri(URI original, URI finalUri, Map<String, String> headers, String validator) {
        Map<String, String> out = new LinkedHashMap<>();
        boolean sameOrigin = sameOrigin(original, finalUri);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                if (!sameOrigin && isSensitiveHeader(e.getKey())) {
                    continue;
                }
                out.put(e.getKey(), e.getValue());
            }
        }
        if (validator != null) {
            out.put("If-Range", validator);
        }
        return Map.copyOf(out);
    }

    static boolean sameOrigin(URI a, URI b) {
        if (a == null || b == null) {
            return true;
        }
        return String.valueOf(a.getScheme()).equalsIgnoreCase(String.valueOf(b.getScheme()))
                && String.valueOf(a.getHost()).equalsIgnoreCase(String.valueOf(b.getHost()))
                && effectivePort(a) == effectivePort(b);
    }

    private static int effectivePort(URI u) {
        if (u.getPort() != -1) {
            return u.getPort();
        }
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    static boolean isSensitiveHeader(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String marker : SENSITIVE_HEADER_MARKERS) {
            if (n.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** Strong ETag if present (weak ETags are not valid in If-Range), otherwise Last-Modified. */
    static String extractValidator(HttpHeaders headers) {
        Optional<String> etag = headers.firstValue("ETag");
        if (etag.isPresent() && !etag.get().startsWith("W/")) {
            return etag.get();
        }
        return headers.firstValue("Last-Modified").orElse(null);
    }

    public byte[] readRange(URI uri, Map<String, String> headers, long start, int length) throws IOException, InterruptedException {
        if (length <= 0) {
            return new byte[0];
        }
        return withRetry(() -> readRangeOnce(uri, headers, start, length));
    }

    private byte[] readRangeOnce(URI uri, Map<String, String> headers, long start, int length) throws IOException, InterruptedException {
        long end = start + length - 1;
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Range", "bytes=" + start + "-" + end)
                .GET();
        applyHeaders(req, headers);

        HttpResponse<InputStream> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = new StallGuardInputStream(resp.body(), stallTimeoutMillis)) {
            if (resp.statusCode() == 200 && (start > 0 || hasIfRange(headers))) {
                throw new NonRetryableHttpException("Server ignored HTTP Range request or the remote file changed since it was probed (returned 200 OK for bytes " + start + "-" + end + ")");
            }
            if (resp.statusCode() == 401 || resp.statusCode() == 403 || resp.statusCode() == 404 || resp.statusCode() == 416) {
                throw new NonRetryableHttpException("HTTP range read failed (" + resp.statusCode() + ") for bytes " + start + "-" + end);
            }
            if (resp.statusCode() != 206 && resp.statusCode() != 200) {
                throw new IOException("Transient HTTP range status (" + resp.statusCode() + ") for bytes " + start + "-" + end);
            }
            byte[] buf = new byte[length];
            int offset = 0;
            while (offset < length) {
                int n = in.read(buf, offset, length - offset);
                if (n == -1) {
                    break;
                }
                offset += n;
            }
            if (offset == length) {
                return buf;
            }
            byte[] trimmed = new byte[offset];
            System.arraycopy(buf, 0, trimmed, 0, offset);
            return trimmed;
        }
    }

    public InputStream openStream(URI uri, Map<String, String> headers, long startOffset) throws IOException, InterruptedException {
        return openStreamRange(uri, headers, startOffset, -1L);
    }

    /**
     * Opens a continuous HTTP stream over [startOffset, endOffsetInclusive] (or to EOF when length <= 0),
     * retrying transient network/5xx/429 failures with exponential backoff.
     */
    public InputStream openStreamRange(URI uri, Map<String, String> headers, long startOffset, long length) throws IOException, InterruptedException {
        return withRetry(() -> openStreamRangeOnce(uri, headers, startOffset, length));
    }

    private InputStream openStreamRangeOnce(URI uri, Map<String, String> headers, long startOffset, long length) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(60))
                .GET();
        if (startOffset > 0 && length > 0) {
            long end = startOffset + length - 1;
            req.header("Range", "bytes=" + startOffset + "-" + end);
        } else if (startOffset == 0 && length > 0) {
            req.header("Range", "bytes=0-" + (length - 1));
        } else if (startOffset > 0) {
            req.header("Range", "bytes=" + startOffset + "-");
        }
        applyHeaders(req, headers);

        boolean rangeRequested = startOffset > 0 || length > 0;
        HttpResponse<InputStream> resp = send(req.build(), uri);
        int code = resp.statusCode();
        if (code == 200 && rangeRequested && (startOffset > 0 || hasIfRange(headers))) {
            resp.body().close();
            throw new NonRetryableHttpException("Server ignored HTTP Range request or the remote file changed since it was probed (returned 200 OK)");
        }
        InputStream body = new StallGuardInputStream(resp.body(), stallTimeoutMillis);

        // Resuming after a drop needs both Range support and a validator that proves the file is still the same
        String validator = headers != null && headers.get("If-Range") != null
                ? headers.get("If-Range")
                : extractValidator(resp.headers());
        if (validator == null || !(code == 206 || isAcceptRangesBytes(resp.headers()))) {
            return body;
        }
        long expected = resp.headers().firstValueAsLong("Content-Length").orElse(length > 0 ? length : -1L);
        long total = code == 206 ? parseTotalFromContentRange(resp.headers()) : expected;
        return new ResumingInputStream(body, expected, received ->
                reopen(uri, headers, validator, startOffset + received,
                        expected < 0 ? -1L : startOffset + expected - 1, total));
    }

    private HttpResponse<InputStream> send(HttpRequest request, URI uri) throws IOException, InterruptedException {
        HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        int code = resp.statusCode();
        if (code == 401 || code == 403 || code == 404 || code == 416) {
            resp.body().close();
            throw new NonRetryableHttpException("HTTP stream request failed with status " + code + " for " + uri);
        }
        if (code < 200 || code >= 300) {
            resp.body().close();
            throw new IOException("Transient HTTP stream status " + code + " for " + uri);
        }
        return resp;
    }

    private InputStream reopen(URI uri, Map<String, String> headers, String validator, long from, long endInclusive, long total)
            throws IOException, InterruptedException {
        Map<String, String> conditional = new LinkedHashMap<>(headers == null ? Map.of() : headers);
        conditional.put("If-Range", validator);
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(60))
                .header("Range", "bytes=" + from + "-" + (endInclusive < 0 ? "" : endInclusive))
                .GET();
        applyHeaders(req, conditional);

        HttpResponse<InputStream> resp = send(req.build(), uri);
        String problem = resumeProblem(resp, validator, from, total);
        if (problem != null) {
            resp.body().close();
            throw new NonRetryableHttpException("Cannot resume the download at byte " + from + ": " + problem);
        }
        return new StallGuardInputStream(resp.body(), stallTimeoutMillis);
    }

    private static String resumeProblem(HttpResponse<?> resp, String validator, long from, long total) {
        if (resp.statusCode() != 206) {
            return "the server ignored the Range request or the file changed (status " + resp.statusCode() + ")";
        }
        Matcher range = CONTENT_RANGE.matcher(resp.headers().firstValue("Content-Range").orElse(""));
        if (!range.find() || Long.parseLong(range.group(1)) != from) {
            return "unexpected Content-Range";
        }
        if (total > 0 && !"*".equals(range.group(3)) && Long.parseLong(range.group(3)) != total) {
            return "the file size changed";
        }
        // Some servers answer 206 without honouring If-Range
        boolean isEtag = validator.startsWith("\"");
        Optional<String> now = resp.headers().firstValue(isEtag ? "ETag" : "Last-Modified");
        return now.isPresent() && !now.get().equals(validator) ? "the file changed" : null;
    }

    @FunctionalInterface
    private interface RetryableOp<T> {
        T execute() throws IOException, InterruptedException;
    }

    private static <T> T withRetry(RetryableOp<T> op) throws IOException, InterruptedException {
        int maxAttempts = 4;
        long backoffMs = 500L;
        for (int attempt = 1; ; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Aborted");
            }
            try {
                return op.execute();
            } catch (NonRetryableHttpException nre) {
                throw nre;
            } catch (IOException ex) {
                if (attempt >= maxAttempts || Thread.currentThread().isInterrupted()) {
                    throw ex;
                }
                Thread.sleep(backoffMs);
                backoffMs *= 2;
            }
        }
    }

    static final class NonRetryableHttpException extends IOException {
        NonRetryableHttpException(String message) {
            super(message);
        }
    }

    private static void applyHeaders(HttpRequest.Builder builder, Map<String, String> headers) {
        builder.header("User-Agent", "Unbox/" + UnboxVersion.VERSION);
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static boolean hasIfRange(Map<String, String> headers) {
        if (headers == null) {
            return false;
        }
        for (String k : headers.keySet()) {
            if (k != null && k.equalsIgnoreCase("If-Range")) {
                return true;
            }
        }
        return false;
    }

    private static long parseContentLength(HttpHeaders headers) {
        return headers.firstValueAsLong("Content-Length").orElse(-1L);
    }

    private static boolean isAcceptRangesBytes(HttpHeaders headers) {
        Optional<String> val = headers.firstValue("Accept-Ranges");
        return val.map(v -> v.toLowerCase().contains("bytes")).orElse(false);
    }

    private static long parseTotalFromContentRange(HttpHeaders headers) {
        Optional<String> cr = headers.firstValue("Content-Range");
        if (cr.isEmpty()) {
            return -1L;
        }
        Matcher m = CONTENT_RANGE_TOTAL.matcher(cr.get());
        if (m.find() && !"*".equals(m.group(1))) {
            return Long.parseLong(m.group(1));
        }
        return -1L;
    }

    private static String extractFileName(HttpHeaders headers, URI uri) {
        Optional<String> cd = headers.firstValue("Content-Disposition");
        if (cd.isPresent()) {
            Matcher m = DISPOSITION_FILENAME.matcher(cd.get());
            if (m.find()) {
                return m.group(1).trim();
            }
        }
        String path = uri.getPath();
        if (path != null && !path.isBlank()) {
            int slash = path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path;
            if (!name.isBlank()) {
                return name;
            }
        }
        return "archive.bin";
    }
}

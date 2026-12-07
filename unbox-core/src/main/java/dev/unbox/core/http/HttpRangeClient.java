package dev.unbox.core.http;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight HTTP/2 client supporting HEAD + 1-byte Range probing and byte-range fetches.
 */
public class HttpRangeClient {
    private static final Pattern CONTENT_RANGE_TOTAL = Pattern.compile("bytes\\s+\\d+-\\d+/(\\d+|\\*)");
    private static final Pattern DISPOSITION_FILENAME = Pattern.compile("filename\\*?=(?:UTF-8''|\"?)([^\";]+)\"?", Pattern.CASE_INSENSITIVE);

    private final HttpClient httpClient;

    public HttpRangeClient() {
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    public HttpRangeClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public HttpProbeResult probe(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder headReq = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(20))
                .method("HEAD", HttpRequest.BodyPublishers.noBody());
        applyHeaders(headReq, headers);

        HttpResponse<Void> headResp = httpClient.send(headReq.build(), HttpResponse.BodyHandlers.discarding());
        URI finalUri = headResp.uri();
        long contentLength = parseContentLength(headResp.headers());
        boolean acceptRanges = isAcceptRangesBytes(headResp.headers());
        String fileName = extractFileName(headResp.headers(), finalUri);

        // Fallback: probe with a 1-byte GET Range request when HEAD omits range support or size
        if (!acceptRanges || contentLength <= 0 || headResp.statusCode() >= 400) {
            HttpRequest.Builder rangeReq = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Range", "bytes=0-0")
                    .GET();
            applyHeaders(rangeReq, headers);

            HttpResponse<InputStream> rangeResp = httpClient.send(rangeReq.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream ignored = rangeResp.body()) {
                finalUri = rangeResp.uri();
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

        return new HttpProbeResult(finalUri, contentLength, acceptRanges, fileName);
    }

    public byte[] readRange(URI uri, Map<String, String> headers, long start, int length) throws IOException, InterruptedException {
        if (length <= 0) {
            return new byte[0];
        }
        long end = start + length - 1;
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Range", "bytes=" + start + "-" + end)
                .GET();
        applyHeaders(req, headers);

        HttpResponse<InputStream> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (resp.statusCode() == 200 && start > 0) {
                throw new IOException("Server ignored HTTP Range request (returned 200 OK for bytes " + start + "-" + end + ")");
            }
            if (resp.statusCode() != 206 && resp.statusCode() != 200) {
                throw new IOException("HTTP range read failed (" + resp.statusCode() + ") for bytes " + start + "-" + end);
            }
            // Strictly cap read to requested length so a 200 OK can never buffer gigabytes into RAM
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
     * Opens a continuous HTTP stream over [startOffset, endOffsetInclusive] (or to EOF when length <= 0).
     */
    public InputStream openStreamRange(URI uri, Map<String, String> headers, long startOffset, long length) throws IOException, InterruptedException {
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

        HttpResponse<InputStream> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            resp.body().close();
            throw new IOException("HTTP stream request failed with status " + resp.statusCode() + " for " + uri);
        }
        if (startOffset > 0 && resp.statusCode() == 200) {
            resp.body().close();
            throw new IOException("Server ignored HTTP Range request (returned 200 OK)");
        }
        return resp.body();
    }

    private static void applyHeaders(HttpRequest.Builder builder, Map<String, String> headers) {
        builder.header("User-Agent", "Unbox/0.1");
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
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

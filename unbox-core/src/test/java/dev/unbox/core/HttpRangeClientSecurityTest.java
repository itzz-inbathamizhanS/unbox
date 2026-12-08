package dev.unbox.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.unbox.core.http.HttpProbeResult;
import dev.unbox.core.http.HttpRangeClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers redirect credential handling, If-Range change detection and the mid-stream stall watchdog.
 */
class HttpRangeClientSecurityTest {

    private static final byte[] DATA = new byte[4096];

    static {
        for (int i = 0; i < DATA.length; i++) {
            DATA[i] = (byte) i;
        }
    }

    /** Serves DATA with Range support and a strong ETag; records the sensitive headers it receives. */
    private static HttpServer dataServer(String etag, List<String> seen) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", (HttpExchange ex) -> {
            seen.add(ex.getRequestMethod()
                    + " auth=" + ex.getRequestHeaders().getFirst("Authorization")
                    + " cookie=" + ex.getRequestHeaders().getFirst("Cookie")
                    + " apikey=" + ex.getRequestHeaders().getFirst("X-Api-Key")
                    + " ua=" + ex.getRequestHeaders().getFirst("X-Trace"));
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            ex.getResponseHeaders().set("ETag", etag);
            if ("HEAD".equals(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Content-Length", String.valueOf(DATA.length));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            String range = ex.getRequestHeaders().getFirst("Range");
            String ifRange = ex.getRequestHeaders().getFirst("If-Range");
            boolean validatorOk = ifRange == null || ifRange.equals(etag);
            if (range != null && validatorOk) {
                String[] p = range.substring("bytes=".length()).split("-");
                int start = Integer.parseInt(p[0]);
                int end = p.length > 1 && !p[1].isEmpty() ? Math.min(DATA.length - 1, Integer.parseInt(p[1])) : DATA.length - 1;
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + DATA.length);
                ex.sendResponseHeaders(206, end - start + 1);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(DATA, start, end - start + 1);
                }
                return;
            }
            // No Range, or If-Range validator mismatch: full 200 response per RFC 9110
            ex.sendResponseHeaders(200, DATA.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(DATA);
            }
        });
        server.start();
        return server;
    }

    private static HttpServer redirector(String location) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getResponseHeaders().set("Location", location);
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.start();
        return server;
    }

    private static String base(HttpServer s) {
        return "http://127.0.0.1:" + s.getAddress().getPort();
    }

    @Test
    void crossOriginRedirectDropsCredentialsEverywhere() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer target = dataServer("\"v1\"", seen);
        HttpServer origin = redirector(base(target) + "/file.zip");
        try {
            HttpProbeResult probe = new HttpRangeClient().probe(
                    URI.create(base(origin) + "/download"),
                    Map.of("Authorization", "Bearer SECRET", "Cookie", "sid=abc", "X-Api-Key", "k123", "X-Trace", "t1"));

            assertEquals(List.of("HEAD auth=null cookie=null apikey=null ua=t1"), seen,
                    "other origin must not see credentials, but harmless headers survive");
            Map<String, String> eff = probe.effectiveHeaders(Map.of());
            assertFalse(eff.containsKey("Authorization"));
            assertFalse(eff.containsKey("Cookie"));
            assertFalse(eff.containsKey("X-Api-Key"));
            assertEquals("t1", eff.get("X-Trace"));
            assertEquals("\"v1\"", eff.get("If-Range"));
            assertEquals("\"v1\"", probe.validator());
            assertEquals(base(target) + "/file.zip", probe.finalUri().toString());
        } finally {
            origin.stop(0);
            target.stop(0);
        }
    }

    @Test
    void sameOriginRedirectKeepsCredentials() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer target = dataServer("\"v1\"", seen);
        // Redirect from /a to /b on the same server: install via a second context
        target.createContext("/a", ex -> {
            ex.getResponseHeaders().set("Location", base(target) + "/b");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        try {
            HttpProbeResult probe = new HttpRangeClient().probe(
                    URI.create(base(target) + "/a"), Map.of("Authorization", "Bearer SECRET"));
            assertEquals("Bearer SECRET", probe.effectiveHeaders(Map.of()).get("Authorization"));
            assertEquals(List.of("HEAD auth=Bearer SECRET cookie=null apikey=null ua=null"), seen);
        } finally {
            target.stop(0);
        }
    }

    @Test
    void changedRemoteFileIsDetectedViaIfRange() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        HttpServer server = dataServer("\"v2\"", seen);
        try {
            URI uri = URI.create(base(server) + "/file.zip");
            HttpRangeClient client = new HttpRangeClient();

            // Validator from a previous (stale) probe no longer matches the server's current ETag
            IOException stale = assertThrows(IOException.class,
                    () -> client.readRange(uri, Map.of("If-Range", "\"v1\""), 100, 50));
            assertTrue(stale.getMessage().contains("changed"), stale.getMessage());
            assertThrows(IOException.class,
                    () -> client.openStreamRange(uri, Map.of("If-Range", "\"v1\""), 0, 50));

            // Current validator works
            byte[] ok = client.readRange(uri, Map.of("If-Range", "\"v2\""), 100, 50);
            assertEquals(50, ok.length);
            assertEquals(DATA[100], ok[0]);
            try (InputStream in = client.openStreamRange(uri, Map.of("If-Range", "\"v2\""), 0, 50)) {
                assertEquals(50, in.readAllBytes().length);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledBodyFailsInsteadOfHangingForever() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            ex.sendResponseHeaders(200, 100_000);
            OutputStream os = ex.getResponseBody();
            os.write(new byte[100]);
            os.flush();
            try {
                Thread.sleep(15_000); // never sends the rest
            } catch (InterruptedException ignored) {
            }
            ex.close();
        });
        server.start();
        try {
            HttpRangeClient client = new HttpRangeClient().stallTimeout(Duration.ofSeconds(1));
            long t0 = System.nanoTime();
            IOException ex = assertThrows(IOException.class, () -> {
                try (InputStream in = client.openStream(URI.create(base(server) + "/x"), Map.of(), 0)) {
                    in.readAllBytes();
                }
            });
            long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
            assertTrue(seconds < 10, "must give up well before the server does, took " + seconds + "s");
            assertTrue(ex.getMessage().contains("stalled") || (ex.getCause() != null && ex.getCause().getMessage().contains("stalled")),
                    String.valueOf(ex));
        } finally {
            server.stop(0);
        }
    }
}

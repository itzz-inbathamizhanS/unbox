package dev.unbox.core;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.unbox.core.archive.UnboxEngine;
import dev.unbox.core.fs.NtfsSparseSupport;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.model.UnboxResult;
import dev.unbox.core.util.UnboxUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Expanded comparative & thread-scaling evaluation for the Wiley SPE manuscript.
 * Benchmarks:
 *  A. Baseline (Download to disk -> Extract) vs. Unbox Streaming vs. Unbox Local Shrink on 256 MB STORED & DEFLATED archives.
 *  B. Multi-connection scaling (threads = 1, 2, 4, 8) under simulated 25 Mbps/stream throttling.
 */
public final class UnboxSpeEvaluation {

    public static void main(String[] args) throws Exception {
        Path docsBench = Path.of("docs", "benchmarks");
        Files.createDirectories(docsBench);
        Path work = Files.createTempDirectory("unbox-spe-eval-");
        StringBuilder csv = new StringBuilder();
        csv.append("experiment,mode,archive_mb,output_mb,peak_disk_mb,amplification,network_mb,time_ms,throughput_mbps\n");

        try {
            byte[] storedZip = buildZip(8, 32 * 1024 * 1024, ZipEntry.STORED, 77);   // 256 MB STORED
            byte[] deflatedZip = buildCompressibleZip(8, 32 * 1024 * 1024, 88);       // 256 MB raw -> compressed DEFLATED

            long storedOutBytes = 8L * 32 * 1024 * 1024;
            double storedArchMb = storedZip.length / (1024.0 * 1024.0);
            double storedOutMb = storedOutBytes / (1024.0 * 1024.0);
            double deflArchMb = deflatedZip.length / (1024.0 * 1024.0);

            AtomicLong netBytes = new AtomicLong();
            HttpServer server = startEvalServer(storedZip, deflatedZip, netBytes, 0L);
            try {
                int port = server.getAddress().getPort();
                URI storedUri = URI.create("http://127.0.0.1:" + port + "/stored.zip");
                URI deflUri = URI.create("http://127.0.0.1:" + port + "/deflated.zip");

                // 1. Traditional Baseline on 256 MB STORED (Download ZIP -> Extract)
                Path baseZip = work.resolve("baseline.zip");
                Path baseOut = work.resolve("baseline-out");
                long t0 = System.nanoTime();
                long baseNet = traditionalDownloadAndExtract(storedUri, baseZip, baseOut);
                long baseMs = (System.nanoTime() - t0) / 1_000_000L;
                long basePeak = Files.size(baseZip) + dirSize(baseOut);
                appendCsv(csv, "256MB_STORED", "Traditional (Download+Unzip)", storedArchMb, storedOutMb,
                        basePeak / (1024.0 * 1024.0), baseNet / (1024.0 * 1024.0), baseMs);

                // 2. Unbox Remote Stream on 256 MB STORED
                netBytes.set(0);
                Path unboxRemoteOut = work.resolve("unbox-remote-stored");
                t0 = System.nanoTime();
                UnboxResult rRemote = new UnboxEngine().extractRemote(storedUri,
                        UnboxOptions.builder(unboxRemoteOut).threads(4).build(),
                        ProgressSnapshot.Listener.noop(), new JobControl());
                long rMs = (System.nanoTime() - t0) / 1_000_000L;
                long rPeak = dirSize(unboxRemoteOut);
                appendCsv(csv, "256MB_STORED", "Unbox Remote Stream", storedArchMb, storedOutMb,
                        rPeak / (1024.0 * 1024.0), netBytes.get() / (1024.0 * 1024.0), rMs);

                // 3. Unbox Local Reverse Truncate on 256 MB STORED
                Path localZip = work.resolve("local_stored.zip");
                Files.write(localZip, storedZip);
                Path localOut = work.resolve("unbox-local-stored");
                AtomicLong peakLocal = new AtomicLong(Files.size(localZip));
                Thread sampler = startSampler(localZip, localOut, peakLocal);
                t0 = System.nanoTime();
                new UnboxEngine().extractLocalInPlace(localZip,
                        UnboxOptions.builder(localOut).confirmShrinkInPlace(true).build(),
                        ProgressSnapshot.Listener.noop(), new JobControl());
                long lMs = (System.nanoTime() - t0) / 1_000_000L;
                sampler.interrupt();
                sampler.join();
                appendCsv(csv, "256MB_STORED", "Unbox Local In-Place", storedArchMb, storedOutMb,
                        peakLocal.get() / (1024.0 * 1024.0), 0.0, lMs);

                // 4. Unbox Remote Stream on 256 MB DEFLATED (compressed payload)
                netBytes.set(0);
                Path deflOut = work.resolve("unbox-remote-deflated");
                t0 = System.nanoTime();
                new UnboxEngine().extractRemote(deflUri,
                        UnboxOptions.builder(deflOut).threads(4).build(),
                        ProgressSnapshot.Listener.noop(), new JobControl());
                long dMs = (System.nanoTime() - t0) / 1_000_000L;
                long dPeak = dirSize(deflOut);
                appendCsv(csv, "256MB_DEFLATED", "Unbox Remote Stream (DEFLATED)", deflArchMb, storedOutMb,
                        dPeak / (1024.0 * 1024.0), netBytes.get() / (1024.0 * 1024.0), dMs);
            } finally {
                server.stop(0);
            }

            // 5. Thread scaling (1, 2, 4, 8 connections) under per-connection 25 Mbps throttle (~3.125 MB/s) on 128 MB ZIP
            byte[] scaleZip = buildZip(8, 16 * 1024 * 1024, ZipEntry.STORED, 99);
            long scaleBytes = 8L * 16 * 1024 * 1024;
            double scaleMb = scaleBytes / (1024.0 * 1024.0);
            AtomicLong scaleNet = new AtomicLong();
            HttpServer throttledServer = startEvalServer(scaleZip, null, scaleNet, 3_125_000L);
            try {
                URI scaleUri = URI.create("http://127.0.0.1:" + throttledServer.getAddress().getPort() + "/stored.zip");
                for (int t : new int[]{1, 2, 4, 8}) {
                    scaleNet.set(0);
                    Path out = work.resolve("scale-t" + t);
                    long t0 = System.nanoTime();
                    new UnboxEngine().extractRemote(scaleUri,
                            UnboxOptions.builder(out).threads(t).build(),
                            ProgressSnapshot.Listener.noop(), new JobControl());
                    long ms = (System.nanoTime() - t0) / 1_000_000L;
                    appendCsv(csv, "THREAD_SCALING_128MB", "threads=" + t, scaleMb, scaleMb,
                            dirSize(out) / (1024.0 * 1024.0), scaleNet.get() / (1024.0 * 1024.0), ms);
                }
            } finally {
                throttledServer.stop(0);
            }

            Path outCsv = docsBench.resolve("spe_evaluation.csv");
            Files.writeString(outCsv, csv.toString(), StandardCharsets.UTF_8);
            System.out.println(csv);
        } finally {
            deleteRecursive(work);
        }
    }

    private static long traditionalDownloadAndExtract(URI uri, Path destZip, Path destOut) throws Exception {
        HttpClient hc = HttpClient.newHttpClient();
        HttpResponse<InputStream> resp = hc.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        long downloaded = 0;
        try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(destZip)) {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                downloaded += n;
            }
        }
        Files.createDirectories(destOut);
        try (ZipInputStream zin = new ZipInputStream(Files.newInputStream(destZip))) {
            ZipEntry e;
            byte[] buf = new byte[256 * 1024];
            while ((e = zin.getNextEntry()) != null) {
                Path t = destOut.resolve(e.getName()).normalize();
                if (e.isDirectory()) {
                    Files.createDirectories(t);
                } else {
                    if (t.getParent() != null) Files.createDirectories(t.getParent());
                    try (OutputStream out = Files.newOutputStream(t)) {
                        int n;
                        while ((n = zin.read(buf)) != -1) {
                            out.write(buf, 0, n);
                        }
                    }
                }
            }
        }
        return downloaded;
    }

    private static void appendCsv(StringBuilder csv, String exp, String mode, double archMb, double outMb, double peakMb, double netMb, long ms) {
        double amp = peakMb / Math.max(0.01, outMb);
        double mbps = netMb > 0 ? (netMb * 1024.0 * 1024.0 * 8.0) / (Math.max(1, ms) / 1000.0) / 1_000_000.0 : 0.0;
        csv.append(String.format(Locale.US, "%s,%s,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%.1f\n",
                exp, mode, archMb, outMb, peakMb, amp, netMb, ms, mbps));
    }

    private static byte[] buildZip(int count, int size, int method, int seed) throws IOException {
        byte[] chunk = new byte[size];
        new Random(seed).nextBytes(chunk);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(count * size + 4096);
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < count; i++) {
                chunk[0] = (byte) i;
                ZipEntry ze = new ZipEntry("shard_" + i + ".bin");
                ze.setMethod(method);
                CRC32 crc = new CRC32();
                crc.update(chunk);
                ze.setSize(size);
                ze.setCompressedSize(size);
                ze.setCrc(crc.getValue());
                zos.putNextEntry(ze);
                zos.write(chunk);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] buildCompressibleZip(int count, int size, int seed) throws IOException {
        byte[] pattern = ("{\"dataset\":\"open-telemetry\",\"id\":123456,\"payload\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] chunk = new byte[size];
        for (int off = 0; off < size; off += pattern.length) {
            System.arraycopy(pattern, 0, chunk, off, Math.min(pattern.length, size - off));
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16 * 1024 * 1024);
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (int i = 0; i < count; i++) {
                chunk[0] = (byte) ('0' + i);
                ZipEntry ze = new ZipEntry("json_shard_" + i + ".jsonl");
                ze.setMethod(ZipEntry.DEFLATED);
                zos.putNextEntry(ze);
                zos.write(chunk);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static HttpServer startEvalServer(byte[] stored, byte[] deflated, AtomicLong netBytes, long throttlePerStreamBps) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        if (stored != null) {
            registerContext(server, "/stored.zip", stored, netBytes, throttlePerStreamBps);
        }
        if (deflated != null) {
            registerContext(server, "/deflated.zip", deflated, netBytes, throttlePerStreamBps);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        return server;
    }

    private static void registerContext(HttpServer server, String path, byte[] data, AtomicLong netBytes, long throttleBps) {
        server.createContext(path, (HttpExchange ex) -> {
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            String range = ex.getRequestHeaders().getFirst("Range");
            int start = 0, end = data.length - 1, status = 200;
            if (range != null && range.startsWith("bytes=")) {
                String[] p = range.substring(6).split("-");
                start = Integer.parseInt(p[0]);
                if (p.length > 1 && !p[1].isEmpty()) end = Math.min(data.length - 1, Integer.parseInt(p[1]));
                status = 206;
                ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            }
            int len = end - start + 1;
            ex.sendResponseHeaders(status, len);
            try (OutputStream os = ex.getResponseBody()) {
                int pos = start;
                long streamNs = System.nanoTime();
                long sent = 0;
                while (pos <= end) {
                    int n = Math.min(128 * 1024, end - pos + 1);
                    os.write(data, pos, n);
                    pos += n;
                    sent += n;
                    netBytes.addAndGet(n);
                    if (throttleBps > 0) {
                        long expNs = (sent * 1_000_000_000L) / throttleBps;
                        long actNs = System.nanoTime() - streamNs;
                        if (expNs > actNs + 2_000_000L) {
                            try { Thread.sleep((expNs - actNs) / 1_000_000L); } catch (InterruptedException ie) { break; }
                        }
                    }
                }
            }
        });
    }

    private static Thread startSampler(Path zipFile, Path outDir, AtomicLong peak) {
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    long cur = (Files.exists(zipFile) ? Files.size(zipFile) : 0L) + dirSize(outDir);
                    peak.accumulateAndGet(cur, Math::max);
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    break;
                } catch (IOException ignored) {
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static long dirSize(Path dir) throws IOException {
        if (!Files.exists(dir)) return 0L;
        try (var s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0L; }
            }).sum();
        }
    }

    private static void deleteRecursive(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var s = Files.walk(root)) {
            for (Path p : s.sorted((a, b) -> b.compareTo(a)).toList()) Files.deleteIfExists(p);
        }
    }
}

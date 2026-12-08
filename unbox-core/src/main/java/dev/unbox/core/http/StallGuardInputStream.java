package dev.unbox.core.http;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * java.net.http only applies its request timeout until the response headers arrive, so a connection
 * that stalls mid-body would block forever. This wrapper arms a watchdog around every blocking read
 * and closes the underlying stream if no data arrives within the timeout, turning a hang into an
 * IOException the caller can report or retry.
 */
final class StallGuardInputStream extends FilterInputStream {
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "unbox-stall-watchdog");
        t.setDaemon(true);
        return t;
    });

    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private final long timeoutMillis;
    private volatile boolean stalled;

    StallGuardInputStream(InputStream in, long timeoutMillis) {
        super(in);
        this.timeoutMillis = timeoutMillis;
    }

    @Override
    public int read() throws IOException {
        ScheduledFuture<?> guard = arm();
        try {
            return in.read();
        } catch (IOException e) {
            throw translate(e);
        } finally {
            guard.cancel(false);
        }
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        ScheduledFuture<?> guard = arm();
        try {
            return in.read(b, off, len);
        } catch (IOException e) {
            throw translate(e);
        } finally {
            guard.cancel(false);
        }
    }

    private ScheduledFuture<?> arm() {
        return TIMER.schedule(() -> {
            stalled = true;
            try {
                in.close();
            } catch (IOException ignored) {
                // closing is only to unblock the reader
            }
        }, timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private IOException translate(IOException e) {
        if (stalled) {
            return new IOException("HTTP stream stalled: no data received for " + (timeoutMillis / 1000.0) + " s", e);
        }
        return e;
    }
}

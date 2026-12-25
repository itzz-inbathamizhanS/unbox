package dev.unbox.core.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/**
 * A response body that survives dropped connections by re-requesting from the last byte received. The reconnect
 * itself (Range + If-Range, with 206 / Content-Range / validator checks) is supplied by {@link HttpRangeClient}, so
 * bytes of a different file version are never spliced in.
 */
final class ResumingInputStream extends InputStream {
    static final int MAX_ATTEMPTS_WITHOUT_PROGRESS = 5;

    @FunctionalInterface
    interface Reopener {
        InputStream reopen(long received) throws IOException, InterruptedException;
    }

    private final Reopener reopener;
    private final long expected;
    private volatile InputStream current;
    private volatile boolean closed;
    private long received;
    private int attempts;

    ResumingInputStream(InputStream first, long expected, Reopener reopener) {
        this.current = first;
        this.expected = expected;
        this.reopener = reopener;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n;
        do {
            n = read(one, 0, 1);
        } while (n == 0);
        return n == -1 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        while (true) {
            if (closed) {
                throw new IOException("Stream closed");
            }
            IOException failure;
            try {
                int n = current.read(b, off, len);
                if (n >= 0) {
                    received += n;
                    if (n > 0) {
                        attempts = 0;
                    }
                    return n;
                }
                if (expected < 0 || received >= expected) {
                    return -1;
                }
                failure = new IOException("Connection closed after " + received + " of " + expected + " bytes");
            } catch (IOException e) {
                if (expected >= 0 && received >= expected) {
                    return -1;
                }
                failure = e;
            }
            resume(failure);
        }
    }

    private void resume(IOException failure) throws IOException {
        closeCurrent();
        while (!closed && !Thread.currentThread().isInterrupted()) {
            if (++attempts > MAX_ATTEMPTS_WITHOUT_PROGRESS) {
                break;
            }
            try {
                Thread.sleep(250L << attempts);
                InputStream next = reopener.reopen(received);
                current = next;
                if (closed) {
                    next.close();
                    break;
                }
                return;
            } catch (HttpRangeClient.NonRetryableHttpException refused) {
                refused.addSuppressed(failure);
                throw refused;
            } catch (IOException again) {
                failure.addSuppressed(again);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while resuming the download");
            }
        }
        throw failure;
    }

    private void closeCurrent() {
        try {
            current.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public int available() throws IOException {
        return current.available();
    }

    @Override
    public void close() throws IOException {
        closed = true;
        current.close();
    }
}

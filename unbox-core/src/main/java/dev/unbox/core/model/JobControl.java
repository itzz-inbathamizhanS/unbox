package dev.unbox.core.model;

import java.io.Closeable;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe cooperative + abortive pause and cancellation signal for long-running extraction jobs.
 * Closing registered streams and interrupting worker threads ensures Cancel stops blocked network I/O immediately.
 */
public final class JobControl {
    private volatile boolean paused;
    private volatile boolean cancelled;
    private final Object pauseLock = new Object();
    private final List<Closeable> activeStreams = new CopyOnWriteArrayList<>();
    private final List<Thread> activeThreads = new CopyOnWriteArrayList<>();

    public Closeable registerStream(Closeable stream) {
        if (stream != null) {
            if (cancelled) {
                closeQuietly(stream);
                throw new CancellationException("Job cancelled by user");
            }
            activeStreams.add(stream);
        }
        return () -> activeStreams.remove(stream);
    }

    public Closeable registerThread() {
        Thread t = Thread.currentThread();
        if (cancelled) {
            throw new CancellationException("Job cancelled by user");
        }
        activeThreads.add(t);
        return () -> activeThreads.remove(t);
    }

    public void pause() {
        paused = true;
    }

    public void resume() {
        synchronized (pauseLock) {
            paused = false;
            pauseLock.notifyAll();
        }
    }

    public void cancel() {
        synchronized (pauseLock) {
            cancelled = true;
            paused = false;
            pauseLock.notifyAll();
        }
        for (Closeable s : activeStreams) {
            closeQuietly(s);
        }
        activeStreams.clear();
        for (Thread t : activeThreads) {
            t.interrupt();
        }
    }

    public boolean isPaused() {
        return paused;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /**
     * Blocks while paused and throws CancellationException if cancelled.
     */
    public void checkpoint() {
        if (cancelled) {
            throw new CancellationException("Job cancelled by user");
        }
        if (paused) {
            synchronized (pauseLock) {
                while (paused && !cancelled) {
                    try {
                        pauseLock.wait(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException("Job interrupted");
                    }
                }
            }
        }
        if (cancelled) {
            throw new CancellationException("Job cancelled by user");
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (Exception ignored) {
        }
    }
}

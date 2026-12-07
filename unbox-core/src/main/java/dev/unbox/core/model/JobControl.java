package dev.unbox.core.model;

import java.util.concurrent.CancellationException;

/**
 * Thread-safe cooperative pause and cancellation signal for long-running extraction jobs.
 */
public final class JobControl {
    private volatile boolean paused;
    private volatile boolean cancelled;
    private final Object pauseLock = new Object();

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
}

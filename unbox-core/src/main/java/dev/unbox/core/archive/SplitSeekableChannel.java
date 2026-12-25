package dev.unbox.core.archive;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stitches split volume files (.001, .002, ...) into one contiguous SeekableByteChannel.
 * Optionally deletes completed leading parts once the extraction cursor passes safely beyond them.
 */
public class SplitSeekableChannel implements SeekableByteChannel {
    /** How far the cursor must be past the end of a part before the part is deleted. */
    public static final long CLEANUP_MARGIN_BYTES = 2L * 1024L * 1024L;

    private final List<Path> parts;
    private final long[] partStarts;
    private final long[] partSizes;
    private final FileChannel[] channels;
    private final boolean[] deleted;
    private final long totalSize;
    private final boolean deleteCompletedParts;
    private final AtomicLong bytesFreed = new AtomicLong();

    private long position = 0;
    private boolean open = true;

    public SplitSeekableChannel(List<Path> parts, boolean deleteCompletedParts) throws IOException {
        if (parts == null || parts.isEmpty()) {
            throw new IllegalArgumentException("Parts list cannot be empty");
        }
        this.parts = List.copyOf(parts);
        this.deleteCompletedParts = deleteCompletedParts;
        int n = parts.size();
        this.partStarts = new long[n];
        this.partSizes = new long[n];
        this.channels = new FileChannel[n];
        this.deleted = new boolean[n];

        long offset = 0;
        for (int i = 0; i < n; i++) {
            Path p = parts.get(i);
            long sz = Files.size(p);
            partStarts[i] = offset;
            partSizes[i] = sz;
            channels[i] = FileChannel.open(p, StandardOpenOption.READ);
            offset += sz;
        }
        this.totalSize = offset;
    }

    public long getBytesFreed() {
        return bytesFreed.get();
    }

    /** Whether {@link #markSequentialCursorAndCleanup} would delete a part at this offset. */
    public synchronized boolean wouldDelete(long safePassedOffset) {
        if (!deleteCompletedParts) {
            return false;
        }
        for (int i = 0; i < parts.size(); i++) {
            if (!deleted[i] && safePassedOffset >= partStarts[i] + partSizes[i] + CLEANUP_MARGIN_BYTES) {
                return true;
            }
        }
        return false;
    }

    public synchronized void markSequentialCursorAndCleanup(long safePassedOffset) {
        if (!deleteCompletedParts) {
            return;
        }
        for (int i = 0; i < parts.size(); i++) {
            if (deleted[i]) {
                continue;
            }
            long partEnd = partStarts[i] + partSizes[i];
            if (safePassedOffset >= partEnd + CLEANUP_MARGIN_BYTES) {
                try {
                    channels[i].close();
                    if (Files.deleteIfExists(parts.get(i))) {
                        deleted[i] = true;
                        bytesFreed.addAndGet(partSizes[i]);
                    }
                } catch (IOException ignored) {
                }
            }
        }
    }

    @Override
    public synchronized int read(ByteBuffer dst) throws IOException {
        ensureOpen();
        if (position >= totalSize) {
            return -1;
        }
        int totalRead = 0;
        while (dst.hasRemaining() && position < totalSize) {
            int idx = findPartIndex(position);
            if (idx < 0 || deleted[idx]) {
                throw new IOException("Split volume part unavailable at offset " + position);
            }
            long localPos = position - partStarts[idx];
            long remainingInPart = partSizes[idx] - localPos;
            int oldLimit = dst.limit();
            if (dst.remaining() > remainingInPart) {
                dst.limit(dst.position() + (int) remainingInPart);
            }
            channels[idx].position(localPos);
            int n = channels[idx].read(dst);
            dst.limit(oldLimit);
            if (n <= 0) {
                break;
            }
            position += n;
            totalRead += n;
        }
        return totalRead == 0 ? -1 : totalRead;
    }

    private int findPartIndex(long offset) {
        for (int i = 0; i < parts.size(); i++) {
            long start = partStarts[i];
            if (offset >= start && offset < start + partSizes[i]) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int write(ByteBuffer src) {
        throw new NonWritableChannelException();
    }

    @Override
    public synchronized long position() throws IOException {
        ensureOpen();
        return position;
    }

    @Override
    public synchronized SeekableByteChannel position(long newPosition) throws IOException {
        ensureOpen();
        if (newPosition < 0) {
            throw new IllegalArgumentException("Negative position");
        }
        this.position = newPosition;
        return this;
    }

    @Override
    public long size() throws IOException {
        ensureOpen();
        return totalSize;
    }

    @Override
    public SeekableByteChannel truncate(long size) {
        throw new NonWritableChannelException();
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public synchronized void close() throws IOException {
        open = false;
        for (FileChannel ch : channels) {
            if (ch != null && ch.isOpen()) {
                ch.close();
            }
        }
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!open) {
            throw new ClosedChannelException();
        }
    }
}

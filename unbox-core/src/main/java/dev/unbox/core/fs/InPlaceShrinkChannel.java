package dev.unbox.core.fs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Local SeekableByteChannel supporting both tail truncation (for ZIP reverse-unpacking)
 * and NTFS sparse hole-punching (for linear/solid archives).
 */
public class InPlaceShrinkChannel implements SeekableByteChannel {
    /** Bytes kept intact behind the read position when a 7z archive is hole-punched between entries. */
    public static final long READ_BEHIND_MARGIN_BYTES = 4L * 1024L * 1024L;

    private final Path path;
    private final FileChannel delegate;
    private final boolean readOnly;
    private final AtomicLong bytesFreed = new AtomicLong();
    private final List<long[]> punched = new ArrayList<>(); // [start, end), never overlapping
    private long trackEnd = -1;
    private long highWater = -1;

    public InPlaceShrinkChannel(Path path, boolean readOnly) throws IOException {
        this.path = path;
        this.readOnly = readOnly;
        this.delegate = readOnly
                ? FileChannel.open(path, StandardOpenOption.READ)
                : FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    public Path path() {
        return path;
    }

    public long getBytesFreed() {
        return bytesFreed.get();
    }

    public synchronized long punchHole(long startOffset, long endOffset) throws IOException {
        if (readOnly) {
            return 0L;
        }
        long freed = NtfsSparseSupport.punchHole(path, startOffset, endOffset);
        if (freed > 0) {
            long start = NtfsSparseSupport.alignUp(Math.max(0L, startOffset));
            punched.add(new long[]{start, start + freed});
            bytesFreed.addAndGet(freed);
        }
        return freed;
    }

    public synchronized long truncateTail(long newSize) throws IOException {
        if (readOnly) {
            return 0L;
        }
        long before = delegate.size();
        if (newSize >= 0 && newSize < before) {
            delegate.truncate(newSize);
            long diff = before - newSize;
            // What had been punched out of the removed tail was counted then
            for (long[] hole : punched) {
                diff -= Math.max(0L, hole[1] - Math.max(hole[0], newSize));
                hole[1] = Math.max(hole[0], Math.min(hole[1], newSize));
            }
            punched.removeIf(hole -> hole[0] == hole[1]);
            bytesFreed.addAndGet(diff);
            return diff;
        }
        return 0L;
    }

    /**
     * Starts measuring how far reads have actually progressed, without gaps, through [start, end).
     */
    public synchronized void trackReads(long start, long end) {
        this.highWater = start;
        this.trackEnd = end;
    }

    /** End of the contiguous region read since {@link #trackReads}; every byte below it has left the file. */
    public synchronized long readHighWater() {
        return highWater;
    }

    @Override
    public synchronized int read(ByteBuffer dst) throws IOException {
        long from = delegate.position();
        int n = delegate.read(dst);
        if (n > 0 && from <= highWater && from + n > highWater && highWater < trackEnd) {
            highWater = Math.min(from + n, trackEnd);
        }
        return n;
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        return delegate.write(src);
    }

    @Override
    public long position() throws IOException {
        return delegate.position();
    }

    @Override
    public SeekableByteChannel position(long newPosition) throws IOException {
        delegate.position(newPosition);
        return this;
    }

    @Override
    public long size() throws IOException {
        return delegate.size();
    }

    @Override
    public SeekableByteChannel truncate(long size) throws IOException {
        truncateTail(size);
        return this;
    }

    @Override
    public boolean isOpen() {
        return delegate.isOpen();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}

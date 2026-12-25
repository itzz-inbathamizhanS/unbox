package dev.unbox.core.fs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * InputStream over InPlaceShrinkChannel that punches NTFS sparse holes behind the read cursor
 * every chunkBytes consumed, keeping a safety tail margin so buffered parsers never see punched zeros.
 */
public class ForwardHolePunchingInputStream extends InputStream {
    private static final long SAFETY_TAIL_BYTES = 1024L * 1024L; // Keep 1 MB behind cursor intact

    private final InPlaceShrinkChannel channel;
    private final long chunkBytes;
    private long readCursor = 0;
    private long punchedUpTo = 0;
    private final boolean sparseCapable;
    private PunchListener beforePunch = () -> {};
    private boolean stopped;

    /** Invoked before each punch; throwing aborts the punch. */
    @FunctionalInterface
    public interface PunchListener {
        void beforePunch() throws IOException;
    }

    public ForwardHolePunchingInputStream(InPlaceShrinkChannel channel, long chunkBytes) {
        this.channel = channel;
        this.chunkBytes = Math.max(1024L * 1024L, chunkBytes);
        this.sparseCapable = NtfsSparseSupport.isSparseSupported(channel.path());
    }

    public void onBeforePunch(PunchListener listener) {
        this.beforePunch = listener;
    }

    /** Leaves everything not yet punched intact from now on. */
    public void stopPunching() {
        stopped = true;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n == -1 ? -1 : (one[0] & 0xFF);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(b, off, len);
        int n = channel.read(buf);
        if (n > 0) {
            readCursor += n;
            maybePunchBehind();
        }
        return n;
    }

    private void maybePunchBehind() throws IOException {
        long safeEnd = readCursor - SAFETY_TAIL_BYTES;
        if (!stopped && sparseCapable && safeEnd - punchedUpTo >= chunkBytes
                && NtfsSparseSupport.alignDown(safeEnd) > NtfsSparseSupport.alignUp(punchedUpTo)) {
            beforePunch.beforePunch();
            long freed = channel.punchHole(punchedUpTo, safeEnd);
            if (freed > 0) {
                punchedUpTo = NtfsSparseSupport.alignDown(safeEnd);
            }
        }
    }

    public long getBytesFreed() {
        return channel.getBytesFreed();
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}

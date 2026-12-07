package dev.unbox.core.http;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Read-only SeekableByteChannel backed by HTTP Range requests and a bounded LRU block cache.
 * Lets ZIP and 7z readers index and unpack remote archives directly in memory with zero disk archive.
 */
public class HttpRangeSeekableChannel implements SeekableByteChannel {
    private static final int DEFAULT_BLOCK_SIZE = 256 * 1024; // 256 KB per cached block (fast indexing)
    private static final int DEFAULT_MAX_BLOCKS = 64;         // 16 MB max RAM cache

    private final HttpRangeClient client;
    private final URI uri;
    private final Map<String, String> headers;
    private final long size;
    private final int blockSize;
    private final Map<Long, byte[]> blockCache;
    private final AtomicLong networkBytesFetched = new AtomicLong();

    private long position = 0;
    private boolean open = true;

    public HttpRangeSeekableChannel(HttpRangeClient client, URI uri, Map<String, String> headers, long size) {
        this(client, uri, headers, size, DEFAULT_BLOCK_SIZE, DEFAULT_MAX_BLOCKS);
    }

    public HttpRangeSeekableChannel(
            HttpRangeClient client,
            URI uri,
            Map<String, String> headers,
            long size,
            int blockSize,
            int maxCachedBlocks
    ) {
        this.client = client;
        this.uri = uri;
        this.headers = headers;
        this.size = size;
        this.blockSize = blockSize;
        this.blockCache = new LinkedHashMap<>(maxCachedBlocks + 1, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
                return size() > maxCachedBlocks;
            }
        };
    }

    public long getNetworkBytesFetched() {
        return networkBytesFetched.get();
    }

    @Override
    public synchronized int read(ByteBuffer dst) throws IOException {
        ensureOpen();
        if (position >= size) {
            return -1;
        }
        int totalRead = 0;
        while (dst.hasRemaining() && position < size) {
            long blockIndex = position / blockSize;
            int offsetInBlock = (int) (position % blockSize);
            byte[] block = getOrFetchBlock(blockIndex);
            if (offsetInBlock >= block.length) {
                break;
            }
            int toCopy = Math.min(dst.remaining(), block.length - offsetInBlock);
            dst.put(block, offsetInBlock, toCopy);
            position += toCopy;
            totalRead += toCopy;
        }
        return totalRead == 0 ? -1 : totalRead;
    }

    private byte[] getOrFetchBlock(long blockIndex) throws IOException {
        byte[] cached = blockCache.get(blockIndex);
        if (cached != null) {
            return cached;
        }
        long start = blockIndex * blockSize;
        int len = (int) Math.min(blockSize, size - start);
        try {
            byte[] fetched = client.readRange(uri, headers, start, len);
            networkBytesFetched.addAndGet(fetched.length);
            blockCache.put(blockIndex, fetched);
            return fetched;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading remote byte range", e);
        }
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
            throw new IllegalArgumentException("Negative position: " + newPosition);
        }
        this.position = newPosition;
        return this;
    }

    @Override
    public long size() throws IOException {
        ensureOpen();
        return size;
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
    public synchronized void close() {
        open = false;
        blockCache.clear();
    }

    private void ensureOpen() throws ClosedChannelException {
        if (!open) {
            throw new ClosedChannelException();
        }
    }
}

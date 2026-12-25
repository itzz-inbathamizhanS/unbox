package dev.unbox.core.journal;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Crash-safe checkpoint state persisted to disk while streaming or shrinking an archive.
 */
public final class UnboxJournal {
    public String jobId;
    public String source;
    public String outputDir;
    public String mode;
    public long totalBytesExpected;
    public long bytesExtracted;
    public long archiveBytesFreed;
    public long tailTruncatedTo = -1L;
    public Set<String> completedEntries = new LinkedHashSet<>();
    public Map<String, Set<Integer>> completedChunks = new LinkedHashMap<>();
    /** Strong ETag / Last-Modified of the remote file when the job started; a mismatch on resume discards the journal. */
    public String remoteValidator;
    public boolean completed;
    /** Set (durably) before the first byte of a local source archive is freed. */
    public boolean sourceConsumed;
    /** Tar symlinks read from the archive but not yet created: target path to link text. */
    public Map<String, String> pendingLinks = new LinkedHashMap<>();
    /** Not persisted: whether this process has written the full journal yet (later updates are appended). */
    public transient boolean persisted;
    /** Not persisted: pendingLinks changed since the last full save. */
    public transient boolean unsavedLinks;
}

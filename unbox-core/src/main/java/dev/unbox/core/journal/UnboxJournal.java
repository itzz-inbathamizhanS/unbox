package dev.unbox.core.journal;

import java.util.LinkedHashSet;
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
    public boolean completed;
}

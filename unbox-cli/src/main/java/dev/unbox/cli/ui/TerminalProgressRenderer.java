package dev.unbox.cli.ui;

import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.util.UnboxUtils;

/**
 * Renders live progress and disk/network space saved in the terminal.
 */
public final class TerminalProgressRenderer implements ProgressSnapshot.Listener {
    private static final int BAR_WIDTH = 24;

    @Override
    public synchronized void onProgress(ProgressSnapshot snap) {
        double pct = snap.percent();
        int filled = (int) Math.round((pct / 100.0) * BAR_WIDTH);
        StringBuilder bar = new StringBuilder(BAR_WIDTH);
        for (int i = 0; i < BAR_WIDTH; i++) {
            bar.append(i < filled ? '#' : '-');
        }

        String entry = snap.currentEntry() == null ? "" : snap.currentEntry();
        if (entry.length() > 28) {
            entry = "..." + entry.substring(entry.length() - 25);
        }

        double mbps = (snap.bytesPerSecond() * 8.0) / 1_000_000.0;
        String line = String.format(
                "\r[%s] %5.1f%% | %s/s (%.1f Mbps) | Extracted: %s | Saved/Freed: %s | %s   ",
                bar,
                pct,
                UnboxUtils.formatBytes(snap.bytesPerSecond()),
                mbps,
                UnboxUtils.formatBytes(snap.bytesExtracted()),
                UnboxUtils.formatBytes(snap.archiveBytesFreedOrSkipped()),
                entry
        );
        System.out.print(line);
        if (snap.phase() == ProgressSnapshot.Phase.COMPLETED
                || snap.phase() == ProgressSnapshot.Phase.FAILED
                || snap.phase() == ProgressSnapshot.Phase.CANCELLED) {
            System.out.println();
        }
    }
}

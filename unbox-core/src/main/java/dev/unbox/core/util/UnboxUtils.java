package dev.unbox.core.util;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Shared formatting and ZipSlip path-safety helpers.
 */
public final class UnboxUtils {
    private UnboxUtils() {
    }

    public static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "unknown";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB", "PB"};
        int idx = -1;
        while (value >= 1024.0 && idx < units.length - 1) {
            value /= 1024.0;
            idx++;
        }
        return String.format(Locale.US, "%.2f %s", value, units[idx]);
    }

    /**
     * Resolves an archive entry path safely under outputDir, preventing ZipSlip traversal.
     */
    public static Path safeResolve(Path outputDir, String entryName) throws IOException {
        String sanitized = entryName.replace('\\', '/');
        while (sanitized.startsWith("/")) {
            sanitized = sanitized.substring(1);
        }
        Path root = outputDir.toAbsolutePath().normalize();
        Path resolved = root.resolve(sanitized).normalize();
        if (!resolved.startsWith(root)) {
            throw new IOException("Blocked unsafe archive entry path: " + entryName);
        }
        return resolved;
    }
}

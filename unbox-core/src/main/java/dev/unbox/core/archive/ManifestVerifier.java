package dev.unbox.core.archive;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Last line of defence before an in-place job deletes whatever is left of the source archive: checks that every
 * file the archive's own index promised actually exists in the output folder with the promised size. It catches
 * handlers that silently produced less than they should (for example a split RAR whose later volumes were never read).
 */
public final class ManifestVerifier {
    private ManifestVerifier() {
    }

    private static String normalize(String name) {
        String s = name.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    /**
     * @param entries entry list read from the archive index before extraction (may be empty when the format has
     *                no index, in which case nothing can be verified and the call is a no-op)
     * @throws IOException describing up to five missing or wrongly sized files
     */
    public static void verify(List<ArchiveEntryInfo> entries, Path outputDir) throws IOException {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        Map<String, Integer> nameCounts = new HashMap<>();
        for (ArchiveEntryInfo e : entries) {
            nameCounts.merge(normalize(e.name()), 1, Integer::sum);
        }
        StringBuilder problems = new StringBuilder();
        int bad = 0;
        for (ArchiveEntryInfo e : entries) {
            if (e.directory() || e.uncompressedSize() < 0) {
                continue;
            }
            // Duplicate names overwrite each other, so only one of the recorded sizes can survive
            if (nameCounts.get(normalize(e.name())) > 1) {
                continue;
            }
            Path target = UnboxUtils.safeResolve(outputDir, e.name());
            String problem = null;
            if (!Files.isRegularFile(target)) {
                problem = "missing: " + e.name();
            } else if (Files.size(target) != e.uncompressedSize()) {
                problem = "size " + Files.size(target) + " != expected " + e.uncompressedSize() + ": " + e.name();
            }
            if (problem != null) {
                bad++;
                if (bad <= 5) {
                    problems.append("\n  - ").append(problem);
                }
            }
        }
        if (bad > 0) {
            throw new IOException("Output verification failed for " + bad + " file(s); the remaining source archive "
                    + "was NOT deleted so nothing more is lost." + problems
                    + (bad > 5 ? "\n  ... and " + (bad - 5) + " more" : ""));
        }
    }
}

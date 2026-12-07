package dev.unbox.core.archive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves split/multipart archive volume sequences (e.g., .zip.001/.002, .7z.001/.002, .part1.rar).
 */
public final class SplitVolumeResolver {
    private static final Pattern NUMERIC_EXT = Pattern.compile("^(.*\\.(?:zip|7z|tar|gz|xz|zst))\\.(\\d{3,4})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PART_RAR = Pattern.compile("^(.*)\\.part(\\d+)\\.rar$", Pattern.CASE_INSENSITIVE);

    private SplitVolumeResolver() {
    }

    public static List<Path> resolveParts(Path firstPart) throws IOException {
        Path abs = firstPart.toAbsolutePath().normalize();
        String name = abs.getFileName().toString();
        Path parent = abs.getParent();
        if (parent == null) {
            return List.of(abs);
        }

        Matcher numMatcher = NUMERIC_EXT.matcher(name);
        if (numMatcher.matches()) {
            String prefix = numMatcher.group(1);
            int width = numMatcher.group(2).length();
            List<Path> parts = new ArrayList<>();
            for (int i = 1; i <= 9999; i++) {
                String candidateName = prefix + "." + String.format(Locale.ROOT, "%0" + width + "d", i);
                Path candidate = parent.resolve(candidateName);
                if (!Files.exists(candidate)) {
                    break;
                }
                parts.add(candidate);
            }
            return parts.isEmpty() ? List.of(abs) : parts;
        }

        Matcher rarMatcher = PART_RAR.matcher(name);
        if (rarMatcher.matches()) {
            String base = rarMatcher.group(1);
            List<Path> found;
            try (var stream = Files.list(parent)) {
                found = stream
                        .filter(p -> {
                            String fn = p.getFileName().toString();
                            Matcher m = PART_RAR.matcher(fn);
                            return m.matches() && m.group(1).equalsIgnoreCase(base);
                        })
                        .sorted(Comparator.comparingInt(p -> {
                            Matcher m = PART_RAR.matcher(p.getFileName().toString());
                            return m.matches() ? Integer.parseInt(m.group(2)) : 0;
                        }))
                        .toList();
            }
            return found.isEmpty() ? List.of(abs) : found;
        }

        return List.of(abs);
    }
}

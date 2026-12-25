package dev.unbox.core.archive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Keeps tar extraction inside the output folder once symbolic links are involved.
 */
final class TarLinks {
    private static final int MAX_LINK_HOPS = 40;

    private TarLinks() {
    }

    /** Fails if the nearest existing parent of target, with symlinks resolved, is outside the output folder. */
    static void requireParentInside(Path root, Path target) throws IOException {
        if (target.equals(root)) {
            return;
        }
        Path existing = target.getParent();
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null || !resolvesInside(root, existing)) {
            throw new IOException("Blocked unsafe archive entry path (leads outside the output folder through a link): "
                    + root.relativize(target));
        }
    }

    static boolean resolvesInside(Path root, Path existing) {
        try {
            return existing.toRealPath().startsWith(root.toRealPath());
        } catch (IOException dangling) {
            return false;
        }
    }

    /** Lexical check before creation; {@link #symlinkStaysInside} is the authoritative one afterwards. */
    static boolean looksSafe(Path root, Path link, String linkText) {
        if (linkText.isEmpty()) {
            return false;
        }
        try {
            return link.getParent().resolve(linkText).normalize().startsWith(root);
        } catch (RuntimeException invalidPath) {
            return false;
        }
    }

    /**
     * Follows an existing symlink one component at a time, the way the OS does (so that "a/.." goes through the
     * symlink a), and reports whether it ends inside the output folder. Missing components are allowed.
     */
    static boolean symlinkStaysInside(Path root, Path link) {
        try {
            Path current = link.getParent().toRealPath();
            Deque<Path> remaining = new ArrayDeque<>();
            current = push(remaining, Files.readSymbolicLink(link), current);
            int hops = 0;
            while (!remaining.isEmpty()) {
                String part = remaining.pop().toString();
                if (part.isEmpty() || part.equals(".")) {
                    continue;
                }
                if (part.equals("..")) {
                    current = current.getParent();
                    if (current == null) {
                        return false;
                    }
                    continue;
                }
                Path next = current.resolve(part);
                if (Files.isSymbolicLink(next)) {
                    if (++hops > MAX_LINK_HOPS) {
                        return false;
                    }
                    current = push(remaining, Files.readSymbolicLink(next), current);
                } else {
                    current = next;
                }
            }
            return current.startsWith(root.toRealPath());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static Path push(Deque<Path> remaining, Path text, Path current) {
        for (int i = text.getNameCount() - 1; i >= 0; i--) {
            remaining.push(text.getName(i));
        }
        return text.getRoot() != null ? text.getRoot() : current;
    }

    /** Whether this process may create symlinks here (Windows needs a privilege or developer mode). */
    static boolean symlinksSupported(Path dir) {
        try {
            Path probe = Files.createTempFile(dir, ".unbox-linkprobe", "");
            Files.delete(probe);
            try {
                Files.createSymbolicLink(probe, Path.of("."));
                return true;
            } finally {
                Files.deleteIfExists(probe);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }
}

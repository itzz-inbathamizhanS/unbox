package dev.unbox.core.journal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Optional;

/**
 * Reads, atomically writes and appends to .unbox-journal files for crash-safe pause/resume.
 */
public final class JournalStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JournalStore() {
    }

    public static Path journalPathFor(Path outputDir, String sourceKey) {
        String hash = shortSha256(sourceKey);
        return outputDir.toAbsolutePath().normalize().resolve(".unbox-" + hash + ".unbox-journal");
    }

    /**
     * Loads a journal: a one-line JSON snapshot followed by appended updates. A torn or damaged tail is ignored (the
     * entries in it are simply extracted again). The older indented single-object format is still accepted.
     *
     * @throws IOException if the file holds no readable snapshot at all
     */
    public static Optional<UnboxJournal> load(Path journalPath) throws IOException {
        if (!Files.exists(journalPath)) {
            return Optional.empty();
        }
        // Lenient decoding: a torn write can end in the middle of a multi-byte character
        String text = new String(Files.readAllBytes(journalPath), StandardCharsets.UTF_8);
        if (text.isBlank()) {
            return Optional.empty();
        }
        int newline = text.indexOf('\n');
        UnboxJournal journal;
        try {
            journal = MAPPER.readValue(newline < 0 ? text : text.substring(0, newline), UnboxJournal.class);
        } catch (IOException notASingleLine) {
            return Optional.of(MAPPER.readValue(text, UnboxJournal.class));
        }
        for (int start = newline + 1; newline >= 0; start = newline + 1) {
            newline = text.indexOf('\n', start);
            if (newline < 0 || !apply(journal, text.substring(start, newline))) {
                break;
            }
        }
        return Optional.of(journal);
    }

    private static boolean apply(UnboxJournal journal, String line) {
        try {
            JsonNode update = MAPPER.readTree(line);
            if (update == null || !update.hasNonNull("e")) {
                return false;
            }
            String entry = update.get("e").asText();
            if (update.has("c")) {
                journal.completedChunks.computeIfAbsent(entry, k -> new LinkedHashSet<>()).add(update.get("c").asInt());
            } else {
                journal.completedEntries.add(entry);
                journal.completedChunks.remove(entry);
                journal.pendingLinks.remove(entry);
                journal.archiveBytesFreed = update.path("f").asLong(journal.archiveBytesFreed);
            }
            journal.bytesExtracted = update.path("x").asLong(journal.bytesExtracted);
            return true;
        } catch (IOException torn) {
            return false;
        }
    }

    /** Appends a completed entry; the first update made by a process rewrites (and so compacts) the journal. */
    public static void recordEntry(Path journalPath, UnboxJournal journal, String entryName) throws IOException {
        append(journalPath, journal, MAPPER.createObjectNode()
                .put("e", entryName).put("f", journal.archiveBytesFreed).put("x", journal.bytesExtracted));
    }

    public static void recordChunk(Path journalPath, UnboxJournal journal, String entryName, int chunkIndex) throws IOException {
        append(journalPath, journal, MAPPER.createObjectNode()
                .put("e", entryName).put("c", chunkIndex).put("x", journal.bytesExtracted));
    }

    private static void append(Path journalPath, UnboxJournal journal, ObjectNode update) throws IOException {
        if (!journal.persisted || !Files.exists(journalPath)) {
            saveAtomic(journalPath, journal);
            return;
        }
        Files.writeString(journalPath, MAPPER.writeValueAsString(update) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
    }

    public static void saveAtomic(Path journalPath, UnboxJournal journal) throws IOException {
        Files.createDirectories(journalPath.getParent());
        Path tmp = journalPath.resolveSibling(journalPath.getFileName() + ".tmp");
        String json = MAPPER.writeValueAsString(journal) + "\n";
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        // Once source data has been freed this file is what stops a wrong resume, so it must survive a power cut
        if (journal.sourceConsumed) {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
        }
        try {
            Files.move(tmp, journalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, journalPath, StandardCopyOption.REPLACE_EXISTING);
        }
        if (journal.sourceConsumed) {
            try (FileChannel dir = FileChannel.open(journalPath.getParent(), StandardOpenOption.READ)) {
                dir.force(true);
            } catch (IOException | UnsupportedOperationException ignored) {
                // Windows cannot open a directory as a channel
            }
        }
        journal.persisted = true;
    }

    public static void deleteQuietly(Path journalPath) {
        try {
            Files.deleteIfExists(journalPath);
        } catch (IOException ignored) {
        }
    }

    private static String shortSha256(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}

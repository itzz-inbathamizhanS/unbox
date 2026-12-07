package dev.unbox.core.journal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Reads and atomically writes .unbox-journal files for crash-safe pause/resume.
 */
public final class JournalStore {
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private JournalStore() {
    }

    public static Path journalPathFor(Path outputDir, String sourceKey) {
        String hash = shortSha256(sourceKey);
        return outputDir.toAbsolutePath().normalize().resolve(".unbox-" + hash + ".unbox-journal");
    }

    public static Optional<UnboxJournal> load(Path journalPath) throws IOException {
        if (!Files.exists(journalPath)) {
            return Optional.empty();
        }
        return Optional.of(MAPPER.readValue(Files.readString(journalPath, StandardCharsets.UTF_8), UnboxJournal.class));
    }

    public static void saveAtomic(Path journalPath, UnboxJournal journal) throws IOException {
        Files.createDirectories(journalPath.getParent());
        Path tmp = journalPath.resolveSibling(journalPath.getFileName() + ".tmp");
        String json = MAPPER.writeValueAsString(journal);
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, journalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, journalPath, StandardCopyOption.REPLACE_EXISTING);
        }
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

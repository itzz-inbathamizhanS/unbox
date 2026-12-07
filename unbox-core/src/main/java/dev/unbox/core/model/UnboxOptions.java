package dev.unbox.core.model;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

/**
 * Configuration options for remote stream extraction and local in-place unpacking.
 */
public record UnboxOptions(
        Path outputDir,
        String password,
        Set<String> selectedEntries,
        int threads,
        Map<String, String> headers,
        boolean confirmShrinkInPlace,
        boolean keepArchive,
        long holePunchChunkBytes,
        boolean resume
) {
    public static final long DEFAULT_HOLE_PUNCH_BYTES = 64L * 1024L * 1024L;

    public static Builder builder(Path outputDir) {
        return new Builder(outputDir);
    }

    public static final class Builder {
        private final Path outputDir;
        private String password;
        private Set<String> selectedEntries;
        private int threads = 4;
        private Map<String, String> headers = Collections.emptyMap();
        private boolean confirmShrinkInPlace = false;
        private boolean keepArchive = false;
        private long holePunchChunkBytes = DEFAULT_HOLE_PUNCH_BYTES;
        private boolean resume = true;

        private Builder(Path outputDir) {
            this.outputDir = outputDir;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        public Builder selectedEntries(Set<String> selectedEntries) {
            this.selectedEntries = selectedEntries;
            return this;
        }

        public Builder threads(int threads) {
            this.threads = Math.max(1, Math.min(16, threads));
            return this;
        }

        public Builder headers(Map<String, String> headers) {
            this.headers = headers == null ? Collections.emptyMap() : Map.copyOf(headers);
            return this;
        }

        public Builder confirmShrinkInPlace(boolean confirm) {
            this.confirmShrinkInPlace = confirm;
            return this;
        }

        public Builder keepArchive(boolean keepArchive) {
            this.keepArchive = keepArchive;
            return this;
        }

        public Builder holePunchChunkBytes(long bytes) {
            this.holePunchChunkBytes = Math.max(1024L * 1024L, bytes);
            return this;
        }

        public Builder resume(boolean resume) {
            this.resume = resume;
            return this;
        }

        public UnboxOptions build() {
            return new UnboxOptions(
                    outputDir,
                    password,
                    selectedEntries,
                    threads,
                    headers,
                    confirmShrinkInPlace,
                    keepArchive,
                    holePunchChunkBytes,
                    resume
            );
        }
    }
}

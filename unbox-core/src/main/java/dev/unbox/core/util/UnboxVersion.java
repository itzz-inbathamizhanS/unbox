package dev.unbox.core.util;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** The release version, filled in from the pom at build time. */
public final class UnboxVersion {
    public static final String VERSION = load();

    private UnboxVersion() {
    }

    private static String load() {
        Properties properties = new Properties();
        try (InputStream in = UnboxVersion.class.getResourceAsStream("/dev/unbox/core/version.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
            // fall through to the default
        }
        return properties.getProperty("version", "unknown");
    }
}

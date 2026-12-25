package dev.unbox.desktop.views;

import java.util.Locale;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/** Plain-text formatting of sizes, times and long names. No Swing. */
public final class Format {
    private static final String[] UNITS = {"KB", "MB", "GB", "TB", "PB"};
    private static final String ELLIPSIS = "\u2026";

    private Format() {
    }

    /** Three significant digits: "208 GB", "11.4 MB", "4.02 KB". */
    public static String size(long bytes) {
        if (bytes < 0) {
            return "unknown";
        }
        if (bytes < 1000) {
            return bytes + " B";
        }
        double value = bytes / 1024.0;
        int unit = 0;
        while (value >= 999.5 && unit < UNITS.length - 1) {
            value /= 1024.0;
            unit++;
        }
        String number = new BigDecimal(value).round(new MathContext(3, RoundingMode.HALF_UP))
                .stripTrailingZeros().toPlainString();
        return number + " " + UNITS[unit];
    }

    /** Coarsely rounded so the text doesn't change on every progress event. */
    public static String timeLeft(long seconds) {
        if (seconds < 60) {
            return "less than a minute left";
        }
        long minutes = Math.round(seconds / 60.0);
        if (minutes < 60) {
            long shown = minutes <= 10 ? minutes : Math.round(minutes / 5.0) * 5;
            if (shown < 60) {
                return "about " + shown + " min left";
            }
            minutes = 60;
        }
        long rounded = Math.round(minutes / 10.0) * 10;
        long hours = rounded / 60;
        long rest = rounded % 60;
        return "about " + hours + " h" + (rest == 0 ? "" : " " + rest + " min") + " left";
    }

    public static String count(long n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** The last part of a path or link, whichever separator it uses. */
    public static String fileName(String source) {
        if (source == null) {
            return "";
        }
        String s = source;
        boolean link = isLink(s);
        if (link) {
            int cut = s.indexOf('?');
            if (cut >= 0) {
                s = s.substring(0, cut);
            }
            cut = s.indexOf('#');
            if (cut >= 0) {
                s = s.substring(0, cut);
            }
        }
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '/' || s.charAt(end - 1) == '\\')) {
            end--;
        }
        s = s.substring(0, end);
        String name = s.substring(Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\')) + 1);
        if (link && name.indexOf('%') >= 0) {
            try {
                name = java.net.URLDecoder.decode(name.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                // Keep the raw form of a badly encoded link
            }
        }
        return name.isEmpty() ? source : name;
    }

    public static boolean isLink(String s) {
        return s.regionMatches(true, 0, "http://", 0, 7) || s.regionMatches(true, 0, "https://", 0, 8);
    }

    /**
     * Shortens {@code text} in the middle, keeping the start and the extension, until {@code width} says it
     * fits in {@code max}. Cuts only between whole characters (not inside accents or surrogate pairs).
     */
    public static String middleEllipsis(String text, int max, ToIntFunction<String> width) {
        if (width.applyAsInt(text) <= max) {
            return text;
        }
        List<Integer> cuts = new ArrayList<>();
        BreakIterator it = BreakIterator.getCharacterInstance();
        it.setText(text);
        for (int i = it.first(); i != BreakIterator.DONE; i = it.next()) {
            cuts.add(i);
        }
        int chars = cuts.size() - 1;
        int dot = text.lastIndexOf('.');
        int extension = dot > 0 && text.length() - dot <= 12 ? text.length() - dot : 0;
        int low = 0;
        int high = chars - 1;
        String best = ELLIPSIS;
        while (low <= high) {
            int keep = (low + high) / 2;
            int tail = Math.min(keep, Math.max(keep / 2, Math.min(extension + 3, keep * 2 / 3)));
            int head = keep - tail;
            String candidate = text.substring(0, cuts.get(head)) + ELLIPSIS + text.substring(cuts.get(chars - tail));
            if (width.applyAsInt(candidate) <= max) {
                best = candidate;
                low = keep + 1;
            } else {
                high = keep - 1;
            }
        }
        return best;
    }

    /** A RAR archive by name, including old-style volumes such as .r00. */
    static boolean isRar(String source) {
        return fileName(source).toLowerCase(Locale.ROOT).matches(".*\\.(rar|r\\d{2,3})");
    }
}

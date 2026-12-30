package dev.unbox.desktop.views;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.PreflightReport;

import java.util.List;
import java.util.Set;

/**
 * What the space plan says: how much room the usual way and Unbox need, against what is free.
 * The bars show what the files take; {@code needBytes} adds the spare room the engine insists on, and
 * {@code afterBytes} is what is free once the job is done. Unknown amounts are -1. No Swing, so it can be tested without a display.
 */
public record SpacePlan(
        State state,
        boolean keep,
        long usualBytes,
        long unboxBytes,
        long freeBytes,
        long needBytes,
        long afterBytes,
        boolean estimated,
        String message,
        String note,
        String details
) {
    public enum State { EMPTY, LINK_UNCHECKED, CHECKING, CHECKED, FAILED, LINK_FAILED, MESSAGE }

    /** Room the preflight check keeps spare on top of the files themselves. */
    static final long SPARE = 128L * 1024 * 1024;
    private static final double HEADROOM = 1.04;
    private static final long CLAMP_RATIO = 4;
    static final String PASSWORD_NOTE = "This archive needs a password. Add it under More options.";

    public static SpacePlan empty(long freeBytes) {
        return new SpacePlan(State.EMPTY, false, -1, -1, freeBytes, -1, -1, false, null, null, null);
    }

    public static SpacePlan linkUnchecked() {
        return new SpacePlan(State.LINK_UNCHECKED, false, -1, -1, -1, -1, -1, false, null, null, null);
    }

    public static SpacePlan checking() {
        return new SpacePlan(State.CHECKING, false, -1, -1, -1, -1, -1, false, null, null, null);
    }

    public static SpacePlan failed(String reason) {
        return new SpacePlan(State.FAILED, false, -1, -1, -1, -1, -1, false, reason, null, null);
    }

    /** A link check that failed; offers to try again. */
    public static SpacePlan linkFailed(String reason) {
        return new SpacePlan(State.LINK_FAILED, false, -1, -1, -1, -1, -1, false, reason, null, null);
    }

    /** Something the user has to do first, shown where the plan goes. */
    public static SpacePlan message(String message) {
        return new SpacePlan(State.MESSAGE, false, -1, -1, -1, -1, -1, false, message, null, null);
    }

    /**
     * A local archive. {@code report} must have been computed for the same keep choice: clearing shows the
     * usual way (all the output) against Unbox; keeping shows the single amount needed.
     */
    public static SpacePlan local(PreflightReport report, boolean keep, boolean needsPassword) {
        return local(report.archiveSizeBytes(), report.estimatedOutputBytes(), report.extraSpaceNeededBytes(), report.freeSpaceBytes(), keep,
                report.warnings(), needsPassword);
    }

    public static SpacePlan local(long archiveBytes, long estimatedOutput, long extraNeeded, long free,
                                  boolean keep, List<String> warnings, boolean needsPassword) {
        boolean estimated = warnings.stream().anyMatch(w -> w.contains("only estimated"));
        String note = needsPassword ? PASSWORD_NOTE : plainWarning(warnings);
        String details = warnings.isEmpty() ? null : String.join("\n", warnings);
        boolean known = estimatedOutput > 0;
        long usual = keep || !known ? -1 : estimatedOutput;
        long files = known ? Math.max(0, extraNeeded - SPARE) : -1;
        // The archive's own space comes back at the end, but only helps when it is on the output drive
        long returned = keep || has(warnings, "different drive") || has(warnings, "shares its data")
                || has(warnings, "RAR5") ? 0 : archiveBytes;
        long after = known ? Math.max(0, free + returned - estimatedOutput) : -1;
        return new SpacePlan(State.CHECKED, keep, usual, files, free, known ? extraNeeded : -1, after,
                estimated, null, note, details);
    }

    /** Some files out of a local archive, which is then always kept. */
    public static SpacePlan picked(List<ArchiveEntryInfo> entries, Set<String> names, long free, boolean needsPassword) {
        long output = entries.stream().filter(e -> names.contains(e.name()))
                .mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
        return local(0, output, output + SPARE, free, true, List.of(), needsPassword);
    }

    /** A link: the usual way stores the download and then the files. */
    public static SpacePlan link(long contentLength, long output, long free, boolean needsPassword) {
        long out = output > 0 ? output : -1;
        long usual = out > 0 && contentLength > 0 ? contentLength + out : -1;
        return new SpacePlan(State.CHECKED, false, usual, out, free, out,
                out > 0 ? Math.max(0, free - out) : -1, false, null,
                needsPassword ? PASSWORD_NOTE : null, null);
    }

    /** The one core warning worth showing, in plain words; null when none needs action. */
    static String plainWarning(List<String> warnings) {
        if (has(warnings, "different drive")) {
            return "The output folder is on another drive, so clearing the archive won't make room.";
        }
        if (has(warnings, "shares its data")) {
            return "A copy or snapshot uses the same data, so clearing the archive won't make room.";
        }
        if (has(warnings, "RAR5")) {
            return "RAR5 archives are always kept. You need room for all the files.";
        }
        if (has(warnings, "RAR volumes are only deleted")) {
            return "RAR archives are deleted only after everything is unpacked. You need room for all the files.";
        }
        if (has(warnings, "Sparse hole-punching requires")) {
            return "This drive can't free space inside a file, so you need room for all the files.";
        }
        if (has(warnings, "Btrfs can set aside")) {
            return "Btrfs drives need some extra free space while unpacking.";
        }
        if (has(warnings, "Largest file")) {
            return "The largest file is bigger than the free space here.";
        }
        return null;
    }

    private static boolean has(List<String> warnings, String part) {
        return warnings.stream().anyMatch(w -> w.contains(part));
    }

    /** True when there are bars to draw. */
    public boolean sized() {
        return state == State.CHECKED && unboxBytes >= 0 && freeBytes >= 0;
    }

    public boolean fits() {
        return sized() && freeBytes >= needBytes;
    }

    public long shortfall() {
        return sized() ? Math.max(0, needBytes - freeBytes) : 0;
    }

    private long largestNeed() {
        return Math.max(usualBytes, unboxBytes);
    }

    /** Free space so much bigger than the need that drawing it to scale would hide the bars. */
    public boolean freeBeyondScale() {
        long need = largestNeed();
        return need > 0 && freeBytes / CLAMP_RATIO >= need && freeBytes > need * CLAMP_RATIO;
    }

    public double scaleMax() {
        if (freeBeyondScale()) {
            return (double) largestNeed() * CLAMP_RATIO;
        }
        return Math.max(1, Math.max(largestNeed(), freeBytes)) * HEADROOM;
    }

    /** Position of an amount on the shared scale, 0 to 1. */
    public double fraction(long bytes) {
        return Math.max(0, Math.min(1, bytes / scaleMax()));
    }

    public String amount(long bytes) {
        return (estimated ? "about " : "") + Format.size(bytes);
    }

    public String headline() {
        return switch (state) {
            case EMPTY -> "Drop an archive anywhere in this window";
            case LINK_UNCHECKED -> "Check whether it fits before you download.";
            case CHECKING -> "Checking space\u2026";
            case FAILED, LINK_FAILED -> "Couldn't check this archive.";
            case MESSAGE -> message;
            case CHECKED -> {
                if (!sized()) {
                    yield "The size isn't listed in this archive, so Unbox can't tell if it fits.";
                }
                if (!fits()) {
                    yield "It won't fit. Free up " + amount(shortfall()) + ", or choose a folder on another drive.";
                }
                String left = (estimated ? "About " : "") + Format.size(afterBytes);
                // Clearing gives the archive's space back, so more can be free afterwards than now
                yield "It fits. " + left + (afterBytes > freeBytes ? " will be free afterwards."
                        : " will stay free.");
            }
        };
    }

    /** Secondary line under the headline, or null. */
    public String body() {
        return switch (state) {
            case EMPTY -> "ZIP, 7z, RAR and TAR files, or paste a download link above."
                    + (freeBytes >= 0 ? "\n" + Format.size(freeBytes) + " free where files will go." : "");
            case FAILED, LINK_FAILED -> message;
            case CHECKED -> sized() || freeBytes < 0 ? null : Format.size(freeBytes) + " free where files will go.";
            default -> null;
        };
    }

    /** Everything the picture says, as sentences. */
    public String sentence() {
        StringBuilder s = new StringBuilder(headline());
        if (body() != null) {
            s.append(' ').append(body().replace('\n', ' '));
        }
        if (sized()) {
            if (keep) {
                s.append(" Needs ").append(amount(unboxBytes)).append('.');
            } else {
                if (usualBytes >= 0) {
                    s.append(" The usual way needs ").append(amount(usualBytes)).append('.');
                }
                s.append(" With Unbox it needs ").append(amount(unboxBytes)).append('.');
            }
            s.append(' ').append(Format.size(freeBytes)).append(" free.");
        }
        if (note != null) {
            s.append(' ').append(note);
        }
        return s.toString();
    }
}

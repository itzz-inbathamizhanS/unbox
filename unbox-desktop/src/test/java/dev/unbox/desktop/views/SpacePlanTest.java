package dev.unbox.desktop.views;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ArchiveFormat;
import dev.unbox.core.preflight.PreflightAnalyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SpacePlanTest {
    private static final long GB = 1L << 30;
    private static final long SPARE = SpacePlan.SPARE;

    @Test
    void localClearingComparesAllOutputWithExtraNeeded() {
        SpacePlan p = SpacePlan.local(78 * GB, 80 * GB, 2 * GB + SPARE, 193 * GB, false, List.of(), false);
        assertEquals(80 * GB, p.usualBytes());
        assertEquals(2 * GB, p.unboxBytes());
        assertTrue(p.fits());
        assertEquals("It fits. 191 GB will stay free.", p.headline());
    }

    @Test
    void keepShowsOneAmount() {
        SpacePlan p = SpacePlan.local(9 * GB, 10 * GB, 10 * GB + SPARE, 20 * GB, true, List.of(), false);
        assertEquals(-1, p.usualBytes());
        assertTrue(p.sentence().contains("Needs 10 GB."));
    }

    @Test
    void linkAddsDownloadToOutput() {
        SpacePlan p = SpacePlan.link(196 * GB, 208 * GB, 300 * GB, false);
        assertEquals(404 * GB, p.usualBytes());
        assertEquals(208 * GB, p.unboxBytes());
    }

    @Test
    void unknownSizesAreTheirOwnState() {
        SpacePlan p = SpacePlan.link(196 * GB, -1, 300 * GB, false);
        assertFalse(p.sized());
        assertFalse(p.fits());
        assertEquals("The size isn't listed in this archive, so Unbox can't tell if it fits.", p.headline());
        assertEquals(-1, SpacePlan.link(-1, 5 * GB, GB, false).usualBytes());
    }

    @Test
    void exactFitFits() {
        SpacePlan p = SpacePlan.local(GB, 5 * GB, 5 * GB, 5 * GB, true, List.of(), false);
        assertTrue(p.fits());
        assertEquals(0, p.shortfall());
        assertEquals("It fits. 0 B will stay free.", p.headline());
    }

    @Test
    void notFittingSaysHowMuchToFree() {
        SpacePlan p = SpacePlan.local(40 * GB, 50 * GB, 50 * GB, 20 * GB, true, List.of(), false);
        assertFalse(p.fits());
        assertEquals("It won't fit. Free up 30 GB, or choose a folder on another drive.", p.headline());
        assertTrue(p.fraction(p.unboxBytes()) > p.fraction(p.freeBytes()));
    }

    @Test
    void hugeFreeSpaceClampsTheScale() {
        SpacePlan p = SpacePlan.local(GB, 2 * GB, GB + SPARE, 4000 * GB, false, List.of(), false);
        assertTrue(p.freeBeyondScale());
        assertEquals(8.0 * GB, p.scaleMax());
        assertEquals(0.25, p.fraction(p.usualBytes()), 1e-9);
        assertFalse(SpacePlan.local(GB, 2 * GB, GB + SPARE, 8 * GB, false, List.of(), false).freeBeyondScale());
    }

    @Test
    void zeroSizes() {
        assertFalse(SpacePlan.local(0, 0, 0, 0, false, List.of(), false).sized());
        SpacePlan full = SpacePlan.local(0, GB, GB, 0, false, List.of(), false);
        assertFalse(full.fits());
        assertEquals(0.0, full.fraction(0));
        assertTrue(full.scaleMax() > 0);
        assertTrue(SpacePlan.empty(0).scaleMax() > 0);
    }

    @Test
    void estimatesAndWarningsArePlain() {
        SpacePlan p = SpacePlan.local(9 * GB, 10 * GB, 10 * GB + SPARE, 30 * GB, false, List.of(
                "The output folder is on a different drive than the archive, so ...",
                "Extracted size is only estimated (4.0x the archive size) ...",
                "In-place shrinking cannot be resumed once archive data has been freed: ..."), false);
        assertEquals("It fits. About 20 GB will stay free.", p.headline());
        assertTrue(p.note().startsWith("The output folder is on another drive"));
        assertTrue(p.details().contains("cannot be resumed"));
        assertNull(SpacePlan.plainWarning(List.of("In-place shrinking cannot be resumed")));
        assertEquals(SpacePlan.PASSWORD_NOTE, SpacePlan.local(GB, GB, SPARE, GB, false, List.of(), true).note());
    }

    @Test
    void smallArchivesDontShowTheSpareRoom() {
        SpacePlan p = SpacePlan.local(580_000, 600_000, 20_000 + SPARE, 50 * GB, false, List.of(), false);
        assertEquals(20_000, p.unboxBytes());
        assertTrue(p.usualBytes() > p.unboxBytes());
        assertTrue(p.fits());
        SpacePlan tight = SpacePlan.local(580_000, 600_000, 20_000 + SPARE, SPARE, false, List.of(), false);
        assertFalse(tight.fits());
    }

    @Test
    void clearingCanLeaveMoreFreeThanBefore() {
        SpacePlan p = SpacePlan.local(10 * GB, 4 * GB, SPARE, 20 * GB, false, List.of(), false);
        assertEquals("It fits. 26 GB will be free afterwards.", p.headline());
    }

    @Test
    void anotherDriveGetsNothingBack() {
        SpacePlan p = SpacePlan.local(9 * GB, 10 * GB, 10 * GB + SPARE, 30 * GB, false,
                List.of("The output folder is on a different drive than the archive"), false);
        assertEquals(20 * GB, p.afterBytes());
    }

    @Test
    void pickedFilesCountOnlyThemselves() {
        SpacePlan p = SpacePlan.picked(List.of(
                new ArchiveEntryInfo("small.txt", 1000, 500, false, 0, 0, false),
                new ArchiveEntryInfo("huge.bin", 900 * GB, 800 * GB, false, 0, 0, false)),
                Set.of("small.txt"), 10 * GB, false);
        assertEquals(1000, p.unboxBytes());
        assertTrue(p.fits());
    }

    @Test
    void sharedArchiveNoteMatchesTheRealWarning(@TempDir Path dir) throws Exception {
        Path zip = Files.write(dir.resolve("a.zip"), new byte[]{1});
        List<ArchiveEntryInfo> entries = List.of(new ArchiveEntryInfo("a", 4096, 4096, false, 0, 0, false));
        SpacePlan p = SpacePlan.local(PreflightAnalyzer.analyzeLocal(zip, dir, ArchiveFormat.ZIP, 4096, entries,
                false, true, 1 << 20, List.of(), true), false, false);
        assertTrue(p.note().startsWith("A copy or snapshot uses the same data"), p.note());
        assertEquals(p.freeBytes() - 4096, p.afterBytes());
    }

    /** The plain notes depend on the wording of the core warnings, so check them against real reports. */
    @Test
    void rarNotesMatchTheRealWarnings(@TempDir Path dir) throws Exception {
        Path rar4 = Files.write(dir.resolve("old.rar"), new byte[]{'R', 'a', 'r', '!', 0x1A, 7, 0, 0});
        Path rar5 = Files.write(dir.resolve("new.rar"), new byte[]{'R', 'a', 'r', '!', 0x1A, 7, 1, 0});
        List<ArchiveEntryInfo> entries = List.of(new ArchiveEntryInfo("a", 5_000_000, 4_000_000, false, 0, 0, false));
        SpacePlan old = SpacePlan.local(PreflightAnalyzer.analyzeLocal(rar4, dir, ArchiveFormat.RAR, 4_000_000,
                entries, false), false, false);
        SpacePlan recent = SpacePlan.local(PreflightAnalyzer.analyzeLocal(rar5, dir, ArchiveFormat.RAR, 4_000_000,
                entries, false), false, false);
        assertTrue(old.note().startsWith("RAR archives are deleted only after"), old.note());
        assertTrue(recent.note().startsWith("RAR5 archives are always kept"), recent.note());
        assertEquals(5_000_000, old.unboxBytes());
        assertEquals(4_000_000, old.afterBytes() - old.freeBytes() + 5_000_000);
        assertEquals(-5_000_000, recent.afterBytes() - recent.freeBytes());
    }

    @Test
    void warningsLeaveTheArchiveLineOut() {
        String kept = "The source archive was NOT deleted and is unchanged.";
        assertEquals("", JobRow.warningText(List.of(kept)));
        assertEquals("a", JobRow.warningText(List.of("a", kept)));
        assertTrue(JobRow.warningText(List.of("a", "b", "c", kept)).startsWith("a\nand 2 more"));
    }

    @Test
    void rarNames() {
        assertTrue(Format.isRar("/x/movie.part1.RAR"));
        assertTrue(Format.isRar("C:\\x\\movie.r00"));
        assertFalse(Format.isRar("/x/rar.zip"));
    }
}

package dev.unbox.core.archive;

import com.github.junrar.Archive;
import com.github.junrar.exception.RarException;
import com.github.junrar.rarfile.BaseBlock;
import com.github.junrar.rarfile.EndArcHeader;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.rarfile.MainHeader;
import com.github.junrar.volume.FileVolume;
import com.github.junrar.volume.VolumeHelper;
import dev.unbox.core.fs.ForwardHolePunchingInputStream;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * RAR extractor supporting RAR4 natively via junrar (streaming, and multi-volume sets on disk)
 * and RAR5 detection with optional external 7z/UnRAR fallback if installed.
 */
final class RarHandler {
    private RarHandler() {
    }

    static boolean isRar5(byte[] header) {
        return header != null && header.length >= 8
                && header[0] == 'R' && header[1] == 'a' && header[2] == 'r' && header[3] == '!'
                && (header[4] & 0xFF) == 0x1A && (header[5] & 0xFF) == 0x07
                && (header[6] & 0xFF) == 0x01 && (header[7] & 0xFF) == 0x00;
    }

    /**
     * The volume chain of a RAR4 archive as found on disk.
     *
     * @param endMarked whether every volume carries its end-of-archive block; without it, a cut-off volume can
     *                  silently list fewer files than it held
     */
    record RarSet(List<Path> volumes, List<ArchiveEntryInfo> entries, boolean endMarked) {
    }

    /** A volume of a multi-volume archive is absent, or the given file is not the first one. */
    static final class MissingVolumeException extends IOException {
        MissingVolumeException(String message) {
            super(message);
        }
    }

    static List<ArchiveEntryInfo> listLocal(Path rarPath, String password) throws IOException {
        return scan(rarPath, password).entries();
    }

    /** Reads the headers of every volume, failing before anything is written if one is missing. */
    static RarSet scan(Path firstVolume, String password) throws IOException {
        if (isRar5(readHead(firstVolume))) {
            throw new IOException("RAR5 listing requires external 7z/UnRAR tool on PATH or Program Files.");
        }
        List<Path> volumes = new ArrayList<>();
        List<ArchiveEntryInfo> entries = new ArrayList<>();
        boolean endMarked = true;
        Path volume = firstVolume.toAbsolutePath().normalize();
        while (volume != null) {
            volumes.add(volume);
            try (Archive archive = open(volume, password)) {
                MainHeader main = archive.getMainHeader();
                if (main == null) {
                    throw new IOException("Failed to read RAR archive: no main header in " + volume.getFileName());
                }
                List<FileHeader> files = archive.getFileHeaders();
                if (volumes.size() == 1 && !files.isEmpty() && files.get(0).isSplitBefore()) {
                    throw new MissingVolumeException(volume.getFileName() + " is not the first volume of this RAR archive; "
                            + "open the first one (.part1.rar or .rar). Nothing was modified.");
                }
                for (FileHeader fh : files) {
                    if (!fh.isSplitBefore()) {
                        entries.add(new ArchiveEntryInfo(fh.getFileName(), fh.getFullUnpackSize(), fh.getFullPackSize(),
                                fh.isDirectory(), -1L, fh.getFileCRC(), fh.isEncrypted()));
                    }
                }
                BaseBlock end = archive.getHeaders().stream()
                        .filter(h -> h instanceof EndArcHeader).findFirst().orElse(null);
                endMarked &= end != null;
                boolean continues = (!files.isEmpty() && files.get(files.size() - 1).isSplitAfter())
                        || (end != null && (end.getFlags() & 1) != 0); // EARC_NEXT_VOLUME
                Path next = null;
                if (continues || (end == null && main.isMultiVolume())) {
                    String nextName = VolumeHelper.nextVolumeName(volume.toString(),
                            !main.isNewNumbering() || archive.isOldFormat());
                    next = nextName == null ? null : Path.of(nextName);
                    if (next == null || !Files.isRegularFile(next)) {
                        if (continues) {
                            throw new MissingVolumeException("Missing RAR volume"
                                    + (next == null ? " after " + volume.getFileName() : ": " + next.getFileName())
                                    + ". Nothing was modified.");
                        }
                        next = null;
                    }
                }
                volume = next;
            } catch (RarException e) {
                throw new IOException("Failed to read RAR archive: " + e.getMessage(), e);
            }
        }
        // junrar ignores unreadable headers (for example a wrong password), which then looks like an empty archive
        if (entries.isEmpty() && !endMarked) {
            throw new IOException("No readable entries in " + firstVolume.getFileName()
                    + " (damaged, or wrong password). Nothing was modified.");
        }
        return new RarSet(List.copyOf(volumes), entries, endMarked);
    }

    private static Archive open(Path volume, String password) throws RarException, IOException {
        return password == null || password.isEmpty()
                ? new Archive(volume.toFile())
                : new Archive(volume.toFile(), password);
    }

    /**
     * Extracts a local RAR4 set through junrar's volume support. The volumes are only read: junrar loads the headers
     * of a whole volume before any data, so nothing may be punched while it works.
     */
    static void extractLocal(
            RarSet set,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        Set<String> resumed = ExtractionSupport.completedBefore(journal);
        try (Archive archive = open(set.volumes().get(0), options.password())) {
            while (true) {
                if (control != null) {
                    control.checkpoint();
                }
                FileHeader fh = archive.nextFileHeader();
                if (fh == null) {
                    Path current = ((FileVolume) archive.getVolume()).getFile().toPath().toAbsolutePath().normalize();
                    int index = set.volumes().indexOf(current);
                    if (index < 0 || index + 1 >= set.volumes().size()) {
                        break;
                    }
                    archive.setVolume(archive.getVolumeManager().nextVolume(archive, archive.getVolume()));
                    continue;
                }
                if (!fh.isSplitBefore()) {
                    extractEntry(archive, fh, options, resumed, reporter, control, journalPath, journal, null);
                }
            }
        } catch (RarException e) {
            throw new IOException("RAR extraction error: " + e.getMessage(), e);
        }
    }

    private static void extractEntry(
            Archive archive,
            FileHeader fh,
            UnboxOptions options,
            Set<String> resumed,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            ForwardHolePunchingInputStream holePunchStream
    ) throws IOException, RarException {
        String name = fh.getFileName();
        boolean wanted = ExtractionSupport.isSelected(name, options.selectedEntries());
        Path target = wanted ? UnboxUtils.safeResolve(options.outputDir(), name) : null;
        if (!wanted || ExtractionSupport.alreadyExtracted(resumed, name, target, fh.isDirectory(), fh.getFullUnpackSize())) {
            if (fh.isSolid() && !fh.isDirectory()) {
                archive.extractFile(fh, OutputStream.nullOutputStream()); // later entries depend on its data
            }
            return;
        }
        if (fh.isDirectory()) {
            ExtractionSupport.createDirectories(target, reporter.isDurableOutputs());
        } else {
            reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
            long size = fh.getFullUnpackSize();
            // extractFile, not getInputStream: the latter swallows CRC and volume errors on its own thread
            ExtractionSupport.writeVerified(out -> {
                try {
                    archive.extractFile(fh, out);
                } catch (RarException e) {
                    if (e.getCause() instanceof RuntimeException cancelled) {
                        throw cancelled;
                    }
                    throw new IOException("RAR extraction error in '" + name + "': "
                            + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
                }
            }, target, -1L, size, control, null, reporter, name);
        }
        long freed = holePunchStream != null ? holePunchStream.getBytesFreed() : 0L;
        if (holePunchStream != null) {
            reporter.setArchiveBytesFreedOrSkipped(freed);
        }
        if (journal != null) {
            journal.bytesExtracted = reporter.getBytesExtracted();
        }
        ExtractionSupport.recordEntryDone(journalPath, journal, name, freed);
        reporter.incrementEntriesDone(name, "Extracted " + name);
    }

    /** Remote RAR4: a single volume, read front to back from the network. */
    static void extractStream(
            InputStream stream,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal
    ) throws IOException {
        Set<String> resumed = ExtractionSupport.completedBefore(journal);
        try (Archive archive = options.password() == null || options.password().isEmpty()
                ? new Archive(stream)
                : new Archive(stream, options.password())) {
            if (archive.getMainHeader() != null && archive.getMainHeader().isMultiVolume()) {
                throw new IOException("Multi-volume RAR cannot be streamed; download all volumes and unpack the first one.");
            }
            FileHeader fh;
            while ((fh = archive.nextFileHeader()) != null) {
                if (control != null) {
                    control.checkpoint();
                }
                extractEntry(archive, fh, options, resumed, reporter, control, journalPath, journal, null);
            }
        } catch (RarException e) {
            throw new IOException("RAR extraction error (for RAR5 archives, ensure UnRAR or 7z is installed): " + e.getMessage(), e);
        }
    }

    static void extractRar5WithSystemTool(Path rarPath, Path outputDir, String password) throws IOException {
        String exe = findRar5Extractor();
        if (exe == null) {
            throw new IOException("RAR5 archive detected. Install 7-Zip or WinRAR (UnRAR.exe) to extract RAR5 archives.");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.add("x");
        cmd.add("-y");
        if (password != null && !password.isEmpty()) {
            cmd.add("-p" + password);
        }
        if (exe.toLowerCase().contains("7z")) {
            cmd.add("-o" + outputDir.toAbsolutePath());
            cmd.add(rarPath.toAbsolutePath().toString());
        } else {
            cmd.add(rarPath.toAbsolutePath().toString());
            cmd.add(outputDir.toAbsolutePath() + java.io.File.separator);
        }
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        try {
            int code = process.waitFor();
            if (code != 0) {
                throw new IOException("RAR5 extractor exited with code " + code + ": " + output);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("RAR5 extraction interrupted", e);
        }
    }

    static byte[] readHead(Path path) throws IOException {
        byte[] buf = new byte[16];
        try (InputStream in = Files.newInputStream(path)) {
            int n = in.read(buf);
            if (n <= 0) {
                return new byte[0];
            }
            if (n < buf.length) {
                byte[] trimmed = new byte[n];
                System.arraycopy(buf, 0, trimmed, 0, n);
                return trimmed;
            }
            return buf;
        }
    }

    private static String findRar5Extractor() {
        String[] candidates = {
                "C:\\Program Files\\7-Zip\\7z.exe",
                "C:\\Program Files\\WinRAR\\UnRAR.exe",
                "C:\\Program Files (x86)\\7-Zip\\7z.exe",
                "unrar",
                "7z"
        };
        for (String c : candidates) {
            if (c.contains("\\")) {
                if (Files.isExecutable(Path.of(c))) {
                    return c;
                }
            } else {
                try {
                    Process p = new ProcessBuilder(c).start();
                    p.destroyForcibly();
                    return c;
                } catch (IOException ignored) {
                }
            }
        }
        return null;
    }
}

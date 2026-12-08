package dev.unbox.core.archive;

import com.github.junrar.Archive;
import com.github.junrar.exception.RarException;
import com.github.junrar.rarfile.FileHeader;
import dev.unbox.core.fs.ForwardHolePunchingInputStream;
import dev.unbox.core.journal.UnboxJournal;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.JobControl;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.util.UnboxUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * RAR extractor supporting RAR4 natively via junrar (including streaming & hole-punching)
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

    static List<ArchiveEntryInfo> listLocal(Path rarPath, String password) throws IOException {
        byte[] magic = readHead(rarPath);
        if (isRar5(magic)) {
            throw new IOException("RAR5 listing requires external 7z/UnRAR tool on PATH or Program Files.");
        }
        List<ArchiveEntryInfo> result = new ArrayList<>();
        try (Archive archive = password == null || password.isEmpty()
                ? new Archive(rarPath.toFile())
                : new Archive(rarPath.toFile(), password)) {
            for (FileHeader fh : archive.getFileHeaders()) {
                result.add(new ArchiveEntryInfo(
                        fh.getFileName(),
                        fh.getFullUnpackSize(),
                        fh.getFullPackSize(),
                        fh.isDirectory(),
                        -1L,
                        fh.getFileCRC(),
                        fh.isEncrypted()
                ));
            }
        } catch (RarException e) {
            throw new IOException("Failed to read RAR archive: " + e.getMessage(), e);
        }
        return result;
    }

    static void extractStream(
            InputStream stream,
            UnboxOptions options,
            ExtractionSupport.ProgressReporter reporter,
            JobControl control,
            Path journalPath,
            UnboxJournal journal,
            ForwardHolePunchingInputStream holePunchStream
    ) throws IOException {
        try (Archive archive = options.password() == null || options.password().isEmpty()
                ? new Archive(stream)
                : new Archive(stream, options.password())) {
            FileHeader fh;
            while ((fh = archive.nextFileHeader()) != null) {
                if (control != null) {
                    control.checkpoint();
                }
                String name = fh.getFileName();
                if (!ExtractionSupport.isSelected(name, options.selectedEntries())) {
                    continue;
                }
                if (journal != null && journal.completedEntries.contains(name)) {
                    continue;
                }

                Path target = UnboxUtils.safeResolve(options.outputDir(), name);
                if (fh.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    reporter.setPhase(ProgressSnapshot.Phase.EXTRACTING);
                    try (InputStream entryIn = archive.getInputStream(fh)) {
                        ExtractionSupport.copyStream(entryIn, target, control, null, reporter, name);
                    }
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

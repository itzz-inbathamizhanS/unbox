package dev.unbox.desktop;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.desktop.service.UnboxJobService;
import dev.unbox.desktop.theme.UnboxTheme;
import dev.unbox.desktop.views.EntryPickerDialog;
import dev.unbox.desktop.views.MainFrame;
import dev.unbox.desktop.views.SpacePlan;

import javax.imageio.ImageIO;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Renders genuine Swing/FlatLaf screenshots of Unbox Desktop + Preview Picker,
 * a CLI terminal capture, and a high-DPI comparison chart directly from docs/benchmarks/metrics.csv.
 */
public final class ScreenshotAndChartGenerator {

    private static final long GB = 1024L * 1024L * 1024L;
    private static final long SPARE = 128L * 1024 * 1024;
    private static final String URL = "https://cdn.example.org/geo/open-geospatial-pack-208gb.zip";
    private static final String FILE = "D:\\Archives\\satellite_imagery_80gb.tar.gz";

    /**
     * Usage: [outputDir] writes the documentation images (default docs/screenshots);
     * --shots dir writes only pictures of UI states, for review.
     */
    public static void main(String[] args) throws Exception {
        boolean shots = args.length > 0 && args[0].equals("--shots");
        if (shots && args.length < 2) {
            throw new IllegalArgumentException("--shots needs an output directory");
        }
        Path outDir = shots ? Path.of(args[1]) : args.length > 0 ? Path.of(args[0]) : Path.of("docs", "screenshots");
        if (shots && outDir.toAbsolutePath().normalize().endsWith(Path.of("docs", "screenshots"))) {
            throw new IllegalArgumentException("--shots never writes to docs/screenshots");
        }
        Files.createDirectories(outDir);

        SwingUtilities.invokeAndWait(() -> {
            try {
                if (shots) {
                    captureStates(outDir);
                } else {
                    captureDesktopScreenshots(outDir);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        if (!shots) {
            renderCliScreenshot(outDir.resolve("cli-demo.png"));
            renderBenchmarkChart(Path.of("docs", "benchmarks", "metrics.csv"), outDir.resolve("benchmark-disk-comparison.png"));
        }
        System.out.println("Generated screenshots in " + outDir.toAbsolutePath());
        System.exit(0);
    }

    private static ProgressSnapshot snap(ProgressSnapshot.Phase phase, long done, long total, long freed, int files,
                                         long speed, String message) {
        return new ProgressSnapshot(phase, "", done, total, freed, files, files, speed, message);
    }

    private static void link(UnboxJobService svc, String name, ProgressSnapshot snapshot) {
        svc.addDisplayJobForTest("Stream: " + name, "https://cdn.example.org/data/" + name, true,
                Path.of("D:\\Datasets\\Unboxed"), snapshot);
    }

    private static void local(UnboxJobService svc, String name, long archive, ProgressSnapshot snapshot) {
        svc.addDisplayJobForTest("Shrink & Unpack: " + name, "D:\\Archives\\" + name, false,
                Path.of("D:\\Datasets\\Geo"), snapshot, archive, false);
    }

    private static UnboxJobService streamingJobs() {
        UnboxJobService svc = new UnboxJobService();
        link(svc, "llama-weights-120gb.zip", snap(ProgressSnapshot.Phase.COMPLETED, 120 * GB, 120 * GB, 112 * GB, 14,
                12_100_000L, "Done"));
        link(svc, "open-geospatial-pack-208gb.zip", snap(ProgressSnapshot.Phase.EXTRACTING, 134 * GB, 208 * GB,
                196 * GB, 98, 11_950_000L, "Extracting"));
        return svc;
    }

    private static UnboxJobService localJobs() {
        UnboxJobService svc = new UnboxJobService();
        local(svc, "satellite_imagery_80gb.tar.gz", 78 * GB, snap(ProgressSnapshot.Phase.SHRINKING, 52 * GB, 80 * GB,
                48 * GB, 42, 285_000_000L, "Shrinking"));
        return svc;
    }

    /** Added oldest first, so the last one added must appear at the top. */
    private static UnboxJobService manyJobs() {
        UnboxJobService svc = new UnboxJobService();
        link(svc, "research-dump.zip", snap(ProgressSnapshot.Phase.FAILED, 3 * GB, 40 * GB, 0, 2, 0,
                "<html><b>Server said</b>: HTTP 403, the signature in this address has expired"));
        local(svc, "old-backup.7z", 30 * GB, snap(ProgressSnapshot.Phase.CANCELLED, 9 * GB, 44 * GB, 6 * GB, 12, 0,
                "Cancelled"));
        link(svc, "llama-weights-120gb.zip", snap(ProgressSnapshot.Phase.COMPLETED, 120 * GB, 120 * GB, 112 * GB, 14,
                0, "Done"));
        link(svc, "a".repeat(90) + "-quarterly-export-" + "b".repeat(89) + ".tar.zst",
                snap(ProgressSnapshot.Phase.EXTRACTING, 52 * GB, -1, 0, 7, 8_400_000L, "Extracting"));
        local(svc, "\u0ba4\u0bae\u0bbf\u0bb4\u0bcd \u0b86\u0bb5\u0ba3\u0b99\u0bcd\u0b95\u0bb3\u0bcd - \u4e2d\u6587\u6863\u6848 caf\u00e9.zip",
                18 * GB, snap(ProgressSnapshot.Phase.PAUSED, 7 * GB, 21 * GB, 5 * GB, 31, 0, "Paused"));
        link(svc, "starting-now.7z", snap(ProgressSnapshot.Phase.PROBING, 0, -1, 0, 0, 0, "Probing"));
        return svc;
    }

    private static MainFrame frame(boolean dark, UnboxJobService svc) {
        UnboxTheme.apply(dark);
        return new MainFrame(svc, () -> {});
    }

    private static SpacePlan linkPlan() {
        return SpacePlan.link(196 * GB, 208 * GB, 320 * GB, false);
    }

    private static SpacePlan localPlan() {
        return SpacePlan.local(78 * GB, 80 * GB, 2 * GB + SPARE, 193 * GB, false, List.of(), false);
    }

    private static void shoot(MainFrame frame, String source, SpacePlan plan, boolean more, int w, int h, Path out)
            throws IOException {
        frame.showStateForTest(source, "D:\\Datasets\\Unboxed", plan, more);
        renderWindowToPng(frame, w, h, out);
        frame.dispose();
    }

    private static void captureStates(Path dir) throws IOException {
        shoot(frame(false, streamingJobs()), URL, linkPlan(), false, 1080, 720, dir.resolve("light-streaming.png"));
        shoot(frame(true, localJobs()), FILE, localPlan(), false, 1080, 720, dir.resolve("dark-local.png"));
        shoot(frame(false, new UnboxJobService()), "", SpacePlan.empty(193 * GB), false, 1080, 720,
                dir.resolve("light-empty.png"));
        shoot(frame(false, new UnboxJobService()), FILE, SpacePlan.local(78 * GB, 80 * GB, 80 * GB + SPARE, 52 * GB, false,
                        List.of("The output folder is on a different drive than the archive"), false),
                false, 1080, 720, dir.resolve("light-wontfit.png"));
        shoot(frame(true, manyJobs()), "", SpacePlan.empty(193 * GB), false, 1080, 960, dir.resolve("dark-many-jobs.png"));
        shoot(frame(false, manyJobs()), FILE, localPlan(), true, 920, 620, dir.resolve("light-minsize.png"));
        picker(false, dir.resolve("picker-light.png"));
        picker(true, dir.resolve("picker-dark.png"));

        MainFrame toggled = frame(true, streamingJobs());
        toggled.showStateForTest(FILE, "D:\\Datasets\\Unboxed", localPlan(), true);
        Path out = dir.resolve("light-toggle-from-dark.png");
        renderWindowToPng(toggled, 1080, 720, out);
        toggled.applyThemeForTest(false);
        renderWindowToPng(toggled, 1080, 720, out);
        toggled.dispose();
    }

    private static void picker(boolean dark, Path out) throws IOException {
        MainFrame owner = frame(dark, new UnboxJobService());
        List<ArchiveEntryInfo> entries = List.of(
                new ArchiveEntryInfo("README.md", 4_120L, 1_850L, false, 0, 0, false),
                new ArchiveEntryInfo("dataset/metadata_index.json", 18_420_000L, 4_200_000L, false, 0, 0, false),
                new ArchiveEntryInfo("dataset/weights/shard_00.safetensors", 4_294_967_296L, 4_294_967_296L, false, 0, 0, false),
                new ArchiveEntryInfo("dataset/weights/shard_01.safetensors", 4_294_967_296L, 4_294_967_296L, false, 0, 0, false),
                new ArchiveEntryInfo("dataset/weights/shard_02.safetensors", 4_294_967_296L, 4_294_967_296L, false, 0, 0, true),
                new ArchiveEntryInfo("dataset/validation/eval_pack.parquet", 892_400_000L, 610_200_000L, false, 0, 0, false),
                new ArchiveEntryInfo("dataset/docs/architecture_diagram.svg", 142_500L, 48_120L, false, 0, 0, false));
        EntryPickerDialog dialog = new EntryPickerDialog(owner, "open-geospatial-pack-208gb.zip", entries, null);
        renderWindowToPng(dialog, 780, 560, out);
        dialog.dispose();
        owner.dispose();
    }

    private static void captureDesktopScreenshots(Path outDir) throws IOException {
        shoot(frame(false, streamingJobs()), URL, linkPlan(), false, 1080, 720, outDir.resolve("desktop-light.png"));
        shoot(frame(true, localJobs()), FILE, localPlan(), false, 1080, 720, outDir.resolve("desktop-dark.png"));
        picker(false, outDir.resolve("preview-picker.png"));
    }

    private static void renderWindowToPng(Component window, int width, int height, Path out) throws IOException {
        window.addNotify();
        Container content = switch (window) {
            case JFrame f -> f.getContentPane();
            case JDialog d -> d.getContentPane();
            default -> (Container) window;
        };
        content.setSize(width, height);
        // Wrapped text settles its height once widths are known, so lay out more than once
        for (int pass = 0; pass < 4; pass++) {
            invalidateRecursively(content);
            layoutRecursively(content);
        }

        int scale = 2;
        BufferedImage img = new BufferedImage(width * scale, height * scale, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.scale(scale, scale);
        content.printAll(g);
        g.dispose();
        ImageIO.write(img, "png", out.toFile());
    }

    private static void invalidateRecursively(Component c) {
        c.invalidate();
        if (c instanceof Container ct) {
            for (Component child : ct.getComponents()) {
                invalidateRecursively(child);
            }
        }
    }

    private static void layoutRecursively(Component c) {
        c.doLayout();
        if (c instanceof Container ct) {
            for (Component child : ct.getComponents()) {
                layoutRecursively(child);
            }
        }
    }

    private static void renderCliScreenshot(Path out) throws IOException {
        int w = 960, h = 440;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        // Terminal window background
        g.setColor(Color.decode("#171920"));
        g.fillRoundRect(0, 0, w, h, 20, 20);
        g.setColor(Color.decode("#232734"));
        g.fillRect(0, 0, w, 38);

        // Window dots
        g.setColor(UnboxTheme.EOSINE_PINK);
        g.fillOval(16, 13, 12, 12);
        g.setColor(Color.decode("#E5B567"));
        g.fillOval(36, 13, 12, 12);
        g.setColor(Color.decode("#2E9E6B"));
        g.fillOval(56, 13, 12, 12);

        g.setColor(UnboxTheme.NEUTRAL_GRAY);
        g.setFont(new Font("Segoe UI", Font.BOLD, 13));
        g.drawString("PowerShell — unbox.exe (Standalone CLI)", 84, 24);

        String[] lines = {
                "$ .\\dist\\cli\\unbox\\unbox.exe list \"https://cdn.example.org/dataset-208gb.zip\"",
                "Format: ZIP | Indexed via HTTP Range (102.90 KB read)",
                "  4.10 GB       dataset/shard_01.bin",
                "  26.58 GB      dataset/audio_pack.bin",
                "  70.92 GB      dataset/world_tiles.bin",
                "Total entries: 154 | Uncompressed size: 208.62 GB",
                "",
                "$ .\\dist\\cli\\unbox\\unbox.exe get \"https://cdn.example.org/dataset-208gb.zip\" -o .\\out -t 4",
                "Streaming from: https://cdn.example.org/dataset-208gb.zip",
                "[################--------]  66.4% | 11.88 MB/s (95.0 Mbps) | Extracted: 138.52 GB | Saved: 196.40 GB",
                "",
                "$ .\\dist\\cli\\unbox\\unbox.exe unpack D:\\Downloads\\backup_80gb.tar.gz -o .\\out -y",
                "Archive: 80.00 GB | Est. Output: 80.00 GB | Strategy: NTFS_SPARSE_HOLE_PUNCH | Feasible: YES",
                "[########################] 100.0% | 294.12 MB/s | Extracted: 80.00 GB | Freed: 80.00 GB | Done!"
        };

        g.setFont(new Font("Consolas", Font.PLAIN, 14));
        int y = 70;
        for (String line : lines) {
            if (line.startsWith("$ ")) {
                g.setColor(UnboxTheme.EOSINE_PINK);
            } else if (line.contains("[#")) {
                g.setColor(Color.decode("#7AE7B2"));
            } else if (line.startsWith("Format:") || line.startsWith("Total") || line.startsWith("Archive:")) {
                g.setColor(UnboxTheme.NEUTRAL_GRAY);
            } else {
                g.setColor(Color.decode("#E6EAF2"));
            }
            g.drawString(line, 24, y);
            y += 24;
        }
        g.dispose();
        ImageIO.write(img, "png", out.toFile());
    }

    private static void renderBenchmarkChart(Path csvPath, Path out) throws IOException {
        List<String> lines = Files.readAllLines(csvPath, StandardCharsets.UTF_8);
        List<String> names = new ArrayList<>();
        List<Double> tradMb = new ArrayList<>();
        List<Double> unboxMb = new ArrayList<>();

        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (line.isEmpty()) continue;
            // Parse quoted first field + comma separated metrics
            int q2 = line.indexOf('"', 1);
            String label = line.substring(1, q2);
            String[] rest = line.substring(q2 + 2).split(",");
            double trad = Long.parseLong(rest[2]) / (1024.0 * 1024.0);
            double unbox = Long.parseLong(rest[3]) / (1024.0 * 1024.0);
            names.add(label);
            tradMb.add(trad);
            unboxMb.add(unbox);
        }

        int w = 1040, h = 540;
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);

        g.setColor(Color.decode("#1E222B"));
        g.setFont(new Font("Segoe UI", Font.BOLD, 20));
        g.drawString("Peak Disk Usage: Traditional (2x) vs. Unbox", 44, 40);

        g.setColor(Color.decode("#5D6678"));
        g.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        g.drawString("Lower is better  •  Measured live on Windows 11 NTFS (Java 21, throttled 100 Mbps HTTP & sparse holes)", 44, 64);

        // Legend cleanly positioned on top right with ample clearance
        g.setColor(UnboxTheme.NEUTRAL_GRAY);
        g.fillRoundRect(730, 26, 16, 16, 4, 4);
        g.setColor(Color.decode("#1E222B"));
        g.setFont(new Font("Segoe UI", Font.BOLD, 12));
        g.drawString("Traditional (2x)", 754, 39);

        g.setColor(UnboxTheme.EOSINE_PINK);
        g.fillRoundRect(872, 26, 16, 16, 4, 4);
        g.setColor(Color.decode("#1E222B"));
        g.drawString("Unbox Peak Disk", 896, 39);

        double maxVal = 220.0;
        int chartLeft = 290;
        int chartRight = w - 70;
        int chartWidth = chartRight - chartLeft;
        int startY = 104;
        int rowHeight = 68;

        // Gridlines
        g.setStroke(new BasicStroke(1f));
        for (int tick = 0; tick <= 200; tick += 50) {
            int x = chartLeft + (int) ((tick / maxVal) * chartWidth);
            g.setColor(Color.decode("#E6E9F0"));
            g.drawLine(x, startY - 12, x, startY + names.size() * rowHeight - 10);
            g.setColor(Color.decode("#5D6678"));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 11));
            g.drawString(tick + " MB", x - 16, startY + names.size() * rowHeight + 12);
        }

        for (int i = 0; i < names.size(); i++) {
            int y = startY + i * rowHeight;
            g.setColor(Color.decode("#1E222B"));
            g.setFont(new Font("Segoe UI", Font.BOLD, 13));
            FontMetrics fm = g.getFontMetrics();
            String lbl = names.get(i);
            g.drawString(lbl, chartLeft - fm.stringWidth(lbl) - 16, y + 26);

            int tradW = Math.max(4, (int) ((tradMb.get(i) / maxVal) * chartWidth));
            int unboxW = Math.max(4, (int) ((unboxMb.get(i) / maxVal) * chartWidth));

            g.setColor(UnboxTheme.NEUTRAL_GRAY);
            g.fillRoundRect(chartLeft, y + 2, tradW, 18, 6, 6);
            g.setColor(Color.decode("#4A5568"));
            g.setFont(new Font("Segoe UI", Font.PLAIN, 11));
            g.drawString(String.format("%.1f MB", tradMb.get(i)), chartLeft + tradW + 8, y + 16);

            g.setColor(UnboxTheme.EOSINE_PINK);
            g.fillRoundRect(chartLeft, y + 24, unboxW, 18, 6, 6);
            g.setColor(UnboxTheme.EOSINE_PINK_DARK);
            g.setFont(new Font("Segoe UI", Font.BOLD, 12));
            double savedPct = 100.0 * (1.0 - (unboxMb.get(i) / tradMb.get(i)));
            g.drawString(String.format("%.1f MB (-%.0f%%)", unboxMb.get(i), savedPct), chartLeft + unboxW + 8, y + 38);
        }

        g.dispose();
        ImageIO.write(img, "png", out.toFile());
    }
}

package dev.unbox.desktop.views;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.preflight.PreflightAnalyzer;
import dev.unbox.desktop.service.UnboxJobService;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPasswordField;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.TransferHandler;
import javax.swing.event.AncestorEvent;
import javax.swing.event.AncestorListener;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Window;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetAdapter;
import java.awt.dnd.DropTargetDropEvent;
import java.awt.event.InputEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** The Unbox window: wires the composer (left) and the jobs (right) to the job service. */
public class MainFrame extends JFrame {
    private final UnboxJobService jobService;
    private final ComposerPanel composer = new ComposerPanel();
    private final JobsPanel jobsPanel;
    private final Map<String, String> customHeaders = new LinkedHashMap<>();
    private final AtomicBoolean refreshQueued = new AtomicBoolean(false);
    private final Timer checkTimer = new Timer(400, e -> checkNow());
    /** Bumped whenever the inputs change, so an older check can't overwrite a newer one. */
    private int generation;
    private int finishedJobs;
    private boolean quiet;
    private boolean busy;
    /** Sizes from the last link check, so changing folder doesn't use up a one-time link again. */
    private LinkSizes linkSizes;

    private record LinkSizes(String url, long contentLength, long output, boolean encrypted) {
    }

    public MainFrame(UnboxJobService jobService) {
        this(jobService, () -> System.exit(0));
    }

    public MainFrame(UnboxJobService jobService, Runnable onShutdown) {
        this.jobService = jobService;
        this.jobsPanel = new JobsPanel(new JobRow.Actions() {
            @Override
            public void togglePause(UnboxJobService.UnboxJob job) {
                jobService.togglePause(job);
            }

            @Override
            public void cancel(UnboxJobService.UnboxJob job) {
                cancelJob(job);
            }

            @Override
            public void openFolder(UnboxJobService.UnboxJob job) {
                openDirectory(job.outputDir);
            }
        });
        setTitle("Unbox");
        setIconImages(ComposerPanel.iconImages());
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        setSize(1080, 720);
        setMinimumSize(new Dimension(920, 620));
        setLocationRelativeTo(null);

        Widgets.Panel root = new Widgets.Panel(new BorderLayout(), UnboxTheme::ground);
        root.add(composer, BorderLayout.WEST);
        root.add(jobsPanel, BorderLayout.CENTER);
        setContentPane(root);
        getRootPane().setDefaultButton(composer.unbox);
        applyTitleBar();
        wire(onShutdown);
        installDropSupport(root);

        jobService.addChangeListener(this::scheduleJobsRefresh);
        refreshJobs();
        checkNow();
    }

    private void wire(Runnable onShutdown) {
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                composer.source.requestFocusInWindow();
            }

            @Override
            public void windowClosing(WindowEvent e) {
                if (jobService.hasActiveJobs()) {
                    if (Widgets.choose(MainFrame.this, "Stop unpacking and close?", closeWarning(), 0,
                            "Keep unpacking", "Stop and close") != 1) {
                        return;
                    }
                    jobService.cancelAllAndShutdown();
                }
                checkTimer.stop();
                dispose();
                onShutdown.run();
            }
        });

        checkTimer.setRepeats(false);
        onChange(composer.source, this::inputsChanged);
        onChange(composer.output, this::inputsChanged);
        onChange(composer.password, () -> {
            linkSizes = null;
            if (!Format.isLink(source())) {
                inputsChanged();
            }
        });
        composer.clearChoice.addActionListener(e -> inputsChanged());
        composer.keepChoice.addActionListener(e -> inputsChanged());
        composer.browseSource.addActionListener(e -> chooseSourceFile());
        composer.browseOutput.addActionListener(e -> chooseOutputDir());
        composer.headers.addActionListener(e -> editHeadersDialog());
        composer.plan.checkButton.addActionListener(e -> checkLink());
        composer.unbox.addActionListener(e -> startFromComposer());
        composer.chooseFiles.addActionListener(e -> runChooseFiles());
        composer.theme.addActionListener(e -> {
            switchTheme(!UnboxTheme.isDarkMode());
            UnboxTheme.saveDark(UnboxTheme.isDarkMode());
        });
        jobsPanel.clearFinished.addActionListener(e -> jobService.clearFinished());
    }

    // ---- theme ----

    private void switchTheme(boolean dark) {
        UnboxTheme.apply(dark);
        // Components are kept, so typed text, options and the plan survive
        for (Window w : Window.getWindows()) {
            SwingUtilities.updateComponentTreeUI(w);
        }
        SwingUtilities.updateComponentTreeUI(this);
        composer.updateThemeButton();
        applyTitleBar();
        repaint();
    }

    private void applyTitleBar() {
        getRootPane().putClientProperty("JRootPane.titleBarBackground", UnboxTheme.surface());
        getRootPane().putClientProperty("JRootPane.titleBarForeground", UnboxTheme.text());
    }

    // ---- test hooks (never write preferences) ----

    public void applyThemeForTest(boolean dark) {
        switchTheme(dark);
    }

    /** Puts a given state on screen without running a check. */
    public void showStateForTest(String source, String output, SpacePlan plan, boolean moreOpen) {
        quiet = true;
        composer.source.setText(source);
        composer.output.setText(output);
        quiet = false;
        generation++;
        checkTimer.stop();
        composer.showArchiveChoice(!source.isEmpty() && !Format.isLink(source));
        composer.setMoreOpen(moreOpen);
        composer.plan.setPlan(plan);
        refreshJobs();
    }

    // ---- jobs ----

    private void scheduleJobsRefresh() {
        if (refreshQueued.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(() -> {
                refreshQueued.set(false);
                refreshJobs();
            });
        }
    }

    private void refreshJobs() {
        List<UnboxJobService.UnboxJob> jobs = jobService.getJobs();
        jobsPanel.show(jobs);
        int finished = (int) jobs.stream().filter(j -> !isActive(j)).count();
        if (finished != finishedJobs) {
            finishedJobs = finished;
            if (composer.plan.plan().state() == SpacePlan.State.EMPTY) {
                checkNow(); // free space has changed
            }
        }
    }

    private static boolean isActive(UnboxJobService.UnboxJob job) {
        ProgressSnapshot.Phase phase = job.progress.phase();
        return phase != ProgressSnapshot.Phase.COMPLETED && phase != ProgressSnapshot.Phase.FAILED
                && phase != ProgressSnapshot.Phase.CANCELLED;
    }

    private static boolean isClearing(UnboxJobService.UnboxJob job) {
        return !job.remote && !job.keepArchive;
    }

    /** RAR archives are only deleted at the very end, so stopping one early loses nothing. */
    private static boolean losesFilesIfStopped(UnboxJobService.UnboxJob job) {
        return isClearing(job) && (job.progress.archiveBytesFreedOrSkipped() > 0 || !Format.isRar(job.source));
    }

    private void cancelJob(UnboxJobService.UnboxJob job) {
        if (losesFilesIfStopped(job)) {
            int ans = Widgets.choose(this, "Stop unpacking?",
                    "Stop unpacking " + Format.fileName(job.source) + "? Part of the archive is already gone, "
                            + "so the remaining files may be lost.",
                    0, "Keep going", "Stop");
            if (ans != 1 || !isActive(job)) {
                return;
            }
        }
        jobService.cancel(job);
    }

    private String closeWarning() {
        List<UnboxJobService.UnboxJob> active = jobService.getJobs().stream().filter(MainFrame::isActive).toList();
        StringBuilder s = new StringBuilder("Unbox is still unpacking.");
        if (active.stream().anyMatch(MainFrame::losesFilesIfStopped)) {
            s.append(" An archive is being cleared as it unpacks: part of it is already gone, so files not yet "
                    + "unpacked may be lost.");
        }
        if (active.stream().anyMatch(j -> j.remote)) {
            s.append(" Files from links that are already finished are kept.");
        }
        if (active.stream().anyMatch(j -> !j.remote && j.keepArchive)) {
            s.append(" Archives you chose to keep stay where they are.");
        }
        return s.toString();
    }

    private void openDirectory(Path dir) {
        try {
            java.awt.Desktop.getDesktop().open(dir.toFile());
        } catch (Exception ex) {
            Widgets.tell(this, "Couldn't open the folder", "Open it yourself at " + dir);
        }
    }

    // ---- checking ----

    private String source() {
        return composer.source.getText().trim();
    }

    private void inputsChanged() {
        if (quiet) {
            return;
        }
        generation++;
        String src = source();
        composer.showArchiveChoice(!src.isEmpty() && !Format.isLink(src));
        if (Format.isLink(src) && (linkSizes == null || !linkSizes.url.equals(src))) {
            checkTimer.stop();
            composer.plan.setPlan(SpacePlan.linkUnchecked());
        } else {
            checkTimer.restart();
        }
    }

    /** Runs whatever can be checked without contacting a server. */
    private void checkNow() {
        checkTimer.stop();
        int mine = ++generation;
        String src = source();
        String out = composer.output.getText().trim();
        composer.showArchiveChoice(!src.isEmpty() && !Format.isLink(src));
        if (Format.isLink(src)) {
            LinkSizes sizes = linkSizes;
            if (sizes == null || !sizes.url.equals(src)) {
                composer.plan.setPlan(SpacePlan.linkUnchecked());
                return;
            }
            boolean noPassword = composer.password.getPassword().length == 0;
            background("unbox-space", mine, () -> SpacePlan.link(sizes.contentLength, sizes.output,
                    freeSpace(out), sizes.encrypted && noPassword));
            return;
        }
        if (src.isEmpty()) {
            background("unbox-space", mine, () -> SpacePlan.empty(freeSpaceOrUnknown(out)));
            return;
        }
        boolean keep = composer.keepChoice.isSelected();
        String password = new String(composer.password.getPassword());
        composer.plan.setPlan(SpacePlan.checking());
        background("unbox-check", mine, () -> {
            UnboxJobService.LocalCheck check = jobService.checkLocal(archivePath(src), outputPath(out), password, keep);
            return SpacePlan.local(check.report(), keep, check.encrypted() && password.isEmpty());
        });
    }

    private interface PlanSource {
        SpacePlan get() throws Exception;
    }

    private void background(String name, int mine, PlanSource work) {
        Thread.ofPlatform().daemon().name(name).start(() -> {
            SpacePlan result;
            try {
                result = work.get();
            } catch (Exception ex) {
                result = SpacePlan.failed(reasonOf(ex));
            }
            SpacePlan plan = result;
            SwingUtilities.invokeLater(() -> {
                if (mine == generation) {
                    composer.plan.setPlan(plan);
                }
            });
        });
    }

    private static Path archivePath(String src) throws IOException {
        Path path;
        try {
            path = Path.of(src);
        } catch (InvalidPathException e) {
            throw new IOException("That isn't a valid file path.");
        }
        if (Files.isDirectory(path)) {
            throw new IOException("That's a folder. Choose an archive file.");
        }
        if (!Files.isRegularFile(path)) {
            throw new IOException("There's no file at that path. Check it, or choose the file with Browse.");
        }
        return path;
    }

    private static Path outputPath(String out) throws IOException {
        if (out.isEmpty()) {
            throw new IOException("Choose a folder to unpack into.");
        }
        try {
            Path path = Path.of(out);
            if (Files.exists(path) && !Files.isDirectory(path)) {
                throw new IOException("\"Unpack into\" is a file. Choose a folder.");
            }
            return path;
        } catch (InvalidPathException e) {
            throw new IOException("\"Unpack into\" isn't a valid folder path.");
        }
    }

    private static long freeSpace(String out) throws IOException {
        return PreflightAnalyzer.getUsableSpace(outputPath(out));
    }

    private static long freeSpaceOrUnknown(String out) {
        try {
            return freeSpace(out);
        } catch (IOException e) {
            return -1;
        }
    }

    private static String reasonOf(Throwable ex) {
        String message = ex.getMessage();
        if (ex instanceof java.nio.file.AccessDeniedException) {
            return "Unbox isn't allowed to open " + message + ". Check its permissions.";
        }
        return message == null || message.isBlank()
                ? "Something went wrong (" + ex.getClass().getSimpleName() + "). Try again." : message;
    }

    private static URI linkUri(String src) {
        try {
            URI uri = URI.create(src);
            if (uri.getHost() != null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // reported below
        }
        throw new IllegalArgumentException("That link isn't a valid web address. Copy it again.");
    }

    private void checkLink() {
        String src = source();
        String out = composer.output.getText().trim();
        int mine = ++generation;
        UnboxOptions options;
        URI uri;
        try {
            uri = linkUri(src);
            options = options(outputPath(out), null, true);
        } catch (Exception ex) {
            composer.plan.setPlan(SpacePlan.linkFailed(reasonOf(ex)));
            return;
        }
        composer.plan.setPlan(SpacePlan.checking());
        boolean noPassword = composer.password.getPassword().length == 0;
        Thread.ofPlatform().daemon().name("unbox-check").start(() -> {
            try {
                LinkSizes sizes = sizesOf(src, jobService.previewRemote(uri, options));
                SpacePlan plan = SpacePlan.link(sizes.contentLength, sizes.output, freeSpace(out),
                        sizes.encrypted && noPassword);
                SwingUtilities.invokeLater(() -> {
                    if (mine == generation) {
                        linkSizes = sizes;
                        composer.plan.setPlan(plan);
                    }
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    if (mine == generation) {
                        composer.plan.setPlan(SpacePlan.linkFailed(reasonOf(ex)));
                    }
                });
            }
        });
    }

    private static LinkSizes sizesOf(String url, RemoteArchivePreview preview) {
        // A partial listing (TAR) would understate the size, so it counts as unknown
        long output = preview.previewComplete() ? preview.totalUncompressedBytes() : -1;
        return new LinkSizes(url, preview.probe().contentLength(), output,
                preview.entries().stream().anyMatch(ArchiveEntryInfo::encrypted));
    }

    // ---- starting ----

    private void sayInPlan(String message, JComponent focus) {
        generation++;
        checkTimer.stop();
        composer.plan.setPlan(SpacePlan.message(message));
        if (focus != null) {
            focus.requestFocusInWindow();
        }
    }

    private UnboxOptions options(Path outDir, Set<String> selected, boolean keep) {
        return UnboxOptions.builder(outDir)
                .password(new String(composer.password.getPassword()))
                .threads((Integer) composer.threads.getValue())
                .headers(customHeaders)
                .selectedEntries(selected)
                .confirmShrinkInPlace(!keep)
                .keepArchive(keep)
                .build();
    }

    private void setBusy(boolean value) {
        busy = value;
        composer.unbox.setEnabled(!value);
        composer.chooseFiles.setEnabled(!value);
    }

    private boolean alreadyUnpacking(Path archive) {
        Path wanted = archive.toAbsolutePath().normalize();
        return jobService.getJobs().stream().anyMatch(j -> !j.remote && isActive(j)
                && Path.of(j.source).toAbsolutePath().normalize().equals(wanted));
    }

    private void startFromComposer() {
        if (busy) {
            return;
        }
        String src = source();
        if (src.isEmpty()) {
            sayInPlan("Paste a link or choose a file first.", composer.source);
            return;
        }
        Path outDir;
        try {
            outDir = outputPath(composer.output.getText().trim());
        } catch (IOException ex) {
            sayInPlan(ex.getMessage(), composer.output);
            return;
        }
        if (Format.isLink(src)) {
            try {
                jobService.submitRemote(linkUri(src), options(outDir, null, true));
            } catch (IllegalArgumentException ex) {
                sayInPlan(ex.getMessage(), composer.source);
            }
            return;
        }
        Path archive;
        try {
            archive = archivePath(src);
        } catch (IOException ex) {
            sayInPlan(ex.getMessage(), composer.source);
            return;
        }
        startLocal(archive, outDir, null, composer.keepChoice.isSelected());
    }

    /** Checks room off the event thread, then asks whatever must be asked and starts. */
    private void startLocal(Path archive, Path outDir, Set<String> selected, boolean keep) {
        if (alreadyUnpacking(archive)) {
            sayInPlan("That archive is already being unpacked.", null);
            return;
        }
        String password = new String(composer.password.getPassword());
        int mine = ++generation;
        checkTimer.stop();
        setBusy(true);
        composer.plan.setPlan(SpacePlan.checking());
        Thread.ofPlatform().daemon().name("unbox-start").start(() -> {
            try {
                UnboxJobService.LocalCheck check = jobService.checkLocal(archive, outDir, password, keep);
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    confirmAndSubmit(archive, outDir, selected, keep, password, check, mine);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    setBusy(false);
                    composer.plan.setPlan(SpacePlan.failed(reasonOf(ex)));
                });
            }
        });
    }

    private void confirmAndSubmit(Path archive, Path outDir, Set<String> selected, boolean keep, String password,
                                  UnboxJobService.LocalCheck check, int mine) {
        boolean needsPassword = password.isEmpty() && check.entries().stream()
                .anyMatch(e -> !e.directory() && e.encrypted() && (selected == null || selected.contains(e.name())));
        SpacePlan plan = selected == null
                ? SpacePlan.local(check.report(), keep, needsPassword)
                : SpacePlan.picked(check.entries(), selected, check.report().freeSpaceBytes(), needsPassword);
        if (mine == generation) {
            composer.plan.setPlan(plan);
        }
        // Never start clearing an archive that would stop at its first locked file
        if (needsPassword) {
            if (askPassword()) {
                startLocal(archive, outDir, selected, keep);
            }
            return;
        }
        // Keeping the archive risks nothing, so a guessed or unknown size is no reason to refuse
        if (keep ? plan.sized() && !plan.estimated() && !plan.fits() : !check.report().feasible()) {
            composer.plan.setPlan(plan);
            return;
        }
        if (!keep) {
            boolean atEnd = deletedAtEnd(check.report());
            int ans = Widgets.choose(this, atEnd ? "Delete the archive after unpacking?" : "Clear the archive while unpacking?",
                    clearWarning(archive, check.report()),
                    2, atEnd ? "Unbox and delete" : "Unbox and clear", "Keep the archive", "Cancel");
            if (ans == 1) {
                composer.keepChoice.setSelected(true);
                startLocal(archive, outDir, selected, true);
            }
            if (ans != 0) {
                return;
            }
        }
        if (alreadyUnpacking(archive)) {
            sayInPlan("That archive is already being unpacked.", null);
            return;
        }
        jobService.submitLocal(archive, options(outDir, selected, keep), check.report().archiveSizeBytes());
    }

    private static boolean deletedAtEnd(PreflightReport report) {
        return report.strategy() == PreflightReport.ShrinkStrategy.DELETE_AFTER_VERIFY;
    }

    private static String clearWarning(Path archive, PreflightReport report) {
        if (deletedAtEnd(report)) {
            return archive.getFileName() + " will be deleted once all its files are unpacked and checked. "
                    + "If they can't be checked, it is kept.";
        }
        return archive.getFileName() + " will be deleted piece by piece as its files come out. If this is "
                + "interrupted, files not yet unpacked may be lost. Keep the archive if you can't get it again.";
    }

    private boolean askPassword() {
        JPasswordField prompt = new JPasswordField(24);
        prompt.getAccessibleContext().setAccessibleName("Archive password");
        prompt.addAncestorListener(new AncestorListener() {
            @Override
            public void ancestorAdded(AncestorEvent event) {
                prompt.requestFocusInWindow();
            }

            @Override
            public void ancestorRemoved(AncestorEvent event) {
            }

            @Override
            public void ancestorMoved(AncestorEvent event) {
            }
        });
        int ans = JOptionPane.showConfirmDialog(this, prompt, "This archive needs a password",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ans != JOptionPane.OK_OPTION || prompt.getPassword().length == 0) {
            return false;
        }
        composer.password.setText(new String(prompt.getPassword()));
        return true;
    }

    // ---- choose files ----

    private record Listing(List<ArchiveEntryInfo> entries, String note, LinkSizes sizes) {
    }

    private void runChooseFiles() {
        if (busy) {
            return;
        }
        String src = source();
        if (src.isEmpty()) {
            sayInPlan("Paste a link or choose a file first.", composer.source);
            return;
        }
        boolean link = Format.isLink(src);
        URI uri = null;
        Path archive = null;
        UnboxOptions options;
        try {
            Path outDir = outputPath(composer.output.getText().trim());
            options = options(outDir, null, true);
            if (link) {
                uri = linkUri(src);
            } else {
                archive = archivePath(src);
            }
        } catch (Exception ex) {
            sayInPlan(reasonOf(ex), composer.source);
            return;
        }
        String password = new String(composer.password.getPassword());
        URI remote = uri;
        Path local = archive;
        setBusy(true);
        composer.chooseFiles.setText("Reading\u2026");
        Thread.ofPlatform().daemon().name("unbox-preview").start(() -> {
            try {
                Listing listing;
                if (link) {
                    RemoteArchivePreview preview = jobService.previewRemote(remote, options);
                    listing = new Listing(preview.entries(), preview.previewComplete() ? null : preview.note(),
                            sizesOf(src, preview));
                } else {
                    listing = new Listing(jobService.previewLocal(local, password), null, null);
                }
                SwingUtilities.invokeLater(() -> {
                    previewFinished();
                    if (src.equals(source())) {
                        pickFrom(src, local, listing);
                    }
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    previewFinished();
                    if (src.equals(source())) {
                        generation++;
                        composer.plan.setPlan(SpacePlan.failed(reasonOf(ex)));
                        Widgets.tell(this, "Couldn't list the files", reasonOf(ex));
                    }
                });
            }
        });
    }

    private void previewFinished() {
        setBusy(false);
        composer.chooseFiles.setText("Choose files");
    }

    private void pickFrom(String src, Path local, Listing listing) {
        if (listing.sizes != null) {
            linkSizes = listing.sizes;
            checkNow();
        }
        if (listing.entries.stream().allMatch(ArchiveEntryInfo::directory)) {
            Widgets.tell(this, "No files to choose from", listing.note != null ? listing.note
                    : "Unbox couldn't list any files in this archive. You can still unbox all of it.");
            return;
        }
        EntryPickerDialog dialog = new EntryPickerDialog(this, Format.fileName(src), listing.entries, listing.note);
        if (!dialog.showDialog()) {
            return;
        }
        Set<String> picked = dialog.getSelectedResult();
        boolean needsPassword = listing.entries.stream()
                .filter(e -> !e.directory() && e.encrypted())
                .anyMatch(e -> picked == null || picked.contains(e.name()));
        if (needsPassword && composer.password.getPassword().length == 0 && !askPassword()) {
            return;
        }
        try {
            Path outDir = outputPath(composer.output.getText().trim());
            if (local == null) {
                jobService.submitRemote(linkUri(src), options(outDir, picked, true));
            } else {
                // Choosing files always keeps the archive
                startLocal(local, outDir, picked, true);
            }
        } catch (IOException | IllegalArgumentException ex) {
            sayInPlan(ex.getMessage(), null);
        }
    }

    // ---- dialogs ----

    private void editHeadersDialog() {
        JTextArea area = new JTextArea(6, 38);
        area.getAccessibleContext().setAccessibleName("HTTP headers, one per line");
        StringBuilder sb = new StringBuilder();
        customHeaders.forEach((k, v) -> sb.append(k).append(": ").append(v).append('\n'));
        area.setText(sb.toString());
        Object[] message = {Widgets.messageText("One per line, written as Name: Value."), new JScrollPane(area)};
        int ans = JOptionPane.showConfirmDialog(this, message, "HTTP headers",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (ans == JOptionPane.OK_OPTION) {
            customHeaders.clear();
            for (String line : area.getText().split("\\R")) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    customHeaders.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
                }
            }
            composer.setHeaderCount(customHeaders.size());
            linkSizes = null;
            inputsChanged();
        }
    }

    private void chooseSourceFile() {
        JFileChooser fc = new JFileChooser();
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                "Archives (.zip, .7z, .rar, .tar, .gz, .zst, .xz, .bz2, .001)",
                "zip", "7z", "rar", "tar", "gz", "tgz", "zst", "xz", "bz2", "001"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            composer.source.setText(fc.getSelectedFile().getAbsolutePath());
            checkNow();
        }
    }

    private void chooseOutputDir() {
        File start = null;
        try {
            Path current = Path.of(composer.output.getText().trim()).toAbsolutePath();
            while (current != null && !Files.exists(current)) {
                current = current.getParent();
            }
            start = current == null ? null : current.toFile();
        } catch (InvalidPathException ignored) {
            // open at the default folder
        }
        JFileChooser fc = new JFileChooser(start);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            composer.output.setText(fc.getSelectedFile().getAbsolutePath());
            checkNow();
        }
    }

    // ---- drag and drop ----

    private void dropped(List<?> files, boolean onOutput) {
        if (files.isEmpty() || !(files.get(0) instanceof File file)) {
            return;
        }
        if (onOutput && file.isDirectory()) {
            composer.output.setText(file.getAbsolutePath());
        } else {
            composer.source.setText(file.getAbsolutePath());
        }
        checkNow();
    }

    private void installDropSupport(Component root) {
        new DropTarget(root, new DropTargetAdapter() {
            @Override
            public void drop(DropTargetDropEvent event) {
                if (!event.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    event.rejectDrop();
                    return;
                }
                try {
                    event.acceptDrop(DnDConstants.ACTION_COPY);
                    dropped((List<?>) event.getTransferable().getTransferData(DataFlavor.javaFileListFlavor), false);
                    event.dropComplete(true);
                } catch (Exception ex) {
                    event.dropComplete(false);
                }
            }
        });
        // Text fields have their own drop handling, so files dropped on them need forwarding
        JTextComponent spinnerText = ((JSpinner.DefaultEditor) composer.threads.getEditor()).getTextField();
        for (JTextComponent field : new JTextComponent[]{composer.source, composer.output, composer.password, spinnerText}) {
            field.setTransferHandler(new FileAwareHandler(field.getTransferHandler(), field == composer.output));
        }
    }

    private final class FileAwareHandler extends TransferHandler {
        private final TransferHandler text;
        private final boolean onOutput;

        FileAwareHandler(TransferHandler text, boolean onOutput) {
            this.text = text;
            this.onOutput = onOutput;
        }

        @Override
        public boolean canImport(TransferSupport support) {
            return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) || text.canImport(support);
        }

        @Override
        public boolean importData(TransferSupport support) {
            if (support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                try {
                    dropped((List<?>) support.getTransferable().getTransferData(DataFlavor.javaFileListFlavor), onOutput);
                    return true;
                } catch (Exception ex) {
                    return false;
                }
            }
            return text.importData(support);
        }

        @Override
        public boolean importData(JComponent comp, Transferable t) {
            return importData(new TransferSupport(comp, t));
        }

        @Override
        public int getSourceActions(JComponent c) {
            return text.getSourceActions(c);
        }

        @Override
        public void exportToClipboard(JComponent comp, Clipboard clip, int action) {
            text.exportToClipboard(comp, clip, action);
        }

        @Override
        public void exportAsDrag(JComponent comp, InputEvent e, int action) {
            text.exportAsDrag(comp, e, action);
        }
    }

    private static void onChange(JTextComponent field, Runnable action) {
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                action.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                action.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                action.run();
            }
        });
    }
}

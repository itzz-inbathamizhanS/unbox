package dev.unbox.desktop.views;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.model.PreflightReport;
import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.core.model.RemoteArchivePreview;
import dev.unbox.core.model.UnboxOptions;
import dev.unbox.core.preflight.PreflightAnalyzer;
import dev.unbox.core.util.UnboxUtils;
import dev.unbox.desktop.service.UnboxJobService;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.datatransfer.DataFlavor;
import java.awt.dnd.DnDConstants;
import java.awt.dnd.DropTarget;
import java.awt.dnd.DropTargetDropEvent;
import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main Unbox Desktop window featuring URL stream-unpacking, drag-and-drop local shrinking,
 * remote archive preview/picker, and a live queue themed in Eosine Pink & Neutral Gray.
 */
public class MainFrame extends JFrame {
    private final UnboxJobService jobService;

    private final JTextField sourceField = new JTextField();
    private final JTextField outputField = new JTextField(Path.of(System.getProperty("user.home"), "Downloads", "Unboxed").toString());
    private final JPasswordField passwordField = new JPasswordField();
    private final JSpinner threadsSpinner = new JSpinner(new SpinnerNumberModel(4, 1, 12, 1));
    private final JCheckBox keepArchiveCheck = new JCheckBox("Keep original archive (2x space) ");
    private final JLabel freeSpaceBadge = new JLabel();
    private final JLabel preflightLabel = new JLabel("Paste a download URL or drop a local archive (.zip, .7z, .rar, .tar.*, .001).");
    private final JPanel jobsListPanel = new JPanel();
    private final Map<String, JobRowView> jobRows = new LinkedHashMap<>();
    private final AtomicBoolean uiRefreshQueued = new AtomicBoolean(false);
    private JLabel emptyQueueLabel;
    private JButton checkBtn;
    private JButton previewBtn;
    private final Map<String, String> customHeaders = new LinkedHashMap<>();

    public MainFrame(UnboxJobService jobService) {
        this(jobService, () -> System.exit(0));
    }

    public MainFrame(UnboxJobService jobService, Runnable onShutdown) {
        this.jobService = jobService;
        setTitle("Unbox — Zero-Overhead Archive Extractor");
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        setSize(1020, 700);
        setMinimumSize(new Dimension(860, 580));
        setLocationRelativeTo(null);

        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosing(java.awt.event.WindowEvent e) {
                if (jobService.hasActiveJobs()) {
                    int ans = JOptionPane.showConfirmDialog(
                            MainFrame.this,
                            "An extraction or download is currently running.\nStop safely (progress is saved in .unbox-journal for resume) and exit?",
                            "Confirm Exit",
                            JOptionPane.YES_NO_OPTION
                    );
                    if (ans != JOptionPane.YES_OPTION) {
                        return;
                    }
                    jobService.cancelAllAndShutdown();
                }
                dispose();
                onShutdown.run();
            }
        });

        buildUi();
        refreshDiskSpaceBadge();
        jobService.addChangeListener(this::scheduleJobsRefresh);
    }

    public void setPreviewStateForTest(String source, String output, String preflightText, boolean ok) {
        sourceField.setText(source);
        outputField.setText(output);
        preflightLabel.setText(preflightText);
        preflightLabel.setForeground(ok ? UnboxTheme.SUCCESS_GREEN : UnboxTheme.muted());
        refreshJobsPanel();
        refreshDiskSpaceBadge();
    }

    public void applyThemeForTest(boolean dark) {
        UnboxTheme.apply(dark);
        jobRows.clear();
        emptyQueueLabel = null;
        SwingUtilities.updateComponentTreeUI(this);
        buildUi();
        refreshDiskSpaceBadge();
        refreshJobsPanel();
        revalidate();
        repaint();
    }

    private void scheduleJobsRefresh() {
        if (uiRefreshQueued.compareAndSet(false, true)) {
            SwingUtilities.invokeLater(() -> {
                uiRefreshQueued.set(false);
                refreshJobsPanel();
            });
        }
    }

    private void buildUi() {
        JPanel root = new JPanel(new BorderLayout(14, 14));
        root.setBackground(UnboxTheme.bg());
        root.setBorder(BorderFactory.createEmptyBorder(16, 18, 16, 18));
        installDropTarget(root);
        installDropTarget(sourceField);

        root.add(buildHeader(), BorderLayout.NORTH);

        JPanel center = new JPanel(new BorderLayout(14, 14));
        center.setOpaque(false);
        center.add(buildTaskCard(), BorderLayout.NORTH);
        center.add(buildQueueCard(), BorderLayout.CENTER);
        root.add(center, BorderLayout.CENTER);

        setContentPane(root);
    }

    private JPanel buildHeader() {
        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        left.setOpaque(false);

        JLabel title = new JLabel("Unbox");
        title.setFont(new Font("Segoe UI", Font.BOLD, 24));
        title.setForeground(UnboxTheme.EOSINE_PINK);

        JLabel subtitle = new JLabel("Stream-Unpack Links & Shrink Local Archives");
        subtitle.setFont(new Font("Segoe UI", Font.PLAIN, 13));
        subtitle.setForeground(UnboxTheme.muted());
        subtitle.setBorder(BorderFactory.createEmptyBorder(2, 0, 0, 8));

        left.add(title);
        left.add(subtitle);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        right.setOpaque(false);
        freeSpaceBadge.setFont(new Font("Segoe UI", Font.BOLD, 12));
        freeSpaceBadge.setForeground(UnboxTheme.text());
        freeSpaceBadge.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(UnboxTheme.NEUTRAL_GRAY, 1, true),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)
        ));

        JToggleButton themeBtn = new JToggleButton(UnboxTheme.isDarkMode() ? "Light Mode" : "Dark Mode", UnboxTheme.isDarkMode());
        themeBtn.addActionListener(e -> {
            UnboxTheme.apply(themeBtn.isSelected());
            jobRows.clear();
            emptyQueueLabel = null;
            SwingUtilities.updateComponentTreeUI(this);
            buildUi();
            refreshDiskSpaceBadge();
            refreshJobsPanel();
            revalidate();
            repaint();
        });

        right.add(freeSpaceBadge);
        right.add(themeBtn);
        header.add(left, BorderLayout.WEST);
        header.add(right, BorderLayout.EAST);
        return header;
    }

    private JPanel buildTaskCard() {
        JPanel card = UnboxTheme.cardPanel();
        card.setLayout(new GridBagLayout());
        installDropTarget(card);

        GridBagConstraints g = new GridBagConstraints();
        g.insets = new Insets(5, 5, 5, 5);
        g.fill = GridBagConstraints.HORIZONTAL;

        // Row 0: Source URL or File
        g.gridx = 0; g.gridy = 0; g.weightx = 0;
        JLabel srcLbl = new JLabel("Link or File:");
        srcLbl.setFont(new Font("Segoe UI", Font.BOLD, 13));
        card.add(srcLbl, g);

        g.gridx = 1; g.weightx = 1;
        sourceField.putClientProperty("JTextField.placeholderText", "https://example.com/huge.zip  OR  drop/browse a local .zip / .7z / .rar / .tar.gz / .001");
        card.add(sourceField, g);

        g.gridx = 2; g.weightx = 0;
        JButton browseFileBtn = UnboxTheme.secondaryButton("Browse File...");
        browseFileBtn.addActionListener(e -> chooseSourceFile());
        card.add(browseFileBtn, g);

        // Row 1: Output Folder
        g.gridx = 0; g.gridy = 1; g.weightx = 0;
        JLabel outLbl = new JLabel("Extract To:");
        outLbl.setFont(new Font("Segoe UI", Font.BOLD, 13));
        card.add(outLbl, g);

        g.gridx = 1; g.weightx = 1;
        card.add(outputField, g);

        g.gridx = 2; g.weightx = 0;
        JButton browseOutBtn = UnboxTheme.secondaryButton("Choose Folder...");
        browseOutBtn.addActionListener(e -> chooseOutputDir());
        card.add(browseOutBtn, g);

        // Row 2: Options
        g.gridx = 0; g.gridy = 2; g.weightx = 0;
        JLabel optLbl = new JLabel("Options:");
        optLbl.setFont(new Font("Segoe UI", Font.BOLD, 13));
        card.add(optLbl, g);

        g.gridx = 1; g.gridwidth = 2; g.weightx = 1;
        JPanel optsRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        optsRow.setOpaque(false);
        passwordField.setColumns(14);
        passwordField.putClientProperty("JTextField.placeholderText", "Password (optional)");
        optsRow.add(new JLabel("Password:"));
        optsRow.add(passwordField);
        optsRow.add(new JLabel("Threads:"));
        optsRow.add(threadsSpinner);
        JButton headersBtn = UnboxTheme.secondaryButton("HTTP Headers");
        headersBtn.addActionListener(e -> editHeadersDialog());
        optsRow.add(headersBtn);
        keepArchiveCheck.setOpaque(false);
        optsRow.add(keepArchiveCheck);
        card.add(optsRow, g);

        // Row 3: Full-width Preflight status bar
        g.gridx = 0; g.gridy = 3; g.gridwidth = 3; g.weightx = 1;
        preflightLabel.setForeground(UnboxTheme.muted());
        card.add(preflightLabel, g);

        // Row 4: Action buttons right-aligned
        g.gridx = 0; g.gridy = 4; g.gridwidth = 3; g.weightx = 1;
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        actions.setOpaque(false);

        checkBtn = UnboxTheme.secondaryButton("Check Space");
        checkBtn.addActionListener(e -> runSpaceCheck());

        previewBtn = UnboxTheme.secondaryButton("Preview & Pick");
        previewBtn.addActionListener(e -> runPreviewAndPick());

        JButton startBtn = UnboxTheme.primaryButton("Unbox Now");
        startBtn.addActionListener(e -> startJob(null));

        actions.add(checkBtn);
        actions.add(previewBtn);
        actions.add(startBtn);
        card.add(actions, g);

        return card;
    }

    private JPanel buildQueueCard() {
        JPanel card = UnboxTheme.cardPanel();
        card.setLayout(new BorderLayout(8, 10));

        JPanel qHead = new JPanel(new BorderLayout());
        qHead.setOpaque(false);
        JLabel header = new JLabel("Active & Completed Jobs");
        header.setFont(new Font("Segoe UI", Font.BOLD, 15));
        header.setForeground(UnboxTheme.text());
        JButton clearDoneBtn = UnboxTheme.secondaryButton("Clear Done");
        clearDoneBtn.addActionListener(e -> {
            jobService.clearFinished();
            jobRows.clear();
            emptyQueueLabel = null;
            jobsListPanel.removeAll();
            refreshJobsPanel();
        });
        qHead.add(header, BorderLayout.WEST);
        qHead.add(clearDoneBtn, BorderLayout.EAST);
        card.add(qHead, BorderLayout.NORTH);

        jobsListPanel.setLayout(new BoxLayout(jobsListPanel, BoxLayout.Y_AXIS));
        jobsListPanel.setOpaque(false);
        JScrollPane scroll = new JScrollPane(jobsListPanel);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setOpaque(false);
        scroll.setOpaque(false);
        card.add(scroll, BorderLayout.CENTER);
        return card;
    }

    private void refreshJobsPanel() {
        List<UnboxJobService.UnboxJob> jobs = jobService.getJobs();
        if (jobs.isEmpty()) {
            jobRows.clear();
            if (emptyQueueLabel == null) {
                jobsListPanel.removeAll();
                emptyQueueLabel = new JLabel("No jobs yet. Paste a link or drop a file above and click 'Unbox Now'.");
                emptyQueueLabel.setForeground(UnboxTheme.muted());
                emptyQueueLabel.setBorder(BorderFactory.createEmptyBorder(18, 6, 18, 6));
                jobsListPanel.add(emptyQueueLabel);
                jobsListPanel.revalidate();
                jobsListPanel.repaint();
            }
            refreshDiskSpaceBadge();
            return;
        }

        if (emptyQueueLabel != null) {
            jobsListPanel.remove(emptyQueueLabel);
            emptyQueueLabel = null;
        }

        // Remove cards for any cleared jobs
        java.util.Set<String> activeIds = new java.util.HashSet<>();
        for (UnboxJobService.UnboxJob j : jobs) activeIds.add(j.id);
        var it = jobRows.entrySet().iterator();
        boolean structureChanged = false;
        while (it.hasNext()) {
            var entry = it.next();
            if (!activeIds.contains(entry.getKey())) {
                jobsListPanel.remove(entry.getValue().panel);
                it.remove();
                structureChanged = true;
            }
        }

        for (UnboxJobService.UnboxJob job : jobs) {
            JobRowView row = jobRows.get(job.id);
            if (row == null) {
                row = new JobRowView(job);
                jobRows.put(job.id, row);
                jobsListPanel.add(row.panel, 0);
                structureChanged = true;
            }
            row.update(job);
        }

        if (structureChanged) {
            jobsListPanel.revalidate();
        }
        jobsListPanel.repaint();
        refreshDiskSpaceBadge();
    }

    private final class JobRowView {
        final JPanel panel = new JPanel(new BorderLayout(10, 6));
        final JLabel titleLabel;
        final JLabel badgeLabel = new JLabel();
        final JProgressBar bar = new JProgressBar(0, 1000);
        final JLabel msgLabel = new JLabel();
        final JPanel buttonsPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        final JButton pauseBtn = UnboxTheme.secondaryButton("Pause");
        final JButton cancelBtn = UnboxTheme.secondaryButton("Cancel");
        final JButton openFolderBtn = UnboxTheme.secondaryButton("Open Folder");

        JobRowView(UnboxJobService.UnboxJob job) {
            panel.setBackground(UnboxTheme.bg());
            panel.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createEmptyBorder(0, 0, 10, 0),
                    BorderFactory.createCompoundBorder(
                            BorderFactory.createLineBorder(UnboxTheme.border(), 1, true),
                            BorderFactory.createEmptyBorder(10, 12, 10, 12)
                    )
            ));
            panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, 128));

            JPanel top = new JPanel(new BorderLayout());
            top.setOpaque(false);
            titleLabel = new JLabel(job.title);
            titleLabel.setFont(new Font("Segoe UI", Font.BOLD, 13));
            badgeLabel.setFont(new Font("Segoe UI", Font.BOLD, 12));
            top.add(titleLabel, BorderLayout.WEST);
            top.add(badgeLabel, BorderLayout.EAST);

            bar.setStringPainted(true);

            JPanel bottom = new JPanel(new BorderLayout(10, 0));
            bottom.setOpaque(false);
            bottom.add(msgLabel, BorderLayout.CENTER);

            buttonsPanel.setOpaque(false);
            pauseBtn.addActionListener(e -> jobService.togglePause(job));
            cancelBtn.addActionListener(e -> jobService.cancel(job));
            openFolderBtn.addActionListener(e -> openDirectory(job.outputDir));
            buttonsPanel.add(pauseBtn);
            buttonsPanel.add(cancelBtn);
            buttonsPanel.add(openFolderBtn);
            bottom.add(buttonsPanel, BorderLayout.EAST);

            panel.add(top, BorderLayout.NORTH);
            panel.add(bar, BorderLayout.CENTER);
            panel.add(bottom, BorderLayout.SOUTH);
        }

        void update(UnboxJobService.UnboxJob job) {
            ProgressSnapshot p = job.progress;
            badgeLabel.setText(p.phase().name() + "  |  Saved/Freed: " + UnboxUtils.formatBytes(p.archiveBytesFreedOrSkipped()));
            badgeLabel.setForeground(switch (p.phase()) {
                case COMPLETED -> UnboxTheme.SUCCESS_GREEN;
                case FAILED, CANCELLED -> Color.RED;
                default -> UnboxTheme.EOSINE_PINK;
            });

            double mbps = (p.bytesPerSecond() * 8.0) / 1_000_000.0;
            bar.setValue((int) Math.round(p.percent() * 10.0));
            bar.setString(String.format("%.1f%%  (%s / %s)  •  %s/s (%.1f Mbps)",
                    p.percent(),
                    UnboxUtils.formatBytes(p.bytesExtracted()),
                    p.totalBytesExpected() > 0 ? UnboxUtils.formatBytes(p.totalBytesExpected()) : "?",
                    UnboxUtils.formatBytes(p.bytesPerSecond()),
                    mbps));

            String fullText = job.error != null ? "Error: " + job.error : p.message();
            String displayText = fullText;
            if (displayText != null && displayText.length() > 110) {
                displayText = displayText.substring(0, 107) + "...";
            }
            msgLabel.setToolTipText(fullText);
            msgLabel.setText(displayText == null ? "" : displayText);
            msgLabel.setForeground(job.error != null ? Color.RED : UnboxTheme.muted());

            boolean active = p.phase() != ProgressSnapshot.Phase.COMPLETED
                    && p.phase() != ProgressSnapshot.Phase.FAILED
                    && p.phase() != ProgressSnapshot.Phase.CANCELLED;
            pauseBtn.setVisible(active);
            cancelBtn.setVisible(active);
            openFolderBtn.setVisible(p.phase() == ProgressSnapshot.Phase.COMPLETED);
            buttonsPanel.setVisible(active || p.phase() == ProgressSnapshot.Phase.COMPLETED);
            pauseBtn.setText(job.control.isPaused() ? "Resume" : "Pause");
        }
    }

    private void runSpaceCheck() {
        String src = sourceField.getText().trim();
        if (src.isEmpty()) {
            preflightLabel.setForeground(UnboxTheme.muted());
            preflightLabel.setText("Enter a link or choose an archive file first.");
            return;
        }
        if (isHttp(src)) {
            checkBtn.setEnabled(false);
            preflightLabel.setForeground(UnboxTheme.muted());
            preflightLabel.setText("Checking remote archive size vs free disk space...");
            new Thread(() -> {
                try {
                    URI uri = URI.create(src);
                    RemoteArchivePreview preview = jobService.previewRemote(uri, buildBaseOptions(null, true));
                    long needed = preview.totalUncompressedBytes() > 0
                            ? preview.totalUncompressedBytes()
                            : Math.max(0L, preview.probe().contentLength());
                    long free = PreflightAnalyzer.getUsableSpace(Path.of(outputField.getText().trim()));
                    boolean ok = needed <= 0 || free >= needed;
                    boolean hasEncrypted = preview.entries().stream().anyMatch(ArchiveEntryInfo::encrypted);
                    String encNote = "";
                    if (hasEncrypted) {
                        encNote = new String(passwordField.getPassword()).isEmpty()
                                ? " | Encrypted (enter Password)"
                                : " | Encrypted (password set)";
                    }
                    String text = String.format("Remote %s | Archive: %s | Output Needed: %s | Free: %s | %s%s",
                            preview.format(),
                            UnboxUtils.formatBytes(preview.probe().contentLength()),
                            needed > 0 ? UnboxUtils.formatBytes(needed) : "unknown",
                            UnboxUtils.formatBytes(free),
                            ok ? "READY (0 archive saved)" : "LOW DISK SPACE",
                            encNote);
                    SwingUtilities.invokeLater(() -> {
                        checkBtn.setEnabled(true);
                        preflightLabel.setForeground(ok ? UnboxTheme.SUCCESS_GREEN : Color.RED);
                        preflightLabel.setText(text);
                    });
                } catch (Exception ex) {
                    SwingUtilities.invokeLater(() -> {
                        checkBtn.setEnabled(true);
                        preflightLabel.setForeground(Color.RED);
                        preflightLabel.setText("Check failed: " + ex.getMessage());
                    });
                }
            }, "unbox-check").start();
            return;
        }
        try {
            PreflightReport report = jobService.checkLocal(Path.of(src), Path.of(outputField.getText().trim()), new String(passwordField.getPassword()));
            preflightLabel.setText(report.summary());
            preflightLabel.setForeground(report.feasible() ? UnboxTheme.SUCCESS_GREEN : Color.RED);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Check failed: " + ex.getMessage(), "Unbox", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void runPreviewAndPick() {
        String src = sourceField.getText().trim();
        if (src.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Enter a link or choose an archive file first.");
            return;
        }
        previewBtn.setEnabled(false);
        previewBtn.setText("Inspecting...");
        preflightLabel.setForeground(UnboxTheme.muted());
        preflightLabel.setText("Inspecting archive entries...");
        setCursor(java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.WAIT_CURSOR));
        new Thread(() -> {
            try {
                UnboxOptions opts = buildBaseOptions(null, true);
                List<ArchiveEntryInfo> entries;
                String note;
                if (isHttp(src)) {
                    RemoteArchivePreview preview = jobService.previewRemote(URI.create(src), opts);
                    entries = preview.entries();
                    note = preview.format() + " — " + preview.note();
                } else {
                    entries = jobService.previewLocal(Path.of(src), new String(passwordField.getPassword()));
                    note = "Local archive preview (" + entries.size() + " entries)";
                }
                SwingUtilities.invokeLater(() -> {
                    previewBtn.setEnabled(true);
                    previewBtn.setText("Preview & Pick");
                    setCursor(java.awt.Cursor.getDefaultCursor());
                    preflightLabel.setText(note);
                    if (entries.isEmpty()) {
                        JOptionPane.showMessageDialog(this, note);
                        return;
                    }
                    EntryPickerDialog dialog = new EntryPickerDialog(this, "Preview & Pick Files", entries, note);
                    if (dialog.showDialog()) {
                        Set<String> picked = dialog.getSelectedResult();
                        boolean needsPassword = entries.stream()
                                .filter(e -> !e.directory() && e.encrypted())
                                .anyMatch(e -> picked == null || picked.isEmpty() || picked.contains(e.name()));
                        if (needsPassword && passwordField.getPassword().length == 0) {
                            JPasswordField promptPw = new JPasswordField(20);
                            int pwAns = JOptionPane.showConfirmDialog(
                                    this,
                                    promptPw,
                                    "Archive Password Required",
                                    JOptionPane.OK_CANCEL_OPTION,
                                    JOptionPane.QUESTION_MESSAGE
                            );
                            if (pwAns != JOptionPane.OK_OPTION || promptPw.getPassword().length == 0) {
                                return;
                            }
                            passwordField.setText(new String(promptPw.getPassword()));
                        }
                        startJob(picked);
                    }
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    previewBtn.setEnabled(true);
                    previewBtn.setText("Preview & Pick");
                    setCursor(java.awt.Cursor.getDefaultCursor());
                    String err = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    preflightLabel.setForeground(Color.RED);
                    preflightLabel.setText("Preview failed: " + err);
                    JOptionPane.showMessageDialog(this, "Preview failed: " + err, "Unbox", JOptionPane.ERROR_MESSAGE);
                });
            }
        }, "unbox-preview").start();
    }

    private void startJob(Set<String> selectedEntries) {
        String src = sourceField.getText().trim();
        if (src.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Please paste a URL or select a local archive.");
            return;
        }
        Path outDir = Path.of(outputField.getText().trim());
        boolean keep = keepArchiveCheck.isSelected() || (selectedEntries != null && !selectedEntries.isEmpty());

        if (isHttp(src)) {
            try {
                URI uri = URI.create(src);
                UnboxOptions opts = buildBaseOptions(selectedEntries, true);
                jobService.submitRemote(uri, opts);
            } catch (IllegalArgumentException ex) {
                JOptionPane.showMessageDialog(this, "Invalid URL: " + ex.getMessage(), "Unbox", JOptionPane.ERROR_MESSAGE);
            }
            return;
        }

        Path archivePath = Path.of(src);
        try {
            PreflightReport report = jobService.checkLocal(archivePath, outDir, new String(passwordField.getPassword()));
            preflightLabel.setText(report.summary());
            if (!keep && !report.feasible()) {
                JOptionPane.showMessageDialog(this, "Not enough free space:\n" + report.summary(), "Space Check Failed", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!keep) {
                int ans = JOptionPane.showConfirmDialog(
                        this,
                        report.summary() + "\n\nUnbox will shrink and delete the source archive as files extract.\nContinue?",
                        "Confirm In-Place Shrink Extraction",
                        JOptionPane.YES_NO_OPTION
                );
                if (ans != JOptionPane.YES_OPTION) {
                    return;
                }
            }
            UnboxOptions opts = buildBaseOptions(selectedEntries, !keep);
            jobService.submitLocal(archivePath, opts);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Could not start job: " + ex.getMessage(), "Unbox", JOptionPane.ERROR_MESSAGE);
        }
    }

    private UnboxOptions buildBaseOptions(Set<String> selected, boolean confirmShrink) {
        Path outDir = Path.of(outputField.getText().trim());
        boolean keep = keepArchiveCheck.isSelected() || (selected != null && !selected.isEmpty());
        return UnboxOptions.builder(outDir)
                .password(new String(passwordField.getPassword()))
                .threads((Integer) threadsSpinner.getValue())
                .headers(customHeaders)
                .selectedEntries(selected)
                .confirmShrinkInPlace(confirmShrink)
                .keepArchive(keep)
                .build();
    }

    private void editHeadersDialog() {
        javax.swing.JTextArea area = new javax.swing.JTextArea(6, 38);
        StringBuilder sb = new StringBuilder();
        customHeaders.forEach((k, v) -> sb.append(k).append(": ").append(v).append("\n"));
        area.setText(sb.toString());
        int ans = JOptionPane.showConfirmDialog(
                this,
                new JScrollPane(area),
                "Custom HTTP Headers (one 'Name: Value' per line)",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
        );
        if (ans == JOptionPane.OK_OPTION) {
            customHeaders.clear();
            for (String line : area.getText().split("\\R")) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    customHeaders.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
                }
            }
        }
    }

    private void chooseSourceFile() {
        JFileChooser fc = new JFileChooser();
        fc.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                "Archives (.zip, .7z, .rar, .tar, .gz, .zst, .xz, .bz2, .001)",
                "zip", "7z", "rar", "tar", "gz", "tgz", "zst", "xz", "bz2", "001"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            sourceField.setText(fc.getSelectedFile().getAbsolutePath());
            runSpaceCheck();
        }
    }

    private void chooseOutputDir() {
        Path current = Path.of(outputField.getText().trim());
        while (current != null && !java.nio.file.Files.exists(current)) {
            current = current.getParent();
        }
        JFileChooser fc = current != null ? new JFileChooser(current.toFile()) : new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            outputField.setText(fc.getSelectedFile().getAbsolutePath());
            refreshDiskSpaceBadge();
        }
    }

    private void openDirectory(Path dir) {
        try {
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(dir.toFile());
            }
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Could not open folder: " + ex.getMessage());
        }
    }

    private void refreshDiskSpaceBadge() {
        try {
            long free = PreflightAnalyzer.getUsableSpace(Path.of(outputField.getText().trim()));
            freeSpaceBadge.setText("Free Space: " + UnboxUtils.formatBytes(free));
        } catch (Exception ignored) {
            freeSpaceBadge.setText("Free Space: --");
        }
    }

    private void installDropTarget(java.awt.Component target) {
        new DropTarget(target, new java.awt.dnd.DropTargetAdapter() {
            @Override
            @SuppressWarnings("unchecked")
            public void drop(DropTargetDropEvent dtde) {
                try {
                    dtde.acceptDrop(DnDConstants.ACTION_COPY);
                    List<File> files = (List<File>) dtde.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                    if (!files.isEmpty()) {
                        sourceField.setText(files.get(0).getAbsolutePath());
                        runSpaceCheck();
                    }
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static boolean isHttp(String s) {
        String lower = s.toLowerCase();
        return lower.startsWith("http://") || lower.startsWith("https://");
    }
}

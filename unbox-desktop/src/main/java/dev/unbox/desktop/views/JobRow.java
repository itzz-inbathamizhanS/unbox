package dev.unbox.desktop.views;

import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.desktop.service.UnboxJobService.UnboxJob;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.SwingConstants;
import javax.swing.Timer;
import javax.swing.border.AbstractBorder;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.geom.RoundRectangle2D;
import java.util.List;

/** One job. Components are made once; updates only change their contents. */
final class JobRow extends Widgets.Stack {
    interface Actions {
        void togglePause(UnboxJob job);

        void cancel(UnboxJob job);

        void openFolder(UnboxJob job);
    }

    private final UnboxJob job;
    private final Widgets.MiddleLabel title = new Widgets.MiddleLabel(UnboxTheme.bold(14));
    private final Widgets.Label state = new Widgets.Label("", UnboxTheme.bold(14), UnboxTheme::text);
    private final Bar bar = new Bar();
    private final Widgets.WrappedText line1 = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::muted, 2);
    private final Widgets.WrappedText line2 = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::muted, 3);
    private final Widgets.WrappedText reason = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::danger, 3);
    private final Widgets.WrappedText advice = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::muted, 3);
    private final Widgets.Panel buttons = new Widgets.Panel(null, null);
    private final JButton pause = UnboxTheme.secondaryButton("Pause");
    private final JButton cancel = UnboxTheme.secondaryButton("Cancel");
    private final JButton open = UnboxTheme.secondaryButton("Open folder");
    private String iconState = "";

    JobRow(UnboxJob job, Actions actions) {
        super(null);
        this.job = job;
        setBorder(BorderFactory.createCompoundBorder(
                new AbstractBorder() {
                    @Override
                    public void paintBorder(Component c, Graphics g, int x, int y, int w, int h) {
                        g.setColor(UnboxTheme.line());
                        g.fillRect(x, y + h - 1, w, 1);
                    }

                    @Override
                    public Insets getBorderInsets(Component c) {
                        return new Insets(0, 0, 1, 0);
                    }
                },
                BorderFactory.createEmptyBorder(16, 0, 16, 0)));

        Widgets.Panel head = new Widgets.Panel(new BorderLayout(12, 0), null);
        head.add(title, BorderLayout.CENTER);
        state.setHorizontalAlignment(SwingConstants.RIGHT);
        state.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, UnboxTheme.FOCUS_WIDTH));
        head.add(state, BorderLayout.EAST);

        buttons.setLayout(new BoxLayout(buttons, BoxLayout.X_AXIS));
        buttons.add(Box.createHorizontalGlue());
        for (JButton b : new JButton[]{pause, cancel, open}) {
            b.setFont(UnboxTheme.font(12));
            // Rows sit on the ground colour, which "raised" barely differs from
            b.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE,
                    "background: $Unbox.onGround; focusedBackground: $Unbox.onGround");
            buttons.add(b);
        }
        String name = Format.fileName(job.source);
        cancel.getAccessibleContext().setAccessibleName("Cancel " + name);
        open.getAccessibleContext().setAccessibleName("Open folder for " + name);
        pause.addActionListener(e -> actions.togglePause(job));
        cancel.addActionListener(e -> actions.cancel(job));
        open.addActionListener(e -> actions.openFolder(job));

        add(head);
        add(Widgets.gap(bar, 8));
        add(Widgets.gap(line1, 8));
        add(Widgets.gap(line2, 2));
        add(Widgets.gap(reason, 6));
        add(Widgets.gap(advice, 2));
        add(Widgets.gap(buttons, 6));
        title.setText(name);
        update();
    }

    private boolean clearing() {
        return !job.remote && !job.keepArchive;
    }

    void update() {
        ProgressSnapshot p = job.progress;
        ProgressSnapshot.Phase phase = p.phase();
        boolean done = phase == ProgressSnapshot.Phase.COMPLETED;
        boolean failed = phase == ProgressSnapshot.Phase.FAILED && !job.control.isCancelled();
        boolean stopped = !done && !failed && (phase == ProgressSnapshot.Phase.CANCELLED || job.control.isCancelled());
        boolean active = !done && !failed && !stopped;
        // A late progress event can overwrite the paused snapshot, so ask the job itself too
        boolean paused = active && (job.control.isPaused() || phase == ProgressSnapshot.Phase.PAUSED);
        boolean finding = active && !paused && (phase == ProgressSnapshot.Phase.PROBING
                || phase == ProgressSnapshot.Phase.INDEXING);
        // Asked to clear, but the engine left the archive in place because something didn't check out
        boolean archiveLeft = done && clearing() && job.result != null && !job.result.archiveDeleted();
        List<String> warnings = done && job.result != null ? job.result.warnings() : List.of();
        long total = p.totalBytesExpected();
        long got = p.bytesExtracted();
        long freed = p.archiveBytesFreedOrSkipped();

        String word;
        String kind = "";
        if (done) {
            boolean clean = warnings.isEmpty() && !archiveLeft;
            word = clean ? "Unboxed" : "Unboxed with warnings";
            kind = clean ? "done" : "warned";
            state.setColor(clean ? UnboxTheme::success : UnboxTheme::warn);
        } else if (failed) {
            word = "Failed";
            kind = "failed";
            state.setColor(UnboxTheme::danger);
        } else if (stopped) {
            word = "Stopped";
            kind = "stopped";
            state.setColor(UnboxTheme::muted);
        } else if (paused) {
            word = "Paused";
            state.setColor(UnboxTheme::muted);
        } else if (finding) {
            word = "Finding files";
            state.setColor(UnboxTheme::muted);
        } else {
            word = total > 0 ? Math.min(99, (int) p.percent()) + "%" : "";
            state.setColor(UnboxTheme::text);
        }
        state.setText(word);
        if (!kind.equals(iconState)) {
            iconState = kind;
            Icon icon = switch (kind) {
                case "done" -> Icons.check(UnboxTheme::success);
                case "warned" -> Icons.warning(UnboxTheme::warn);
                case "failed" -> Icons.cross(UnboxTheme::danger);
                case "stopped" -> Icons.cross(UnboxTheme::muted);
                default -> null;
            };
            state.setIcon(icon);
        }

        double fraction = done ? 1 : total > 0 ? Math.min(1, (double) got / total) : active ? -1 : 0;
        double lane = -1;
        if (clearing() && job.archiveBytes > 0) {
            // Same byte scale as the progress above it
            double scale = total > 0 ? total : job.archiveBytes;
            lane = done && !archiveLeft ? 0 : Math.min(1, Math.max(0, job.archiveBytes - freed) / scale);
        }
        bar.set(fraction, lane, active && !paused);

        String first = null;
        String second = null;
        if (done) {
            first = Format.count(p.entriesDone(), "file") + " in " + job.outputDir;
            if (job.remote && freed > 0) {
                second = Format.size(freed) + " of archive never saved to disk";
            } else if (archiveLeft) {
                second = freed > 0
                        ? "The archive wasn't deleted, but part of it is gone, so it can't be unpacked again."
                        : "The archive wasn't deleted and hasn't changed.";
            } else if (clearing() && freed > 0) {
                second = Format.size(freed) + " of archive cleared from disk";
            }
        } else if (!failed) {
            StringBuilder s = new StringBuilder();
            if (total > 0 && got > 0) {
                s.append(Format.size(got)).append(" of ").append(Format.size(total));
            } else if (got > 0) {
                s.append(Format.size(got)).append(" unpacked").append(active ? " so far" : "");
            } else if (active) {
                s.append(finding ? "Reading the archive" : "Starting");
            }
            if (active && !paused && got > 0 && p.bytesPerSecond() > 0) {
                s.append(", ").append(Format.size(p.bytesPerSecond())).append("/s");
                if (total > got) {
                    s.append(", ").append(Format.timeLeft((total - got) / p.bytesPerSecond()));
                }
            }
            if (active && phase == ProgressSnapshot.Phase.VERIFYING) {
                s.setLength(0);
                s.append("Checking the unpacked files");
            }
            first = s.toString();
            if (stopped && clearing() && freed > 0) {
                second = "Part of the archive is already gone, so the remaining files may be lost.";
            } else if (stopped) {
                second = null;
            } else if (job.remote && freed > 0) {
                second = Format.size(freed) + " of archive never saved to disk";
            } else if (clearing() && freed > 0) {
                second = Format.size(freed) + " of the archive cleared so far";
            }
        }
        show(line1, first);
        show(line2, second);

        String why = null;
        String then = null;
        if (failed) {
            String raw = job.error != null ? job.error : p.message();
            why = plainReason(raw);
            then = adviceFor(raw, freed);
            reason.setColor(UnboxTheme::danger);
            reason.setToolTipText(raw);
        } else if (!warnings.isEmpty()) {
            why = warningText(warnings);
            reason.setColor(UnboxTheme::warn);
            reason.setToolTipText(String.join("\n", warnings));
        }
        show(reason, why);
        show(advice, then);

        pause.setVisible(active);
        String pauseText = paused ? "Resume" : "Pause";
        if (!pauseText.equals(pause.getText())) {
            pause.setText(pauseText);
        }
        pause.getAccessibleContext().setAccessibleName(pauseText + " " + title.getText());
        cancel.setVisible(active);
        open.setVisible(done);
        buttons.setVisible(active || done);
    }

    private static void show(Widgets.WrappedText target, String value) {
        boolean visible = value != null && !value.isEmpty();
        target.setText(visible ? value : "");
        if (target.isVisible() != visible) {
            target.setVisible(visible);
        }
    }

    /** The first warnings about files; what happened to the archive has its own line. */
    static String warningText(List<String> warnings) {
        List<String> files = warnings.stream().filter(w -> !w.startsWith("The source archive was NOT deleted")).toList();
        if (files.size() <= 2) {
            return String.join("\n", files);
        }
        return files.get(0) + "\nand " + (files.size() - 1) + " more. Point here to read them all.";
    }

    static String plainReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Something went wrong and no reason was given.";
        }
        if (raw.startsWith("Preflight check failed")) {
            return "There isn't enough free space in the output folder.";
        }
        return raw;
    }

    private String adviceFor(String raw, long freed) {
        String lower = raw == null ? "" : raw.toLowerCase(java.util.Locale.ROOT);
        if (clearing() && freed > 0) {
            return "Part of the archive is already gone. Files unpacked so far are in " + job.outputDir + ".";
        }
        if (lower.contains("password")) {
            return "Add the password under More options, then start again.";
        }
        if (lower.startsWith("preflight") || lower.contains("no space") || lower.contains("not enough space")) {
            return "Free up space, or choose a folder on another drive.";
        }
        if (lower.contains("crc") || lower.contains("integrity")) {
            return "The archive may be damaged. Get it again, then start over.";
        }
        if (job.remote) {
            return "Check the link and your connection, then start again.";
        }
        return null;
    }

    /** Progress, plus a thin lane for how much of a local archive is still on disk. */
    private static final class Bar extends JComponent {
        private double fraction;
        /** -1 when there is no lane. */
        private double lane = -1;
        /** Size unknown and still working: a segment travels along the track. */
        private boolean moving;
        private int step;
        private final Timer timer = new Timer(40, e -> {
            step++;
            repaint();
        });

        void set(double nextFraction, double nextLane, boolean working) {
            boolean nextMoving = working && nextFraction < 0;
            boolean heightChanged = (nextLane < 0) != (lane < 0);
            boolean changed = heightChanged || nextFraction != fraction || nextLane != lane || nextMoving != moving;
            fraction = nextFraction;
            lane = nextLane;
            moving = nextMoving;
            if (moving && isDisplayable()) {
                timer.start();
            } else {
                timer.stop();
            }
            if (heightChanged) {
                revalidate();
            }
            if (changed) {
                repaint();
            }
        }

        @Override
        public void addNotify() {
            super.addNotify();
            if (moving) {
                timer.start();
            }
        }

        @Override
        public void removeNotify() {
            timer.stop();
            super.removeNotify();
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(100, lane < 0 ? 8 : 15);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            Widgets.drawingHints(g2);
            int x = UnboxTheme.FOCUS_WIDTH;
            int w = getWidth() - 2 * x;
            g2.setColor(UnboxTheme.line());
            g2.fill(new RoundRectangle2D.Double(x, 0, w, 8, 8, 8));
            g2.setColor(UnboxTheme.pink());
            if (fraction > 0) {
                g2.fill(new RoundRectangle2D.Double(x, 0, Math.max(8, fraction * w), 8, 8, 8));
            } else if (fraction < 0) {
                int seg = w / 5;
                int pos = (step * 6 + seg + w / 3) % (w + seg) - seg;
                Graphics2D clipped = (Graphics2D) g2.create();
                clipped.clip(new RoundRectangle2D.Double(x, 0, w, 8, 8, 8));
                clipped.fillRoundRect(x + pos, 0, seg, 8, 8, 8);
                clipped.dispose();
            }
            if (lane > 0) {
                g2.setColor(UnboxTheme.silver());
                g2.fill(new RoundRectangle2D.Double(x, 11, Math.max(4, lane * w), 4, 4, 4));
            }
            g2.dispose();
        }
    }
}

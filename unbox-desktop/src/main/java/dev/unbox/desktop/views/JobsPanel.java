package dev.unbox.desktop.views;

import dev.unbox.core.model.ProgressSnapshot;
import dev.unbox.desktop.service.UnboxJobService.UnboxJob;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Rectangle;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The right pane: newest job first. */
final class JobsPanel extends Widgets.Panel {
    private static final String EMPTY = "empty";
    private static final String LIST = "list";

    final JButton clearFinished = UnboxTheme.secondaryButton("Clear finished");
    private final Map<String, JobRow> rows = new HashMap<>();
    private final CardLayout cards = new CardLayout();
    private final Widgets.Panel body = new Widgets.Panel(cards, null);
    private final ListPanel list = new ListPanel();
    private final JobRow.Actions actions;

    private static final class ListPanel extends Widgets.Stack implements Scrollable {
        ListPanel() {
            super(UnboxTheme::ground);
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle r, int orientation, int direction) {
            return 24;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle r, int orientation, int direction) {
            return Math.max(24, r.height - 24);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }

    JobsPanel(JobRow.Actions actions) {
        super(new BorderLayout(), UnboxTheme::ground);
        this.actions = actions;
        setBorder(BorderFactory.createEmptyBorder(22, 22, 12, 12));

        Widgets.Panel head = new Widgets.Panel(new BorderLayout(), null);
        head.setBorder(BorderFactory.createEmptyBorder(0, 0, 4, 12));
        Widgets.Label heading = new Widgets.Label("Jobs", UnboxTheme.bold(20), UnboxTheme::text);
        heading.setBorder(BorderFactory.createEmptyBorder(0, UnboxTheme.FOCUS_WIDTH, 0, 0));
        heading.setPreferredSize(new Dimension(100, 40));
        head.add(heading, BorderLayout.WEST);
        clearFinished.setFont(UnboxTheme.font(12));
        clearFinished.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE,
                "background: $Unbox.onGround; focusedBackground: $Unbox.onGround");
        clearFinished.setVisible(false);
        head.add(clearFinished, BorderLayout.EAST);
        add(head, BorderLayout.NORTH);

        Widgets.Panel empty = new Widgets.Panel(new GridBagLayout(), null);
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        empty.add(new Widgets.Label("Nothing unpacking yet", UnboxTheme.bold(14), UnboxTheme::text), c);
        c.insets.top = 6;
        empty.add(new Widgets.Label("Archives you unbox show up here with their progress.", UnboxTheme.font(12),
                UnboxTheme::muted), c);

        JScrollPane scroll = new JScrollPane(list, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setViewportBorder(null);
        scroll.getViewport().setOpaque(false);
        scroll.setOpaque(false);
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        scroll.getVerticalScrollBar().putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE,
                "track: $Unbox.ground");
        list.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 12));

        body.add(empty, EMPTY);
        body.add(scroll, LIST);
        add(body, BorderLayout.CENTER);
        cards.show(body, EMPTY);
    }

    /** Brings the rows in line with {@code jobs} (newest first) without rebuilding existing ones. */
    void show(List<UnboxJob> jobs) {
        Set<String> ids = new HashSet<>();
        jobs.forEach(j -> ids.add(j.id));
        boolean changed = false;
        for (var it = rows.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (!ids.contains(entry.getKey())) {
                list.remove(entry.getValue());
                it.remove();
                changed = true;
            }
        }
        boolean finished = false;
        for (int i = 0; i < jobs.size(); i++) {
            UnboxJob job = jobs.get(i);
            JobRow row = rows.get(job.id);
            if (row == null) {
                row = new JobRow(job, actions);
                rows.put(job.id, row);
                list.add(row, Math.min(i, list.getComponentCount()));
                changed = true;
            } else {
                row.update();
            }
            ProgressSnapshot.Phase ph = job.progress.phase();
            finished |= ph == ProgressSnapshot.Phase.COMPLETED || ph == ProgressSnapshot.Phase.FAILED
                    || ph == ProgressSnapshot.Phase.CANCELLED;
        }
        clearFinished.setVisible(finished);
        cards.show(body, jobs.isEmpty() ? EMPTY : LIST);
        if (changed) {
            list.revalidate();
            list.repaint();
        }
    }
}

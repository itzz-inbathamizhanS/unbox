package dev.unbox.desktop.views;

import dev.unbox.desktop.theme.UnboxTheme;

import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JToolTip;
import javax.swing.SwingConstants;
import java.awt.BasicStroke;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.geom.Rectangle2D;
import java.awt.geom.RoundRectangle2D;

/** The space plan: bars on one scale, against a marker for free space. */
final class SpacePlanView extends Widgets.Stack {
    private static final int PAD = 12;

    private final Widgets.WrappedText headline = new Widgets.WrappedText(UnboxTheme.bold(14), UnboxTheme::text, 4, 0);
    private final Widgets.WrappedText body = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::muted, 8, 0);
    private final Bars bars = new Bars();
    private final Widgets.WrappedText note = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::warn, 4, 0);
    private final Note noteRow = new Note();
    private final Widgets.Panel buttonRow = new Widgets.Panel(new BorderLayout(), null);
    final JButton checkButton = UnboxTheme.secondaryButton("Check space");
    private SpacePlan plan = SpacePlan.empty(-1);

    private final class Note extends Widgets.Panel implements Widgets.HeightForWidth {
        Note() {
            super(new BorderLayout(8, 0), null);
            JLabel icon = new JLabel(Icons.warning(UnboxTheme::warn));
            icon.setVerticalAlignment(SwingConstants.TOP);
            add(icon, BorderLayout.WEST);
            add(note, BorderLayout.CENTER);
        }

        @Override
        public int heightFor(int width) {
            return Math.max(16, note.heightFor(width - 24));
        }

        @Override
        public JToolTip createToolTip() {
            return Widgets.plainToolTip(this);
        }
    }

    SpacePlanView() {
        super(null);
        int f = UnboxTheme.FOCUS_WIDTH;
        setBorder(BorderFactory.createEmptyBorder(PAD, PAD + f, PAD, PAD + f));
        checkButton.setFont(UnboxTheme.font(12));
        // The panel is already raised, so the button takes the field colour to stand out
        checkButton.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE,
                "background: $TextField.background; focusedBackground: $TextField.background");
        buttonRow.add(checkButton, BorderLayout.WEST);
        add(headline);
        add(Widgets.gap(body, 4));
        add(Widgets.gap(bars, 12));
        add(Widgets.gap(noteRow, 8));
        add(Widgets.gap(buttonRow, 8));
        setPlan(plan);
    }

    SpacePlan plan() {
        return plan;
    }

    void setPlan(SpacePlan next) {
        plan = next;
        headline.setText(next.headline());
        boolean failed = next.state() == SpacePlan.State.FAILED || next.state() == SpacePlan.State.LINK_FAILED;
        boolean bad = failed || next.sized() && !next.fits();
        headline.setColor(bad ? UnboxTheme::danger
                : next.state() == SpacePlan.State.MESSAGE ? UnboxTheme::warn : UnboxTheme::text);
        body.setText(next.body());
        body.setVisible(next.body() != null);
        bars.setVisible(next.sized());
        note.setText(next.note());
        noteRow.setVisible(next.note() != null);
        noteRow.setToolTipText(next.details());
        note.setToolTipText(next.details());
        buttonRow.setVisible(next.state() == SpacePlan.State.LINK_UNCHECKED
                || next.state() == SpacePlan.State.LINK_FAILED);
        getAccessibleContext().setAccessibleName("Space plan");
        getAccessibleContext().setAccessibleDescription(next.sentence());
        revalidate();
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        Widgets.drawingHints(g2);
        g2.setColor(UnboxTheme.raised());
        int f = UnboxTheme.FOCUS_WIDTH;
        g2.fillRoundRect(f, 0, getWidth() - 2 * f, getHeight(), 8, 8);
        g2.dispose();
    }

    @Override
    public AccessibleContext getAccessibleContext() {
        if (accessibleContext == null) {
            accessibleContext = new AccessibleJPanel() {
                @Override
                public AccessibleRole getAccessibleRole() {
                    return AccessibleRole.PANEL;
                }
            };
        }
        return accessibleContext;
    }

    private final class Bars extends JComponent {
        private static final int LABEL = 21;
        private static final int BAR = 14;
        private static final int GAP = 10;
        private static final int FREE_LABEL = 24;

        private int rows() {
            return plan.keep() || plan.usualBytes() < 0 ? 1 : 2;
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(300, rows() * (LABEL + BAR) + (rows() - 1) * GAP + FREE_LABEL);
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (!plan.sized()) {
                return;
            }
            Graphics2D g2 = (Graphics2D) g.create();
            Widgets.drawingHints(g2);
            g2.setFont(UnboxTheme.font(12));
            FontMetrics fm = g2.getFontMetrics();
            int width = getWidth();
            boolean marker = !plan.freeBeyondScale();
            // Kept inside the component so a marker at either end is still a full 2px
            int markerX = Math.max(1, Math.min(width - 1, (int) Math.round(plan.fraction(plan.freeBytes()) * width)));
            int y = 0;
            int lastBarBottom = 0;
            for (int row = 0; row < rows(); row++) {
                boolean usual = rows() == 2 && row == 0;
                long bytes = usual ? plan.usualBytes() : plan.unboxBytes();
                String name = plan.keep() ? "Needs" : usual ? "Usual way" : "With Unbox";
                String value = plan.amount(bytes);
                g2.setColor(UnboxTheme.text());
                g2.drawString(name, 0, y + fm.getAscent());
                g2.drawString(value, width - fm.stringWidth(value), y + fm.getAscent());
                y += LABEL;

                int w = bytes <= 0 ? 0 : Math.max(4, (int) Math.round(plan.fraction(bytes) * width));
                Shape bar = new RoundRectangle2D.Double(0, y, w, BAR, 8, 8);
                g2.setColor(usual ? UnboxTheme.silver() : UnboxTheme.pink());
                g2.fill(bar);
                if (marker && bytes > plan.freeBytes() && w > markerX) {
                    hatch(g2, bar, markerX, y, w - markerX);
                }
                if (marker) {
                    g2.setColor(UnboxTheme.text());
                    g2.fillRect(markerX - 1, y - 3, 2, BAR + 6);
                }
                lastBarBottom = y + BAR;
                y += BAR + GAP;
            }
            String free = Format.size(plan.freeBytes()) + " free";
            g2.setColor(UnboxTheme.text());
            int labelWidth = fm.stringWidth(free);
            int x = width - labelWidth;
            if (marker) {
                g2.fillRect(markerX - 1, lastBarBottom, 2, 7);
                x = Math.max(0, Math.min(width - labelWidth, markerX - labelWidth / 2));
            }
            g2.drawString(free, x, lastBarBottom + 7 + fm.getAscent());
            g2.dispose();
        }

        /** Diagonal stripes over the part that doesn't fit, so it isn't marked by colour alone. */
        private void hatch(Graphics2D g, Shape bar, int x, int y, int width) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.clip(bar);
            g2.clip(new Rectangle2D.Double(x, y, width, BAR));
            g2.setColor(UnboxTheme.raised());
            g2.fillRect(x, y, width, BAR);
            g2.setColor(UnboxTheme.text());
            g2.setStroke(new BasicStroke(1.6f));
            for (int s = x - BAR; s < x + width + BAR; s += 6) {
                g2.drawLine(s, y + BAR, s + BAR, y);
            }
            g2.dispose();
        }
    }
}

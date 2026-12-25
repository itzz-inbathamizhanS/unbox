package dev.unbox.desktop.views;

import dev.unbox.desktop.theme.UnboxTheme;

import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JToolTip;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.LayoutManager;
import java.awt.RenderingHints;
import java.awt.font.FontRenderContext;
import java.awt.font.LineBreakMeasurer;
import java.awt.font.TextAttribute;
import java.awt.font.TextLayout;
import java.text.AttributedString;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Small building blocks. Everything that shows user text (file names, server errors) here is safe from
 * being read as HTML.
 */
final class Widgets {
    private static final String GAP = "unbox.gap";

    private Widgets() {
    }

    /** Space a {@link Stack} leaves above this child. */
    static <T extends JComponent> T gap(T component, int above) {
        component.putClientProperty(GAP, above);
        return component;
    }

    static JToolTip plainToolTip(JComponent owner) {
        JToolTip tip = new JToolTip();
        tip.putClientProperty("html.disable", Boolean.TRUE);
        tip.setComponent(owner);
        return tip;
    }

    static void drawingHints(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
    }

    /** A label whose colour follows the theme. */
    static final class Label extends JLabel {
        private Supplier<Color> color;

        Label(String text, Font font, Supplier<Color> color) {
            putClientProperty("html.disable", Boolean.TRUE);
            this.color = color;
            setFont(font);
            setText(text);
        }

        void setColor(Supplier<Color> color) {
            this.color = color;
            repaint();
        }

        /** A little slack: glyphs drawn on a scaled display can run wider than the unscaled measurement. */
        @Override
        public Dimension getPreferredSize() {
            Dimension size = super.getPreferredSize();
            return new Dimension(size.width + 2 + size.width / 32, size.height);
        }

        @Override
        public Color getForeground() {
            return color == null ? super.getForeground() : color.get();
        }

        @Override
        public JToolTip createToolTip() {
            return plainToolTip(this);
        }
    }

    /** A panel whose background follows the theme. */
    static class Panel extends JPanel {
        private final Supplier<Color> background;

        Panel(LayoutManager layout, Supplier<Color> background) {
            super(layout);
            this.background = background;
            setOpaque(background != null);
        }

        @Override
        public Color getBackground() {
            return background == null ? super.getBackground() : background.get();
        }
    }

    interface HeightForWidth {
        int heightFor(int width);
    }

    /** Full-width children top to bottom; wrapped text gets the height its width calls for. */
    static class Stack extends Panel implements HeightForWidth {
        Stack(Supplier<Color> background) {
            super(null, background);
            setLayout(new LayoutManager() {
                @Override
                public void addLayoutComponent(String name, Component comp) {
                }

                @Override
                public void removeLayoutComponent(Component comp) {
                }

                @Override
                public Dimension preferredLayoutSize(Container parent) {
                    int width = parent.getWidth() > 0 ? parent.getWidth() : 372;
                    return new Dimension(width, heightFor(width));
                }

                @Override
                public Dimension minimumLayoutSize(Container parent) {
                    return new Dimension(0, 0);
                }

                @Override
                public void layoutContainer(Container parent) {
                    Insets in = parent.getInsets();
                    int width = Math.max(0, parent.getWidth() - in.left - in.right);
                    int y = in.top;
                    for (Component c : parent.getComponents()) {
                        if (c.isVisible()) {
                            y += gapAbove(c);
                            int h = heightOf(c, width);
                            c.setBounds(in.left, y, width, h);
                            y += h;
                        }
                    }
                }
            });
        }

        private static int gapAbove(Component c) {
            return c instanceof JComponent j && j.getClientProperty(GAP) instanceof Integer i ? i : 0;
        }

        private static int heightOf(Component c, int width) {
            return c instanceof HeightForWidth h ? h.heightFor(width) : c.getPreferredSize().height;
        }

        @Override
        public int heightFor(int width) {
            Insets in = getInsets();
            int inner = Math.max(0, width - in.left - in.right);
            int height = in.top + in.bottom;
            for (Component c : getComponents()) {
                if (c.isVisible()) {
                    height += gapAbove(c) + heightOf(c, inner);
                }
            }
            return height;
        }

        @Override
        @SuppressWarnings("deprecation")
        public void reshape(int x, int y, int width, int height) {
            boolean widthChanged = width != getWidth();
            super.reshape(x, y, width, height);
            if (widthChanged) {
                revalidate();
            }
        }
    }

    /** Word-wrapped plain text with a line limit. */
    static final class WrappedText extends JComponent implements HeightForWidth {
        private String text = "";
        private Supplier<Color> color;
        private final int maxLines;
        private final int inset;

        WrappedText(Font font, Supplier<Color> color, int maxLines) {
            this(font, color, maxLines, UnboxTheme.FOCUS_WIDTH);
        }

        WrappedText(Font font, Supplier<Color> color, int maxLines, int inset) {
            this.color = color;
            this.maxLines = maxLines;
            this.inset = inset;
            setFont(font);
        }

        void setText(String value) {
            String next = value == null ? "" : value;
            if (!next.equals(text)) {
                text = next;
                getAccessibleContext().setAccessibleName(text);
                revalidate();
                repaint();
            }
        }

        void setColor(Supplier<Color> value) {
            color = value;
            repaint();
        }

        private List<TextLayout> layout(int width) {
            List<TextLayout> lines = new ArrayList<>();
            int room = Math.max(20, width - 2 * inset);
            FontRenderContext frc = new FontRenderContext(null, true, true);
            for (String paragraph : text.split("\n")) {
                if (paragraph.isEmpty()) {
                    continue;
                }
                AttributedString styled = new AttributedString(paragraph);
                styled.addAttribute(TextAttribute.FONT, getFont());
                LineBreakMeasurer measurer = new LineBreakMeasurer(styled.getIterator(), frc);
                while (measurer.getPosition() < paragraph.length()) {
                    int start = measurer.getPosition();
                    TextLayout next = measurer.nextLayout(room);
                    if (lines.size() == maxLines - 1 && measurer.getPosition() < paragraph.length()) {
                        // Last allowed line: keep the end of the message, shorten the middle
                        next = new TextLayout(Format.middleEllipsis(paragraph.substring(start), room,
                                s -> (int) Math.ceil(new TextLayout(s, getFont(), frc).getAdvance())), getFont(), frc);
                        lines.add(next);
                        return lines;
                    }
                    lines.add(next);
                    if (lines.size() >= maxLines) {
                        return lines;
                    }
                }
            }
            return lines;
        }

        private int lineHeight() {
            return getFontMetrics(getFont()).getHeight() + 1;
        }

        @Override
        public int heightFor(int width) {
            return text.isEmpty() ? 0 : layout(width).size() * lineHeight();
        }

        @Override
        public Dimension getPreferredSize() {
            int width = getWidth() > 0 ? getWidth() : 340;
            return new Dimension(width, heightFor(width));
        }

        @Override
        public JToolTip createToolTip() {
            return plainToolTip(this);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            drawingHints(g2);
            g2.setColor(color.get());
            FontMetrics fm = g2.getFontMetrics(getFont());
            int y = fm.getAscent();
            for (TextLayout line : layout(getWidth())) {
                line.draw(g2, inset, y);
                y += lineHeight();
            }
            g2.dispose();
        }

        @Override
        public AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) {
                accessibleContext = new AccessibleJComponent() {
                    @Override
                    public AccessibleRole getAccessibleRole() {
                        return AccessibleRole.LABEL;
                    }
                };
            }
            return accessibleContext;
        }
    }

    /** One line, shortened in the middle when it doesn't fit; the full text is the tooltip. */
    static final class MiddleLabel extends JComponent {
        private String text = "";

        MiddleLabel(Font font) {
            setFont(font);
        }

        void setText(String value) {
            if (!value.equals(text)) {
                text = value;
                setToolTipText(value);
                getAccessibleContext().setAccessibleName(value);
                repaint();
            }
        }

        String getText() {
            return text;
        }

        @Override
        public Dimension getPreferredSize() {
            return new Dimension(40, getFontMetrics(getFont()).getHeight());
        }

        @Override
        public JToolTip createToolTip() {
            return plainToolTip(this);
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            drawingHints(g2);
            g2.setFont(getFont());
            g2.setColor(UnboxTheme.text());
            FontMetrics fm = g2.getFontMetrics();
            String shown = Format.middleEllipsis(text, getWidth() - UnboxTheme.FOCUS_WIDTH, fm::stringWidth);
            g2.drawString(shown, UnboxTheme.FOCUS_WIDTH, (getHeight() - fm.getHeight()) / 2 + fm.getAscent());
            g2.dispose();
        }

        @Override
        public AccessibleContext getAccessibleContext() {
            if (accessibleContext == null) {
                accessibleContext = new AccessibleJComponent() {
                    @Override
                    public AccessibleRole getAccessibleRole() {
                        return AccessibleRole.LABEL;
                    }
                };
            }
            return accessibleContext;
        }
    }

    /** Wrapped, non-HTML message text for option panes. */
    static JTextArea messageText(String text) {
        JTextArea area = new JTextArea(text);
        area.setEditable(false);
        area.setFocusable(false);
        area.setOpaque(false);
        area.setBorder(null);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(UnboxTheme.font(13));
        area.setSize(380, Short.MAX_VALUE);
        area.setPreferredSize(new Dimension(380, area.getPreferredSize().height));
        return area;
    }

    static void tell(Component parent, String title, String text) {
        JOptionPane.showMessageDialog(parent, messageText(text), title, JOptionPane.PLAIN_MESSAGE);
    }

    /** Returns the index of the chosen option, or -1 if the dialog was closed. */
    static int choose(Component parent, String title, String text, int initial, String... options) {
        return JOptionPane.showOptionDialog(parent, messageText(text), title, JOptionPane.DEFAULT_OPTION,
                JOptionPane.PLAIN_MESSAGE, null, options, options[initial]);
    }
}

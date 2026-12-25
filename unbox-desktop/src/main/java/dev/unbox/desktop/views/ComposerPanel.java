package dev.unbox.desktop.views;

import com.formdev.flatlaf.FlatClientProperties;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPasswordField;
import javax.swing.JScrollBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.KeyStroke;
import javax.swing.Scrollable;
import javax.swing.SpinnerNumberModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.Image;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BaseMultiResolutionImage;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** The left pane: what to unbox, where to, and whether it fits. */
final class ComposerPanel extends Widgets.Panel {
    static final int WIDTH = 420;
    private static final int PAD = 24 - UnboxTheme.FOCUS_WIDTH;
    private static final int FIELD_HEIGHT = 36 + 2 * UnboxTheme.FOCUS_WIDTH;
    private static final int PRIMARY_HEIGHT = 40 + 2 * UnboxTheme.FOCUS_WIDTH;

    final JTextField source = new JTextField();
    final JTextField output = new JTextField(Path.of(System.getProperty("user.home"), "Downloads", "Unboxed").toString());
    final JPasswordField password = new JPasswordField();
    final JSpinner threads = new JSpinner(new SpinnerNumberModel(4, 1, 12, 1));
    final JButton browseSource = UnboxTheme.secondaryButton("Browse");
    final JButton browseOutput = UnboxTheme.secondaryButton("Browse");
    final JButton headers = UnboxTheme.secondaryButton("HTTP headers");
    final JButton theme = UnboxTheme.secondaryButton("");
    final JButton unbox = UnboxTheme.primaryButton("Unbox");
    final JButton chooseFiles = UnboxTheme.secondaryButton("Choose files");
    final JToggleButton clearChoice = new JToggleButton("Clear as it unpacks", true);
    final JToggleButton keepChoice = new JToggleButton("Keep");
    final SpacePlanView plan = new SpacePlanView();

    private final JButton moreToggle = UnboxTheme.secondaryButton("More options");
    private final Widgets.Stack more = new Widgets.Stack(null);
    private final Widgets.Stack archive = new Widgets.Stack(null);
    private final Widgets.Label archiveHint = new Widgets.Label("", UnboxTheme.font(12), UnboxTheme::muted);

    private static final class Content extends Widgets.Stack implements Scrollable {
        private JScrollBar bar;

        Content() {
            super(UnboxTheme::surface);
        }

        /** The scroll bar sits inside the right padding, so edges don't move when it appears. */
        @Override
        public Insets getInsets() {
            int taken = bar != null && bar.isVisible() ? bar.getWidth() : 0;
            return new Insets(0, PAD, 8, Math.max(0, PAD - taken));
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

    ComposerPanel() {
        super(new BorderLayout(), UnboxTheme::surface);
        add(header(), BorderLayout.NORTH);

        Content content = new Content();
        content.add(fieldLabel("Link or file", source));
        content.add(Widgets.gap(withButton(source, browseSource), 2));
        source.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Paste a link or choose a file");
        browseSource.getAccessibleContext().setAccessibleName("Browse for an archive");
        content.add(Widgets.gap(fieldLabel("Unpack into", output), 8));
        content.add(Widgets.gap(withButton(output, browseOutput), 2));
        browseOutput.getAccessibleContext().setAccessibleName("Browse for an output folder");
        content.add(Widgets.gap(plan, 16));

        archive.add(plainLabel("Archive"));
        archive.add(Widgets.gap(segmented(), 2));
        archiveHint.setBorder(BorderFactory.createEmptyBorder(0, UnboxTheme.FOCUS_WIDTH, 0, 0));
        archive.add(Widgets.gap(archiveHint, 4));
        content.add(Widgets.gap(archive, 16));
        keepChoice.addItemListener(e -> updateArchiveHint());
        updateArchiveHint();

        moreToggle.setIcon(Icons.chevron(this::moreOpen));
        moreToggle.putClientProperty(FlatClientProperties.STYLE,
                "background: $Unbox.surface; focusedBackground: $Unbox.surface; margin: 2,4,2,8");
        Widgets.Panel moreRow = new Widgets.Panel(new BorderLayout(), null);
        moreRow.add(moreToggle, BorderLayout.WEST);
        content.add(Widgets.gap(moreRow, 12));
        more.add(fieldLabel("Password", password));
        password.setPreferredSize(new Dimension(10, FIELD_HEIGHT));
        more.add(Widgets.gap(password, 2));
        more.add(Widgets.gap(fieldLabel("Connections", threads), 8));
        Widgets.Panel connections = new Widgets.Panel(new BorderLayout(), null);
        threads.setPreferredSize(new Dimension(88, FIELD_HEIGHT));
        headers.setPreferredSize(new Dimension(180, FIELD_HEIGHT));
        connections.add(threads, BorderLayout.WEST);
        connections.add(headers, BorderLayout.EAST);
        more.add(Widgets.gap(connections, 2));
        more.setVisible(false);
        content.add(Widgets.gap(more, 8));
        moreToggle.addActionListener(e -> setMoreOpen(!moreOpen()));

        JScrollPane scroll = new JScrollPane(content, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getViewport().setOpaque(false);
        scroll.setOpaque(false);
        scroll.getVerticalScrollBar().setUnitIncrement(24);
        content.bar = scroll.getVerticalScrollBar();
        content.bar.putClientProperty(FlatClientProperties.STYLE, "track: $Unbox.surface");
        add(scroll, BorderLayout.CENTER);
        keepFocusedControlVisible(content);

        Widgets.Panel actions = new Widgets.Panel(new BorderLayout(4, 0), null);
        actions.setBorder(BorderFactory.createEmptyBorder(8, PAD, PAD, PAD));
        unbox.setPreferredSize(new Dimension(100, PRIMARY_HEIGHT));
        chooseFiles.setPreferredSize(new Dimension(128, PRIMARY_HEIGHT));
        actions.add(unbox, BorderLayout.CENTER);
        actions.add(chooseFiles, BorderLayout.EAST);
        add(actions, BorderLayout.SOUTH);
        showArchiveChoice(false);
    }

    @Override
    public Dimension getPreferredSize() {
        return new Dimension(WIDTH, super.getPreferredSize().height);
    }

    private JComponent header() {
        Widgets.Panel header = new Widgets.Panel(new BorderLayout(), null);
        header.setBorder(BorderFactory.createEmptyBorder(PAD - 2, PAD, 16, PAD));
        Widgets.Label mark = new Widgets.Label("Unbox", UnboxTheme.bold(22), UnboxTheme::text);
        mark.setBorder(BorderFactory.createEmptyBorder(0, UnboxTheme.FOCUS_WIDTH, 0, 0));
        Image image = markImage();
        if (image != null) {
            mark.setIcon(markIcon(image));
            mark.setIconTextGap(8);
        }
        header.add(mark, BorderLayout.WEST);
        theme.setPreferredSize(new Dimension(FIELD_HEIGHT, FIELD_HEIGHT));
        theme.putClientProperty(FlatClientProperties.STYLE,
                "background: $Unbox.surface; focusedBackground: $Unbox.surface; margin: 0,0,0,0");
        updateThemeButton();
        header.add(theme, BorderLayout.EAST);
        return header;
    }

    private static Icon markIcon(Image image) {
        return new Icon() {
            @Override
            public void paintIcon(Component c, Graphics g, int x, int y) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g2.drawImage(image, x, y, 32, 32, c);
                g2.dispose();
            }

            @Override
            public int getIconWidth() {
                return 32;
            }

            @Override
            public int getIconHeight() {
                return 32;
            }
        };
    }

    /** Every size of the application icon, so the toolkit can pick the sharpest for the screen. */
    static List<Image> iconImages() {
        List<Image> images = new ArrayList<>();
        for (int size : new int[]{16, 24, 32, 48, 64, 128, 256}) {
            URL url = ComposerPanel.class.getResource("/icons/unbox-" + size + ".png");
            if (url != null) {
                try {
                    images.add(ImageIO.read(url));
                } catch (IOException ignored) {
                    // A missing icon size only costs sharpness
                }
            }
        }
        return images;
    }

    private static Image markImage() {
        List<Image> images = iconImages().stream().filter(i -> i.getWidth(null) >= 32).toList();
        return images.isEmpty() ? null : new BaseMultiResolutionImage(images.toArray(Image[]::new));
    }

    void updateThemeButton() {
        boolean dark = UnboxTheme.isDarkMode();
        theme.setIcon(dark ? Icons.sun() : Icons.moon());
        String label = dark ? "Switch to light theme" : "Switch to dark theme";
        theme.setToolTipText(label);
        theme.getAccessibleContext().setAccessibleName(label);
    }

    private static Widgets.Label plainLabel(String text) {
        Widgets.Label label = new Widgets.Label(text, UnboxTheme.font(12), UnboxTheme::muted);
        label.setBorder(BorderFactory.createEmptyBorder(0, UnboxTheme.FOCUS_WIDTH, 0, 0));
        return label;
    }

    private static Widgets.Label fieldLabel(String text, JComponent target) {
        Widgets.Label label = plainLabel(text);
        label.setLabelFor(target);
        return label;
    }

    private static JComponent withButton(JTextField field, JButton button) {
        Widgets.Panel row = new Widgets.Panel(new BorderLayout(4, 0), null);
        field.setPreferredSize(new Dimension(10, FIELD_HEIGHT));
        button.setPreferredSize(new Dimension(84, FIELD_HEIGHT));
        row.add(field, BorderLayout.CENTER);
        row.add(button, BorderLayout.EAST);
        return row;
    }

    private JComponent segmented() {
        Widgets.Panel track = new Widgets.Panel(new GridLayout(1, 2), null) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                Widgets.drawingHints(g2);
                g2.setColor(UnboxTheme.raised());
                int f = UnboxTheme.FOCUS_WIDTH;
                g2.fillRoundRect(f, f, getWidth() - 2 * f, getHeight() - 2 * f, 10, 10);
                g2.dispose();
            }
        };
        ButtonGroup group = new ButtonGroup();
        for (JToggleButton b : new JToggleButton[]{clearChoice, keepChoice}) {
            group.add(b);
            b.putClientProperty(FlatClientProperties.STYLE, "borderWidth: 0");
            b.setPreferredSize(new Dimension(10, FIELD_HEIGHT));
            track.add(b);
        }
        // Only the selected half takes Tab focus, so the arrow keys move between the two
        arrowTo(clearChoice, keepChoice, KeyEvent.VK_RIGHT, KeyEvent.VK_DOWN);
        arrowTo(keepChoice, clearChoice, KeyEvent.VK_LEFT, KeyEvent.VK_UP);
        return track;
    }

    private static void arrowTo(JToggleButton from, JToggleButton to, int... keys) {
        for (int key : keys) {
            from.getInputMap().put(KeyStroke.getKeyStroke(key, 0), "other");
        }
        from.getActionMap().put("other", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                to.requestFocusInWindow();
                to.doClick(0);
            }
        });
    }

    private void updateArchiveHint() {
        archiveHint.setText(keepChoice.isSelected()
                ? "The archive stays. You need room for all the files."
                : "Frees space while unpacking, then deletes the archive.");
    }

    void showArchiveChoice(boolean show) {
        if (archive.isVisible() != show) {
            archive.setVisible(show);
            archive.revalidate();
            archive.repaint();
        }
    }

    boolean moreOpen() {
        return more != null && more.isVisible();
    }

    void setMoreOpen(boolean open) {
        more.setVisible(open);
        moreToggle.getAccessibleContext().setAccessibleDescription(open ? "Expanded" : "Collapsed");
        more.revalidate();
        moreToggle.repaint();
    }

    void setHeaderCount(int count) {
        headers.setText(count == 0 ? "HTTP headers" : "HTTP headers (" + count + ")");
    }

    /** With a short window the middle scrolls; follow the keyboard. */
    private static void keepFocusedControlVisible(Container root) {
        for (Component c : root.getComponents()) {
            if (c instanceof JComponent j) {
                j.addFocusListener(new FocusAdapter() {
                    @Override
                    public void focusGained(FocusEvent e) {
                        j.scrollRectToVisible(new Rectangle(0, 0, j.getWidth(), j.getHeight()));
                    }
                });
                keepFocusedControlVisible(j);
            }
        }
    }
}

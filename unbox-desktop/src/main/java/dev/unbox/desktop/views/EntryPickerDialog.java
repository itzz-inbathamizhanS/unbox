package dev.unbox.desktop.views;

import com.formdev.flatlaf.FlatClientProperties;
import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.JToolTip;
import javax.swing.KeyStroke;
import javax.swing.RowFilter;
import javax.swing.SwingConstants;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.table.TableColumn;
import javax.swing.table.TableRowSorter;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.KeyboardFocusManager;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Choose which files to unbox. */
public class EntryPickerDialog extends JDialog {
    private boolean confirmed = false;
    private Set<String> selectedResult = null;

    private final List<ArchiveEntryInfo> files;
    private final EntryTableModel model;
    private final JTable table;
    private final Widgets.Label summary = new Widgets.Label("", UnboxTheme.font(12), UnboxTheme::muted);
    private final JButton confirm = UnboxTheme.primaryButton("");

    /**
     * @param archiveName shown in the heading
     * @param note        why the listing is incomplete, or null when it is complete
     */
    public EntryPickerDialog(JFrame owner, String archiveName, List<ArchiveEntryInfo> entries, String note) {
        super(owner, "Choose files", true);
        files = entries.stream().filter(e -> !e.directory()).toList();
        model = new EntryTableModel(files);
        setSize(780, 560);
        setMinimumSize(new Dimension(560, 400));
        setLocationRelativeTo(owner);
        getRootPane().putClientProperty("JRootPane.titleBarBackground", UnboxTheme.surface());
        getRootPane().putClientProperty("JRootPane.titleBarForeground", UnboxTheme.text());

        Widgets.Panel content = new Widgets.Panel(new BorderLayout(0, 8), UnboxTheme::surface);
        content.setBorder(BorderFactory.createEmptyBorder(22, 22, 22, 22));
        setContentPane(content);

        table = new JTable(model);
        table.setRowHeight(32);
        table.setFillsViewportHeight(true);
        table.getAccessibleContext().setAccessibleName("Files in " + archiveName);
        TableRowSorter<EntryTableModel> sorter = new TableRowSorter<>(model);
        sorter.setSortable(0, false);
        table.setRowSorter(sorter);
        setUpColumns();
        setUpInput();

        Widgets.Stack top = new Widgets.Stack(null);
        Widgets.MiddleLabel heading = new Widgets.MiddleLabel(UnboxTheme.bold(20));
        heading.setText("Choose files from " + archiveName);
        top.add(heading);
        long total = files.stream().mapToLong(ArchiveEntryInfo::safeUncompressedSize).sum();
        Widgets.WrappedText counts = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::muted, 1);
        counts.setText(Format.count(files.size(), "file") + ", " + Format.size(total));
        top.add(Widgets.gap(counts, 2));
        if (note != null && !note.isBlank()) {
            Widgets.WrappedText why = new Widgets.WrappedText(UnboxTheme.font(12), UnboxTheme::warn, 3);
            why.setText(note);
            top.add(Widgets.gap(why, 4));
        }

        JTextField filter = new JTextField();
        filter.putClientProperty(FlatClientProperties.PLACEHOLDER_TEXT, "Filter files by name");
        filter.getAccessibleContext().setAccessibleName("Filter files by name");
        filter.getDocument().addDocumentListener(new DocumentListener() {
            private void apply() {
                String text = filter.getText().trim();
                sorter.setRowFilter(text.isEmpty() ? null : RowFilter.regexFilter("(?iu)" + Pattern.quote(text), 1));
                table.getTableHeader().repaint();
            }

            @Override
            public void insertUpdate(DocumentEvent e) {
                apply();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                apply();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                apply();
            }
        });
        JButton selectAll = UnboxTheme.secondaryButton("Select all");
        selectAll.addActionListener(e -> setVisibleRows(true));
        JButton clear = UnboxTheme.secondaryButton("Clear");
        clear.addActionListener(e -> setVisibleRows(false));
        Widgets.Panel filterRow = new Widgets.Panel(null, null);
        filterRow.setLayout(new BoxLayout(filterRow, BoxLayout.X_AXIS));
        for (JButton b : new JButton[]{selectAll, clear}) {
            Dimension size = new Dimension(b.getPreferredSize().width, 40);
            b.setPreferredSize(size);
            b.setMaximumSize(size);
        }
        filter.setPreferredSize(new Dimension(100, 40));
        filter.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        filterRow.add(filter);
        filterRow.add(Box.createHorizontalStrut(4));
        filterRow.add(selectAll);
        filterRow.add(clear);
        top.add(Widgets.gap(filterRow, 12));
        content.add(top, BorderLayout.NORTH);

        JScrollPane scroll = new JScrollPane(table, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder(0, 2, 0, 2));
        content.add(scroll, BorderLayout.CENTER);

        JButton cancel = UnboxTheme.secondaryButton("Cancel");
        cancel.addActionListener(e -> dispose());
        confirm.addActionListener(e -> confirmSelection());
        Widgets.Panel bottom = new Widgets.Panel(new BorderLayout(), null);
        summary.setBorder(BorderFactory.createEmptyBorder(0, 2, 0, 0));
        bottom.add(summary, BorderLayout.WEST);
        Widgets.Panel right = new Widgets.Panel(null, null);
        right.setLayout(new BoxLayout(right, BoxLayout.X_AXIS));
        right.add(cancel);
        right.add(Box.createHorizontalStrut(4));
        right.add(confirm);
        bottom.add(right, BorderLayout.EAST);
        content.add(bottom, BorderLayout.SOUTH);

        getRootPane().setDefaultButton(confirm);
        bind(getRootPane(), JComponent.WHEN_IN_FOCUSED_WINDOW, KeyEvent.VK_ESCAPE, "cancel", this::dispose);
        model.addTableModelListener(e -> refreshSummary());
        refreshSummary();
    }

    public boolean showDialog() {
        setVisible(true);
        return confirmed;
    }

    /** The chosen names, or null when everything is chosen. */
    public Set<String> getSelectedResult() {
        return selectedResult;
    }

    private void confirmSelection() {
        Set<String> picked = new LinkedHashSet<>();
        for (int i = 0; i < files.size(); i++) {
            if (model.checked[i]) {
                picked.add(files.get(i).name());
            }
        }
        if (picked.isEmpty()) {
            return;
        }
        selectedResult = picked.size() == files.size() ? null : picked;
        confirmed = true;
        dispose();
    }

    private void refreshSummary() {
        long bytes = 0;
        int count = 0;
        for (int i = 0; i < files.size(); i++) {
            if (model.checked[i]) {
                count++;
                bytes += files.get(i).safeUncompressedSize();
            }
        }
        summary.setText(count + " of " + Format.count(files.size(), "file") + ", " + Format.size(bytes));
        confirm.setText(count == files.size() && count > 1 ? "Unbox all " + count + " files"
                : "Unbox " + Format.count(count, "file"));
        confirm.setEnabled(count > 0);
        table.getTableHeader().repaint();
    }

    /** Select all and Clear act on the rows the filter leaves visible. */
    private void setVisibleRows(boolean value) {
        for (int row = 0; row < table.getRowCount(); row++) {
            model.checked[table.convertRowIndexToModel(row)] = value;
        }
        model.changed();
    }

    private void toggle(int[] viewRows) {
        if (viewRows.length == 0) {
            return;
        }
        boolean value = false;
        for (int row : viewRows) {
            value |= !model.checked[table.convertRowIndexToModel(row)];
        }
        for (int row : viewRows) {
            int i = table.convertRowIndexToModel(row);
            model.checked[i] = value;
            model.fireTableRowsUpdated(i, i);
        }
    }

    private void setUpInput() {
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                int row = table.rowAtPoint(e.getPoint());
                if (row >= 0 && e.getButton() == MouseEvent.BUTTON1 && !e.isShiftDown() && !e.isControlDown()
                        && !e.isMetaDown()) {
                    toggle(new int[]{row});
                }
            }
        });
        bind(table, JComponent.WHEN_FOCUSED, KeyEvent.VK_SPACE, "toggle", () -> toggle(table.getSelectedRows()));
        bind(table, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_ENTER, "confirm", this::confirmSelection);
        bind(table, JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT, KeyEvent.VK_ESCAPE, "cancel", this::dispose);
        // Tab leaves the table instead of walking its cells
        table.setFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS, null);
        table.setFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS, null);
    }

    private static void bind(JComponent c, int condition, int key, String name, Runnable action) {
        c.getInputMap(condition).put(KeyStroke.getKeyStroke(key, 0), name);
        c.getActionMap().put(name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }

    private void setUpColumns() {
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setFont(UnboxTheme.font(12));
        TableColumn check = table.getColumnModel().getColumn(0);
        check.setMinWidth(44);
        check.setMaxWidth(44);
        TableColumn name = table.getColumnModel().getColumn(1);
        TableColumn size = table.getColumnModel().getColumn(2);
        size.setMinWidth(100);
        size.setMaxWidth(100);

        JCheckBox box = new JCheckBox();
        box.setHorizontalAlignment(SwingConstants.CENTER);
        check.setCellRenderer((t, value, selected, focus, row, col) -> {
            box.setSelected(Boolean.TRUE.equals(value));
            box.setBackground(selected ? t.getSelectionBackground() : t.getBackground());
            box.setOpaque(true);
            box.getAccessibleContext().setAccessibleName("Include " + files.get(t.convertRowIndexToModel(row)).name());
            return box;
        });

        JCheckBox all = new JCheckBox();
        all.setHorizontalAlignment(SwingConstants.CENTER);
        all.getAccessibleContext().setAccessibleName("Select all shown files");
        check.setHeaderRenderer((t, value, selected, focus, row, col) -> {
            int on = 0;
            for (int r = 0; r < t.getRowCount(); r++) {
                on += model.checked[t.convertRowIndexToModel(r)] ? 1 : 0;
            }
            all.setSelected(on > 0 && on == t.getRowCount());
            all.putClientProperty(FlatClientProperties.SELECTED_STATE,
                    on > 0 && on < t.getRowCount() ? FlatClientProperties.SELECTED_STATE_INDETERMINATE : null);
            all.setOpaque(false);
            return all;
        });
        table.getTableHeader().addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (table.getTableHeader().columnAtPoint(e.getPoint()) == 0) {
                    boolean anyOff = false;
                    for (int r = 0; r < table.getRowCount(); r++) {
                        anyOff |= !model.checked[table.convertRowIndexToModel(r)];
                    }
                    setVisibleRows(anyOff);
                }
            }
        });

        NameCell nameCell = new NameCell();
        name.setCellRenderer((t, value, selected, focus, row, col) -> {
            nameCell.show(files.get(t.convertRowIndexToModel(row)),
                    selected ? t.getSelectionBackground() : t.getBackground());
            return nameCell;
        });
        name.setHeaderRenderer(alignedHeader(SwingConstants.LEFT));

        Widgets.Label sizeCell = new Widgets.Label("", UnboxTheme.font(13), UnboxTheme::text);
        sizeCell.setHorizontalAlignment(SwingConstants.RIGHT);
        sizeCell.setBorder(BorderFactory.createEmptyBorder(0, 0, 0, 8));
        sizeCell.setOpaque(true);
        size.setCellRenderer((t, value, selected, focus, row, col) -> {
            sizeCell.setText(Format.size((Long) value));
            sizeCell.setBackground(selected ? t.getSelectionBackground() : t.getBackground());
            return sizeCell;
        });
        size.setHeaderRenderer(alignedHeader(SwingConstants.RIGHT));
    }

    private TableCellRenderer alignedHeader(int alignment) {
        return (t, value, selected, focus, row, col) -> {
            // Asked for each time: a theme change replaces the header's default renderer
            Component c = t.getTableHeader().getDefaultRenderer()
                    .getTableCellRendererComponent(t, value, selected, focus, row, col);
            if (c instanceof JLabel label) {
                label.setHorizontalAlignment(alignment);
                label.setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
            }
            return c;
        };
    }

    /** File name, then its folder in muted text, with a lock for encrypted entries. Plain painted text. */
    private static final class NameCell extends JComponent {
        private String name = "";
        private String folder = "";
        private boolean encrypted;
        private Color fill;

        void show(ArchiveEntryInfo entry, Color background) {
            String path = entry.name();
            int cut = path.lastIndexOf('/');
            name = path.substring(cut + 1);
            folder = cut < 0 ? "" : path.substring(0, cut);
            encrypted = entry.encrypted();
            fill = background;
            setToolTipText(encrypted ? path + " (encrypted)" : path);
            getAccessibleContext().setAccessibleName(getToolTipText());
        }

        @Override
        public JToolTip createToolTip() {
            return Widgets.plainToolTip(this);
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

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            Widgets.drawingHints(g2);
            g2.setColor(fill);
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setFont(UnboxTheme.font(13));
            FontMetrics fm = g2.getFontMetrics();
            int y = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            int x = 8;
            String shown = Format.middleEllipsis(name, getWidth() - x - 8 - (encrypted ? 22 : 0), fm::stringWidth);
            g2.setColor(UnboxTheme.text());
            g2.drawString(shown, x, y);
            x += fm.stringWidth(shown);
            if (encrypted) {
                Icons.lock(UnboxTheme::muted).paintIcon(this, g2, x + 6, (getHeight() - 16) / 2);
                x += 22;
            }
            int left = getWidth() - x - 20;
            if (!folder.isEmpty() && left > 40) {
                g2.setColor(UnboxTheme.muted());
                g2.drawString(Format.middleEllipsis(folder, left, fm::stringWidth), x + 12, y);
            }
            g2.dispose();
        }
    }

    private static final class EntryTableModel extends AbstractTableModel {
        private final List<ArchiveEntryInfo> rows;
        private final boolean[] checked;

        EntryTableModel(List<ArchiveEntryInfo> rows) {
            this.rows = rows;
            this.checked = new boolean[rows.size()];
            java.util.Arrays.fill(this.checked, true);
        }

        void changed() {
            if (!rows.isEmpty()) {
                fireTableRowsUpdated(0, rows.size() - 1);
            }
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return 3;
        }

        @Override
        public String getColumnName(int col) {
            return switch (col) {
                case 0 -> "Include";
                case 1 -> "Name";
                default -> "Size";
            };
        }

        @Override
        public Class<?> getColumnClass(int col) {
            return switch (col) {
                case 0 -> Boolean.class;
                case 1 -> String.class;
                default -> Long.class;
            };
        }

        @Override
        public Object getValueAt(int row, int col) {
            ArchiveEntryInfo info = rows.get(row);
            return switch (col) {
                case 0 -> checked[row];
                case 1 -> info.name();
                default -> info.safeUncompressedSize();
            };
        }
    }
}

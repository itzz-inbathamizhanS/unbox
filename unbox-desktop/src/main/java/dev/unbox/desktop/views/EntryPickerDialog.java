package dev.unbox.desktop.views;

import dev.unbox.core.model.ArchiveEntryInfo;
import dev.unbox.core.util.UnboxUtils;
import dev.unbox.desktop.theme.UnboxTheme;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.RowFilter;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.TableRowSorter;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Font;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Modal dialog allowing the user to preview archive contents and select specific entries
 * before downloading or extracting.
 */
public class EntryPickerDialog extends JDialog {
    private boolean confirmed = false;
    private Set<String> selectedResult = null;

    public EntryPickerDialog(JFrame owner, String title, List<ArchiveEntryInfo> entries, String note) {
        super(owner, title, true);
        setSize(760, 520);
        setLocationRelativeTo(owner);
        setLayout(new BorderLayout(10, 10));
        getContentPane().setBackground(UnboxTheme.bg());

        List<ArchiveEntryInfo> fileEntries = entries.stream().filter(e -> !e.directory()).toList();
        EntryTableModel model = new EntryTableModel(fileEntries);
        JTable table = new JTable(model);
        table.setRowHeight(26);
        table.getColumnModel().getColumn(0).setMaxWidth(60);
        table.getColumnModel().getColumn(2).setMaxWidth(120);

        TableRowSorter<EntryTableModel> sorter = new TableRowSorter<>(model);
        table.setRowSorter(sorter);

        JPanel top = new JPanel(new BorderLayout(8, 6));
        top.setOpaque(false);
        top.setBorder(BorderFactory.createEmptyBorder(12, 14, 0, 14));

        JLabel infoLabel = new JLabel(note == null ? "Select files to extract:" : note);
        infoLabel.setForeground(UnboxTheme.muted());

        JTextField searchField = new JTextField();
        searchField.putClientProperty("JTextField.placeholderText", "Filter files by name...");
        searchField.getDocument().addDocumentListener((SimpleDocumentListener) e -> {
            String text = searchField.getText().trim();
            sorter.setRowFilter(text.isEmpty() ? null : RowFilter.regexFilter("(?i)" + java.util.regex.Pattern.quote(text), 1));
        });

        top.add(infoLabel, BorderLayout.NORTH);
        top.add(searchField, BorderLayout.CENTER);
        add(top, BorderLayout.NORTH);

        JScrollPane scroll = new JScrollPane(table);
        scroll.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(0, 14, 0, 14),
                BorderFactory.createLineBorder(UnboxTheme.border())
        ));
        add(scroll, BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout());
        bottom.setOpaque(false);
        bottom.setBorder(BorderFactory.createEmptyBorder(0, 14, 12, 14));

        JLabel summaryLabel = new JLabel();
        summaryLabel.setFont(new Font("Segoe UI", Font.BOLD, 12));
        Runnable refreshSummary = () -> {
            long total = 0;
            int count = 0;
            for (int i = 0; i < fileEntries.size(); i++) {
                if (model.checked[i]) {
                    count++;
                    total += fileEntries.get(i).safeUncompressedSize();
                }
            }
            summaryLabel.setText(count + " / " + fileEntries.size() + " files selected (" + UnboxUtils.formatBytes(total) + ")");
        };
        model.addTableModelListener(e -> refreshSummary.run());
        refreshSummary.run();

        JPanel leftBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        leftBtns.setOpaque(false);
        JButton selectAll = UnboxTheme.secondaryButton("Select All");
        selectAll.addActionListener(e -> model.setAll(true));
        JButton selectNone = UnboxTheme.secondaryButton("Clear");
        selectNone.addActionListener(e -> model.setAll(false));
        leftBtns.add(selectAll);
        leftBtns.add(selectNone);
        leftBtns.add(summaryLabel);

        JPanel rightBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        rightBtns.setOpaque(false);
        JButton cancel = UnboxTheme.secondaryButton("Cancel");
        cancel.addActionListener(e -> dispose());
        JButton extractBtn = UnboxTheme.primaryButton("Unbox Selected");
        extractBtn.addActionListener(e -> {
            Set<String> picked = new LinkedHashSet<>();
            for (int i = 0; i < fileEntries.size(); i++) {
                if (model.checked[i]) {
                    picked.add(fileEntries.get(i).name());
                }
            }
            if (picked.isEmpty()) {
                javax.swing.JOptionPane.showMessageDialog(this, "Please select at least 1 file to extract.");
                return;
            }
            selectedResult = picked.size() == fileEntries.size() ? null : picked;
            confirmed = true;
            dispose();
        });
        rightBtns.add(cancel);
        rightBtns.add(extractBtn);

        bottom.add(leftBtns, BorderLayout.WEST);
        bottom.add(rightBtns, BorderLayout.EAST);
        add(bottom, BorderLayout.SOUTH);
    }

    public boolean showDialog() {
        setVisible(true);
        return confirmed;
    }

    public Set<String> getSelectedResult() {
        return selectedResult;
    }

    private static final class EntryTableModel extends AbstractTableModel {
        private final List<ArchiveEntryInfo> rows;
        private final boolean[] checked;

        EntryTableModel(List<ArchiveEntryInfo> rows) {
            this.rows = rows;
            this.checked = new boolean[rows.size()];
            java.util.Arrays.fill(this.checked, true);
        }

        void setAll(boolean value) {
            java.util.Arrays.fill(checked, value);
            fireTableDataChanged();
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
                case 0 -> "Pick";
                case 1 -> "File Path";
                case 2 -> "Size";
                default -> "";
            };
        }

        @Override
        public Class<?> getColumnClass(int col) {
            return col == 0 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int row, int col) {
            return col == 0;
        }

        @Override
        public Object getValueAt(int row, int col) {
            ArchiveEntryInfo info = rows.get(row);
            return switch (col) {
                case 0 -> checked[row];
                case 1 -> info.encrypted() ? info.name() + "  [Encrypted]" : info.name();
                case 2 -> UnboxUtils.formatBytes(info.safeUncompressedSize());
                default -> "";
            };
        }

        @Override
        public void setValueAt(Object aValue, int row, int col) {
            if (col == 0 && aValue instanceof Boolean b) {
                checked[row] = b;
                fireTableCellUpdated(row, col);
            }
        }
    }

    @FunctionalInterface
    interface SimpleDocumentListener extends javax.swing.event.DocumentListener {
        void update(javax.swing.event.DocumentEvent e);
        @Override default void insertUpdate(javax.swing.event.DocumentEvent e) { update(e); }
        @Override default void removeUpdate(javax.swing.event.DocumentEvent e) { update(e); }
        @Override default void changedUpdate(javax.swing.event.DocumentEvent e) { update(e); }
    }
}

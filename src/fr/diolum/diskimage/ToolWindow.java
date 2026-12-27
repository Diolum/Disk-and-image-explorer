package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;

/**
 * A window that examines the open disk while the main window remains usable: options at the top, results in the middle,
 * progress and buttons at the bottom. It closes with the disk.
 */
abstract class ToolWindow extends JDialog {
    private static final long serialVersionUID = 1L;
    private static final List<ToolWindow> OPEN = new ArrayList<ToolWindow>();

    /** Work done away from the interface; the text it returns is shown at the bottom. */
    interface Work {
        String run(Extractor.Monitor m) throws IOException;
    }

    final transient Gui gui;
    /** Goes on whatever happens to the open disk. */
    boolean independent;
    final JPanel options = new JPanel();
    final JLabel info = new JLabel(" ");
    final JButton go = new JButton(), export = new JButton(Lang.t("Enregistrer le résultat..."));
    final JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
    private final JProgressBar bar = new JProgressBar();
    private final String goText;
    private volatile boolean cancel;
    private transient SwingWorker<String, Void> running;

    ToolWindow(Gui gui, String title, String goText) {
        super(gui, title, false);
        this.gui = gui;
        this.goText = goText;
        go.setText(goText);
        options.setLayout(new javax.swing.BoxLayout(options, javax.swing.BoxLayout.Y_AXIS));
        options.setBorder(BorderFactory.createEmptyBorder(10, 12, 8, 12));
        bar.setIndeterminate(true);
        bar.setVisible(false);
        bar.setPreferredSize(new Dimension(120, bar.getPreferredSize().height));
        export.setEnabled(false);
        JPanel south = new JPanel(new BorderLayout(0, 8)), left = new JPanel(new BorderLayout(8, 0));
        south.setBorder(BorderFactory.createEmptyBorder(8, 12, 10, 8));
        left.add(bar, BorderLayout.WEST);
        left.add(info, BorderLayout.CENTER);
        info.setMinimumSize(new Dimension(40, 10));
        south.add(left, BorderLayout.NORTH);
        south.add(buttons, BorderLayout.SOUTH);
        getContentPane().add(options, BorderLayout.NORTH);
        getContentPane().add(south, BorderLayout.SOUTH);
        go.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                if (running != null) stop();
                else start();
            }
        });
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent e) { closed(); }
        });
        OPEN.add(this);
    }

    /** The button was pressed: check the options, then call run(). */
    abstract void start();

    /** Closes the windows about a disk that is about to be closed, and waits for their work to let go of it. */
    static void closeAll() {
        for (ToolWindow w : new ArrayList<ToolWindow>(OPEN)) {
            if (w.independent) continue;
            w.closed();
            w.dispose();
        }
    }

    /** Work in progress that closing the program would cut short, or null. */
    static ToolWindow working() {
        for (ToolWindow w : OPEN) if (w.independent && w.running != null) return w;
        return null;
    }

    void closed() {
        OPEN.remove(this);
        stop();
    }

    void stop() {
        cancel = true;
        go.setEnabled(false);
    }

    final boolean busy() { return running != null; }

    /** One line of options, from left to right. */
    static JPanel line(Component... parts) {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 3));
        for (Component c : parts) p.add(c);
        p.setAlignmentX(LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, p.getPreferredSize().height));
        return p;
    }

    final void open(Component focus, int width, int height) {
        getRootPane().setDefaultButton(go);
        setSize(width, height);
        setLocationRelativeTo(gui);
        setVisible(true);
        if (focus != null) focus.requestFocusInWindow();
    }

    /** total: number of bytes expected, 0 when unknown. after: once the work is over, even stopped, on the interface's thread. */
    final void run(final long total, final Work work, final Runnable after) {
        if (running != null) return;
        cancel = false;
        go.setText(Lang.t("Arrêter"));
        bar.setIndeterminate(total <= 0);
        bar.setMaximum(1000);
        bar.setValue(0);
        bar.setVisible(true);
        info.setText(Lang.t("Préparation..."));
        final Extractor.Monitor m = new Extractor.Monitor() {
            private volatile long last;

            @Override public void progress(final long files, final long bytes, final String cur) {
                long now = System.currentTimeMillis();
                if (now - last < 100) return;
                last = now;
                SwingUtilities.invokeLater(new Runnable() {
                    @Override public void run() {
                        if (running == null) return;
                        info.setText((files > 0 ? files + Lang.t(" fichiers, ") : "") + Bin.size(bytes) + "  " + (cur.length() > 60 ? "..." + cur.substring(cur.length() - 57) : cur));
                        if (total > 0) bar.setValue((int) Math.min(1000, bytes * 1000.0 / total));
                    }
                });
            }

            @Override public boolean cancelled() { return cancel; }

            @Override public void message(String text) { }
        };
        running = new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    return work.run(m);
                } catch (Extractor.Cancelled e) {
                    return Lang.t("Interrompu.");
                } catch (IOException e) {
                    return Lang.t("Erreur : ") + e.getMessage();
                } catch (RuntimeException e) {
                    return Lang.t("Erreur : ") + e;
                }
            }

            @Override protected void done() {
                String text;
                try {
                    text = get();
                } catch (Exception e) {
                    text = Lang.t("Erreur : ") + e.getMessage();
                }
                running = null;
                bar.setVisible(false);
                go.setText(goText);
                go.setEnabled(true);
                if (!isDisplayable()) {
                    closed();
                    return;
                }
                info.setText(text);
                info.setToolTipText(text);
                if (after != null) after.run();
            }
        };
        running.execute();
    }

    /** Writes a table to a file for a spreadsheet. */
    final void save(String name, String text) {
        JFileChooser fc = new JFileChooser(gui.disk == null ? null : gui.disk.home());
        fc.setSelectedFile(new File(name));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (f.exists() && JOptionPane.showConfirmDialog(this, f.getName() + Lang.t(" existe déjà. Le remplacer ?"), getTitle(), JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        try {
            Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
            info.setText(Lang.t("Enregistré : ") + f.getName());
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage() == null ? e.toString() : e.getMessage(), getTitle(), JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Shows a file or a folder in the main window. */
    final void show(Volume v, Entry e) {
        if (gui.disk == null || !gui.disk.volumes.contains(v)) return;
        gui.reveal(v, e);
        gui.toFront();
    }

    // ---------------------------------------------------------------- tables

    /** The rows of a table: objects, and what each column says about them. */
    abstract static class Rows<T> extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        final transient List<T> all = new ArrayList<T>();
        private final String[] names;

        Rows(String... names) { this.names = names; }

        /** A Long is written as a size, and sorted as a number. */
        abstract Object cell(T row, int column);

        @Override public int getRowCount() { return all.size(); }

        @Override public int getColumnCount() { return names.length; }

        @Override public String getColumnName(int c) { return names[c]; }

        @Override public Object getValueAt(int r, int c) { return cell(all.get(r), c); }

        @Override public Class<?> getColumnClass(int c) {
            for (int i = 0; i < Math.min(50, all.size()); i++) {
                Object o = getValueAt(i, c);
                if (o != null) return o.getClass();
            }
            return Object.class;
        }

        void set(List<? extends T> rows) {
            all.clear();
            all.addAll(rows);
            fireTableDataChanged();
        }

        void add(List<? extends T> rows) {
            int n = all.size();
            all.addAll(rows);
            if (all.size() > n) fireTableRowsInserted(n, all.size() - 1);
        }
    }

    /** A sortable table; act runs on a double click with the row of the model. */
    static JTable table(final Rows<?> model, final int[] widths, final ActionListener act) {
        final JTable t = new JTable(model);
        t.setRowHeight(22);
        t.setShowGrid(false);
        t.setIntercellSpacing(new Dimension(0, 0));
        t.setFillsViewportHeight(true);
        t.setAutoCreateColumnsFromModel(false);
        TableRowSorter<Rows<?>> s = new TableRowSorter<Rows<?>>(model);
        s.setMaxSortKeys(1);
        for (int i = 0; i < model.getColumnCount(); i++)
            s.setComparator(i, new java.util.Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    if (a instanceof Number && b instanceof Number) return Long.compare(((Number) a).longValue(), ((Number) b).longValue());
                    return String.valueOf(a).compareToIgnoreCase(String.valueOf(b));
                }
            });
        t.setRowSorter(s);
        DefaultTableCellRenderer r = new DefaultTableCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getTableCellRendererComponent(JTable x, Object v, boolean sel, boolean focus, int row, int col) {
                super.getTableCellRendererComponent(x, v instanceof Long ? Bin.size((Long) v) : v, sel, false, row, col);
                setHorizontalAlignment(v instanceof Number ? SwingConstants.RIGHT : SwingConstants.LEFT);
                setBorder(BorderFactory.createEmptyBorder(0, 8, 0, 8));
                if (!sel) setBackground(row % 2 == 0 ? Theme.content() : Theme.stripe());
                String text = getText();
                setToolTipText(text == null || text.isEmpty() ? null : text.startsWith("<html>") ? text : text.length() > 30 ? text : null);
                return this;
            }
        };
        for (int i = 0; i < widths.length; i++) {
            t.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
            t.getColumnModel().getColumn(i).setCellRenderer(r);
        }
        if (act != null)
            t.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    int row = t.rowAtPoint(e.getPoint());
                    if (e.getClickCount() == 2 && row >= 0) act.actionPerformed(new ActionEvent(t, t.convertRowIndexToModel(row), "open"));
                }
            });
        return t;
    }
}

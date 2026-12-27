package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTree;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import javax.swing.event.TreeExpansionEvent;
import javax.swing.event.TreeWillExpandListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreeCellRenderer;
import javax.swing.tree.TreePath;

/** What takes up room on the open disk: folders by size, biggest files, files kept several times. */
final class UsageWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private final DefaultTreeModel model = new DefaultTreeModel(new DefaultMutableTreeNode());
    private final JTree tree = new JTree(model);
    private final JTabbedPane tabs = new JTabbedPane();
    private transient List<Usage.Node> roots = new ArrayList<Usage.Node>();
    private boolean searched;
    private final Rows<Usage.Node> big = new Rows<Usage.Node>(Lang.t("Taille"), Lang.t("Nom"), Lang.t("Où")) {
        private static final long serialVersionUID = 1L;

        @Override Object cell(Usage.Node n, int c) { return c == 0 ? (Object) Long.valueOf(n.bytes) : c == 1 ? n.entry.name : n.volume.name + ":" + n.entry.parentPath(); }
    };

    private static final class Copy {
        final int group;
        final long size, wasted;
        final Usage.Node file;

        Copy(int group, Usage.Group g, Usage.Node file) {
            this.group = group;
            this.file = file;
            size = g.size;
            wasted = g.wasted();
        }
    }

    private final Rows<Copy> same = new Rows<Copy>(Lang.t("Groupe"), Lang.t("Taille"), Lang.t("En trop"), Lang.t("Nom"), Lang.t("Où")) {
        private static final long serialVersionUID = 1L;

        @Override Object cell(Copy x, int c) {
            switch (c) {
                case 0: return Integer.valueOf(x.group);
                case 1: return Long.valueOf(x.size);
                case 2: return Long.valueOf(x.wasted);
                case 3: return x.file.entry.name;
                default: return x.file.volume.name + ":" + x.file.entry.parentPath();
            }
        }
    };

    UsageWindow(Gui gui) {
        super(gui, Lang.t("Place occupée"), Lang.t("Chercher les fichiers en double"));
        tree.setRootVisible(false);
        tree.setShowsRootHandles(true);
        tree.setRowHeight(26);
        tree.setCellRenderer(new Cell());
        tree.addTreeWillExpandListener(new TreeWillExpandListener() {
            @Override public void treeWillExpand(TreeExpansionEvent e) { grow((DefaultMutableTreeNode) e.getPath().getLastPathComponent()); }

            @Override public void treeWillCollapse(TreeExpansionEvent e) { }
        });
        tree.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                TreePath p = tree.getPathForLocation(e.getX(), e.getY());
                if (e.getClickCount() != 2 || p == null) return;
                Object o = ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
                if (o instanceof Usage.Node && !((Usage.Node) o).entry.isDir()) show(((Usage.Node) o).volume, ((Usage.Node) o).entry);
            }
        });
        tabs.addTab(Lang.t("Dossiers"), plain(new JScrollPane(tree)));
        tabs.addTab(Lang.t("Plus gros fichiers"), plain(new JScrollPane(table(big, new int[] { 90, 260, 480 }, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { show(big.all.get(e.getID()).volume, big.all.get(e.getID()).entry); }
        }))));
        tabs.addTab(Lang.t("Fichiers en double"), plain(new JScrollPane(table(same, new int[] { 60, 80, 80, 230, 400 }, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { show(same.all.get(e.getID()).file.volume, same.all.get(e.getID()).file.entry); }
        }))));
        tabs.addChangeListener(new ChangeListener() {
            @Override public void stateChanged(ChangeEvent e) { if (!busy()) export.setEnabled(tabs.getSelectedIndex() < 2 || !same.all.isEmpty()); }
        });
        options.setVisible(false);
        getContentPane().add(tabs, BorderLayout.CENTER);
        JButton open = new JButton(Lang.t("Voir dans la fenêtre principale"));
        open.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { showSelected(); }
        });
        export.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { save(tabs.getSelectedIndex() == 2 ? Lang.t("doublons.csv") : Lang.t("place_occupee.csv"), csv()); }
        });
        buttons.add(open);
        buttons.add(export);
        buttons.add(go);
    }

    private static JComponent plain(JScrollPane s) {
        s.setBorder(BorderFactory.createEmptyBorder());
        return s;
    }

    void open() {
        open(null, 920, 600);
        go.setEnabled(true);
        measure();
    }

    void tab(int i) { tabs.setSelectedIndex(i); }

    private void measure() {
        final Disk d = gui.disk;
        final List<Usage.Node> found = new ArrayList<Usage.Node>();
        run(0, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                long bytes = 0, files = 0;
                for (Volume v : MountTree.mountable(d)) {
                    Usage.Node n = Usage.measure(v, v.fs.root(), m);
                    found.add(n);
                    bytes += n.bytes;
                    files += n.files;
                }
                return files + Lang.t(" fichiers, ") + Bin.size(bytes);
            }
        }, new Runnable() {
            @Override public void run() {
                roots = found;
                DefaultMutableTreeNode top = new DefaultMutableTreeNode();
                List<Usage.Node> all = new ArrayList<Usage.Node>();
                for (Usage.Node n : roots) {
                    top.add(node(n));
                    all.addAll(Usage.biggest(n, 500));
                }
                model.setRoot(top);
                if (roots.size() == 1 && top.getChildCount() == 1) tree.expandPath(new TreePath(((DefaultMutableTreeNode) top.getChildAt(0)).getPath()));
                java.util.Collections.sort(all, new java.util.Comparator<Usage.Node>() {
                    @Override public int compare(Usage.Node a, Usage.Node b) { return Long.compare(b.bytes, a.bytes); }
                });
                big.set(all.size() > 500 ? all.subList(0, 500) : all);
                export.setEnabled(!roots.isEmpty());
            }
        });
    }

    private static DefaultMutableTreeNode node(Usage.Node n) {
        DefaultMutableTreeNode t = new DefaultMutableTreeNode(n);
        // The children are only added when the folder is opened: a disk may hold a million files.
        if (!n.children.isEmpty()) t.add(new DefaultMutableTreeNode("..."));
        return t;
    }

    private void grow(DefaultMutableTreeNode t) {
        if (!(t.getUserObject() instanceof Usage.Node) || t.getChildCount() != 1 || !"...".equals(((DefaultMutableTreeNode) t.getChildAt(0)).getUserObject())) return;
        t.removeAllChildren();
        List<Usage.Node> l = ((Usage.Node) t.getUserObject()).children;
        for (int i = 0; i < l.size() && i < 2000; i++) t.add(node(l.get(i)));
        if (l.size() > 2000) t.add(new DefaultMutableTreeNode((l.size() - 2000) + Lang.t(" autres éléments, plus petits")));
        model.nodeStructureChanged(t);
    }

    private void showSelected() {
        Usage.Node n = null;
        if (tabs.getSelectedIndex() == 0) {
            TreePath p = tree.getSelectionPath();
            Object o = p == null ? null : ((DefaultMutableTreeNode) p.getLastPathComponent()).getUserObject();
            if (o instanceof Usage.Node) n = (Usage.Node) o;
        } else {
            javax.swing.JTable t = (javax.swing.JTable) ((JScrollPane) tabs.getSelectedComponent()).getViewport().getView();
            int r = t.getSelectedRow() < 0 ? -1 : t.convertRowIndexToModel(t.getSelectedRow());
            if (r >= 0) n = tabs.getSelectedIndex() == 1 ? big.all.get(r) : same.all.get(r).file;
        }
        if (n == null) info.setText(Lang.t("Choisissez d'abord un élément de la liste."));
        else show(n.volume, n.entry);
    }

    /** The button looks for duplicates. */
    @Override void start() {
        if (roots.isEmpty()) return;
        tabs.setSelectedIndex(2);
        final List<Copy> found = new ArrayList<Copy>();
        run(0, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                List<Usage.Group> l = Usage.duplicates(roots, 1024, m);
                long lost = 0;
                int k = 0;
                for (Usage.Group g : l) {
                    lost += g.wasted();
                    k++;
                    for (Usage.Node n : g.files) if (found.size() < 50000) found.add(new Copy(k, g, n));
                }
                return l.isEmpty() ? Lang.t("Aucun fichier de plus de 1 Ko n'est en double.") : l.size() + (l.size() > 1 ? Lang.t(" groupes de fichiers identiques, ") : Lang.t(" groupe de fichiers identiques, "))
                        + Bin.size(lost) + Lang.t(" occupés pour rien.");
            }
        }, new Runnable() {
            @Override public void run() {
                same.set(found);
                export.setEnabled(!found.isEmpty());
            }
        });
    }

    private String csv() {
        StringBuilder s = new StringBuilder("\uFEFF");
        if (tabs.getSelectedIndex() == 2) {
            s.append(Lang.t("Groupe;Taille;Partition;Chemin")).append("\r\n");
            for (Copy x : same.all) s.append(x.group).append(';').append(x.size).append(';').append(Compare.cell(x.file.volume.name)).append(';').append(Compare.cell(x.file.entry.path)).append("\r\n");
        } else if (tabs.getSelectedIndex() == 1) {
            s.append(Lang.t("Taille;Partition;Chemin")).append("\r\n");
            for (Usage.Node n : big.all) s.append(n.bytes).append(';').append(Compare.cell(n.volume.name)).append(';').append(Compare.cell(n.entry.path)).append("\r\n");
        } else {
            s.append(Lang.t("Taille;Fichiers;Partition;Dossier")).append("\r\n");
            for (Usage.Node n : roots) folders(n, s);
        }
        return s.toString();
    }

    private static void folders(Usage.Node n, StringBuilder s) {
        s.append(n.bytes).append(';').append(n.files).append(';').append(Compare.cell(n.volume.name)).append(';').append(Compare.cell(n.entry.path)).append("\r\n");
        for (Usage.Node c : n.children) if (c.entry.isDir()) folders(c, s);
    }

    /** A line of the tree: the name, then its share of the folder that holds it as a bar, and its size. */
    private final class Cell extends JComponent implements TreeCellRenderer {
        private static final long serialVersionUID = 1L;
        private static final int NAME = 330, BAR = 190;
        private final JLabel name = new JLabel();
        private transient Usage.Node node;
        private double share;
        private boolean selected;

        @Override public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean open, boolean leaf, int row, boolean focus) {
            DefaultMutableTreeNode d = (DefaultMutableTreeNode) v;
            Object o = d.getUserObject();
            node = o instanceof Usage.Node ? (Usage.Node) o : null;
            selected = sel;
            name.setText(o == null ? "" : o.toString());
            name.setIcon(node == null ? null : node.entry.path.equals("/") ? Icons.forVolume(node.volume, 16) : Icons.forEntry(node.entry, 16));
            Object up = d.getParent() == null ? null : ((DefaultMutableTreeNode) d.getParent()).getUserObject();
            long of = up instanceof Usage.Node ? ((Usage.Node) up).bytes : 0;
            if (up == null) for (Usage.Node r : roots) of += r.bytes;
            share = node == null || of <= 0 ? 0 : (double) node.bytes / of;
            return this;
        }

        @Override public Dimension getPreferredSize() { return new Dimension(NAME + BAR + 290, 24); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int h = getHeight();
            if (selected) {
                g.setColor(Theme.selection());
                g.fillRoundRect(0, 1, getWidth() - 4, h - 2, 8, 8);
            }
            Color text = selected ? Color.WHITE : Theme.text();
            name.setForeground(text);
            name.setFont(tree.getFont());
            name.setSize(NAME - 10, h);
            Graphics n = g.create(4, 0, NAME - 10, h);
            name.paint(n);
            n.dispose();
            if (node != null) {
                g.setColor(selected ? new Color(255, 255, 255, 70) : Theme.border());
                g.fillRoundRect(NAME, h / 2 - 5, BAR, 10, 6, 6);
                g.setColor(selected ? Color.WHITE : Widgets.accent());
                int w = (int) Math.round(BAR * share);
                if (w > 0) g.fillRoundRect(NAME, h / 2 - 5, Math.max(4, w), 10, 6, 6);
                g.setFont(tree.getFont());
                FontMetrics f = g.getFontMetrics();
                int base = (h + f.getAscent() - f.getDescent()) / 2;
                g.setColor(text);
                String p = String.format("%.1f %%", share * 100), s = Bin.size(node.bytes);
                g.drawString(p, NAME + BAR + 64 - f.stringWidth(p), base);
                g.drawString(s, NAME + BAR + 150 - f.stringWidth(s), base);
                if (node.entry.isDir()) {
                    g.setColor(selected ? Color.WHITE : Theme.secondary());
                    g.drawString(node.files + (node.files > 1 ? Lang.t(" fichiers") : Lang.t(" fichier")) + (node.partial ? Lang.t(", en partie illisible") : ""), NAME + BAR + 164, base);
                }
            }
            g.dispose();
        }
    }
}

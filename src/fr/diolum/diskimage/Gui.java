package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import javax.swing.AbstractAction;
import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JCheckBoxMenuItem;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.JToolBar;
import javax.swing.JTree;
import javax.swing.JComponent;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.TransferHandler;
import javax.swing.UIManager;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import javax.swing.event.TreeExpansionEvent;
import javax.swing.event.TreeSelectionEvent;
import javax.swing.event.TreeSelectionListener;
import javax.swing.event.TreeWillExpandListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.TableRowSorter;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import javax.swing.tree.TreeSelectionModel;

/** The main window: partitions and folders on the left, folder contents and preview on the right. */
public final class Gui extends JFrame {
    private static final long serialVersionUID = 1L;
    private static final String[] COLUMNS = { Lang.t("Nom"), Lang.t("Modifié le"), Lang.t("Taille"), "Type", Lang.t("Droits"), Lang.t("Propriétaire"), Lang.t("Cible du lien") };
    private static final int PREVIEW_BYTES = 1 << 16;

    transient Disk disk;
    private transient Node current;
    private File lastDir;
    private String pendingLocation;
    Action editMode;
    private Action addAct, mkdirAct, renameAct, deleteAct, saveAct, saveAsAct, discardAct;
    private final List<Action> editActions = new ArrayList<Action>();
    private final DefaultTreeModel treeModel = new DefaultTreeModel(new DefaultMutableTreeNode(Lang.t("Aucune image ouverte")));
    private final JTree tree = new JTree(treeModel);
    private final Rows rows = new Rows();
    private final JTable table = new JTable(rows);
    private Action backAct, forwardAct, upAct, quickLookAct, innerAct, recoverAct, partitionsAct, imageAct, unlockAct, repairAct, growAct, diagnosticAct, mountAct, versionsAct, rescueAct;
    /** The open disk as the Finder or the Explorer sees it, null when it is not mounted. */
    private transient Mount mounted;
    /** The disks that hold the open one, when it is an image found inside another disk: the outermost first. */
    private final transient List<Outer> outer = new ArrayList<Outer>();

    private static final class Outer {
        final Disk disk;
        /** Where the inner image is on this disk. */
        final String location;

        Outer(Disk disk, String location) {
            this.disk = disk;
            this.location = location;
        }
    }

    /** The points of the last diagnostic of the open disk, null while there is none. */
    private List<Diagnostic.Point> report;
    /** The right-click menu on the file list. */
    JPopupMenu contextMenu;
    /** Encrypted volumes whose password was already asked automatically: it is not asked again on every click. */
    private final java.util.Set<Volume> askedUnlock = new java.util.HashSet<Volume>();
    private final JPanel editTools = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
    private JToggleButton gridButton, listButton;
    private final JTextField searchField = new JTextField();
    private final Widgets.PathBar pathBar = new Widgets.PathBar(new Widgets.PathBar.Listener() {
        @Override public void go(String location) { Gui.this.go(location); }
    });
    private final JList<Entry> icons = new JList<Entry>();
    private final DefaultListModel<Entry> iconModel = new DefaultListModel<Entry>();
    private final JPanel centerCards = new JPanel(new CardLayout());
    private final JPanel previewPane = new JPanel(new BorderLayout());
    private final Viewer viewer = new Viewer(true);
    private final JLabel infoName = new JLabel(), infoDetails = new JLabel();
    private JSplitPane mainSplit;
    private final JLabel status = new JLabel(" "), statusRight = new JLabel();
    private boolean gridMode, searching, editNoticeShown, draggingOut;
    private final List<String> backStack = new ArrayList<String>(), forwardStack = new ArrayList<String>();
    private boolean moving;
    private transient QuickLook quickLook;
    private final JCheckBoxMenuItem optLinks =
            new JCheckBoxMenuItem(Lang.t("Remplacer les liens symboliques par une copie du fichier visé"), true);
    private final transient Map<String, List<Entry>> listings = new LinkedHashMap<String, List<Entry>>(32, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<String, List<fr.diolum.diskimage.Entry>> e) {
            return size() > 16;
        }
    };

    /** A tree node: the disk, a partition or a folder. */
    private static final class Node extends DefaultMutableTreeNode {
        private static final long serialVersionUID = 1L;
        final transient Volume vol;
        transient Entry dir;
        boolean loaded;

        Node(Volume vol, Entry dir, String label) {
            super(label);
            this.vol = vol;
            this.dir = dir;
            if (dir != null) add(new DefaultMutableTreeNode(""));
            else loaded = true;
        }

        @Override public boolean isLeaf() { return dir == null && getChildCount() == 0; }
    }

    private static final class Rows extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private transient List<Entry> list = new ArrayList<Entry>();

        void set(List<Entry> l) {
            list = l;
            fireTableDataChanged();
        }

        Entry get(int row) { return list.get(row); }

        @Override public int getRowCount() { return list.size(); }

        @Override public int getColumnCount() { return COLUMNS.length; }

        @Override public String getColumnName(int c) { return COLUMNS[c]; }

        @Override public Class<?> getColumnClass(int c) { return c == 0 ? Entry.class : c == 2 ? Long.class : String.class; }

        @Override public Object getValueAt(int r, int c) {
            Entry e = list.get(r);
            switch (c) {
                case 0: return e;
                case 1: return e.mtime > 0 ? Bin.date(e.mtime) : "";
                case 2: return e.isDir() ? null : Long.valueOf(e.size);
                case 3: return Icons.kindLabel(e);
                case 4: return e.modeString();
                case 5: return e.mode < 0 ? "" : e.uid + " / " + e.gid;
                default: return e.link == null ? (e.rdev >= 0 ? (e.rdev >> 8) + ", " + (e.rdev & 0xFF) : "") : e.link;
            }
        }
    }

    private static final Comparator<Entry> BY_NAME = new Comparator<Entry>() {
        @Override public int compare(Entry a, Entry b) {
            if (a.isDir() != b.isDir()) return a.isDir() ? -1 : 1;
            int c = a.name.compareToIgnoreCase(b.name);
            return c != 0 ? c : a.name.compareTo(b.name);
        }
    };

    /** Opens the window, optionally on an image and a location (for example root:/etc). */
    public static void launch(final File image, final String location) {
        System.setProperty("apple.laf.useScreenMenuBar", "true");
        System.setProperty("apple.awt.application.name", Main.NAME);
        System.setProperty("com.apple.mrj.application.apple.menu.about.name", Main.NAME);
        Theme.detect();
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() {
                setupLookAndFeel();
                final Gui g = new Gui();
                g.setVisible(true);
                g.pendingLocation = location;
                if (image != null) g.open(image);
                // Tells, once the window is on screen, which optional programs are missing and how to install them.
                javax.swing.Timer t = new javax.swing.Timer(700, new java.awt.event.ActionListener() {
                    @Override public void actionPerformed(ActionEvent e) { g.toolsDialog(true); }
                });
                t.setRepeats(false);
                t.start();
            }
        });
    }

    /** Remembers the language chosen in the Options menu; the texts change at the next launch. */
    private void chooseLanguage(String code, String name) {
        if (code.equals(Lang.code())) return;
        Lang.save(code);
        JOptionPane.showMessageDialog(this, name + "\n\nLe changement de langue s'appliquera au prochain lancement de " + Main.NAME
                + ".\nThe language change will apply the next time " + Main.NAME + " starts.", "Langue / Language",
                JOptionPane.INFORMATION_MESSAGE);
    }

    /** The system look (Finder on Mac, Explorer on Windows); GTK or Nimbus on Linux. */
    static void setupLookAndFeel() {
        String sys = UIManager.getSystemLookAndFeelClassName();
        try {
            if (sys.endsWith("MetalLookAndFeel")) {
                sys = "javax.swing.plaf.nimbus.NimbusLookAndFeel";
                for (UIManager.LookAndFeelInfo i : UIManager.getInstalledLookAndFeels())
                    if (i.getClassName().contains("GTK") && System.getenv("XDG_CURRENT_DESKTOP") != null) sys = i.getClassName();
            }
            UIManager.setLookAndFeel(sys);
        } catch (Exception e) {
            // keep the default look
        }
        UIManager.put("Table.showGrid", Boolean.FALSE);
        Theme.apply();
    }

    /** Like Explorer: when the window is too narrow, the buttons lose their text. */
    private void fitToolbar(JPanel left, JPanel right) {
        java.awt.Container bar = left.getParent();
        if (bar == null || bar.getWidth() == 0) return;
        Widgets.toolLabels(left, true);
        int need = left.getPreferredSize().width + right.getPreferredSize().width + 16;
        Widgets.toolLabels(left, need <= bar.getWidth());
        bar.revalidate();
        bar.repaint();
    }

    // Accessors used by the interface tests.
    void selectName(String name) {
        for (int i = 0; i < rows.getRowCount(); i++) {
            if (rows.get(i).name.equals(name)) {
                List<Entry> one = new ArrayList<Entry>();
                one.add(rows.get(i));
                select(one);
                return;
            }
        }
    }

    void setGrid(boolean on) { setView(on); }

    void devices() { chooseDevice(); }

    void mountAll() { mount(MountTree.mountable(disk)); }

    void showMountMenu() { mountMenu(null); }

    void recoverAll() {
        java.util.Set<String> f = new java.util.HashSet<String>();
        for (String[] x : Carver.FAMILIES) f.add(x[0]);
        runRecovery(0, null, f);
    }

    void recoverWindow() { recoverDialog(); }

    void searchFor(String q) {
        searchField.setText(q);
        searchInline(q);
    }

    void quick() { toggleQuickLook(); }

    void activateForTest() { activate(true); }

    void setEdit(boolean on) {
        editNoticeShown = true;
        editMode.putValue(Action.SELECTED_KEY, Boolean.valueOf(on));
        toggleEditMode();
    }

    Gui() {
        super(Main.NAME + " " + Main.VERSION);
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        if (Icons.MAC) getRootPane().putClientProperty("apple.awt.brushMetalLook", Boolean.TRUE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (confirmLeaving() && confirmUnsaved()) dispose();
            }

            @Override public void windowClosed(WindowEvent e) {
                closeDisk();
                System.exit(0);
            }
        });

        Action open = action(Lang.t("Ouvrir une image..."), KeyEvent.VK_O, new Runnable() {
            @Override public void run() { chooseImage(); }
        });
        Action openDevice = new AbstractAction(Lang.t("Ouvrir un disque de l'ordinateur...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { chooseDevice(); }
        };
        openDevice.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_O,
                Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | java.awt.event.InputEvent.SHIFT_DOWN_MASK));
        recoverAct = action(Lang.t("Rechercher des fichiers effacés..."), KeyEvent.VK_R, new Runnable() {
            @Override public void run() { recoverDialog(); }
        });
        recoverAct.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_R,
                Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | java.awt.event.InputEvent.SHIFT_DOWN_MASK));
        recoverAct.putValue(Action.SHORT_DESCRIPTION, Lang.t("Rechercher les fichiers effacés dans les zones libres du disque"));
        diagnosticAct = new AbstractAction(Lang.t("Diagnostic du disque...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { diagnosticDialog(); }
        };
        partitionsAct = new AbstractAction(Lang.t("Rechercher des partitions perdues...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { partitionsDialog(); }
        };
        growAct = new AbstractAction(Lang.t("Agrandir le disque virtuel...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { growDialog(); }
        };
        repairAct = new AbstractAction(Lang.t("Réparer le disque...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { repairDialog(); }
        };
        imageAct = action(Lang.t("Créer une image ou convertir..."), KeyEvent.VK_I, new Runnable() {
            @Override public void run() { imageDialog(); }
        });
        imageAct.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_I,
                Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | java.awt.event.InputEvent.SHIFT_DOWN_MASK));
        unlockAct = new AbstractAction(Lang.t("Déverrouiller un volume chiffré...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { unlockChoose(); }
        };
        mountAct = new AbstractAction(Lang.t("Monter en lecture seule...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { mountMenu(e.getSource() instanceof JButton ? (Component) e.getSource() : null); }
        };
        final Action recoverMenu = new AbstractAction(Lang.t("Diagnostic, fichiers effacés, partitions perdues, réparation")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) {
                JPopupMenu m = new JPopupMenu();
                // No shortcut here: two-modifier ones would be written badly, and the File menu provides them.
                for (Action act : new Action[] { diagnosticAct, recoverAct, partitionsAct, versionsAct, rescueAct, repairAct }) m.add(new JMenuItem(act)).setAccelerator(null);
                Widgets.stylePopup(m);
                Component c = e.getSource() instanceof Component ? (Component) e.getSource() : Gui.this;
                m.show(c, 0, c.getHeight());
            }
        };
        Action extract = action(Lang.t("Extraire la sélection..."), KeyEvent.VK_E, new Runnable() {
            @Override public void run() { extractSelection(); }
        });
        Action extractAll = action(Lang.t("Tout extraire..."), KeyEvent.VK_T, new Runnable() {
            @Override public void run() { extractAll(); }
        });
        Action search = action(Lang.t("Rechercher..."), KeyEvent.VK_F, new Runnable() {
            @Override public void run() {
                searchField.requestFocusInWindow();
                searchField.selectAll();
            }
        });
        backAct = action(Lang.t("Précédent"), KeyEvent.VK_OPEN_BRACKET, new Runnable() {
            @Override public void run() { history(-1); }
        });
        forwardAct = action(Lang.t("Suivant"), KeyEvent.VK_CLOSE_BRACKET, new Runnable() {
            @Override public void run() { history(1); }
        });
        upAct = action(Lang.t("Dossier parent"), KeyEvent.VK_UP, new Runnable() {
            @Override public void run() { goUp(); }
        });
        quickLookAct = new AbstractAction(Lang.t("Coup d'œil")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { toggleQuickLook(); }
        };
        quickLookAct.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0));

        editMode = new AbstractAction(Lang.t("Modification")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { toggleEditMode(); }
        };
        editMode.putValue(Action.SELECTED_KEY, Boolean.FALSE);
        editMode.putValue(Action.SHORT_DESCRIPTION, Lang.t("Autoriser la modification de l'image (ajouter, renommer, supprimer)"));
        addAct = editAction(Lang.t("Ajouter des fichiers..."), KeyEvent.VK_I, new Runnable() {
            @Override public void run() { addFiles(null); }
        });
        mkdirAct = editAction(Lang.t("Nouveau dossier..."), KeyEvent.VK_N, new Runnable() {
            @Override public void run() { newFolder(); }
        });
        renameAct = editAction(Lang.t("Renommer..."), KeyEvent.VK_R, new Runnable() {
            @Override public void run() { renameSelection(); }
        });
        deleteAct = editAction(Lang.t("Supprimer"), KeyEvent.VK_BACK_SPACE, new Runnable() {
            @Override public void run() { deleteSelection(); }
        });
        saveAct = editAction(Lang.t("Enregistrer les modifications"), KeyEvent.VK_S, new Runnable() {
            @Override public void run() { saveChanges(); }
        });
        saveAsAct = editAction(Lang.t("Enregistrer sous une nouvelle image..."), 0, new Runnable() {
            @Override public void run() { saveAs(); }
        });
        discardAct = editAction(Lang.t("Annuler les modifications"), 0, new Runnable() {
            @Override public void run() { discardChanges(); }
        });
        final Action listView = new AbstractAction(Lang.t("Liste")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { setView(false); }
        };
        final Action gridView = new AbstractAction(Lang.t("Icônes")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { setView(true); }
        };
        listView.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_2, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()));
        gridView.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_1, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()));
        final Action togglePreview = new AbstractAction(Lang.t("Panneau d'aperçu")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { setPreviewVisible(!previewPane.isVisible()); }
        };

        // ------------------------------------------------------------ menus
        JMenuBar bar = new JMenuBar();
        JMenu file = new JMenu(Lang.t("Fichier"));
        file.add(open);
        file.add(new JMenuItem(new AbstractAction(Lang.t("Ouvrir un fichier de n'importe quel type...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { chooseFile(false); }
        }));
        file.add(openDevice);
        file.add(unlockAct);
        file.addSeparator();
        file.add(extract);
        file.add(extractAll);
        file.add(imageAct);
        file.add(growAct);
        file.add(mountAct);
        file.addSeparator();
        file.add(diagnosticAct);
        file.add(recoverAct);
        file.add(partitionsAct);
        file.add(repairAct);
        file.addSeparator();
        file.add(search);
        if (!Icons.MAC) {
            file.addSeparator();
            file.add(new JMenuItem(new AbstractAction(Lang.t("Quitter")) {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) {
                    if (confirmLeaving() && confirmUnsaved()) dispose();
                }
            }));
        }
        JMenu edit = new JMenu(Lang.t("Édition"));
        edit.add(new JCheckBoxMenuItem(editMode));
        edit.addSeparator();
        for (Action a : new Action[] { addAct, mkdirAct, renameAct, deleteAct }) edit.add(a);
        edit.addSeparator();
        for (Action a : new Action[] { saveAct, saveAsAct, discardAct }) edit.add(a);
        JMenu view = new JMenu(Lang.t("Présentation"));
        view.add(gridView);
        view.add(listView);
        view.addSeparator();
        view.add(togglePreview);
        view.add(quickLookAct);
        view.addSeparator();
        view.add(backAct);
        view.add(forwardAct);
        view.add(upAct);
        JMenu tools = new JMenu(Lang.t("Outils"));
        tools.add(new JMenuItem(new AbstractAction(Lang.t("Comparer avec une autre image...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { compareWindow(); }
        }));
        JMenuItem inside = new JMenuItem(new AbstractAction(Lang.t("Chercher dans le contenu...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { contentWindow(); }
        });
        inside.setAccelerator(KeyStroke.getKeyStroke(KeyEvent.VK_F, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask() | java.awt.event.InputEvent.SHIFT_DOWN_MASK));
        tools.add(inside);
        tools.add(new JMenuItem(new AbstractAction(Lang.t("Place occupée et fichiers en double...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { usageWindow(); }
        }));
        tools.addSeparator();
        tools.add(new JMenuItem(new AbstractAction(Lang.t("Contrôler les fichiers (intacts ou abîmés)...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { checkWindow(); }
        }));
        versionsAct = new AbstractAction(Lang.t("Versions précédentes de Windows")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { versions(); }
        };
        versionsAct.putValue(Action.SHORT_DESCRIPTION, Lang.t("Lire un disque Windows tel qu'il était à ses points de restauration"));
        rescueAct = new AbstractAction(Lang.t("Copier un disque en mauvais état...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { rescueWindow(); }
        };
        tools.add(versionsAct);
        tools.add(new JMenuItem(new AbstractAction(Lang.t("Assembler plusieurs disques (RAID, LVM, Btrfs, ZFS)...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { assemble(); }
        }));
        tools.addSeparator();
        tools.add(rescueAct);
        tools.add(new JMenuItem(new AbstractAction(Lang.t("Écrire cette image sur un disque...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { writeWindow(); }
        }));
        JMenu options = new JMenu("Options");
        options.add(optLinks);
        // Language: the choice is remembered and takes effect at the next launch.
        JMenu language = new JMenu("Langue / Language");
        javax.swing.ButtonGroup languages = new javax.swing.ButtonGroup();
        for (final String[] l : Lang.available()) {
            javax.swing.JRadioButtonMenuItem item = new javax.swing.JRadioButtonMenuItem(l[1], l[0].equals(Lang.code()));
            item.addActionListener(new java.awt.event.ActionListener() {
                @Override public void actionPerformed(ActionEvent e) { chooseLanguage(l[0], l[1]); }
            });
            languages.add(item);
            language.add(item);
        }
        options.addSeparator();
        options.add(language);
        JMenu help = new JMenu(Lang.t("Aide"));
        help.add(new JMenuItem(new AbstractAction(Lang.t("Mode d'emploi")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { showHelp(); }
        }));
        help.add(new JMenuItem(new AbstractAction(Lang.t("Éléments complémentaires...")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { toolsDialog(false); }
        }));
        help.add(new JMenuItem(new AbstractAction(Lang.t("À propos")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { about(); }
        }));
        bar.add(file);
        bar.add(edit);
        bar.add(view);
        bar.add(tools);
        bar.add(options);
        bar.add(help);
        setJMenuBar(bar);

        // ------------------------------------------------------------ toolbar
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
        left.setOpaque(false);
        left.add(Widgets.iconButton(backAct, "back"));
        left.add(Widgets.iconButton(forwardAct, "forward"));
        left.add(Widgets.iconButton(upAct, "up"));
        left.add(Widgets.spacer(10));
        left.add(Widgets.tool(open, "open", Lang.t("Ouvrir")));
        left.add(Widgets.tool(openDevice, "disks", Lang.t("Disques")));
        left.add(Widgets.tool(extract, "extract", Lang.t("Extraire")));
        left.add(Widgets.tool(extractAll, "extractall", Lang.t("Tout extraire")));
        left.add(Widgets.tool(imageAct, "makeimage", Lang.t("Créer image")));
        left.add(Widgets.tool(mountAct, "mount", Lang.t("Monter")));
        left.add(Widgets.tool(recoverMenu, "recover", Lang.t("Récupérer")));
        editTools.setOpaque(false);
        editTools.add(Widgets.spacer(10));
        editTools.add(Widgets.tool(addAct, "add", Lang.t("Ajouter")));
        editTools.add(Widgets.tool(mkdirAct, "newfolder", Lang.t("Nouveau dossier")));
        editTools.add(Widgets.tool(renameAct, "rename", Lang.t("Renommer")));
        editTools.add(Widgets.tool(deleteAct, "delete", Lang.t("Supprimer")));
        editTools.add(Widgets.tool(saveAct, "save", Lang.t("Enregistrer")));
        editTools.setVisible(false);
        left.add(editTools);

        JPanel rightTools = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        rightTools.setOpaque(false);
        gridButton = new JToggleButton(gridView);
        listButton = new JToggleButton(listView);
        javax.swing.ButtonGroup vg = new javax.swing.ButtonGroup();
        for (JToggleButton b : new JToggleButton[] { gridButton, listButton }) {
            vg.add(b);
            b.setText(null);
            b.setFocusable(false);
            b.putClientProperty("JButton.buttonType", "segmentedTextured");
            b.setIcon(Icons.get(b == gridButton ? "grid" : "list", 18));
            b.setToolTipText(b == gridButton ? Lang.t("Présentation par icônes") : Lang.t("Présentation par liste"));
            rightTools.add(b);
        }
        gridButton.putClientProperty("JButton.segmentPosition", "first");
        listButton.putClientProperty("JButton.segmentPosition", "last");
        listButton.setSelected(true);
        rightTools.add(Widgets.spacer(6));
        JButton prevBtn = Widgets.iconButton(togglePreview, "preview");
        prevBtn.setToolTipText(Lang.t("Afficher ou masquer le panneau d'aperçu"));
        rightTools.add(prevBtn);
        rightTools.add(Widgets.spacer(14));
        JLabel modLabel = new JLabel(Lang.t("Modification"));
        modLabel.setFont(modLabel.getFont().deriveFont(12f));
        rightTools.add(modLabel);
        rightTools.add(Widgets.spacer(4));
        rightTools.add(new Widgets.Switch(editMode));
        rightTools.add(Widgets.spacer(6));

        JPanel toolbar = new JPanel(new BorderLayout());
        toolbar.setOpaque(!Icons.MAC);
        toolbar.setBorder(BorderFactory.createEmptyBorder(6, 6, 2, 4));
        toolbar.add(left, BorderLayout.WEST);
        toolbar.add(rightTools, BorderLayout.EAST);
        final JPanel leftF = left, rightF = rightTools;
        toolbar.addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentResized(java.awt.event.ComponentEvent e) { fitToolbar(leftF, rightF); }
        });
        editTools.addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentShown(java.awt.event.ComponentEvent e) { fitToolbar(leftF, rightF); }

            @Override public void componentHidden(java.awt.event.ComponentEvent e) { fitToolbar(leftF, rightF); }
        });

        searchField.putClientProperty("JTextField.variant", "search");
        searchField.putClientProperty("JTextField.Search.Prompt", Lang.t("Rechercher"));
        searchField.setToolTipText(Lang.t("Rechercher dans la partition affichée (les caractères * et ? sont acceptés), puis Entrée"));
        searchField.setColumns(16);
        searchField.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { searchInline(searchField.getText().trim()); }
        });
        JPanel address = new JPanel(new BorderLayout(8, 0));
        address.setOpaque(false);
        address.setBorder(BorderFactory.createEmptyBorder(2, 8, 6, 8));
        JPanel pathBox = new JPanel(new BorderLayout());
        pathBox.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.border()),
                BorderFactory.createEmptyBorder(0, 4, 0, 4)));
        pathBox.setBackground(Theme.field());
        pathBox.add(pathBar, BorderLayout.CENTER);
        address.add(pathBox, BorderLayout.CENTER);
        JPanel sf = new JPanel(new BorderLayout(4, 0));
        sf.setOpaque(false);
        if (!Icons.MAC) sf.add(new JLabel(Icons.get("search", 16)), BorderLayout.WEST);
        sf.add(searchField, BorderLayout.CENTER);
        address.add(sf, BorderLayout.EAST);

        JPanel top = new JPanel(new BorderLayout());
        top.setOpaque(!Icons.MAC);
        top.add(toolbar, BorderLayout.NORTH);
        top.add(address, BorderLayout.SOUTH);

        // ------------------------------------------------------------ sidebar
        tree.setRootVisible(true);
        tree.setShowsRootHandles(true);
        tree.setRowHeight(Icons.MAC ? 24 : 22);
        tree.putClientProperty("JTree.lineStyle", "None");
        tree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        tree.setCellRenderer(new javax.swing.tree.DefaultTreeCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getTreeCellRendererComponent(JTree t, Object v, boolean sel, boolean exp, boolean leaf, int row, boolean focus) {
                super.getTreeCellRendererComponent(t, v, sel, exp, leaf, row, focus);
                setToolTipText(null);
                if (v instanceof Node) {
                    Node n = (Node) v;
                    if (n.vol == null) setIcon(Icons.get(disk != null && disk.isDevice() ? "drive" : "diskimage", 18));
                    else if (n.getParent() == treeModel.getRoot()) {
                        setIcon(Icons.forVolume(n.vol, 18));
                        Volume vol = n.vol;
                        String grey = sel ? "" : " color=\"" + Theme.secondaryHtml() + "\"";
                        boolean carved = vol.fs instanceof CarvedFs;
                        setText("<html>" + escape(vol.label != null && !vol.label.isEmpty() ? vol.label : vol.name)
                                + " <font" + grey + ">" + escape((vol.label != null && !vol.label.isEmpty() && !carved ? vol.name + ", " : "") + shortKind(vol.kind)) + "</font></html>");
                        setToolTipText(vol.label());
                    } else setIcon(Icons.get("folder", 18));
                } else {
                    setIcon(null);
                }
                return this;
            }
        });
        tree.addTreeWillExpandListener(new TreeWillExpandListener() {
            @Override public void treeWillExpand(TreeExpansionEvent e) {
                Object n = e.getPath().getLastPathComponent();
                if (n instanceof Node) load((Node) n);
            }

            @Override public void treeWillCollapse(TreeExpansionEvent e) { }
        });
        tree.addTreeSelectionListener(new TreeSelectionListener() {
            @Override public void valueChanged(TreeSelectionEvent e) {
                Object n = tree.getLastSelectedPathComponent();
                if (n instanceof Node && n != current) show((Node) n);
            }
        });

        // ------------------------------------------------------------ list
        TableRowSorter<Rows> sorter = new TableRowSorter<Rows>(rows);
        sorter.setComparator(0, BY_NAME);
        table.setRowSorter(sorter);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.setShowGrid(false);
        if (Theme.dark) {
            for (JComponent c : new JComponent[] { table, icons, tree }) {
                c.setBackground(Theme.content());
                c.setForeground(Theme.text());
            }
            table.getTableHeader().setBackground(Theme.window());
            table.getTableHeader().setForeground(Theme.text());
        }
        table.setIntercellSpacing(new Dimension(0, 0));
        table.setRowHeight(Icons.MAC ? 22 : 21);
        table.setFillsViewportHeight(true);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        table.putClientProperty("JTable.autoStartsEdit", Boolean.FALSE);
        int[] widths = { 300, 145, 80, 130, 85, 85, 160 };
        int[] mins = { 120, 120, 55, 80, 70, 70, 60 };
        for (int i = 0; i < widths.length; i++) {
            table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
            table.getColumnModel().getColumn(i).setMinWidth(mins[i]);
        }
        final Color stripe = Icons.MAC || Theme.dark ? Theme.stripe() : null;
        DefaultTableCellRenderer base = new DefaultTableCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getTableCellRendererComponent(JTable t, Object v, boolean sel, boolean focus, int r, int c) {
                super.getTableCellRendererComponent(t, v, sel, false, r, c);
                setBorder(BorderFactory.createEmptyBorder(0, c == 0 ? 6 : 4, 0, 6));
                setIcon(null);
                setHorizontalAlignment(SwingConstants.LEFT);
                if (!sel) {
                    setBackground(stripe != null && r % 2 == 1 ? stripe : t.getBackground());
                    setForeground(c == 0 ? t.getForeground() : UIManager.getColor("Label.disabledForeground") != null && c > 3
                            ? Theme.secondary() : t.getForeground());
                }
                if (v instanceof Entry) {
                    Entry en = (Entry) v;
                    setText(en.name);
                    setIcon(Icons.forEntry(en, 16));
                    setIconTextGap(6);
                    setToolTipText(searching ? en.path : null);
                } else if (c == 2) {
                    setHorizontalAlignment(SwingConstants.RIGHT);
                    setText(v instanceof Long ? Bin.size(((Long) v).longValue()) : "--");
                }
                return this;
            }
        };
        table.setDefaultRenderer(Object.class, base);
        table.setDefaultRenderer(Entry.class, base);
        table.setDefaultRenderer(Long.class, base);
        table.setDefaultRenderer(String.class, base);
        table.getSelectionModel().addListSelectionListener(new ListSelectionListener() {
            @Override public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting() && !gridMode) selectionChanged();
            }
        });

        // ------------------------------------------------------------ icon view
        icons.setModel(iconModel);
        icons.setLayoutOrientation(JList.HORIZONTAL_WRAP);
        icons.setVisibleRowCount(-1);
        icons.setFixedCellWidth(104);
        icons.setFixedCellHeight(96);
        icons.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        icons.setCellRenderer(new Widgets.IconCell());
        icons.addListSelectionListener(new ListSelectionListener() {
            @Override public void valueChanged(ListSelectionEvent e) {
                if (!e.getValueIsAdjusting() && gridMode) selectionChanged();
            }
        });

        final JPopupMenu popup = new JPopupMenu();
        popup.add(quickLookAct);
        innerAct = new AbstractAction(Lang.t("Ouvrir comme une image de disque")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { if (selection().size() == 1 && selection().get(0).isFile()) openInner(selection().get(0), false); }
        };
        popup.add(innerAct);
        popup.add(extract);
        popup.addSeparator();
        for (Action a : new Action[] { addAct, mkdirAct, renameAct, deleteAct }) popup.add(a);
        popup.addSeparator();
        popup.add(new JMenuItem(new AbstractAction(Lang.t("Aller à la cible du lien")) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { activate(false); }
        }));
        Widgets.stylePopup(popup);
        contextMenu = popup;
        MouseAdapter mouse = new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) activate(true);
            }

            @Override public void mousePressed(MouseEvent e) { maybePopup(e); }

            @Override public void mouseReleased(MouseEvent e) { maybePopup(e); }

            private void maybePopup(MouseEvent e) {
                if (!e.isPopupTrigger()) return;
                if (e.getComponent() == table) {
                    int r = table.rowAtPoint(e.getPoint());
                    if (r >= 0 && !table.isRowSelected(r)) table.setRowSelectionInterval(r, r);
                    if (r < 0) table.clearSelection();
                } else {
                    int r = icons.locationToIndex(e.getPoint());
                    if (r >= 0 && icons.getCellBounds(r, r).contains(e.getPoint())) {
                        if (!icons.isSelectedIndex(r)) icons.setSelectedIndex(r);
                    } else {
                        icons.clearSelection();
                    }
                }
                popup.show(e.getComponent(), e.getX(), e.getY());
            }
        };
        table.addMouseListener(mouse);
        icons.addMouseListener(mouse);
        for (JComponent c : new JComponent[] { table, icons }) {
            c.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "quicklook");
            c.getActionMap().put("quicklook", quickLookAct);
            c.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open");
            c.getActionMap().put("open", new AbstractAction() {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) { activate(true); }
            });
            c.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()), "open");
            c.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), "up");
            c.getActionMap().put("up", upAct);
        }

        // ------------------------------------------------------------ preview panel
        infoName.setFont(infoName.getFont().deriveFont(Font.BOLD, 13f));
        infoName.setHorizontalAlignment(SwingConstants.CENTER);
        infoName.setVerticalTextPosition(SwingConstants.BOTTOM);
        infoName.setHorizontalTextPosition(SwingConstants.CENTER);
        infoDetails.setFont(infoDetails.getFont().deriveFont(11.5f));
        infoDetails.setVerticalAlignment(SwingConstants.TOP);
        infoDetails.setHorizontalAlignment(SwingConstants.CENTER);
        JPanel infoBox = new JPanel(new BorderLayout(0, 4));
        infoBox.setBorder(BorderFactory.createEmptyBorder(8, 10, 6, 10));
        infoBox.add(infoName, BorderLayout.NORTH);
        infoBox.add(infoDetails, BorderLayout.CENTER);
        previewPane.add(infoBox, BorderLayout.NORTH);
        previewPane.add(viewer, BorderLayout.CENTER);
        previewPane.setMinimumSize(new Dimension(220, 100));

        centerCards.add(new JScrollPane(table), "list");
        JScrollPane iconScroll = new JScrollPane(icons);
        centerCards.add(iconScroll, "grid");
        for (Component c : centerCards.getComponents()) ((JScrollPane) c).setBorder(BorderFactory.createEmptyBorder());
        JPanel welcome = new JPanel(new java.awt.GridBagLayout());
        welcome.setBackground(Theme.content());
        JLabel wl = new JLabel(Lang.t("<html><center><b style='font-size:15pt'>Aucune image ouverte</b><br><br>")
                + Lang.t("Glissez ici une image de disque (VMDK, VDI, VHD, DMG, ISO, IMG...)<br>ou utilisez le bouton « Ouvrir ».</center></html>"),
                Icons.get("diskimage", 96), SwingConstants.CENTER);
        wl.setVerticalTextPosition(SwingConstants.BOTTOM);
        wl.setHorizontalTextPosition(SwingConstants.CENTER);
        wl.setIconTextGap(18);
        wl.setForeground(UIManager.getColor("Label.disabledForeground"));
        welcome.add(wl);
        centerCards.add(welcome, "welcome");
        ((CardLayout) centerCards.getLayout()).show(centerCards, "welcome");

        mainSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, centerCards, previewPane);
        mainSplit.setResizeWeight(1.0);
        mainSplit.setBorder(BorderFactory.createEmptyBorder());
        mainSplit.setContinuousLayout(true);
        JScrollPane side = new JScrollPane(tree, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        javax.swing.ToolTipManager.sharedInstance().registerComponent(tree);
        side.setBorder(BorderFactory.createEmptyBorder());
        JPanel sidePanel = new JPanel(new BorderLayout());
        sidePanel.add(Widgets.caption(Lang.t("EMPLACEMENTS")), BorderLayout.NORTH);
        sidePanel.add(side, BorderLayout.CENTER);
        if (Icons.MAC || Theme.dark) {
            Color sb = Theme.sidebar();
            sidePanel.setBackground(sb);
            tree.setBackground(sb);
            side.getViewport().setBackground(sb);
            tree.setOpaque(true);
        }
        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sidePanel, mainSplit);
        split.setDividerLocation(260);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setContinuousLayout(true);
        split.setDividerSize(Icons.MAC ? 1 : 5);
        if (Theme.dark) {
            for (JSplitPane sp : new JSplitPane[] { split, mainSplit }) {
                if (sp.getUI() instanceof javax.swing.plaf.basic.BasicSplitPaneUI) {
                    javax.swing.plaf.basic.BasicSplitPaneDivider dv = ((javax.swing.plaf.basic.BasicSplitPaneUI) sp.getUI()).getDivider();
                    dv.setBackground(new Color(18, 18, 20));
                    dv.setBorder(BorderFactory.createEmptyBorder());
                }
                sp.setBackground(new Color(18, 18, 20));
            }
        }

        status.setFont(status.getFont().deriveFont(11.5f));
        statusRight.setFont(statusRight.getFont().deriveFont(Font.BOLD, 11.5f));
        statusRight.setForeground(new Color(215, 120, 0));
        JPanel statusBar = new JPanel(new BorderLayout());
        statusBar.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.border()),
                BorderFactory.createEmptyBorder(3, 10, 3, 10)));
        statusBar.add(status, BorderLayout.CENTER);
        statusBar.add(statusRight, BorderLayout.EAST);

        getContentPane().add(top, BorderLayout.NORTH);
        getContentPane().add(split, BorderLayout.CENTER);
        getContentPane().add(statusBar, BorderLayout.SOUTH);

        // ------------------------------------------------------------ drag and drop
        TransferHandler openDrop = new TransferHandler() {
            private static final long serialVersionUID = 1L;

            @Override public boolean canImport(TransferSupport s) { return s.isDataFlavorSupported(DataFlavor.javaFileListFlavor); }

            @Override public boolean importData(TransferSupport s) {
                List<File> files = droppedFiles(s);
                if (files.isEmpty()) return false;
                if (confirmUnsaved()) open(files.get(0));
                return true;
            }
        };
        TransferHandler filesDrop = new TransferHandler() {
            private static final long serialVersionUID = 1L;

            @Override public boolean canImport(TransferSupport s) {
                return !draggingOut && s.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }

            @Override public boolean importData(TransferSupport s) {
                List<File> files = droppedFiles(s);
                if (files.isEmpty()) return false;
                if (disk == null) {
                    open(files.get(0));
                    return true;
                }
                dropIntoFolder(files.toArray(new File[0]));
                return true;
            }

            @Override public int getSourceActions(JComponent c) { return COPY; }

            @Override protected java.awt.datatransfer.Transferable createTransferable(JComponent c) {
                java.awt.datatransfer.Transferable t = dragOut();
                draggingOut = t != null;
                return t;
            }

            @Override protected void exportDone(JComponent c, java.awt.datatransfer.Transferable t, int action) { draggingOut = false; }
        };
        getRootPane().setTransferHandler(openDrop);
        tree.setTransferHandler(openDrop);
        side.setTransferHandler(openDrop);
        table.setTransferHandler(filesDrop);
        icons.setTransferHandler(filesDrop);
        table.setDragEnabled(true);
        icons.setDragEnabled(true);
        for (Component c : centerCards.getComponents()) ((JComponent) c).setTransferHandler(c instanceof JScrollPane ? filesDrop : openDrop);

        viewer.showMessage("");
        updateEditState();
        updateHistoryButtons();
        setSize(1240, 760);
        mainSplit.setDividerLocation(1240 - 260 - 330);
        setLocationRelativeTo(null);
    }

    private Action action(String name, int key, final Runnable r) {
        AbstractAction a = new AbstractAction(name) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { r.run(); }
        };
        a.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(key, Toolkit.getDefaultToolkit().getMenuShortcutKeyMask()));
        return a;
    }

    // ---------------------------------------------------------------- opening

    /** Extensions offered by "Open an image": disk, partition, CD and DVD images. */
    static final java.util.Set<String> IMAGE_EXTENSIONS = new java.util.HashSet<String>(java.util.Arrays.asList(
            "img", "ima", "image", "raw", "bin", "dd", "dsk", "dump", "dmp", "mbr", "vfd", "flp", "hds", "hdd", "vmdk", "vdi", "vhd",
            "vhdx", "avhd", "avhdx", "qcow", "qcow2", "ova", "dmg", "sparseimage", "sparsebundle", "cdr", "toast", "iso", "nrg", "cue",
            "mdf", "ccd", "e01", "s01", "001", "rom", "squashfs", "sqsh", "sfs", "cramfs", "ext2", "ext3", "ext4", "fat", "hfs",
            "hfsx", "ufs", "xfs", "btrfs", "apfs", "udf", "vmfs", "f2fs", "jfs", "minix", "erofs", "adf", "hdf", "qed", "asif", "simg",
            "luks", "gz", "xz", "bz2", "zst", "zip"));

    static boolean isImageName(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 && IMAGE_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
    }

    /** The files of a disk that open as images on a double click: an archive only when its name says what it holds (disk.img.gz). */
    private static boolean isInnerImage(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        return isImageName(n) && (!n.matches(".*\\.(gz|xz|bz2|zst|zip)") || isImageName(n.substring(0, n.lastIndexOf('.'))));
    }

    private void chooseImage() { chooseFile(true); }

    /** File chooser: the Mac one (which follows dark mode), or Java's elsewhere, filtered or not. */
    private void chooseFile(final boolean filtered) {
        File chosen = null;
        String title = filtered ? Lang.t("Ouvrir une image de disque") : Lang.t("Ouvrir un fichier (tous les types)");
        if (Icons.MAC) {
            System.setProperty("apple.awt.use-file-dialog-packages", "true");
            java.awt.FileDialog fd = new java.awt.FileDialog(this, title, java.awt.FileDialog.LOAD);
            if (lastDir != null) fd.setDirectory(lastDir.getPath());
            if (filtered) fd.setFilenameFilter(new java.io.FilenameFilter() {
                @Override public boolean accept(File dir, String name) { return isImageName(name); }
            });
            fd.setVisible(true);
            if (fd.getFile() != null) chosen = new File(fd.getDirectory(), fd.getFile());
        } else {
            JFileChooser fc = new JFileChooser(lastDir);
            fc.setDialogTitle(title);
            if (filtered) {
                javax.swing.filechooser.FileFilter images = new javax.swing.filechooser.FileFilter() {
                    @Override public boolean accept(File f) { return f.isDirectory() || isImageName(f.getName()); }

                    @Override public String getDescription() {
                        return Lang.t("Images de disque (img, vmdk, vdi, vhd, vhdx, qcow2, dmg, iso, nrg, bin, rom, E01...)");
                    }
                };
                fc.addChoosableFileFilter(images);
                fc.setFileFilter(images);
            }
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) chosen = fc.getSelectedFile();
        }
        if (chosen != null && confirmUnsaved()) open(chosen);
    }

    private void closeDisk() {
        unmount();
        ToolWindow.closeAll();
        close(disk);
        for (int i = outer.size() - 1; i >= 0; i--) close(outer.get(i).disk);
        outer.clear();
        disk = null;
        askedUnlock.clear();
    }

    private static void close(Disk d) {
        try {
            if (d != null) d.close();
        } catch (IOException e) {
            // closing: nothing to report
        }
    }

    /** The password of an image encrypted as a whole; false when the user gives up. */
    boolean askSecret(String name, String why) {
        javax.swing.JPasswordField field = new javax.swing.JPasswordField(24);
        JPanel p = new JPanel(new BorderLayout(0, 8));
        p.add(new JLabel("<html><b>" + escape(name) + "</b><br>" + escape(why) + "</html>"), BorderLayout.NORTH);
        p.add(field, BorderLayout.CENTER);
        final JOptionPane pane = new JOptionPane(p, JOptionPane.QUESTION_MESSAGE, JOptionPane.OK_CANCEL_OPTION);
        JDialog d = pane.createDialog(this, Lang.t("Image chiffrée"));
        focusLater(d, field);
        d.setVisible(true);
        d.dispose();
        if (!Integer.valueOf(JOptionPane.OK_OPTION).equals(pane.getValue())) {
            Secret.give(null);
            return false;
        }
        char[] typed = field.getPassword();
        Secret.give(typed);
        java.util.Arrays.fill(typed, '\0');
        return true;
    }

    private static void focusLater(JDialog d, final JComponent field) {
        d.addWindowListener(new WindowAdapter() {
            @Override public void windowOpened(WindowEvent e) { field.requestFocusInWindow(); }
        });
    }

    // ---------------------------------------------------------------- an image inside the image

    /** Opens the selected file, itself a disk image, while the open disk waits. quiet: when it is not one, only a look at it is wanted. */
    private void openInner(final Entry e, final boolean quiet) {
        if (disk.modified()) {
            status.setText(Lang.t("Enregistrez ou annulez d'abord les modifications en cours."));
            return;
        }
        final Volume v = current.vol;
        final Disk holder = disk;
        final Inner f = new Inner(holder, v, e);
        status.setText(Lang.t("Ouverture de ") + e.name + "...");
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        new SwingWorker<Disk, Void>() {
            @Override protected Disk doInBackground() throws Exception {
                Unpacking u = new Unpacking();
                Unpack.progress = u;
                try {
                    return new Disk(f);
                } finally {
                    Unpack.progress = null;
                    u.close();
                }
            }

            @Override protected void done() {
                setCursor(Cursor.getDefaultCursor());
                Disk d = null;
                String why;
                try {
                    d = get();
                    boolean found = false;
                    for (Volume x : d.volumes) found |= x.fs != null;
                    why = found || !quiet && !d.volumes.isEmpty() ? null : Lang.t("Aucune partition reconnue dans ") + e.name + ".";
                } catch (Exception x) {
                    Throwable c = x.getCause() != null ? x.getCause() : x;
                    if (c instanceof Secret.Needed && disk == holder) {
                        if (askSecret(e.name, c.getMessage())) openInner(e, quiet);
                        return;
                    }
                    why = c.getMessage() == null ? c.toString() : c.getMessage();
                }
                if (disk != holder) {
                    close(d);
                    return;
                }
                if (why != null) {
                    close(d);
                    status.setText(why);
                    if (quiet) toggleQuickLook();
                    else JOptionPane.showMessageDialog(Gui.this, why, Lang.t("Ouverture impossible"), JOptionPane.ERROR_MESSAGE);
                    return;
                }
                if (mounted != null && !confirmUnsaved()) {
                    close(d);
                    return;
                }
                unmount();
                ToolWindow.closeAll();
                outer.add(new Outer(holder, v.name + ":" + e.path));
                opened(d);
            }
        }.execute();
    }

    /** Goes back to one of the disks that hold the open one: 0 for the outermost. */
    private void leaveInner(int level) {
        if (level < 0 || level >= outer.size() || !confirmUnsaved()) return;
        unmount();
        ToolWindow.closeAll();
        Outer o = null;
        while (outer.size() > level) {
            close(disk);
            o = outer.remove(outer.size() - 1);
            disk = o.disk;
        }
        pendingLocation = o.location;
        opened(disk);
    }

    /** Shows a disk that was just opened, or that is found again. */
    private void opened(Disk d) {
        disk = d;
        current = null;
        backStack.clear();
        forwardStack.clear();
        editNoticeShown = false;
        report = null;
        showDisk();
        examine(d);
        if (pendingLocation != null) go(pendingLocation);
        pendingLocation = null;
        // What was gone through to get there does not count as history.
        backStack.clear();
        updateHistoryButtons();
        updateEditState();
    }

    /** The open disk belongs to a set whose other disks were not found next to it. */
    private void offerOthers(Disk d) {
        StringBuilder s = new StringBuilder("<html><div style='width:430px'>").append(Lang.t("Ce disque va avec d'autres, sans lesquels une partie de ses volumes ne peut pas être lue :")).append("<br>");
        for (String i : d.incomplete) s.append("<br><b>").append(escape(i)).append("</b>");
        s.append("<br><br>").append(Lang.t("Les images des autres disques n'ont pas été trouvées dans le même dossier.")).append("</div></html>");
        Object[] b = { Lang.t("Indiquer les autres disques..."), Lang.t("Continuer sans eux") };
        if (JOptionPane.showOptionDialog(this, s.toString(), Lang.t("Assembler plusieurs disques"), JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, b, b[0]) == 0) assemble();
    }

    private void assemble() {
        if (!needDisk() || !outer.isEmpty() || !confirmUnsaved()) return;
        List<File> l = AssembleDialog.ask(this);
        if (l != null) open(disk.file, l);
    }

    /** Shows a file, or the contents of a folder, of the open disk. */
    void reveal(Volume v, Entry e) {
        if (e.isDir()) navigate(v, e.path, null);
        else navigate(v, e.parentPath(), e.name);
    }

    private boolean needDisk() {
        if (disk != null) return true;
        status.setText(Lang.t("Ouvrez d'abord une image ou un disque."));
        return false;
    }

    CompareWindow compareWindow() {
        if (!needDisk()) return null;
        CompareWindow w = new CompareWindow(this);
        w.open();
        return w;
    }

    SearchWindow contentWindow() {
        if (!needDisk()) return null;
        SearchWindow w = new SearchWindow(this, current == null ? null : current.vol, current == null ? null : current.dir);
        w.open();
        return w;
    }

    CheckWindow checkWindow() {
        if (!needDisk()) return null;
        CheckWindow w = new CheckWindow(this, current == null ? null : current.vol, current == null ? null : current.dir);
        w.open();
        return w;
    }

    RescueWindow rescueWindow() {
        RescueWindow w = new RescueWindow(this);
        w.open();
        return w;
    }

    WriteWindow writeWindow() {
        if (!needDisk()) return null;
        String no = !outer.isEmpty() ? Lang.t("Cette image est rangée dans un autre disque : extrayez-la d'abord, puis ouvrez la copie.")
                : disk.modified() ? Lang.t("Enregistrez ou annulez d'abord les modifications en cours.") : null;
        if (no != null) {
            JOptionPane.showMessageDialog(this, no, Lang.t("Écrire une image sur un disque"), JOptionPane.INFORMATION_MESSAGE);
            return null;
        }
        WriteWindow w = new WriteWindow(this);
        w.open();
        return w;
    }

    /** Adds to the list of partitions the former states that Windows kept of its volumes. */
    void versions() {
        if (!needDisk()) return;
        final Disk d = disk;
        final List<Volume> found = new ArrayList<Volume>();
        boolean ntfs = false;
        for (Volume v : d.volumes) ntfs |= Vss.possible(v);
        if (!ntfs) {
            JOptionPane.showMessageDialog(this, Lang.t("Les versions précédentes n'existent que sur les volumes NTFS de Windows, et ce disque n'en a pas."),
                    Lang.t("Versions précédentes"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        runTask(Lang.t("Recherche des versions précédentes"), 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                for (Volume v : new ArrayList<Volume>(d.volumes)) if (Vss.possible(v)) found.addAll(Vss.versions(d, v));
                return found.isEmpty() ? Lang.t("Aucune version précédente gardée par Windows sur ce disque.")
                        : found.size() + (found.size() > 1 ? Lang.t(" versions précédentes ajoutées à la liste de gauche.") : Lang.t(" version précédente ajoutée à la liste de gauche."));
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (disk != d) return null;
                if (found.isEmpty()) {
                    JOptionPane.showMessageDialog(Gui.this, Lang.t("Windows n'a gardé aucune version précédente sur ce disque.\nIl les supprime quand la place manque, ou quand la protection du système est désactivée."),
                            Lang.t("Versions précédentes"), JOptionPane.INFORMATION_MESSAGE);
                    return null;
                }
                for (Volume v : found) removeVolume(v.name);
                d.adopt(found, null);
                showDisk();
                for (Volume v : found) if (v == found.get(found.size() - 1)) go(v.name + ":/");
                return null;
            }
        });
    }

    UsageWindow usageWindow() {
        if (!needDisk()) return null;
        UsageWindow w = new UsageWindow(this);
        w.open();
        return w;
    }

    // ---------------------------------------------------------------- mounting

    /** The name of the program that shows the files of the computer. */
    private static String explorer() { return PhysicalDisks.MAC ? Lang.t("le Finder") : Lang.t("l'Explorateur"); }

    /** What to mount (the whole disk or one partition); once it is done, how to see it and how to let it go. */
    private void mountMenu(Component under) {
        final Disk dk = disk;
        if (dk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Monter en lecture seule"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (mounted == null && editing()) {
            JOptionPane.showMessageDialog(this, Lang.t("Désactivez d'abord la modification : le disque est monté en lecture seule."),
                    Lang.t("Monter en lecture seule"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        JPopupMenu m = new JPopupMenu();
        if (mounted != null) {
            if (PhysicalDisks.MAC || PhysicalDisks.WINDOWS)
                m.add(new JMenuItem(new AbstractAction(Lang.t("Ouvrir dans ") + explorer()) {
                    private static final long serialVersionUID = 1L;

                    @Override public void actionPerformed(ActionEvent e) { showMounted(); }
                }));
            else
                m.add(new JMenuItem(new AbstractAction(Lang.t("Afficher l'adresse")) {
                    private static final long serialVersionUID = 1L;

                    @Override public void actionPerformed(ActionEvent e) { showAddress(); }
                }));
            m.add(new JMenuItem(new AbstractAction(Lang.t("Démonter « ") + mounted.name + Lang.t(" »")) {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) {
                    unmount();
                    status.setText(Lang.t("Disque démonté."));
                }
            }));
        } else {
            final List<Volume> all = MountTree.mountable(dk);
            if (all.isEmpty()) {
                JOptionPane.showMessageDialog(this, Lang.t("Aucune partition lisible à monter. Un volume chiffré doit d'abord être déverrouillé."),
                        Lang.t("Monter en lecture seule"), JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            if (all.size() == 1) {
                mount(all);
                return;
            }
            m.add(new JMenuItem(new AbstractAction(Lang.t("Tout le disque (un dossier par partition)")) {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) { mount(all); }
            }));
            m.addSeparator();
            for (final Volume v : all)
                m.add(new JMenuItem(new AbstractAction(Lang.t("Seulement ") + v.name + (v.where().isEmpty() ? "" : " " + v.where()) + " (" + v.kind + ")") {
                    private static final long serialVersionUID = 1L;

                    @Override public void actionPerformed(ActionEvent e) { mount(java.util.Collections.singletonList(v)); }
                }));
        }
        Widgets.stylePopup(m);
        if (under != null) m.show(under, 0, under.getHeight());
        else m.show(getRootPane(), 20, 20);
    }

    private void mount(final List<Volume> volumes) {
        final Disk dk = disk;
        final Mount[] done = new Mount[1];
        final boolean[] service = new boolean[1];
        runTask(Lang.t("Montage du disque"), 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                try {
                    done[0] = new Mount(dk, volumes, new Runnable() {
                        @Override public void run() {
                            SwingUtilities.invokeLater(new Runnable() {
                                @Override public void run() { ejected(done[0]); }
                            });
                        }
                    });
                } catch (Mount.NeedService e) {
                    service[0] = true;
                    return e.getMessage();
                }
                return Lang.t("Disque monté en lecture seule : ") + done[0].place();
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (service[0]) {
                    if (prepareWindows(Lang.t("Windows a besoin de son service WebClient pour monter le disque, et ce service est arrêté."),
                            Lang.t("Démarrer le service (administrateur)"))) mount(volumes);
                    return null;
                }
                if (done[0] == null) return null;
                if (disk != dk) {
                    done[0].close();
                    return null;
                }
                mounted = done[0];
                updateEditState();
                if (PhysicalDisks.MAC || PhysicalDisks.WINDOWS) showMounted();
                else showAddress();
                if (PhysicalDisks.WINDOWS) tellLimit(volumes);
                return null;
            }
        });
    }

    private void unmount() {
        if (mounted == null) return;
        Mount m = mounted;
        mounted = null;
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            m.close();
        } finally {
            setCursor(Cursor.getDefaultCursor());
        }
        updateEditState();
    }

    /** The disk was ejected from the Finder. */
    private void ejected(Mount m) {
        if (m == null || mounted != m) return;
        mounted = null;
        updateEditState();
        status.setText(Lang.t("Disque démonté."));
    }

    private void showMounted() {
        try {
            mounted.show();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), Lang.t("Monter en lecture seule"), JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Under Linux the file manager mounts the disk itself, from its address. */
    private void showAddress() {
        JTextField address = new JTextField(mounted.place(), 44);
        address.setEditable(false);
        address.selectAll();
        Object[] choices = { Lang.t("Copier l'adresse"), Lang.t("Fermer") };
        int c = JOptionPane.showOptionDialog(this, new Object[] { Lang.t("Le disque est prêt. Pour le voir comme un disque monté, donnez cette adresse au\ngestionnaire de fichiers (« Se connecter à un serveur » ou barre d'adresse) :"), address },
                Lang.t("Monter en lecture seule"), JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, choices, choices[0]);
        if (c == 0) Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(mounted.place()), null);
    }

    /** Said once: Windows refuses the large files of such a disk, unless its limit is raised. */
    private boolean limitTold;

    private void tellLimit(List<Volume> volumes) {
        long limit = Mount.windowsLimit();
        if (limitTold || limit >= Mount.WINDOWS_MOST) return;
        limitTold = true;
        if (prepareWindows(Lang.t("Le disque est monté. Windows y refuse les fichiers de plus de ") + Bin.size(limit)
                + Lang.t(" tant que son réglage n'est pas changé\n(4 Go au plus ; pour un fichier plus gros, utiliser Extraire)."),
                Lang.t("Lever la limite (administrateur)"))) {
            unmount();
            mount(volumes);
        }
    }

    /** Asks before changing the settings of Windows; returns true once they are changed. */
    private boolean prepareWindows(String why, String action) {
        Object[] choices = { action, Lang.t("Plus tard") };
        int c = JOptionPane.showOptionDialog(this, why + "\n\n" + Lang.t("Ce bouton démarre le service WebClient et porte à 4 Go la taille des fichiers qu'il accepte.\nLe réglage reste en place ensuite, pour tous les disques réseau de ce type."),
                Lang.t("Monter en lecture seule"), JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, choices, choices[1]);
        if (c != 0) return false;
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        boolean ok = false;
        try {
            ok = Mount.prepareWindows();
        } catch (IOException e) {
            // told below
        } finally {
            setCursor(Cursor.getDefaultCursor());
        }
        if (!ok) JOptionPane.showMessageDialog(this, Lang.t("Windows n'a pas pu être réglé (autorisation refusée, ou service désactivé par l'administrateur)."),
                Lang.t("Monter en lecture seule"), JOptionPane.WARNING_MESSAGE);
        return ok;
    }

    // ---------------------------------------------------------------- deleted files

    /** The deleted-file search window: the area to scan and the file types, then the search. */
    private void recoverDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Fichiers effacés"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Volume sel = current != null && current.vol != null && !(current.vol.fs instanceof CarvedFs) ? current.vol : null;
        boolean selFree = false;
        try {
            selFree = sel != null && sel.fs != null && sel.fs.freeExtents() != null;
        } catch (IOException | RuntimeException e) {
            selFree = false;
        }
        JPanel p = new JPanel();
        p.setLayout(new javax.swing.BoxLayout(p, javax.swing.BoxLayout.Y_AXIS));
        JLabel intro = new JLabel(Lang.t("<html><div style='width:430px'>Les fichiers effacés restent souvent sur le disque tant que leur place ")
                + Lang.t("n'a pas été réutilisée. Sur NTFS, FAT, exFAT, ext3 et ext4, ceux dont la description existe encore reviennent avec leur nom et ")
                + Lang.t("leur dossier. Les autres sont reconnus à leur contenu dans les zones libres et rangés par type, sans leur nom. ")
                + Lang.t("Le disque n'est pas modifié.</div></html>"));
        p.add(intro);
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption(Lang.t("ZONE À PARCOURIR")));
        final javax.swing.JRadioButton free = new javax.swing.JRadioButton(Lang.t("Zones libres de tout le disque (espace libre des partitions FAT, ")
                + Lang.t("exFAT, NTFS, ext, partitions illisibles et zones hors partitions)"), true);
        final javax.swing.JRadioButton one = new javax.swing.JRadioButton(sel == null ? Lang.t("Espace libre de la partition affichée")
                : Lang.t("Espace libre de la partition ") + sel.name + " (" + sel.kind + ")");
        final javax.swing.JRadioButton all = new javax.swing.JRadioButton(Lang.t("Tout le disque, secteur par secteur (retrouve aussi les fichiers existants)"));
        one.setEnabled(selFree);
        javax.swing.ButtonGroup g = new javax.swing.ButtonGroup();
        for (javax.swing.JRadioButton r : new javax.swing.JRadioButton[] { free, one, all }) {
            g.add(r);
            r.setAlignmentX(0f);
            p.add(r);
        }
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption(Lang.t("TYPES DE FICHIERS")));
        final javax.swing.JCheckBox[] boxes = new javax.swing.JCheckBox[Carver.FAMILIES.length];
        for (int i = 0; i < boxes.length; i++) {
            boxes[i] = new javax.swing.JCheckBox(Carver.FAMILIES[i][1], true);
            boxes[i].setAlignmentX(0f);
            p.add(boxes[i]);
        }
        for (Component c : p.getComponents()) if (c instanceof JComponent) ((JComponent) c).setAlignmentX(0f);
        int r = JOptionPane.showOptionDialog(this, p, Lang.t("Rechercher des fichiers effacés"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE,
                Icons.get("recover", 48), new Object[] { Lang.t("Lancer la recherche"), Lang.t("Annuler") }, Lang.t("Lancer la recherche"));
        if (r != 0) return;
        final java.util.Set<String> families = new java.util.HashSet<String>();
        for (int i = 0; i < boxes.length; i++) if (boxes[i].isSelected()) families.add(Carver.FAMILIES[i][0]);
        if (families.isEmpty()) return;
        final int mode = one.isSelected() ? 1 : all.isSelected() ? 2 : 0;
        runRecovery(mode, sel, families);
    }

    private void runRecovery(final int mode, final Volume sel, final java.util.Set<String> families) {
        final JDialog d = new JDialog(this, Lang.t("Recherche de fichiers effacés"), false);
        final javax.swing.JProgressBar bar = new javax.swing.JProgressBar(0, 1000);
        final JLabel what = new JLabel(Lang.t("Préparation..."));
        final JButton stop = new JButton(Lang.t("Arrêter"));
        final boolean[] cancel = { false };
        JPanel c = new JPanel(new BorderLayout(0, 8));
        c.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
        c.add(what, BorderLayout.NORTH);
        c.add(bar, BorderLayout.CENTER);
        JPanel b = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        b.add(stop);
        c.add(b, BorderLayout.SOUTH);
        d.setContentPane(c);
        d.setSize(500, 170);
        d.setLocationRelativeTo(this);
        stop.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                cancel[0] = true;
                stop.setEnabled(false);
                what.setText(Lang.t("Arrêt en cours..."));
            }
        });
        d.setVisible(true);
        final Disk dk = disk;
        final long t0 = System.currentTimeMillis();
        final Carver cv = new Carver(families);
        final List<Object[]> named = new ArrayList<Object[]>();
        new SwingWorker<Carver, Object[]>() {
            private String scope = "";

            @Override protected Carver doInBackground() throws Exception {
                List<Carver.Zone> zones;
                List<String> notes = new ArrayList<String>();
                if (mode == 1) {
                    zones = Carver.volumeZones(sel);
                    scope = Lang.t("espace libre de ") + sel.name;
                } else if (mode == 2) {
                    zones = new ArrayList<Carver.Zone>();
                    zones.add(new Carver.Zone(dk.image, 0, dk.image.size()));
                    scope = Lang.t("tout le disque");
                } else {
                    zones = Carver.freeZones(dk, notes);
                    scope = Lang.t("zones libres du disque");
                }
                // First, in seconds, the files that are still described, with their names.
                for (Volume v : new ArrayList<Volume>(dk.volumes)) {
                    if (cancel[0] || !Deleted.supported(v) || (mode == 1 && v != sel)) continue;
                    List<Deleted.Item> l = Deleted.search(v.fs, null);
                    if (!l.isEmpty()) named.add(new Object[] { v, l });
                }
                long total = 0;
                for (Carver.Zone z : zones) total += z.length;
                scope += " (" + Bin.size(total) + ")";
                cv.scan(zones, new Carver.Progress() {
                    @Override public void update(long done, long tot, int found) { publish(new Object[] { done, tot, found }); }

                    @Override public boolean cancelled() { return cancel[0]; }
                });
                return cv;
            }

            @Override protected void process(List<Object[]> v) {
                Object[] last = v.get(v.size() - 1);
                long done = (Long) last[0], tot = Math.max(1, (Long) last[1]);
                int found = (Integer) last[2];
                bar.setValue((int) (done * 1000 / tot));
                long el = (System.currentTimeMillis() - t0) / 1000;
                String left = done > 0 && el > 3 ? Lang.t(", reste environ ") + clock((tot - done) * el / done) : "";
                String act = cv.activity;
                if (!cancel[0]) what.setText("<html>" + Bin.size(done) + Lang.t(" sur ") + Bin.size(tot) + Lang.t(" parcourus, ") + found
                        + (found > 1 ? Lang.t(" fichiers retrouvés") : Lang.t(" fichier retrouvé")) + left + "<br><font color=\"" + Theme.secondaryHtml() + "\">"
                        + (act == null ? "&nbsp;" : Lang.t("Examen d'un fichier ") + escape(act) + "...") + "</font></html>");
            }

            @Override protected void done() {
                d.dispose();
                try {
                    get();
                    if (disk != dk) return;
                    List<Carver.Found> res = cv.results();
                    int withName = 0;
                    for (java.util.Iterator<Volume> it = dk.volumes.iterator(); it.hasNext();)
                        if (it.next().fs instanceof CarvedFs) it.remove();
                    for (Object[] n : named) {
                        Volume from = (Volume) n[0];
                        @SuppressWarnings("unchecked") List<Deleted.Item> l = (List<Deleted.Item>) n[1];
                        res = Deleted.unnamed(res, l, from.fs.freeImage());
                        withName += l.size();
                        dk.volumes.add(deletedVolume(from, l));
                    }
                    if (res.isEmpty() && withName > 0) {
                        showDisk();
                        go("effaces_" + ((Volume) named.get(0)[0]).name + ":/");
                        status.setText(withName + Lang.t(" fichiers effacés retrouvés avec leur nom."));
                        return;
                    }
                    if (res.isEmpty()) {
                        JOptionPane.showMessageDialog(Gui.this, Lang.t("Aucun fichier retrouvé dans ") + scope + ".", Lang.t("Fichiers effacés"),
                                JOptionPane.INFORMATION_MESSAGE);
                        showDisk();
                        return;
                    }
                    CarvedFs fs = new CarvedFs(res, scope + (cancel[0] ? Lang.t(", recherche arrêtée avant la fin") : ""));
                    Volume v = new Volume(-1, 0, 0, fs, res.size() + (res.size() > 1 ? Lang.t(" fichiers") : Lang.t(" fichier")), "retrouves");
                    v.label = Lang.t("Fichiers retrouvés");
                    dk.volumes.add(v);
                    showDisk();
                    go(withName > 0 ? "effaces_" + ((Volume) named.get(0)[0]).name + ":/" : "retrouves:/");
                    status.setText((withName > 0 ? withName + Lang.t(" fichiers effacés retrouvés avec leur nom, ") : "") + res.size() + Lang.t(" fichiers retrouvés dans ") + scope + Lang.t(". Ils peuvent être prévisualisés, glissés ou extraits.")
                            + (cv.unreadable > 0 ? " " + cv.unreadable + Lang.t(" zones illisibles ignorées") + "." : ""));
                } catch (Exception e) {
                    Throwable t = e.getCause() != null ? e.getCause() : e;
                    JOptionPane.showMessageDialog(Gui.this, Lang.t("Recherche impossible : ") + t.getMessage(), Lang.t("Fichiers effacés"), JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    // ---------------------------------------------------------------- encrypted volumes

    /** File menu: unlocks the displayed volume if it is encrypted, otherwise offers the disk's. */
    private void unlockChoose() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Volume chiffré"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        List<Volume> locked = new ArrayList<Volume>();
        for (Volume v : disk.volumes) if (Disk.locked(v)) locked.add(v);
        if (locked.isEmpty()) {
            JOptionPane.showMessageDialog(this, Lang.t("Ce disque ne contient pas de volume chiffré à déverrouiller.\nLes volumes BitLocker et APFS ")
                    + Lang.t("chiffrés se déverrouillent ici, ainsi que les volumes LUKS de Linux."), Lang.t("Volume chiffré"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        Volume v = current != null && Disk.locked(current.vol) ? current.vol : locked.get(0);
        if (locked.size() > 1 && !(current != null && Disk.locked(current.vol))) {
            Object pick = JOptionPane.showInputDialog(this, Lang.t("Volume à déverrouiller :"), Lang.t("Volume chiffré"), JOptionPane.QUESTION_MESSAGE, null,
                    locked.toArray(), v);
            if (pick == null) return;
            v = (Volume) pick;
        }
        unlockDialog(v);
    }

    /** For the tests. */
    void unlockWindow(String name) { unlockDialog(disk.volume(name)); }

    void unlockWith(String name, String password) { runUnlock(disk.volume(name), password.toCharArray(), null); }

    /** Asks for an encrypted volume's password or key, then unlocks it. */
    private void unlockDialog(final Volume v) {
        String no = Disk.unlockRefusal(v);
        String title = Lang.t("Volume chiffré ") + v.name;
        if (no != null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ce volume ne peut pas être déverrouillé ici : ") + no + ".", title, JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        String hint = Disk.passwordHint(v);
        final boolean keyFile = Disk.offersKeyFile(v);
        final javax.swing.JPasswordField field = new javax.swing.JPasswordField(30);
        final char echo = field.getEchoChar();
        final javax.swing.JCheckBox show = new javax.swing.JCheckBox(Lang.t("Afficher ce qui est saisi"));
        show.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { field.setEchoChar(show.isSelected() ? (char) 0 : echo); }
        });
        JPanel p = new JPanel();
        p.setLayout(new javax.swing.BoxLayout(p, javax.swing.BoxLayout.Y_AXIS));
        p.add(new JLabel(Lang.t("<html><div style='width:360px'>Le volume ") + (v.label == null ? escape(v.name) : Lang.t("« ") + escape(v.label) + Lang.t(" »"))
                + Lang.t(" est chiffré (") + escape(v.fs.typeName()) + "). " + escape(Disk.unlockPrompt(v)) + Lang.t(" Ce que vous saisissez sert à lire le ")
                + Lang.t("volume : rien n'est enregistré ni écrit sur le disque.</div></html>")));
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(field);
        p.add(javax.swing.Box.createVerticalStrut(4));
        p.add(show);
        if (hint != null) {
            p.add(javax.swing.Box.createVerticalStrut(6));
            p.add(new JLabel("<html><div style='width:360px'><font color=\"" + Theme.secondaryHtml() + "\">" + escape(hint)
                    + "</font></div></html>"));
        }
        for (Component c : p.getComponents()) if (c instanceof JComponent) ((JComponent) c).setAlignmentX(0f);
        final boolean bek = keyFile && v.fs instanceof Bitlocker.Locked;
        final String fromFile = bek ? Lang.t("Fichier de clé .BEK...") : Lang.t("Fichier de clé...");
        Object[] options = keyFile ? new Object[] { Lang.t("Déverrouiller"), fromFile, Lang.t("Annuler") } : new Object[] { Lang.t("Déverrouiller"), Lang.t("Annuler") };
        final JOptionPane pane = new JOptionPane(p, JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION, Icons.get("drive-locked", 48), options,
                Lang.t("Déverrouiller"));
        JDialog d = pane.createDialog(this, title);
        d.addWindowFocusListener(new java.awt.event.WindowAdapter() {
            @Override public void windowGainedFocus(java.awt.event.WindowEvent e) { field.requestFocusInWindow(); }
        });
        field.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { pane.setValue(Lang.t("Déverrouiller")); }
        });
        d.setVisible(true);
        d.dispose();
        char[] pw = field.getPassword();
        field.setText("");
        Object choice = pane.getValue();
        if (disk == null || !Disk.locked(v) || !(Lang.t("Déverrouiller").equals(choice) || fromFile.equals(choice))) {
            java.util.Arrays.fill(pw, '\0');
            return;
        }
        if (fromFile.equals(choice)) {
            java.util.Arrays.fill(pw, '\0');
            JFileChooser fc = new JFileChooser(lastDir);
            fc.setDialogTitle(bek ? Lang.t("Fichier de clé BitLocker (.BEK)") : Lang.t("Fichier de clé LUKS"));
            fc.setFileHidingEnabled(false);
            if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            runUnlock(v, null, fc.getSelectedFile());
            return;
        }
        runUnlock(v, pw, null);
    }

    /** Unlocks in the background (computing the key takes a second or two), then shows the volume. */
    private void runUnlock(final Volume v, final char[] pw, final File keyFile) {
        final Disk dk = disk;
        final Volume[] opened = new Volume[1];
        runTask(Lang.t("Déverrouillage de ") + v.name, 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                try {
                    opened[0] = keyFile != null ? dk.unlock(v, keyFile) : dk.unlock(v, pw);
                } finally {
                    if (pw != null) java.util.Arrays.fill(pw, '\0');
                }
                return "Volume " + v.name + Lang.t(" déverrouillé (") + opened[0].kind + Lang.t("). Le disque n'a pas été modifié.");
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (disk != dk) return null;
                if (opened[0] == null) {
                    if (Disk.locked(v)) unlockDialog(v);
                    return null;
                }
                String msg = status.getText();
                showDisk();
                go(opened[0].name + (opened[0].readable() ? ":/" : ""));
                status.setText(msg);
                return null;
            }
        });
    }

    // ---------------------------------------------------------------- lost partitions

    /** The lost-partition search window: the mode choice, then the search. */
    private void partitionsDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Partitions perdues"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (disk.isOptical()) {
            JOptionPane.showMessageDialog(this, Lang.t("Un CD ou un DVD n'a pas de table de partitions."), Lang.t("Partitions perdues"),
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        JPanel p = new JPanel();
        p.setLayout(new javax.swing.BoxLayout(p, javax.swing.BoxLayout.Y_AXIS));
        p.add(new JLabel(Lang.t("<html><div style='width:430px'>Une partition supprimée, ou dont la table de partitions est effacée ou ")
                + Lang.t("endommagée, reste en général intacte sur le disque. La recherche repère le début des systèmes de fichiers connus, ")
                + Lang.t("vérifie que leur contenu se lit, et sait utiliser les copies de secours quand le début d'une partition est détruit. ")
                + Lang.t("Les partitions retrouvées sont ajoutées à la liste de gauche. Le disque n'est pas modifié.</div></html>")));
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption(Lang.t("RECHERCHE")));
        final javax.swing.JRadioButton quick = new javax.swing.JRadioButton(Lang.t("Rapide : aux endroits où une partition commence d'ordinaire"), true);
        final javax.swing.JRadioButton deep = new javax.swing.JRadioButton(Lang.t("Approfondie : tous les secteurs du disque (aussi longue qu'une ")
                + Lang.t("lecture complète)"));
        javax.swing.ButtonGroup g = new javax.swing.ButtonGroup();
        g.add(quick);
        g.add(deep);
        p.add(quick);
        p.add(deep);
        for (Component c : p.getComponents()) if (c instanceof JComponent) ((JComponent) c).setAlignmentX(0f);
        int r = JOptionPane.showOptionDialog(this, p, Lang.t("Rechercher des partitions perdues"), JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE, Icons.get("partitions", 48), new Object[] { Lang.t("Lancer la recherche"), Lang.t("Annuler") }, Lang.t("Lancer la recherche"));
        if (r == 0) runPartitionSearch(deep.isSelected());
    }

    Disk diskForTest() { return disk; }

    void partitionsWindow() { partitionsDialog(); }

    void imageWindow() { imageDialog(); }

    /** For the tests: starts the search without going through the choice window. */
    void findPartitions(boolean deep) { runPartitionSearch(deep); }

    private void runPartitionSearch(final boolean deep) {
        final JDialog d = new JDialog(this, Lang.t("Recherche des partitions perdues"), false);
        final javax.swing.JProgressBar bar = new javax.swing.JProgressBar(0, 1000);
        final JLabel what = new JLabel(Lang.t("Préparation..."));
        final JButton stop = new JButton(Lang.t("Arrêter"));
        final boolean[] cancel = { false };
        JPanel c = new JPanel(new BorderLayout(0, 8));
        c.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
        c.add(what, BorderLayout.NORTH);
        c.add(bar, BorderLayout.CENTER);
        JPanel b = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        b.add(stop);
        c.add(b, BorderLayout.SOUTH);
        d.setContentPane(c);
        d.setSize(500, 150);
        d.setLocationRelativeTo(this);
        stop.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                cancel[0] = true;
                stop.setEnabled(false);
                what.setText(Lang.t("Arrêt en cours..."));
            }
        });
        d.setVisible(true);
        final Disk dk = disk;
        final long t0 = System.currentTimeMillis();
        new SwingWorker<List<PartitionFinder.Hit>, long[]>() {
            @Override protected List<PartitionFinder.Hit> doInBackground() throws IOException {
                return PartitionFinder.search(dk, deep, new PartitionFinder.Monitor() {
                    private long last;

                    @Override public boolean cancelled() { return cancel[0] || disk != dk; }

                    @Override public void progress(long done, long total, int found) {
                        long now = System.currentTimeMillis();
                        if (now - last < 150) return;
                        last = now;
                        publish(new long[] { done, total, found });
                    }
                });
            }

            @Override protected void process(List<long[]> v) {
                long[] last = v.get(v.size() - 1);
                long done = last[0], tot = Math.max(1, last[1]), el = (System.currentTimeMillis() - t0) / 1000;
                bar.setValue((int) (done * 1000 / tot));
                String left = done > 0 && el > 3 ? Lang.t(", reste environ ") + clock((tot - done) * el / done) : "";
                if (!cancel[0]) what.setText(Bin.size(done) + Lang.t(" sur ") + Bin.size(tot) + Lang.t(" examinés, ") + last[2]
                        + (last[2] > 1 ? Lang.t(" partitions retrouvées") : Lang.t(" partition retrouvée")) + left);
            }

            @Override protected void done() {
                d.dispose();
                try {
                    List<PartitionFinder.Hit> hits = get();
                    if (disk != dk) return;
                    if (hits.isEmpty()) {
                        JOptionPane.showMessageDialog(Gui.this, Lang.t("Aucune partition perdue trouvée") + (cancel[0] ? Lang.t(" avant l'arrêt de la recherche.")
                                : deep ? "." : Lang.t(".\nLa recherche approfondie examine tous les secteurs : elle retrouve aussi les partitions ")
                                        + Lang.t("qui commencent à un endroit inhabituel.")), Lang.t("Partitions perdues"), JOptionPane.INFORMATION_MESSAGE);
                        return;
                    }
                    choosePartitions(dk, hits, cancel[0]);
                } catch (Exception e) {
                    Throwable t = e.getCause() != null ? e.getCause() : e;
                    JOptionPane.showMessageDialog(Gui.this, Lang.t("Recherche impossible : ") + t.getMessage(), Lang.t("Partitions perdues"), JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    /** List of the partitions found: the user ticks those to add to the disk's list. */
    private void choosePartitions(Disk dk, final List<PartitionFinder.Hit> hits, boolean stopped) {
        final Object[][] rows = new Object[hits.size()][];
        for (int i = 0; i < rows.length; i++) {
            PartitionFinder.Hit h = hits.get(i);
            rows[i] = new Object[] { Boolean.TRUE, String.valueOf(h.start / 512), Bin.size(h.bytes), h.kind(), h.label(),
                    h.remark == null ? "" : h.remark };
        }
        final String[] cols = { "", Lang.t("Premier secteur"), Lang.t("Taille"), "Type", Lang.t("Étiquette"), Lang.t("Remarque") };
        javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
            private static final long serialVersionUID = 1L;

            @Override public int getRowCount() { return rows.length; }

            @Override public int getColumnCount() { return cols.length; }

            @Override public String getColumnName(int c) { return cols[c]; }

            @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }

            @Override public boolean isCellEditable(int r, int c) { return c == 0; }

            @Override public Object getValueAt(int r, int c) { return rows[r][c]; }

            @Override public void setValueAt(Object v, int r, int c) {
                rows[r][c] = v;
                fireTableCellUpdated(r, c);
            }
        };
        JTable t = new JTable(model);
        t.setRowHeight(22);
        t.setShowGrid(false);
        int[] widths = { 28, 110, 80, 120, 140, 300 };
        for (int i = 0; i < widths.length; i++) t.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        t.getColumnModel().getColumn(0).setMaxWidth(32);
        JScrollPane sp = new JScrollPane(t);
        sp.setPreferredSize(new Dimension(780, Math.min(320, 60 + 22 * rows.length)));
        JPanel p = new JPanel(new BorderLayout(0, 8));
        p.add(new JLabel("<html><div style='width:740px'>" + hits.size() + (hits.size() > 1 ? Lang.t(" partitions retrouvées") : Lang.t(" partition retrouvée"))
                + (stopped ? Lang.t(" avant l'arrêt de la recherche") : "") + Lang.t(". Celles qui sont cochées seront ajoutées à la liste de gauche, où ")
                + Lang.t("leur contenu s'explore, s'extrait et se copie dans une image comme celui des autres. Rien n'est écrit sur le disque.")
                + "</div></html>"), BorderLayout.NORTH);
        p.add(sp, BorderLayout.CENTER);
        int r = JOptionPane.showOptionDialog(this, p, Lang.t("Partitions perdues retrouvées"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE,
                null, new Object[] { Lang.t("Ajouter à la liste"), Lang.t("Annuler") }, Lang.t("Ajouter à la liste"));
        if (r != 0 || disk != dk) return;
        String first = null;
        int n = 0;
        for (int i = 0; i < rows.length; i++) {
            if (!Boolean.TRUE.equals(rows[i][0])) continue;
            PartitionFinder.Hit h = hits.get(i);
            dk.adopt(h.volumes, Lang.t("Partition perdue retrouvée au secteur ") + h.start / 512 + Lang.t(" : ") + h.kind()
                    + (h.remark == null ? "" : " (" + h.remark + ")"));
            n++;
            for (Volume v : h.volumes) if (first == null && v.readable()) first = v.name;
        }
        if (n == 0) return;
        showDisk();
        if (first != null) go(first + ":/");
        status.setText(n + (n > 1 ? Lang.t(" partitions perdues ajoutées") : Lang.t(" partition perdue ajoutée")) + Lang.t(" à la liste. Le disque n'a pas été modifié."));
    }

    // ---------------------------------------------------------------- repairing a computer disk

    /** Builds the list of repairs for the open disk, then shows them with their safeguards. */
    private void repairDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord un disque de l'ordinateur."), Lang.t("Réparer le disque"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (!outer.isEmpty()) {
            JOptionPane.showMessageDialog(this, Lang.t("Cette image est rangée dans un autre disque : extrayez-la d'abord, puis ouvrez la copie pour la réparer."),
                    Lang.t("Réparer le disque"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (disk.isOptical()) {
            JOptionPane.showMessageDialog(this, Lang.t("Les images de CD et de DVD sont en lecture seule."), Lang.t("Réparer le disque"),
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (disk.modified()) {
            JOptionPane.showMessageDialog(this, Lang.t("Des modifications ne sont pas enregistrées. Annulez-les (Édition) avant de réparer le disque."),
                    Lang.t("Réparer le disque"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Disk dk = disk;
        status.setText(Lang.t("Analyse des réparations possibles..."));
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        new SwingWorker<Repair, Void>() {
            @Override protected Repair doInBackground() throws Exception { return Repair.plan(dk); }

            @Override protected void done() {
                setCursor(Cursor.getDefaultCursor());
                if (disk != dk) return;
                Repair r;
                try {
                    r = get();
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    status.setText(" ");
                    JOptionPane.showMessageDialog(Gui.this, c.getMessage() == null ? c.toString() : c.getMessage(), Lang.t("Réparer le disque"),
                            JOptionPane.ERROR_MESSAGE);
                    return;
                }
                if (r == null) {
                    boolean mightHelp = false;
                    for (Volume v : dk.volumes) if (v.fs == null) mightHelp = true;
                    if (mightHelp) {
                        status.setText(Lang.t("Rien à réparer pour l'instant : lancez d'abord « Rechercher des partitions perdues »."));
                        int c = JOptionPane.showOptionDialog(Gui.this, "<html><div style='width:470px'>"
                                + Lang.t("Rien à réparer pour l'instant.") + "<br><br>"
                                + Lang.t("Si le disque est abîmé, lancez d'abord « Rechercher des partitions perdues » : les secteurs d'amorce détruits et les tables de partitions effacées ne sont réparables qu'une fois les partitions retrouvées et ajoutées à la liste de gauche. Relancez ensuite « Réparer le disque ».") + "</div></html>",
                                Lang.t("Réparer le disque"), JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null,
                                new Object[] { Lang.t("Rechercher des partitions perdues..."), Lang.t("Fermer") },
                                Lang.t("Rechercher des partitions perdues..."));
                        if (c == 0) partitionsDialog();
                        return;
                    }
                    status.setText(Lang.t("Rien à réparer : la table de partitions et les amorces semblent intactes."));
                    JOptionPane.showMessageDialog(Gui.this, Lang.t("Rien à réparer : la table de partitions et les amorces du disque semblent intactes."),
                            Lang.t("Réparer le disque"), JOptionPane.INFORMATION_MESSAGE);
                    return;
                }
                showRepairDialog(dk, r);
            }
        }.execute();
    }

    private void showRepairDialog(final Disk dk, final Repair r) {
        final Object[][] rows = new Object[r.ops.size()][];
        for (int i = 0; i < rows.length; i++) {
            Repair.Op o = r.ops.get(i);
            rows[i] = new Object[] { Boolean.TRUE, o.title, o.detail == null ? "" : o.detail };
        }
        final String[] cols = { "", Lang.t("Réparation"), Lang.t("Détail") };
        javax.swing.table.AbstractTableModel model = new javax.swing.table.AbstractTableModel() {
            private static final long serialVersionUID = 1L;

            @Override public int getRowCount() { return rows.length; }

            @Override public int getColumnCount() { return cols.length; }

            @Override public String getColumnName(int c) { return cols[c]; }

            @Override public Class<?> getColumnClass(int c) { return c == 0 ? Boolean.class : String.class; }

            @Override public boolean isCellEditable(int row, int c) { return c == 0; }

            @Override public Object getValueAt(int row, int c) { return rows[row][c]; }

            @Override public void setValueAt(Object v, int row, int c) {
                rows[row][c] = v;
                fireTableCellUpdated(row, c);
            }
        };
        JTable t = new JTable(model);
        t.setRowHeight(22);
        t.setShowGrid(false);
        int[] widths = { 28, 330, 420 };
        for (int i = 0; i < widths.length; i++) t.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        t.getColumnModel().getColumn(0).setMaxWidth(32);
        JScrollPane sp = new JScrollPane(t);
        sp.setPreferredSize(new Dimension(800, Math.min(260, 50 + 22 * rows.length)));

        String token = new File(r.devicePath).getName();
        JPanel p = new JPanel(new BorderLayout(0, 10));
        StringBuilder warn = new StringBuilder("<html><div style='width:780px'>");
        if (r.toDevice) {
            warn.append("<b style='color:#b00020'>").append(Lang.t("Attention : écrire sur un disque est irréversible et peut détruire des données.")).append("</b><br><br>");
            warn.append(Lang.t("Le programme va réparer <b>")).append(dk.displayName()).append("</b> (").append(r.devicePath).append(Lang.t(") en écrivant directement dessus. Avant d'écrire :")).append("<br>");
            warn.append(Lang.t("&bull; les partitions de ce disque sont démontées (fermez ce qui les utilise) ;")).append("<br>");
            if (r.writesSectors()) warn.append(Lang.t("&bull; une image de secours des secteurs écrasés est enregistrée (elle permet de revenir en arrière) ;")).append("<br>");
            if (r.hasIrreversible()) warn.append(Lang.t("&bull; une vérification du système de fichiers (fsck) <b>ne peut pas</b> être annulée par l'image de secours ;")).append("<br>");
            warn.append(Lang.t("&bull; gardez si possible une image complète du disque (bouton « Créer une image ») avant de réparer.")).append("<br><br>");
        } else {
            warn.append("<b style='color:#b00020'>").append(Lang.t("Attention : la réparation écrit dans l'image et peut détruire des données.")).append("</b><br><br>");
            warn.append(Lang.t("Le programme va réparer l'image <b>")).append(dk.displayName()).append("</b>. ");
            warn.append(Lang.t("« Réparer l'image » écrit dans le fichier ouvert (gardez-en une copie, ou une image de secours est enregistrée pour revenir en arrière). ")).append("<br>");
            warn.append(Lang.t("« Dans une nouvelle image » laisse l'image d'origine intacte et écrit le résultat réparé dans un nouveau fichier.")).append("<br><br>");
        }
        warn.append(Lang.t("Astuce : s'il manque encore une amorce ou une table à réparer, lancez « Rechercher des partitions perdues » puis réessayez.")).append("<br><br>");
        warn.append(Lang.t("Décochez ce que vous ne voulez pas faire.")).append("</div></html>");
        p.add(new JLabel(warn.toString()), BorderLayout.NORTH);
        p.add(sp, BorderLayout.CENTER);
        final JTextField confirm = new JTextField();
        if (r.toDevice) {
            JPanel south = new JPanel(new BorderLayout(8, 0));
            south.add(new JLabel("<html>" + Lang.t("Pour confirmer, tapez le nom du disque <b>") + token + Lang.t("</b> :") + "</html>"), BorderLayout.WEST);
            south.add(confirm, BorderLayout.CENTER);
            p.add(south, BorderLayout.SOUTH);
        }

        boolean inPlace = r.imageSaveRefusal() == null;
        Object[] buttons = r.toDevice ? new Object[] { Lang.t("Réparer"), Lang.t("Annuler") }
                : inPlace ? new Object[] { Lang.t("Réparer l'image"), Lang.t("Dans une nouvelle image..."), Lang.t("Annuler") }
                        : new Object[] { Lang.t("Dans une nouvelle image..."), Lang.t("Annuler") };
        int choice = JOptionPane.showOptionDialog(this, p, Lang.t("Réparer le disque"), JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, buttons, buttons[buttons.length - 1]);
        if (choice < 0 || buttons[choice].equals(Lang.t("Annuler")) || disk != dk) return;
        int n = 0;
        for (int i = 0; i < rows.length; i++) {
            r.ops.get(i).selected = Boolean.TRUE.equals(rows[i][0]);
            if (r.ops.get(i).selected) n++;
        }
        if (n == 0) return;

        if (r.toDevice) {
            if (!confirm.getText().trim().equals(token)) {
                JOptionPane.showMessageDialog(this, Lang.t("Nom du disque incorrect : réparation annulée."), Lang.t("Réparer le disque"), JOptionPane.WARNING_MESSAGE);
                return;
            }
            final File backup = chooseBackup(token);
            if (r.writesSectors() && backup == null) return;
            runRepair(dk, Lang.t("Réparation de ") + dk.displayName(), dk.file, new RepairRun() {
                @Override public void run(Repair.Log log) throws IOException { r.apply(backup, log); }
            });
            return;
        }
        // Image: write into the image, or into a new image.
        final boolean newImage = buttons[choice].equals(Lang.t("Dans une nouvelle image..."));
        final File saveAs, backup;
        if (newImage) {
            JFileChooser fc = new JFileChooser();
            fc.setDialogTitle(Lang.t("Enregistrer l'image réparée sous"));
            String base = dk.file.getName().replaceFirst("\\.[^.]+$", "");
            fc.setSelectedFile(new File(dk.home(), base + "_repare.img"));
            if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            saveAs = fc.getSelectedFile();
            backup = null;
        } else {
            saveAs = null;
            backup = chooseBackup(new File(r.devicePath).getName());
            if (backup == null) return;
        }
        runRepair(dk, Lang.t("Réparation de ") + dk.displayName(), newImage ? saveAs : dk.file, new RepairRun() {
            @Override public void run(Repair.Log log) throws IOException { r.applyToImage(backup, saveAs, log); }
        });
    }

    /** Asks where to save the backup image of the overwritten sectors (undo), or null if cancelled. */
    private File chooseBackup(String token) {
        JFileChooser fc = new JFileChooser();
        fc.setDialogTitle(Lang.t("Où enregistrer l'image de secours (pour pouvoir revenir en arrière)"));
        fc.setSelectedFile(new File(System.getProperty("user.home"), "secours_" + token + ".bin"));
        return fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION ? fc.getSelectedFile() : null;
    }

    private interface RepairRun {
        void run(Repair.Log log) throws IOException;
    }

    /** Runs a repair in the background, then reopens the given file to show the result. */
    private void runRepair(final Disk dk, String title, final File reopen, final RepairRun action) {
        runTask(title, 0, new Task() {
            @Override public String run(final Extractor.Monitor m) throws IOException {
                action.run(new Repair.Log() {
                    @Override public void step(String message) { m.progress(0, 0, message); }

                    @Override public boolean cancelled() { return m.cancelled(); }
                });
                return Lang.t("Réparation terminée.");
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                open(reopen); // reopen to show the repaired state
                return null;
            }
        });
    }

    // ---------------------------------------------------------------- optional programs

    /**
     * Lists the optional programs (JavaFX, e2fsprogs, ntfs-3g...) with their state and the commands that install
     * the missing ones on this system. At start-up it only shows when something is missing and was not hidden.
     */
    void toolsDialog(boolean startup) {
        final List<Tools.Item> all = Tools.check();
        final List<Tools.Item> missing = Tools.missing(all);
        if (startup && !Tools.worthTelling(missing)) return;
        StringBuilder h = new StringBuilder("<html><div style='width:560px'>");
        if (missing.isEmpty()) {
            h.append(Lang.t("Tous les éléments complémentaires utiles sur ")).append(Tools.systemName()).append(Lang.t(" sont installés.")).append("<br><br>");
        } else {
            h.append(Lang.t("Le programme fonctionne sans ces éléments, mais les fonctions indiquées en ont besoin. Ils ne sont pas installés sur cet ordinateur (")
                    + Tools.systemName() + Lang.t(") :") + "<br><br>");
        }
        for (Tools.Item i : startup ? missing : all) {
            String mark = !i.applicable ? "<font color='#888888'>&ndash;</font>" : i.present ? "<font color='#2e8b57'>&#10003;</font>" : "<font color='#c0392b'>&#10007;</font>";
            h.append(mark).append(" <b>").append(escape(i.name)).append("</b>").append(Lang.t(" : ")).append(escape(i.purpose));
            if (!i.applicable) h.append(" <font color='#888888'>").append(Lang.t("(sans objet sur ")).append(Tools.systemName()).append(")</font>");
            if (i.missing() && i.note != null) h.append("<br><font color='#555555'>").append(escape(i.note)).append("</font>");
            h.append("<br>");
        }
        if (Tools.WINDOWS) h.append("<br><font color='#555555'>").append(escape(Tools.windowsNote())).append("</font>");
        h.append("</div></html>");
        JPanel p = new JPanel(new BorderLayout(0, 10));
        p.add(new JLabel(h.toString()), BorderLayout.NORTH);
        final List<String> cmds = Tools.commands(missing);
        final StringBuilder text = new StringBuilder();
        for (String c : cmds) text.append(c).append('\n');
        if (!cmds.isEmpty()) {
            JPanel c = new JPanel(new BorderLayout(0, 4));
            c.add(new JLabel(Tools.WINDOWS ? Lang.t("Commandes à taper dans une invite de commandes (ou PowerShell) :")
                    : Lang.t("Commandes à taper dans un terminal :")), BorderLayout.NORTH);
            JTextArea area = new JTextArea(text.toString().trim());
            area.setEditable(false);
            area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
            area.setRows(Math.min(cmds.size(), 6));
            area.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
            c.add(new JScrollPane(area), BorderLayout.CENTER);
            p.add(c, BorderLayout.CENTER);
        }
        final javax.swing.JCheckBox hide = new javax.swing.JCheckBox(Lang.t("Ne plus signaler ces éléments au démarrage (menu Aide, « Éléments complémentaires » pour les revoir)"));
        if (startup) p.add(hide, BorderLayout.SOUTH);
        Object[] buttons = cmds.isEmpty() ? new Object[] { Lang.t("Fermer") } : new Object[] { Lang.t("Copier les commandes"), Lang.t("Fermer") };
        int r = JOptionPane.showOptionDialog(this, p, Lang.t("Éléments complémentaires"), JOptionPane.DEFAULT_OPTION,
                missing.isEmpty() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE, null, buttons, buttons[buttons.length - 1]);
        if (!cmds.isEmpty() && r == 0) {
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(text.toString()), null);
                status.setText(Lang.t("Commandes copiées dans le presse-papiers"));
            } catch (Exception e) {
                // No clipboard: the commands stay selectable in the window.
            }
        }
        if (startup && hide.isSelected()) Tools.hide(missing);
    }

    // ---------------------------------------------------------------- enlarging a virtual disk

    /** Enlarges the open image (VDI, VMDK, VHD, IMG) into a new image, and its last partition on request. */
    private void growDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image de disque."), Lang.t("Agrandir le disque virtuel"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (disk.modified()) {
            JOptionPane.showMessageDialog(this, Lang.t("Des modifications ne sont pas enregistrées. Enregistrez-les ou annulez-les (Édition) avant d'agrandir le disque."),
                    Lang.t("Agrandir le disque virtuel"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Disk dk = disk;
        final Grow.Plan plan;
        try {
            plan = Grow.plan(dk);
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), Lang.t("Agrandir le disque virtuel"), JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (plan.blocking != null) {
            JOptionPane.showMessageDialog(this, plan.blocking, Lang.t("Agrandir le disque virtuel"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        boolean big = plan.oldSize >= (1L << 30);
        double suggested = Math.max(plan.oldSize * 2.0, Grow.minimum(plan)) / (big ? (1L << 30) : (1L << 20));
        final JTextField size = new JTextField(String.valueOf((long) Math.ceil(suggested)), 8);
        final javax.swing.JComboBox<String> unit = new javax.swing.JComboBox<String>(new String[] { Lang.t("Mo"), Lang.t("Go") });
        unit.setSelectedIndex(big ? 1 : 0);
        final javax.swing.JCheckBox part = new javax.swing.JCheckBox(plan.last == null ? Lang.t("Agrandir aussi la dernière partition")
                : plan.slot == 0 ? Lang.t("Agrandir aussi le système de fichiers du volume")
                : Lang.t("Agrandir aussi la partition ") + plan.last.name + " (" + plan.last.kind + Lang.t(") jusqu'à la fin du disque"));
        part.setEnabled(plan.canGrowPartition());
        part.setSelected(plan.canGrowPartition());
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        JLabel intro = new JLabel("<html><div style='width:520px'>" + Lang.t("Taille actuelle : ") + "<b>" + Bin.size(plan.oldSize) + "</b>. "
                + Lang.t("L'image d'origine n'est pas modifiée : le disque agrandi est écrit dans une nouvelle image, où l'espace ajouté ne prend pas de place tant qu'il est vide.")
                + "</div></html>");
        JPanel row = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0));
        row.add(new JLabel(Lang.t("Nouvelle taille :")));
        row.add(size);
        row.add(unit);
        String detail = plan.canGrowPartition() ? plan.note : plan.refusal;
        JLabel info = new JLabel("<html><div style='width:520px; color:#555555'>" + (detail == null ? "" : detail) + "</div></html>");
        JLabel vm = new JLabel("<html><div style='width:520px'>" + Lang.t("Dans VirtualBox ou VMware, remplacez ensuite l'ancien disque par le nouveau dans les réglages de stockage de la machine virtuelle.")
                + "</div></html>");
        for (JComponent c : new JComponent[] { intro, row, part, info, vm }) {
            c.setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(c);
            p.add(Box.createVerticalStrut(8));
        }
        int r = JOptionPane.showOptionDialog(this, p, Lang.t("Agrandir le disque virtuel"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE, null,
                new Object[] { Lang.t("Agrandir..."), Lang.t("Annuler") }, Lang.t("Agrandir..."));
        if (r != 0 || disk != dk) return;
        final long newSize;
        try {
            newSize = Grow.parseSize(size.getText().trim() + (unit.getSelectedIndex() == 1 ? "G" : "M"));
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), Lang.t("Agrandir le disque virtuel"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (newSize < Grow.minimum(plan)) {
            JOptionPane.showMessageDialog(this, Lang.t("La nouvelle taille doit dépasser la taille actuelle (") + Bin.size(plan.oldSize) + ").",
                    Lang.t("Agrandir le disque virtuel"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        String srcFormat = Imager.formatOf(dk.file);
        final String format = srcFormat != null ? srcFormat : Imager.defaultFormat(newSize);
        String tooBig = Imager.refusal(format, newSize);
        if (tooBig != null) {
            JOptionPane.showMessageDialog(this, tooBig, Lang.t("Agrandir le disque virtuel"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        JFileChooser fc = new JFileChooser(dk.home());
        fc.setDialogTitle(Lang.t("Enregistrer le disque agrandi sous"));
        String base = dk.file.getName().replaceFirst("\\.[^.]+$", "");
        fc.setSelectedFile(new File(dk.home(), base + "_agrandi." + format));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File chosen = fc.getSelectedFile();
        if (!chosen.getName().toLowerCase(java.util.Locale.ROOT).endsWith("." + format)) chosen = new File(chosen.getPath() + "." + format);
        final File out = chosen;
        if (out.getAbsoluteFile().equals(dk.file.getAbsoluteFile())) {
            JOptionPane.showMessageDialog(this, Lang.t("Choisissez un autre fichier que l'image ouverte."), Lang.t("Agrandir le disque virtuel"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (out.exists() && JOptionPane.showConfirmDialog(this, Lang.t("Ce fichier existe déjà. Le remplacer ?"), Lang.t("Agrandir le disque virtuel"),
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        final boolean growPart = part.isSelected();
        final java.util.List<String> notes = new ArrayList<String>();
        final String[] summary = new String[1];
        runTask(Lang.t("Agrandissement de ") + dk.displayName(), 2 * newSize, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                Imager.Result res = Grow.apply(dk, plan, newSize, growPart, format, out, m, notes);
                summary[0] = out.getName() + Lang.t(" : ") + res.summary();
                return summary[0];
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (summary[0] == null || !out.isFile()) return null;
                StringBuilder sb = new StringBuilder("<html><div style='width:520px'>").append(summary[0]).append("<br><br>");
                for (String n : notes) sb.append("&bull; ").append(n).append("<br>");
                sb.append("</div></html>");
                JOptionPane.showMessageDialog(Gui.this, sb.toString(), Lang.t("Agrandir le disque virtuel"), JOptionPane.INFORMATION_MESSAGE);
                open(out);
                return null;
            }
        });
    }

    // ---------------------------------------------------------------- image creation, conversion

    /** The image-creation window: source (whole disk or one partition), format and options, then the destination file. */
    private void imageDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Créer une image"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Disk dk = disk;
        final List<Volume> sources = new ArrayList<Volume>();
        sources.add(null);
        javax.swing.JComboBox<String> src = new javax.swing.JComboBox<String>();
        src.addItem((dk.isDevice() ? Lang.t("Disque entier : ") : Lang.t("Image entière : ")) + dk.displayName() + " (" + Bin.size(dk.image.size()) + ")");
        Volume shown = current != null ? current.vol : null;
        for (Volume v : dk.volumes) {
            if (!Imager.canImage(dk, v) || (v.startByte == 0 && v.sizeBytes == dk.image.size() && v.own == null)) continue;
            sources.add(v);
            String remark = Disk.imageRemark(v);
            src.addItem("Partition " + v.name + Lang.t(" : ") + v.kind + ", " + Bin.size(v.sizeBytes) + (v.where().isEmpty() ? "" : ", " + v.where())
                    + (remark == null ? "" : " (" + remark + ")"));
        }
        javax.swing.JComboBox<String> fmt = new javax.swing.JComboBox<String>();
        for (String[] f : Imager.FORMATS) fmt.addItem(f[1]);
        String def = Imager.defaultFormat(dk.image.size());
        for (int i = 0; i < Imager.FORMATS.length; i++) if (Imager.FORMATS[i][0].equals(def)) fmt.setSelectedIndex(i);
        javax.swing.JCheckBox skip = new javax.swing.JCheckBox(Lang.t("Ne pas copier l'espace libre des partitions FAT, exFAT, NTFS et ext"));
        javax.swing.JCheckBox verify = new javax.swing.JCheckBox(Lang.t("Relire l'image après l'écriture pour la vérifier"), true);
        JPanel p = new JPanel();
        p.setLayout(new javax.swing.BoxLayout(p, javax.swing.BoxLayout.Y_AXIS));
        p.add(new JLabel("<html><div style='width:470px'>" + (dk.isDevice() ? Lang.t("Copie le disque, ou une seule de ses partitions, dans un ")
                + Lang.t("fichier image, à enregistrer sur un autre disque que celui qui est copié.") : Lang.t("Copie l'image ouverte, ou une seule de ses partitions, dans un nouveau fichier : c'est aussi la façon ")
                        + Lang.t("de la convertir dans un autre format."))
                + Lang.t(" La source n'est pas modifiée.") + (dk.modified() ? Lang.t(" Les modifications non enregistrées sont comprises dans la copie.") : "")
                + "</div></html>"));
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption("SOURCE"));
        p.add(src);
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption("FORMAT"));
        p.add(fmt);
        p.add(new JLabel("<html><div style='width:470px'><font color=\"" + Theme.secondaryHtml() + Lang.t("\">Les trois premiers formats ne ")
                + Lang.t("stockent pas les zones vides : le fichier est plus petit que le disque et redonne pourtant son contenu exact. Pour ")
                + Lang.t("réécrire une telle image sur un disque, la convertir d'abord en image brute IMG avec cette même fenêtre.</font></div></html>")));
        p.add(javax.swing.Box.createVerticalStrut(10));
        p.add(Widgets.caption("OPTIONS"));
        p.add(skip);
        p.add(new JLabel("<html><div style='width:470px'><font color=\"" + Theme.secondaryHtml() + Lang.t("\">Image plus petite, mais les ")
                + Lang.t("fichiers effacés ne pourront plus y être recherchés. Sans effet sur une partition non démontée proprement.</font></div></html>")));
        p.add(verify);
        for (Component c : p.getComponents()) if (c instanceof JComponent) ((JComponent) c).setAlignmentX(0f);
        int r = JOptionPane.showOptionDialog(this, p, dk.isDevice() ? Lang.t("Créer une image du disque") : Lang.t("Créer une image ou convertir"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE, Icons.get("makeimage", 48),
                new Object[] { Lang.t("Choisir le fichier..."), Lang.t("Annuler") }, Lang.t("Choisir le fichier..."));
        if (r != 0 || disk != dk) return;
        createImage(dk, sources.get(src.getSelectedIndex()), Imager.FORMATS[fmt.getSelectedIndex()][0], skip.isSelected(), verify.isSelected(), null);
    }

    /** Asks for the destination file (unless it is given) then starts the copy. */
    void createImage(final Disk dk, final Volume only, final String format, final boolean skipFree, final boolean verify, File dest) {
        final long size = only == null ? dk.image.size() : only.own != null ? only.own.size() : only.sizeBytes;
        String no = Imager.refusal(format, size);
        if (no != null) {
            JOptionPane.showMessageDialog(this, Lang.t("Format impossible : ") + no + ".", Lang.t("Créer une image"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (dest == null) {
            String base = dk.displayName().replaceFirst("\\.[^.]*$", "").replaceAll("[\\\\/:*?\"<>| ()]+", "_");
            if (only != null) base += "_" + only.name;
            File dir = dk.isDevice() && lastDir != null ? lastDir : dk.home();
            JFileChooser fc = new JFileChooser(dir);
            fc.setDialogTitle(Lang.t("Fichier image à créer (.") + format + ")");
            fc.setSelectedFile(new File(dir, base + "." + (format.equals("e01") ? "E01" : format)));
            if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            dest = fc.getSelectedFile();
            if (!format.equals(Imager.formatOf(dest))) dest = new File(dest.getPath() + "." + (format.equals("e01") ? "E01" : format));
        }
        if (!dk.isDevice() && dest.getAbsoluteFile().equals(dk.file.getAbsoluteFile())) {
            JOptionPane.showMessageDialog(this, Lang.t("La destination doit être un autre fichier que l'image ouverte."), Lang.t("Créer une image"),
                    JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (dest.exists() && JOptionPane.showConfirmDialog(this, dest.getName() + Lang.t(" existe déjà. Le remplacer ?"), Lang.t("Créer une image"),
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        File parent = dest.getAbsoluteFile().getParentFile();
        long room = parent == null ? -1 : parent.getUsableSpace();
        if (format.equals("img") && room > 0 && room < size && JOptionPane.showConfirmDialog(this, Lang.t("Une image brute peut occuper jusqu'à ")
                + Bin.size(size) + Lang.t(", et il reste ") + Bin.size(room) + Lang.t(" à cet endroit.\nContinuer quand même ?"), Lang.t("Créer une image"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        final File out = dest;
        final Imager.Result[] res = new Imager.Result[1];
        final List<String> notes = new ArrayList<String>();
        runTask(Lang.t("Création de ") + out.getName(), size * (verify ? 2 : 1), new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                res[0] = Imager.create(dk, only, skipFree, format, verify, out, m, notes);
                return Lang.t("Image créée : ") + out.getName() + ", " + res[0].summary() + ".";
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (res[0] == null) return null;
                Imager.Result x = res[0];
                StringBuilder s = new StringBuilder("<html><div style='width:430px'><b>" + escape(out.getName()) + "</b><br>"
                        + escape(x.summary()) + Lang.t(".<br>Durée : ") + clock(x.millis / 1000) + Lang.t(". Empreinte MD5 du contenu : ") + x.md5 + ".");
                for (String n : notes) s.append("<br>").append(escape(n)).append('.');
                if (x.badZones > 0) s.append(Lang.t("<br><br>Le disque source a des secteurs illisibles : il est sans doute en fin de vie."));
                s.append("</div></html>");
                String[] opts = { "OK", Lang.t("Ouvrir l'image créée") };
                int c = JOptionPane.showOptionDialog(Gui.this, new JLabel(s.toString()), Lang.t("Image créée"), JOptionPane.DEFAULT_OPTION,
                        x.badZones > 0 ? JOptionPane.WARNING_MESSAGE : JOptionPane.INFORMATION_MESSAGE, null, opts, opts[0]);
                if (c == 1 && confirmUnsaved()) open(out);
                return null;
            }
        });
    }

    private static String clock(long s) {
        return s >= 3600 ? String.format("%d h %02d min", s / 3600, s / 60 % 60) : s >= 60 ? String.format("%d min %02d s", s / 60, s % 60) : s + " s";
    }

    /** List of the computer's disks, to open one like an image. */
    private void chooseDevice() {
        if (!confirmUnsaved()) return;
        final JDialog d = new JDialog(this, Lang.t("Disques de l'ordinateur"), true);
        final DefaultListModel<PhysicalDisks.Info> model = new DefaultListModel<PhysicalDisks.Info>();
        final JList<PhysicalDisks.Info> list = new JList<PhysicalDisks.Info>(model);
        final JLabel note = new JLabel(" ");
        final Map<String, List<String>> places = new HashMap<String, List<String>>();
        final JButton let = new JButton(Lang.t("Démonter"));
        list.setCellRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean focus) {
                super.getListCellRendererComponent(l, v, i, sel, focus);
                if (v instanceof PhysicalDisks.Info) {
                    PhysicalDisks.Info x = (PhysicalDisks.Info) v;
                    setIcon(Icons.get(x.removable ? "usb" : "drive", 32));
                    setText("<html><b>" + escape(x.name) + "</b> &nbsp;" + Bin.size(x.size) + "<br>" + (sel ? "" : "<font color=\"" + Theme.secondaryHtml() + "\">")
                            + escape(x.detail) + (places.containsKey(x.path) ? Lang.t(", monté : ") + escape(Mounts.text(places.get(x.path))) : "") + (sel ? "" : "</font>") + "</html>");
                    setIconTextGap(10);
                    setBorder(BorderFactory.createEmptyBorder(5, 8, 5, 8));
                }
                return this;
            }
        });
        // What the computer has mounted can be let go of from here, or mounted again.
        final Runnable state = new Runnable() {
            @Override public void run() {
                PhysicalDisks.Info i = list.getSelectedValue();
                List<String> at = i == null ? null : places.get(i.path);
                String why = i == null ? null : Mounts.refusal(i, at);
                let.setText(at != null || i == null || why != null ? Lang.t("Démonter") : Lang.t("Remonter"));
                let.setEnabled(i != null && why == null);
                let.setToolTipText(why != null ? why : at != null ? Lang.t("Retire ce disque du Finder ou de l'Explorateur, sans l'éjecter") : Lang.t("Fait réapparaître ce disque dans le Finder ou l'Explorateur"));
            }
        };
        final Runnable reload = new Runnable() {
            @Override public void run() {
                final int kept = list.getSelectedIndex();
                model.clear();
                note.setText(Lang.t("Recherche des disques..."));
                new SwingWorker<List<PhysicalDisks.Info>, Void>() {
                    private Map<String, List<String>> found = new HashMap<String, List<String>>();

                    @Override protected List<PhysicalDisks.Info> doInBackground() throws Exception {
                        try {
                            found = Mounts.list();
                        } catch (IOException e) {
                            // the disks can still be read without knowing where they are mounted
                        }
                        return PhysicalDisks.list();
                    }

                    @Override protected void done() {
                        try {
                            places.clear();
                            places.putAll(found);
                            for (PhysicalDisks.Info i : get()) model.addElement(i);
                            note.setText(model.isEmpty() ? Lang.t("Aucun disque trouvé.") : Lang.t("Les disques sont lus sans jamais être modifiés."));
                            if (!model.isEmpty()) list.setSelectedIndex(kept >= 0 && kept < model.size() ? kept : 0);
                            state.run();
                        } catch (Exception e) {
                            Throwable c = e.getCause() != null ? e.getCause() : e;
                            note.setText(Lang.t("Liste impossible : ") + c.getMessage());
                        }
                    }
                }.execute();
            }
        };
        final JButton ok = new JButton(Lang.t("Ouvrir")), cancel = new JButton(Lang.t("Annuler")), refresh = new JButton(Lang.t("Actualiser"));
        ok.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                PhysicalDisks.Info i = list.getSelectedValue();
                if (i == null) return;
                d.dispose();
                open(new File(i.path));
            }
        });
        cancel.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { d.dispose(); }
        });
        list.addListSelectionListener(new ListSelectionListener() {
            @Override public void valueChanged(ListSelectionEvent e) { state.run(); }
        });
        let.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                final PhysicalDisks.Info i = list.getSelectedValue();
                if (i == null) return;
                final List<String> at = places.get(i.path);
                let.setEnabled(false);
                note.setText(at != null ? Lang.t("Démontage de ") + i.name + "..." : Lang.t("Montage de ") + i.name + "...");
                new SwingWorker<Void, Void>() {
                    @Override protected Void doInBackground() throws Exception {
                        if (at != null) Mounts.unmount(i, at);
                        else Mounts.mount(i);
                        return null;
                    }

                    @Override protected void done() {
                        try {
                            get();
                            reload.run();
                        } catch (Exception x) {
                            Throwable c = x.getCause() != null ? x.getCause() : x;
                            note.setText(" ");
                            state.run();
                            JOptionPane.showMessageDialog(d, (at != null ? Lang.t("Le disque n'a pas pu être démonté : fermez les fichiers et les programmes qui l'utilisent, puis réessayez.")
                                    : Lang.t("Le système n'a pas pu monter ce disque : il ne sait sans doute pas lire ses partitions.")) + "\n\n" + c.getMessage(),
                                    i.name, JOptionPane.WARNING_MESSAGE);
                        }
                    }
                }.execute();
            }
        });
        refresh.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { reload.run(); }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { if (e.getClickCount() == 2) ok.doClick(); }
        });
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        buttons.add(let);
        buttons.add(refresh);
        buttons.add(cancel);
        buttons.add(ok);
        JPanel south = new JPanel(new BorderLayout());
        note.setBorder(BorderFactory.createEmptyBorder(4, 10, 0, 10));
        note.setForeground(UIManager.getColor("Label.disabledForeground"));
        south.add(note, BorderLayout.NORTH);
        south.add(buttons, BorderLayout.SOUTH);
        JLabel intro = new JLabel(Lang.t("<html>Choisissez un disque : il sera lu directement, même si macOS ou Windows ne savent pas ")
                + Lang.t("ouvrir ses partitions. La lecture demande les droits d'administrateur.</html>"));
        intro.setBorder(BorderFactory.createEmptyBorder(10, 10, 6, 10));
        d.getContentPane().add(intro, BorderLayout.NORTH);
        JScrollPane sp = new JScrollPane(list);
        sp.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createEmptyBorder(0, 10, 0, 10), sp.getBorder()));
        d.getContentPane().add(sp, BorderLayout.CENTER);
        d.getContentPane().add(south, BorderLayout.SOUTH);
        d.getRootPane().setDefaultButton(ok);
        d.setSize(560, 400);
        d.setLocationRelativeTo(this);
        reload.run();
        d.setVisible(true);
    }

    /** Gets administrator rights to read a disk: a separate reader (macOS, Linux) or a restart (Windows). */
    private void askAdmin(final String path, String why) {
        withRights(path, why, new Runnable() {
            @Override public void run() { open(new File(path)); }
        });
    }

    /** Opens another image or disk, once the changes to the present one are settled. */
    void openOther(File f) { if (confirmUnsaved()) open(f); }

    /** then: what to do once the rights are there (macOS, Linux); Windows restarts the program on this disk instead. */
    void withRights(final String path, String why, final Runnable then) {
        if (PhysicalDisks.usesHelper()) {
            int c = JOptionPane.showConfirmDialog(this, why + Lang.t("\n\nLe mot de passe d'un administrateur va être demandé.\n")
                    + Lang.t("Il sert seulement à lire les disques, qui ne sont jamais modifiés."), Lang.t("Droits d'administrateur"),
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (c != JOptionPane.OK_OPTION) return;
            status.setText(Lang.t("En attente du mot de passe administrateur..."));
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
            new SwingWorker<PhysicalDisks.Helper, Void>() {
                @Override protected PhysicalDisks.Helper doInBackground() throws Exception { return PhysicalDisks.Helper.start(); }

                @Override protected void done() {
                    setCursor(Cursor.getDefaultCursor());
                    try {
                        if (get() == null) {
                            status.setText(Lang.t("Mot de passe annulé."));
                            return;
                        }
                        status.setText(" ");
                        then.run();
                    } catch (Exception e) {
                        Throwable t = e.getCause() != null ? e.getCause() : e;
                        status.setText(" ");
                        JOptionPane.showMessageDialog(Gui.this, Lang.t("Le lecteur de disques n'a pas pu démarrer :\n") + t.getMessage(),
                                Lang.t("Droits d'administrateur"), JOptionPane.ERROR_MESSAGE);
                    }
                }
            }.execute();
            return;
        }
        int c = JOptionPane.showConfirmDialog(this, why + Lang.t("\n\nRelancer DiskImage Explorer avec les droits d'administrateur ?\n")
                + Lang.t("Windows va demander l'autorisation ; une nouvelle fenêtre s'ouvrira sur ce disque."),
                Lang.t("Droits d'administrateur"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (c != JOptionPane.OK_OPTION) return;
        try {
            if (PhysicalDisks.relaunchAsAdmin(path)) status.setText(Lang.t("DiskImage Explorer a été relancé en administrateur."));
            else status.setText(Lang.t("Relance annulée."));
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, Lang.t("Relance impossible : ") + e.getMessage(), Lang.t("Droits d'administrateur"), JOptionPane.ERROR_MESSAGE);
        }
    }

    void open(File f) { open(f, null); }

    /** more: the other disks of a RAID or of a volume spread over several disks; null to look for them next to this one. */
    private void open(final File f, final List<File> more) {
        if (!PhysicalDisks.isDevice(f) && !(f instanceof Inner)) lastDir = f.getParentFile();
        status.setText(Lang.t("Ouverture de ") + f.getName() + "...");
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        new SwingWorker<Disk, Void>() {
            @Override protected Disk doInBackground() throws Exception {
                Unpacking u = new Unpacking();
                Unpack.progress = u;
                try {
                    return new Disk(f, more);
                } finally {
                    Unpack.progress = null;
                    u.close();
                }
            }

            @Override protected void done() {
                setCursor(Cursor.getDefaultCursor());
                try {
                    Disk d = get();
                    if (f instanceof Inner && !outer.isEmpty()) {
                        // The inner image itself, read again after its changes were given up: its holders stay open.
                        unmount();
                        ToolWindow.closeAll();
                        close(disk);
                    } else closeDisk();
                    opened(d);
                    if (more == null && !d.incomplete.isEmpty()) offerOthers(d);
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    status.setText(" ");
                    if (c instanceof Extractor.Cancelled) {
                        status.setText(Lang.t("Ouverture interrompue."));
                        return;
                    }
                    if (c instanceof PhysicalDisks.NeedAdmin) {
                        askAdmin(f.getPath(), c.getMessage());
                        return;
                    }
                    if (c instanceof Secret.Needed) {
                        if (askSecret(f.getName(), c.getMessage())) open(f, more);
                        return;
                    }
                    JOptionPane.showMessageDialog(Gui.this, c.getMessage() == null ? c.toString() : c.getMessage(),
                            Lang.t("Ouverture impossible"), JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    /** The window shown while a compressed image is being unpacked, if that takes more than a moment. */
    private final class Unpacking implements Unpack.Progress {
        private final long start = System.currentTimeMillis();
        private volatile boolean cancel, closed;
        private JDialog window;
        private JProgressBar bar;
        private JLabel what;

        @Override public boolean cancelled() { return cancel; }

        @Override public void unpacking(final String name, final int thousandths, final long bytes) {
            if (System.currentTimeMillis() - start < 700) return;
            SwingUtilities.invokeLater(new Runnable() {
                @Override public void run() {
                    if (closed) return;
                    if (window == null) build(name);
                    bar.setValue(thousandths);
                    what.setText(Bin.size(bytes) + Lang.t(" décompressés"));
                }
            });
        }

        private void build(String name) {
            window = new JDialog(Gui.this, Lang.t("Décompression de ") + name, false);
            bar = new JProgressBar(0, 1000);
            what = new JLabel(" ");
            final JButton stop = new JButton(Lang.t("Arrêter"));
            stop.addActionListener(new ActionListener() {
                @Override public void actionPerformed(ActionEvent e) {
                    cancel = true;
                    stop.setEnabled(false);
                }
            });
            JPanel c = new JPanel(new BorderLayout(0, 8)), b = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
            c.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
            c.add(what, BorderLayout.NORTH);
            c.add(bar, BorderLayout.CENTER);
            b.add(stop);
            c.add(b, BorderLayout.SOUTH);
            c.setPreferredSize(new Dimension(440, c.getPreferredSize().height));
            window.setContentPane(c);
            window.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
            window.pack();
            window.setLocationRelativeTo(Gui.this);
            window.setVisible(true);
        }

        void close() {
            closed = true;
            SwingUtilities.invokeLater(new Runnable() {
                @Override public void run() { if (window != null) window.dispose(); }
            });
        }
    }

    // ---------------------------------------------------------------- diagnostic

    /**
     * Examines an image that was just opened, without making anyone wait. The result goes to the summary of the disk; the
     * report opens by itself only when no file can be reached. A real disk is examined on request only.
     */
    private void examine(final Disk d) {
        if (d.isDevice() && !Diagnostic.nothingReadable(d)) return;
        final Extractor.Monitor m = new Extractor.Monitor() {
            @Override public void progress(long files, long bytes, String current) { }

            @Override public boolean cancelled() { return disk != d; }

            @Override public void message(String text) { }
        };
        new SwingWorker<List<Diagnostic.Point>, Void>() {
            @Override protected List<Diagnostic.Point> doInBackground() throws Exception { return Diagnostic.run(d, m); }

            @Override protected void done() {
                if (disk != d) return;
                try {
                    report = get();
                } catch (Exception e) {
                    return;
                }
                int problems = 0;
                for (Diagnostic.Point p : report) if (p.level == 2) problems++;
                if (current != null && current.vol == null) viewer.showInfo(diskSummary());
                if (Diagnostic.nothingReadable(d) && isShowing() && !quiet) showReport(report);
                else if (problems > 0) status.setText(problems + (problems > 1 ? Lang.t(" problèmes trouvés sur ce disque") : Lang.t(" problème trouvé sur ce disque"))
                        + Lang.t(" : voir Fichier, Diagnostic du disque"));
            }
        }.execute();
    }

    /** For the tests: no window opens by itself. */
    boolean quiet;

    private void diagnosticDialog() {
        if (disk == null) {
            JOptionPane.showMessageDialog(this, Lang.t("Ouvrez d'abord une image ou un disque."), Lang.t("Diagnostic"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Disk dk = disk;
        final List<List<Diagnostic.Point>> done = new ArrayList<List<Diagnostic.Point>>();
        runTask(Lang.t("Diagnostic du disque"), 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                done.add(Diagnostic.run(dk, m));
                return Lang.t("Diagnostic terminé.");
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (disk != dk || done.isEmpty()) return null;
                report = done.get(0);
                if (current != null && current.vol == null) viewer.showInfo(diskSummary());
                showReport(report);
                return null;
            }
        });
    }

    /** A colored dot: green for information, orange for a point to know, red for a problem. */
    private static Icon dot(final int level) {
        return new Icon() {
            @Override public int getIconWidth() { return 14; }

            @Override public int getIconHeight() { return 14; }

            @Override public void paintIcon(Component c, java.awt.Graphics g, int x, int y) {
                java.awt.Graphics2D q = (java.awt.Graphics2D) g.create();
                q.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                q.setColor(level == 0 ? new java.awt.Color(52, 168, 83) : level == 1 ? new java.awt.Color(240, 150, 20) : new java.awt.Color(217, 48, 37));
                q.fillOval(x + 1, y + 1, 11, 11);
                q.dispose();
            }
        };
    }

    void showReport(final List<Diagnostic.Point> points) {
        final JDialog d = new JDialog(this, Lang.t("Diagnostic de ") + disk.displayName(), false);
        JPanel list = new JPanel(new java.awt.GridBagLayout());
        list.setBackground(Theme.content());
        java.awt.GridBagConstraints g = new java.awt.GridBagConstraints();
        g.gridy = 0;
        for (final Diagnostic.Point p : points) {
            JLabel mark = new JLabel(dot(p.level));
            JLabel text = new JLabel("<html><div style='width:390px'>" + escape(p.text).replace("« ", "«&nbsp;").replace(" »", "&nbsp;»") + (p.advice == null ? "" : "<br><font color=\"" + Theme.secondaryHtml() + "\">"
                    + escape(p.advice) + "</font>") + "</div></html>");
            g.gridx = 0;
            g.weightx = 0;
            g.anchor = java.awt.GridBagConstraints.NORTHWEST;
            g.insets = new java.awt.Insets(11, 12, 5, 8);
            list.add(mark, g);
            g.gridx = 1;
            g.weightx = 1;
            g.fill = java.awt.GridBagConstraints.HORIZONTAL;
            g.insets = new java.awt.Insets(8, 0, 5, 8);
            list.add(text, g);
            g.fill = java.awt.GridBagConstraints.NONE;
            String label = p.tool == Diagnostic.Tool.UNLOCK ? Lang.t("Déverrouiller...") : p.tool == Diagnostic.Tool.PARTITIONS ? Lang.t("Partitions perdues...")
                    : p.tool == Diagnostic.Tool.REPAIR ? Lang.t("Réparer...") : p.tool == Diagnostic.Tool.DELETED ? p.volume == null ? Lang.t("Fichiers effacés...")
                            : Lang.t("Voir les fichiers") : null;
            if (label != null) {
                JButton b = new JButton(label);
                b.addActionListener(new ActionListener() {
                    @Override public void actionPerformed(ActionEvent e) {
                        d.dispose();
                        if (disk == null) return;
                        if (p.tool == Diagnostic.Tool.UNLOCK) unlockDialog(p.volume);
                        else if (p.tool == Diagnostic.Tool.PARTITIONS) partitionsDialog();
                        else if (p.tool == Diagnostic.Tool.REPAIR) repairDialog();
                        else if (p.volume != null && Deleted.supported(p.volume)) showDeleted(p.volume);
                        else recoverDialog();
                    }
                });
                g.gridx = 2;
                g.weightx = 0;
                g.insets = new java.awt.Insets(8, 0, 5, 12);
                list.add(b, g);
            }
            g.gridy++;
        }
        g.gridx = 0;
        g.weighty = 1;
        list.add(javax.swing.Box.createVerticalStrut(1), g);
        JButton copy = new JButton(Lang.t("Copier le rapport")), close = new JButton(Lang.t("Fermer"));
        copy.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(Diagnostic.text(points)), null);
            }
        });
        close.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { d.dispose(); }
        });
        JPanel south = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 8));
        south.add(copy);
        south.add(close);
        javax.swing.JScrollPane sp = new javax.swing.JScrollPane(list, javax.swing.JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                javax.swing.JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        sp.setBorder(BorderFactory.createEmptyBorder());
        sp.getVerticalScrollBar().setUnitIncrement(16);
        JPanel c = new JPanel(new BorderLayout());
        c.add(sp, BorderLayout.CENTER);
        c.add(south, BorderLayout.SOUTH);
        d.setContentPane(c);
        d.getRootPane().setDefaultButton(close);
        d.pack();
        d.setSize(Math.max(690, d.getWidth() + 20), Math.min(560, d.getHeight() + 20));
        d.setLocationRelativeTo(this);
        d.setVisible(true);
    }

    /** Finds the deleted files of a volume by their names and shows them as a partition. */
    void showDeleted(final Volume v) {
        final Disk dk = disk;
        final Volume[] made = new Volume[1];
        runTask(Lang.t("Fichiers effacés de ") + v.name, 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                List<Deleted.Item> found = Deleted.search(v.fs, m);
                if (found.isEmpty()) return Lang.t("Aucun fichier effacé retrouvé avec son nom dans ") + v.name + ".";
                made[0] = deletedVolume(v, found);
                return found.size() + Lang.t(" fichiers effacés retrouvés avec leur nom dans ") + v.name + ".";
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (disk != dk || made[0] == null) return null;
                String msg = status.getText();
                removeVolume(made[0].name);
                dk.volumes.add(made[0]);
                showDisk();
                go(made[0].name + ":/");
                status.setText(msg);
                return null;
            }
        });
    }

    private static Volume deletedVolume(Volume v, List<Deleted.Item> found) {
        Volume w = new Volume(-1, 0, 0, new Deleted.Fs(found, v.name), found.size() + (found.size() > 1 ? Lang.t(" fichiers") : Lang.t(" fichier")), "effaces_" + v.name);
        w.label = Lang.t("Fichiers effacés de ") + v.name;
        return w;
    }

    private void removeVolume(String name) {
        for (java.util.Iterator<Volume> it = disk.volumes.iterator(); it.hasNext();) if (it.next().name.equals(name)) it.remove();
    }

    private void showDisk() {
        listings.clear();
        ((CardLayout) centerCards.getLayout()).show(centerCards, gridMode ? "grid" : "list");
        updateTitle();
        Node root = new Node(null, null, disk.displayName());
        Node first = null;
        for (Volume v : disk.volumes) {
            Node n;
            try {
                n = new Node(v, v.readable() ? v.fs.root() : null, v.label());
            } catch (IOException e) {
                n = new Node(v, null, v.label() + Lang.t(" (illisible)"));
            }
            root.add(n);
            if (n.dir != null && !Disk.locked(v) && (first == null || v == disk.rootVolume)) first = n;
        }
        treeModel.setRoot(root);
        tree.expandPath(new TreePath(root.getPath()));
        Node sel = first != null ? first : root;
        TreePath p = new TreePath(sel.getPath());
        tree.setSelectionPath(p);
        tree.expandPath(p);
    }

    // ---------------------------------------------------------------- navigation

    private List<Entry> listing(Volume v, Entry dir) throws IOException {
        String key = v.folderName() + ":" + dir.id + ":" + dir.path;
        List<Entry> l = listings.get(key);
        if (l == null) {
            l = new ArrayList<Entry>(v.list(dir));
            Collections.sort(l, BY_NAME);
            listings.put(key, l);
        }
        return l;
    }

    private void load(Node n) {
        if (n.loaded) return;
        n.loaded = true;
        n.removeAllChildren();
        try {
            for (Entry e : listing(n.vol, n.dir)) if (e.isDir()) n.add(new Node(n.vol, e, e.name));
        } catch (IOException ex) {
            n.add(new DefaultMutableTreeNode(Lang.t("erreur : ") + ex.getMessage()));
        }
        treeModel.nodeStructureChanged(n);
    }

    private void show(Node n) {
        if (current != null && current != n && current.vol != null && !moving) {
            String loc = location(current);
            if (loc != null && (backStack.isEmpty() || !backStack.get(backStack.size() - 1).equals(loc))) backStack.add(loc);
            forwardStack.clear();
        }
        current = n;
        searching = false;
        clearSelection();
        if (n.vol == null) {
            setRows(new ArrayList<Entry>());
            viewer.showInfo(diskSummary());
            setInfo(Icons.get(disk.isDevice() ? "drive" : "diskimage", 64), disk.displayName(), disk.volumes.size() + " partitions");
            status.setText(disk.volumes.size() + " partitions");
        } else if (Disk.locked(n.vol)) {
            setRows(new ArrayList<Entry>());
            viewer.showInfo(volumeSummary(n.vol));
            setInfo(Icons.forVolume(n.vol, 64), n.vol.name + (n.vol.label != null ? Lang.t(" « ") + n.vol.label + Lang.t(" »") : ""), n.vol.kind);
            status.setText(Lang.t("Volume chiffré : son mot de passe est nécessaire pour le lire (menu Fichier, Déverrouiller un volume chiffré)."));
            final Volume v = n.vol;
            if (askedUnlock.add(v)) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override public void run() { if (disk != null && disk.volumes.contains(v) && Disk.locked(v)) unlockDialog(v); }
                });
            }
        } else if (n.dir == null) {
            setRows(new ArrayList<Entry>());
            viewer.showInfo(volumeSummary(n.vol));
            setInfo(Icons.forVolume(n.vol, 64), n.vol.name, n.vol.kind);
            status.setText("Partition " + n.vol.name + Lang.t(" : pas de système de fichiers lisible"));
        } else {
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
            try {
                List<Entry> l = listing(n.vol, n.dir);
                setRows(l);
                statusFor(l);
            } catch (IOException ex) {
                setRows(new ArrayList<Entry>());
                status.setText(Lang.t("Erreur : ") + ex.getMessage());
            } finally {
                setCursor(Cursor.getDefaultCursor());
            }
            if (n.dir.path.equals("/")) {
                viewer.showInfo(volumeSummary(n.vol));
                setInfo(Icons.forVolume(n.vol, 64), n.vol.name + (n.vol.label != null ? Lang.t(" « ") + n.vol.label + Lang.t(" »") : ""), n.vol.kind);
            } else {
                viewer.showMessage("");
                setInfo(Icons.get("folder", 64), n.dir.name, Lang.t("Dossier"));
            }
        }
        updatePathBar();
        updateEditState();
        updateHistoryButtons();
    }

    private void statusFor(List<Entry> l) {
        long size = 0;
        int dirs = 0;
        for (Entry e : l) {
            if (e.isDir()) dirs++;
            else if (e.isFile()) size += e.size;
        }
        String free = "";
        if (current != null && current.vol != null && current.vol.fs != null) {
            long f = current.vol.fs.freeBytes();
            if (f >= 0 && !(current.vol.fs instanceof FatFs)) free = ", " + Bin.size(f) + Lang.t(" disponibles");
        }
        status.setText(l.size() + (l.size() > 1 ? Lang.t(" éléments") : Lang.t(" élément")) + " (" + dirs + Lang.t(" dossiers), ") + Bin.size(size) + free);
    }

    private String location(Node n) {
        if (n == null || n.vol == null) return null;
        return n.vol.name + ":" + (n.dir == null ? "/" : n.dir.path);
    }

    private boolean unixColumns = true;

    /** The Permissions, Owner and Target columns appear only if the partition has them (not on FAT, NTFS...). */
    private void showUnixColumns(boolean on) {
        if (on == unixColumns) return;
        unixColumns = on;
        int[] widths = { 85, 85, 160 }, mins = { 70, 70, 60 };
        for (int i = 4; i < 7; i++) {
            javax.swing.table.TableColumn c = table.getColumnModel().getColumn(i);
            c.setMinWidth(on ? mins[i - 4] : 0);
            c.setMaxWidth(on ? Integer.MAX_VALUE : 0);
            c.setPreferredWidth(on ? widths[i - 4] : 0);
            c.setResizable(on);
        }
    }

    private void setRows(List<Entry> l) {
        boolean unix = false;
        for (Entry e : l) if (e.mode >= 0 || e.link != null) unix = true;
        if (!l.isEmpty()) showUnixColumns(unix);
        rows.set(l);
        iconModel.clear();
        for (Entry e : l) iconModel.addElement(e);
    }

    private void clearSelection() {
        table.clearSelection();
        icons.clearSelection();
    }

    private void setInfo(javax.swing.Icon icon, String name, String details) {
        infoName.setIcon(icon);
        infoName.setText("<html><center>" + escape(name) + "</center></html>");
        infoDetails.setText("<html><center>" + escape(details) + "</center></html>");
    }

    private static String shortKind(String kind) {
        int i = kind.indexOf(" (");
        return i > 0 && kind.length() > 24 ? kind.substring(0, i) : kind;
    }

    static String escape(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Updates the path bar: image, partition, then each folder. */
    private void updatePathBar() {
        List<String> parts = new ArrayList<String>(), targets = new ArrayList<String>();
        List<javax.swing.Icon> ic = new ArrayList<javax.swing.Icon>();
        if (disk == null) {
            pathBar.set("", parts, targets, ic);
            return;
        }
        for (int i = 0; i < outer.size(); i++) {
            parts.add(outer.get(i).disk.displayName());
            targets.add("<" + i);
            ic.add(Icons.get(outer.get(i).disk.isDevice() ? "drive" : "diskimage", 16));
        }
        parts.add(disk.displayName());
        targets.add("*");
        ic.add(Icons.get(disk.isDevice() ? "drive" : "diskimage", 16));
        if (current != null && current.vol != null) {
            Volume v = current.vol;
            parts.add(v.name + (v.label != null ? Lang.t(" « ") + v.label + Lang.t(" »") : ""));
            targets.add(v.name + ":/");
            ic.add(Icons.forVolume(v, 16));
            if (current.dir != null && !current.dir.path.equals("/")) {
                StringBuilder p = new StringBuilder();
                for (String c : current.dir.path.split("/")) {
                    if (c.isEmpty()) continue;
                    p.append('/').append(c);
                    parts.add(c);
                    targets.add(v.name + ":" + p);
                    ic.add(Icons.get("folder", 16));
                }
            }
        }
        if (searching) {
            parts.add(Lang.t("Résultats de la recherche"));
            targets.add(location(current));
            ic.add(Icons.get("search", 16));
        }
        pathBar.set(current != null ? (location(current) == null ? "" : location(current)) : "", parts, targets, ic);
    }

    // ---------------------------------------------------------------- history and view

    private void history(int dir) {
        List<String> from = dir < 0 ? backStack : forwardStack, to = dir < 0 ? forwardStack : backStack;
        if (dir < 0 && from.isEmpty() && !outer.isEmpty()) {
            leaveInner(outer.size() - 1);
            return;
        }
        if (from.isEmpty() || disk == null) return;
        String target = from.remove(from.size() - 1);
        String loc = location(current);
        if (loc != null) to.add(loc);
        moving = true;
        try {
            go(target);
        } finally {
            moving = false;
        }
        updateHistoryButtons();
    }

    private void updateHistoryButtons() {
        if (backAct == null) return;
        backAct.setEnabled(!backStack.isEmpty() || !outer.isEmpty());
        forwardAct.setEnabled(!forwardStack.isEmpty());
        upAct.setEnabled(current != null && current.vol != null && (current.dir == null || !current.dir.path.equals("/")) || searching || !outer.isEmpty());
    }

    private void goUp() {
        if (current == null || current.vol == null) {
            leaveInner(outer.size() - 1);
            return;
        }
        if (searching) {
            show(current);
            return;
        }
        if (current.dir == null || current.dir.path.equals("/")) {
            Object root = treeModel.getRoot();
            if (root instanceof Node) tree.setSelectionPath(new TreePath(((Node) root).getPath()));
            return;
        }
        String name = current.dir.name;
        navigate(current.vol, current.dir.parentPath(), name);
    }

    private void setView(boolean grid) {
        List<Entry> sel = selection();
        gridMode = grid;
        ((CardLayout) centerCards.getLayout()).show(centerCards, grid ? "grid" : "list");
        gridButton.setSelected(grid);
        listButton.setSelected(!grid);
        select(sel);
        (grid ? (JComponent) icons : table).requestFocusInWindow();
    }

    private void select(List<Entry> sel) {
        clearSelection();
        for (Entry e : sel) {
            for (int i = 0; i < rows.getRowCount(); i++) {
                if (rows.get(i) != e) continue;
                if (gridMode) {
                    icons.addSelectionInterval(i, i);
                    icons.ensureIndexIsVisible(i);
                } else {
                    int r = table.convertRowIndexToView(i);
                    table.addRowSelectionInterval(r, r);
                    table.scrollRectToVisible(table.getCellRect(r, 0, true));
                }
            }
        }
    }

    private void setPreviewVisible(boolean on) {
        previewPane.setVisible(on);
        if (on) mainSplit.setDividerLocation(Math.max(200, mainSplit.getWidth() - 330));
        mainSplit.revalidate();
    }

    private void selectionChanged() {
        previewSelection();
        updateEditState();
        if (quickLook != null && quickLook.isVisible()) quickLook.follow();
    }

    // ---------------------------------------------------------------- built-in search

    private void searchInline(String q) {
        if (q.isEmpty()) {
            if (current != null) show(current);
            return;
        }
        if (disk == null || current == null || current.vol == null || !current.vol.readable()) return;
        final Volume vol = current.vol;
        final Pattern pattern = glob(q);
        final List<Entry> found = new ArrayList<Entry>();
        searching = true;
        setRows(found);
        updatePathBar();
        updateHistoryButtons();
        status.setText(Lang.t("Recherche de « ") + q + Lang.t(" » dans ") + vol.name + "...");
        new SwingWorker<Void, Entry>() {
            @Override protected Void doInBackground() throws Exception {
                ArrayDeque<Entry> stack = new ArrayDeque<Entry>();
                stack.push(vol.fs.root());
                int n = 0;
                while (!stack.isEmpty() && n < 5000 && searching) {
                    List<Entry> l;
                    try {
                        l = vol.list(stack.pop());
                    } catch (IOException e) {
                        continue;
                    }
                    for (Entry c : l) {
                        if (pattern.matcher(c.name).find()) {
                            publish(c);
                            n++;
                        }
                        if (c.isDir()) stack.push(c);
                    }
                }
                return null;
            }

            @Override protected void process(List<Entry> l) {
                if (!searching) return;
                found.addAll(l);
                setRows(new ArrayList<Entry>(found));
                status.setText(found.size() + Lang.t(" résultats..."));
            }

            @Override protected void done() {
                if (searching) status.setText(found.size() + Lang.t(" résultats") + (found.size() >= 5000 ? Lang.t(" (liste limitée)") : "")
                        + Lang.t(" pour « ") + searchField.getText().trim() + Lang.t(" »"));
            }
        }.execute();
    }

    // ---------------------------------------------------------------- drag and drop

    private static List<File> droppedFiles(TransferHandler.TransferSupport s) {
        List<File> out = new ArrayList<File>();
        try {
            for (Object o : (List<?>) s.getTransferable().getTransferData(DataFlavor.javaFileListFlavor)) out.add((File) o);
        } catch (Exception e) {
            // nothing usable
        }
        return out;
    }

    /** Computer files dropped on the list: added to the displayed folder (in edit mode). */
    private void dropIntoFolder(File[] files) {
        if (!editing()) {
            String w = editProblem();
            if (w != null && disk != null && current != null && current.dir != null && disk.editRefusal(current.vol) != null) {
                JOptionPane.showMessageDialog(this, Lang.t("Cette partition ne peut pas être modifiée : ") + w + ".", Lang.t("Ajouter"), JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            int c = JOptionPane.showConfirmDialog(this, Lang.t("Pour ajouter ces fichiers dans l'image, il faut activer la modification.\n")
                    + Lang.t("L'activer maintenant ?"), Lang.t("Ajouter des fichiers"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.QUESTION_MESSAGE);
            if (c != JOptionPane.OK_OPTION) return;
            editMode.putValue(Action.SELECTED_KEY, Boolean.TRUE);
            toggleEditMode();
            if (!editing()) return;
        }
        addFiles(files);
    }

    /** Dragging items from the list to the Finder or Explorer: they are first extracted to a temporary folder. */
    private java.awt.datatransfer.Transferable dragOut() {
        final List<Entry> sel = selection();
        if (sel.isEmpty() || current == null || current.vol == null) return null;
        try {
            final File tmp = java.nio.file.Files.createTempDirectory("diskimage-").toFile();
            tmp.deleteOnExit();
            Extractor x = new Extractor(disk, null);
            x.copyLinkTargets = optLinks.isSelected();
            long total = 0;
            for (Entry e : sel) total += e.isDir() ? 0 : e.size;
            if (total > (500L << 20)) {
                status.setText(Lang.t("Sélection trop grosse pour être glissée : utiliser « Extraire »."));
                return null;
            }
            setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
            try {
                x.extractEntries(current.vol, sel, tmp);
            } finally {
                setCursor(Cursor.getDefaultCursor());
            }
            File[] made = tmp.listFiles();
            final List<File> out = made == null ? new ArrayList<File>() : java.util.Arrays.asList(made);
            return new java.awt.datatransfer.Transferable() {
                @Override public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[] { DataFlavor.javaFileListFlavor }; }

                @Override public boolean isDataFlavorSupported(DataFlavor f) { return DataFlavor.javaFileListFlavor.equals(f); }

                @Override public Object getTransferData(DataFlavor f) { return out; }
            };
        } catch (IOException ex) {
            status.setText(Lang.t("Erreur : ") + ex.getMessage());
            return null;
        }
    }

    // ---------------------------------------------------------------- Quick Look

    private void toggleQuickLook() {
        if (quickLook != null && quickLook.isVisible()) {
            quickLook.close();
            return;
        }
        List<Entry> sel = selection();
        if (sel.size() != 1 || current == null || current.vol == null) return;
        if (quickLook == null) quickLook = new QuickLook();
        quickLook.follow();
        quickLook.setVisible(true);
    }

    /** A quick-preview window, like the Finder's Quick Look: space bar to open and close, arrows to move. */
    private final class QuickLook extends JDialog {
        private static final long serialVersionUID = 1L;
        private final Viewer big = new Viewer(false);

        QuickLook() {
            super(Gui.this, Lang.t("Coup d'œil"), false);
            getContentPane().add(big, BorderLayout.CENTER);
            JComponent root = getRootPane();
            for (int key : new int[] { KeyEvent.VK_SPACE, KeyEvent.VK_ESCAPE }) root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                    .put(KeyStroke.getKeyStroke(key, 0), "close");
            root.getActionMap().put("close", new AbstractAction() {
                private static final long serialVersionUID = 1L;

                @Override public void actionPerformed(ActionEvent e) { close(); }
            });
            int[][] moves = { { KeyEvent.VK_DOWN, 1 }, { KeyEvent.VK_UP, -1 }, { KeyEvent.VK_RIGHT, 1 }, { KeyEvent.VK_LEFT, -1 } };
            for (final int[] m : moves) {
                root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(m[0], 0), "move" + m[1]);
                root.getActionMap().put("move" + m[1], new AbstractAction() {
                    private static final long serialVersionUID = 1L;

                    @Override public void actionPerformed(ActionEvent e) { moveSelection(m[1]); }
                });
            }
            setSize(820, 640);
            setLocationRelativeTo(Gui.this);
        }

        void follow() {
            List<Entry> sel = selection();
            if (sel.size() != 1) return;
            Entry e = sel.get(0);
            setTitle(e.name);
            showEntry(big, e);
        }

        void close() {
            big.stop();
            setVisible(false);
            Gui.this.toFront();
        }
    }

    private void moveSelection(int d) {
        if (gridMode) {
            int i = icons.getSelectedIndex() + d;
            if (i >= 0 && i < iconModel.size()) {
                icons.setSelectedIndex(i);
                icons.ensureIndexIsVisible(i);
            }
        } else {
            int r = table.getSelectedRow() + d;
            if (r >= 0 && r < table.getRowCount()) {
                table.setRowSelectionInterval(r, r);
                table.scrollRectToVisible(table.getCellRect(r, 0, true));
            }
        }
    }

    /** Shows an item in a viewer (the target file for a link). */
    private void showEntry(Viewer v, Entry e) {
        try {
            Entry content = e;
            if (e.isLink()) {
                Disk.Target t = disk.resolve(current.vol, e.parentPath(), e.link, 0);
                content = t != null && t.entry.isFile() ? t.entry : null;
            }
            if (content == null || !content.isFile()) {
                v.showMessage(e.isDir() ? Lang.t("Dossier") : e.isLink() ? Lang.t("Lien vers ") + e.link : e.typeLabel());
                return;
            }
            final Entry c = content;
            final String key = disk.file.getPath() + "|" + current.vol.name + "|" + c.path + "|" + c.size + "|" + c.mtime;
            v.show(c.name, c.size, new Viewer.Source() {
                @Override public byte[] read(int max) throws IOException { return c.fs.head(c, (int) Math.min(max, Math.max(0, c.size))); }

                @Override public void copy(java.io.OutputStream out) throws IOException { c.fs.copy(c, out, Long.MAX_VALUE); }

                @Override public String key() { return disk.modified() ? null : key; }
            });
        } catch (IOException ex) {
            v.showMessage(Lang.t("Erreur : ") + ex.getMessage());
        }
    }

    private void about() {
        JOptionPane.showMessageDialog(this, Main.NAME + " " + Main.VERSION + "\ndiolum.fr\n\n"
                + Lang.t("Explore, extrait et modifie les images de disque : disques virtuels (VMDK, VDI, VHD, VHDX,\n")
                + Lang.t("QCOW2, Parallels, DMG, E01...), images brutes ou compressées, CD et DVD (ISO, NRG, BIN/CUE),\n")
                + Lang.t("avec leurs partitions (MBR, GPT, Apple, BSD, Sun, SGI, Amiga, Atari, LVM, SCO)\n")
                + Lang.t("et leurs systèmes de fichiers (SCO HTFS et EAFS, NTFS, exFAT, FAT, ext2/3/4, HFS+, APFS,\n")
                + Lang.t("XFS, Btrfs, F2FS, JFS, ReiserFS, UFS, Minix, Amiga, SquashFS, ISO 9660, UDF...),\n")
                + Lang.t("y compris chiffrés (BitLocker, LUKS, APFS).\n\n")
                + Lang.t("Logiciel libre, sous licence GNU GPL version 3 (fichier LICENSE).\n")
                + "Copyright (C) 2026 diolum.fr",
                Lang.t("À propos"), JOptionPane.INFORMATION_MESSAGE, Icons.get("diskimage", 64));
    }

    private Node volumeNode(Volume v) {
        Object root = treeModel.getRoot();
        if (!(root instanceof Node)) return null;
        for (int i = 0; i < ((Node) root).getChildCount(); i++) {
            Node n = (Node) ((Node) root).getChildAt(i);
            if (n.vol == v) return n;
        }
        return null;
    }

    /** Shows folder path of partition v and, if select is given, selects that item in it. */
    private void navigate(Volume v, String path, String select) {
        Node n = volumeNode(v);
        if (n == null || n.dir == null) return;
        for (String c : path.split("/")) {
            if (c.isEmpty()) continue;
            load(n);
            Node next = null;
            for (int i = 0; i < n.getChildCount(); i++) {
                Object k = n.getChildAt(i);
                if (k instanceof Node && ((Node) k).dir.name.equals(c)) {
                    next = (Node) k;
                    break;
                }
            }
            if (next == null) break;
            n = next;
        }
        TreePath p = new TreePath(n.getPath());
        tree.setSelectionPath(p);
        tree.scrollPathToVisible(p);
        if (current != n) show(n);
        if (select != null) {
            for (int i = 0; i < rows.getRowCount(); i++) {
                if (rows.get(i).name.equals(select)) {
                    List<Entry> one = new ArrayList<Entry>();
                    one.add(rows.get(i));
                    select(one);
                    break;
                }
            }
        }
    }

    /** Goes to the given location, written as in the Location field. */
    void go(String location) {
        if (disk == null) return;
        if (location.matches("<\\d")) {
            leaveInner(location.charAt(1) - '0');
            return;
        }
        if (location.equals("*")) {
            Object root = treeModel.getRoot();
            if (root instanceof Node) tree.setSelectionPath(new TreePath(((Node) root).getPath()));
            return;
        }
        String text = location.trim();
        Volume v = current != null ? current.vol : null;
        int colon = text.indexOf(':');
        if (colon > 0 && !text.startsWith("/")) {
            v = disk.volume(text.substring(0, colon));
            text = text.substring(colon + 1);
        }
        if (v == null || !v.readable()) {
            status.setText(Lang.t("Partition inconnue ou illisible"));
            return;
        }
        try {
            Disk.Target t = disk.locate(v, text.isEmpty() ? "/" : text, false);
            if (t != null && t.entry.isLink()) {
                // A link to a folder is followed, a link to a file is shown in its folder.
                Disk.Target r = disk.resolve(t.vol, t.entry.parentPath(), t.entry.link, 0);
                if (r != null && r.entry.isDir()) t = r;
            }
            if (t == null) status.setText(Lang.t("Chemin introuvable : ") + text);
            else if (t.entry.isDir()) navigate(t.vol, t.entry.path, null);
            else navigate(t.vol, t.entry.parentPath(), t.entry.name);
        } catch (IOException e) {
            status.setText(Lang.t("Erreur : ") + e.getMessage());
        }
    }

    private List<Entry> selection() {
        List<Entry> l = new ArrayList<Entry>();
        if (gridMode) {
            for (int i : icons.getSelectedIndices()) l.add(iconModel.get(i));
        } else {
            for (int r : table.getSelectedRows()) l.add(rows.get(table.convertRowIndexToModel(r)));
        }
        return l;
    }

    /** Double click: enter a folder or go to a link's target. */
    private void activate(boolean enterDirs) {
        List<Entry> sel = selection();
        if (sel.size() != 1 || current == null || current.dir == null) return;
        Entry e = sel.get(0);
        if (e.isDir() && enterDirs) {
            navigate(current.vol, e.path, null);
        } else if (searching && enterDirs) {
            navigate(current.vol, e.parentPath(), e.name);
        } else if (e.isFile() && enterDirs && isInnerImage(e.name) && (e.size >= 32768 || e.name.toLowerCase(java.util.Locale.ROOT).matches(".*\\.(vmdk|cue|ccd)"))) {
            openInner(e, true);
        } else if (e.isFile() && enterDirs) {
            toggleQuickLook();
        } else if (e.isLink()) {
            try {
                Disk.Target t = disk.resolve(current.vol, current.dir.path, e.link, 0);
                if (t == null) status.setText(Lang.t("La cible de ce lien est introuvable : ") + e.link);
                else if (t.entry.isDir()) navigate(t.vol, t.entry.path, null);
                else navigate(t.vol, t.entry.parentPath(), t.entry.name);
            } catch (IOException ex) {
                status.setText(Lang.t("Erreur : ") + ex.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- preview

    private String diskSummary() {
        StringBuilder s = new StringBuilder();
        if (report != null) s.append(Lang.t("DIAGNOSTIC")).append('\n').append(Diagnostic.text(report)).append('\n');
        for (String n : disk.notes) s.append(n).append('\n');
        s.append('\n').append(String.format("%-4s %-8s %-28s %10s  %s%n", Lang.t("N°"), Lang.t("Nom"), "Type", Lang.t("Taille"), Lang.t("Montage, étiquette")));
        for (Volume v : disk.volumes) {
            s.append(String.format("%-4s %-8s %-28s %10s  %s%n", v.index >= 0 ? String.valueOf(v.index) : "", v.name, v.kind,
                    Bin.size(v.sizeBytes), v.where()));
        }
        return s.toString();
    }

    private String volumeSummary(Volume v) {
        StringBuilder s = new StringBuilder("Partition " + v.name + "\n\n");
        List<String[]> info = new ArrayList<String[]>();
        if (v.index >= 0) info.add(new String[] { Lang.t("Division SCO"), String.valueOf(v.index) });
        if (v.fs == null) info.add(new String[] { "Type", v.kind });
        info.add(new String[] { Lang.t("Taille de la partition"), Bin.size(v.sizeBytes) });
        if (v.system != null) info.add(new String[] { Lang.t("Système installé"), v.system });
        if (v.mount != null) info.add(new String[] { Lang.t("Montée sous Unix en"), v.mount });
        if (v.unlocked) info.add(new String[] { Lang.t("Chiffrement"), Lang.t("déverrouillé") + (v.encryption == null ? "" : ", " + v.encryption) });
        if (v.fs != null) info.addAll(v.fs.info());
        for (String[] p : info) s.append(String.format("%-24s %s%n", p[0], p[1]));
        return s.toString();
    }

    private void previewSelection() {
        List<Entry> sel = selection();
        if (current == null || current.dir == null) return;
        if (sel.size() != 1) {
            if (sel.size() > 1) {
                long size = 0;
                for (Entry e : sel) if (e.isFile()) size += e.size;
                setInfo(Icons.get("file", 64), sel.size() + Lang.t(" éléments"), Bin.size(size));
                viewer.showMessage("");
            } else if (current.dir.path.equals("/")) {
                setInfo(Icons.forVolume(current.vol, 64), current.vol.name, current.vol.kind);
                viewer.showInfo(volumeSummary(current.vol));
            } else {
                setInfo(Icons.get("folder", 64), current.dir.name, Lang.t("Dossier"));
                viewer.showMessage("");
            }
            if (!searching) statusFor(rows.list);
            return;
        }
        Entry e = sel.get(0);
        StringBuilder d = new StringBuilder(escape(Icons.kindLabel(e)));
        if (!e.isDir()) d.append(", ").append(Bin.size(e.size));
        if (e.mtime > 0) d.append(Lang.t("<br>Modifié le ")).append(Bin.date(e.mtime));
        if (e.mode >= 0) d.append("<br>").append(e.modeString()).append(Lang.t(", propriétaire ")).append(e.uid).append(" / ").append(e.gid);
        if (e.link != null) d.append(Lang.t("<br>Lien vers ")).append(escape(e.link));
        if (e.rdev >= 0) d.append(Lang.t("<br>Périphérique ")).append(e.rdev >> 8).append(", ").append(e.rdev & 0xFF);
        if (searching) d.append("<br>").append(escape(e.path));
        infoName.setIcon(Icons.forEntry(e, 64));
        infoName.setText("<html><center>" + escape(e.name) + "</center></html>");
        infoDetails.setText("<html><center>" + d + "</center></html>");
        if (previewPane.isVisible()) showEntry(viewer, e);
        status.setText(e.path + (e.isDir() ? "" : ", " + Bin.size(e.size)));
    }

    /** Decodes as UTF-8 if the content is valid UTF-8 (recent disks), otherwise as Latin-1 (old SCO files). */
    private static String text(byte[] b) {
        // The preview may cut a multi-byte character: up to 3 incomplete bytes at the end are tolerated.
        for (int cut = 0; cut <= 3 && cut < b.length; cut++) {
            try {
                return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(b, 0, b.length - cut)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                // try again with one more byte removed
            }
        }
        return Bin.latin1(b, 0, b.length);
    }

    /** Text if the content looks like text, otherwise a hexadecimal view of the start. */
    private static String render(byte[] b) {
        int n = Math.min(b.length, 4096), odd = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0 || (c < 0x20 && c != '\n' && c != '\r' && c != '\t' && c != 0x0C && c != 0x1B)) odd++;
        }
        if (odd * 50 <= n) return text(b);
        StringBuilder s = new StringBuilder();
        for (int o = 0; o < n; o += 16) {
            s.append(String.format("%08X  ", o));
            StringBuilder t = new StringBuilder();
            for (int i = 0; i < 16; i++) {
                if (o + i < n) {
                    int c = b[o + i] & 0xFF;
                    s.append(String.format("%02X ", c));
                    t.append(c >= 0x20 && c < 0x7F ? (char) c : '.');
                } else {
                    s.append("   ");
                }
                if (i == 7) s.append(' ');
            }
            s.append(' ').append(t).append('\n');
        }
        return s.toString();
    }

    // ---------------------------------------------------------------- extraction

    interface Job {
        void run(Extractor x) throws IOException;
    }

    private File chooseFolder(String title) {
        JFileChooser fc = new JFileChooser(lastDir);
        fc.setDialogTitle(title);
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setApproveButtonText(Lang.t("Extraire ici"));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return null;
        lastDir = fc.getSelectedFile();
        return fc.getSelectedFile();
    }

    private void extractAll() {
        if (disk == null) return;
        final File out = chooseFolder(Lang.t("Dossier où extraire toutes les partitions"));
        if (out == null) return;
        long total = 0;
        for (Volume v : disk.volumes) if (v.readable()) total += v.fs.usedBytes();
        runExtraction(Lang.t("Extraction de toutes les partitions"), total, out, new Job() {
            @Override public void run(Extractor x) throws IOException { x.extractAll(out); }
        });
    }

    private void extractSelection() {
        if (disk == null || current == null || current.vol == null || !current.vol.readable()) return;
        final Volume v = current.vol;
        final List<Entry> sel = selection();
        final boolean whole = sel.isEmpty() && current.dir != null && current.dir.path.equals("/");
        if (sel.isEmpty() && !whole) sel.add(current.dir);
        final File out = chooseFolder(whole ? Lang.t("Dossier où extraire la partition ") + v.name
                : sel.size() == 1 ? Lang.t("Dossier où extraire « ") + sel.get(0).name + Lang.t(" »") : Lang.t("Dossier où extraire les ") + sel.size() + Lang.t(" éléments"));
        if (out == null) return;
        runExtraction(whole ? Lang.t("Extraction de la partition ") + v.name : "Extraction", whole ? v.fs.usedBytes() : 0, out, new Job() {
            @Override public void run(Extractor x) throws IOException {
                if (whole) x.extractVolume(v, out);
                else x.extractEntries(v, sel, out);
            }
        });
    }

    void runExtraction(String title, final long totalBytes, final File out, final Job job) {
        final JDialog dlg = new JDialog(this, title, true);
        final JProgressBar bar = new JProgressBar(0, 1000);
        bar.setIndeterminate(totalBytes <= 0);
        final JLabel counts = new JLabel(Lang.t("Préparation...")), currentFile = new JLabel(" ");
        final AtomicBoolean cancel = new AtomicBoolean();
        final JButton stop = new JButton(Lang.t("Arrêter"));
        stop.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                cancel.set(true);
                stop.setEnabled(false);
            }
        });
        final Extractor x = new Extractor(disk, new Extractor.Monitor() {
            @Override public void progress(final long files, final long bytes, final String cur) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override public void run() {
                        counts.setText(files + Lang.t(" fichiers, ") + Bin.size(bytes));
                        currentFile.setText(cur.length() > 70 ? "..." + cur.substring(cur.length() - 67) : cur);
                        if (totalBytes > 0) bar.setValue((int) Math.min(1000, bytes * 1000 / totalBytes));
                    }
                });
            }

            @Override public boolean cancelled() { return cancel.get(); }

            @Override public void message(String text) { }
        });
        x.copyLinkTargets = optLinks.isSelected();
        final SwingWorker<String, Void> worker = new SwingWorker<String, Void>() {
            @Override protected String doInBackground() {
                try {
                    job.run(x);
                    return Lang.t("Extraction terminée.");
                } catch (Extractor.Cancelled c) {
                    return Lang.t("Extraction interrompue.");
                } catch (IOException e) {
                    return Lang.t("Extraction arrêtée sur une erreur : ") + e.getMessage();
                }
            }

            @Override protected void done() {
                dlg.dispose();
                String result;
                try {
                    result = get();
                } catch (Exception e) {
                    result = Lang.t("Erreur : ") + e;
                }
                showResult(result, x, out);
            }
        };
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
        for (Component c : new Component[] { counts, Box.createVerticalStrut(6), currentFile, Box.createVerticalStrut(10), bar,
                Box.createVerticalStrut(12), stop }) {
            if (c instanceof javax.swing.JComponent) ((javax.swing.JComponent) c).setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(c);
        }
        dlg.setContentPane(p);
        dlg.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        dlg.setMinimumSize(new Dimension(560, 170));
        dlg.pack();
        dlg.setLocationRelativeTo(this);
        worker.execute();
        dlg.setVisible(true);
    }

    private void showResult(String result, Extractor x, File out) {
        StringBuilder s = new StringBuilder(result).append(Lang.t("\n\nDossier : ")).append(out.getAbsolutePath()).append("\n\n");
        s.append(x.dirs).append(Lang.t(" dossiers, ")).append(x.files).append(Lang.t(" fichiers, ")).append(x.links).append(Lang.t(" liens symboliques, "))
                .append(x.specials).append(Lang.t(" fichiers spéciaux\n"));
        s.append(Bin.size(x.bytes)).append(Lang.t(" copiés, ")).append(x.renamed).append(Lang.t(" noms adaptés, ")).append(x.errors.size())
                .append(Lang.t(" erreurs\n"));
        if (!x.errors.isEmpty()) {
            s.append(Lang.t("\nErreurs :\n"));
            for (int i = 0; i < x.errors.size() && i < 300; i++) s.append(x.errors.get(i)).append('\n');
        }
        JTextArea a = new JTextArea(s.toString(), Math.min(22, 9 + x.errors.size()), 70);
        a.setEditable(false);
        JOptionPane.showMessageDialog(this, new JScrollPane(a), "Extraction",
                x.errors.isEmpty() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
        status.setText(result);
    }

    // ---------------------------------------------------------------- search

    void search() {
        if (disk == null || current == null || current.vol == null || !current.vol.readable()) return;
        final Volume vol = current.vol;
        final JDialog dlg = new JDialog(this, Lang.t("Rechercher dans la partition ") + vol.name, false);
        final JTextField field = new JTextField(28);
        final JButton go = new JButton(Lang.t("Chercher"));
        final DefaultListModel<Entry> model = new DefaultListModel<Entry>();
        final JList<Entry> list = new JList<Entry>(model);
        final JLabel info = new JLabel(Lang.t("Nom ou partie du nom. Les caractères * et ? sont acceptés."));
        final SwingWorker<?, ?>[] running = new SwingWorker<?, ?>[1];
        list.setCellRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean focus) {
                super.getListCellRendererComponent(l, v, i, sel, focus);
                if (v instanceof Entry) setText(((Entry) v).path + (((Entry) v).isDir() ? "/" : ""));
                return this;
            }
        });
        ActionListener start = new ActionListener() {
            @Override public void actionPerformed(ActionEvent ev) {
                if (running[0] != null) running[0].cancel(true);
                model.clear();
                String q = field.getText().trim();
                if (q.isEmpty()) return;
                final Pattern pattern = glob(q);
                info.setText(Lang.t("Recherche en cours..."));
                SwingWorker<Integer, Entry> w = new SwingWorker<Integer, Entry>() {
                    @Override protected Integer doInBackground() throws Exception {
                        int n = 0;
                        ArrayDeque<Entry> stack = new ArrayDeque<Entry>();
                        stack.push(vol.fs.root());
                        while (!stack.isEmpty() && !isCancelled() && n < 5000) {
                            List<Entry> l;
                            try {
                                l = vol.list(stack.pop());
                            } catch (IOException e) {
                                continue;
                            }
                            for (Entry c : l) {
                                if (pattern.matcher(c.name).find()) {
                                    publish(c);
                                    n++;
                                }
                                if (c.isDir()) stack.push(c);
                            }
                        }
                        return n;
                    }

                    @Override protected void process(List<Entry> found) {
                        if (isCancelled()) return;
                        for (Entry c : found) model.addElement(c);
                        info.setText(model.size() + Lang.t(" résultats, recherche en cours..."));
                    }

                    @Override protected void done() {
                        if (!isCancelled()) info.setText(model.size() + Lang.t(" résultats") + (model.size() >= 5000 ? Lang.t(" (liste limitée)") : ""));
                    }
                };
                running[0] = w;
                w.execute();
            }
        };
        field.addActionListener(start);
        go.addActionListener(start);
        list.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) {
                Entry sel = list.getSelectedValue();
                if (e.getClickCount() != 2 || sel == null) return;
                if (sel.isDir()) navigate(vol, sel.path, null);
                else navigate(vol, sel.parentPath(), sel.name);
            }
        });
        dlg.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (running[0] != null) running[0].cancel(true);
            }
        });
        JPanel north = new JPanel(new BorderLayout(6, 0));
        north.setBorder(BorderFactory.createEmptyBorder(8, 8, 6, 8));
        north.add(field, BorderLayout.CENTER);
        north.add(go, BorderLayout.EAST);
        info.setBorder(BorderFactory.createEmptyBorder(4, 8, 6, 8));
        dlg.getContentPane().add(north, BorderLayout.NORTH);
        dlg.getContentPane().add(new JScrollPane(list), BorderLayout.CENTER);
        dlg.getContentPane().add(info, BorderLayout.SOUTH);
        dlg.setSize(640, 460);
        dlg.setLocationRelativeTo(this);
        dlg.setVisible(true);
        field.requestFocusInWindow();
    }

    static Pattern glob(String q) {
        if (q.indexOf('*') < 0 && q.indexOf('?') < 0) return Pattern.compile(Pattern.quote(q), Pattern.CASE_INSENSITIVE);
        StringBuilder r = new StringBuilder("^");
        for (char c : q.toCharArray()) {
            if (c == '*') r.append(".*");
            else if (c == '?') r.append('.');
            else r.append(Pattern.quote(String.valueOf(c)));
        }
        return Pattern.compile(r.append('$').toString(), Pattern.CASE_INSENSITIVE);
    }


    // ---------------------------------------------------------------- editing

    private Action editAction(String name, int key, final Runnable r) {
        Action a = key == 0 ? new AbstractAction(name) {
            private static final long serialVersionUID = 1L;

            @Override public void actionPerformed(ActionEvent e) { r.run(); }
        } : action(name, key, r);
        boolean mac = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac");
        if (!mac && key == KeyEvent.VK_BACK_SPACE) a.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0));
        if (!mac && key == KeyEvent.VK_R) a.putValue(Action.ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_F2, 0));
        editActions.add(a);
        return a;
    }

    private boolean editing() { return disk != null && Boolean.TRUE.equals(editMode.getValue(Action.SELECTED_KEY)); }

    /** The reason the displayed folder cannot be modified, or null. */
    private String editProblem() {
        if (disk == null) return Lang.t("aucune image ouverte");
        if (disk.editRefusal() != null) return disk.editRefusal();
        if (current == null || current.vol == null || current.dir == null) return Lang.t("choisir d'abord un dossier d'une partition");
        return disk.editRefusal(current.vol);
    }

    private void updateTitle() {
        if (disk == null) return;
        setTitle((disk.modified() ? "* " : "") + disk.displayName() + " - " + Main.NAME + " " + Main.VERSION);
    }

    private void updateEditState() {
        boolean on = editing();
        boolean here = on && editProblem() == null;
        int count = selection().size();
        boolean sel = count > 0;
        if (addAct == null) return;
        if (innerAct != null) innerAct.setEnabled(count == 1 && current != null && current.vol != null && selection().get(0).isFile());
        addAct.setEnabled(here);
        mkdirAct.setEnabled(here);
        renameAct.setEnabled(here && count == 1);
        deleteAct.setEnabled(here && sel);
        boolean mod = disk != null && disk.modified();
        saveAct.setEnabled(mod);
        discardAct.setEnabled(mod);
        saveAsAct.setEnabled(disk != null && disk.editRefusal() == null);
        if (editTools.isVisible() != on) {
            editTools.setVisible(on);
            editTools.getParent().revalidate();
        }
        statusRight.setText(mod ? Lang.t("Modifications non enregistrées") : on ? Lang.t("Modification activée")
                : mounted != null ? Lang.t("Monté : ") + mounted.place() : "");
        statusRight.setForeground(mod ? new Color(215, 120, 0) : Widgets.accent());
        updateTitle();
    }

    private void toggleEditMode() {
        boolean on = Boolean.TRUE.equals(editMode.getValue(Action.SELECTED_KEY));
        if (on && mounted != null) {
            editMode.putValue(Action.SELECTED_KEY, Boolean.FALSE);
            JOptionPane.showMessageDialog(this, Lang.t("Le disque est monté en lecture seule : le démonter avant de le modifier."), Lang.t("Mode édition"),
                    JOptionPane.INFORMATION_MESSAGE);
        } else if (on && disk != null && disk.editRefusal() != null) {
            editMode.putValue(Action.SELECTED_KEY, Boolean.FALSE);
            JOptionPane.showMessageDialog(this, Lang.t("Modification impossible : ") + disk.editRefusal() + ".", Lang.t("Mode édition"),
                    JOptionPane.INFORMATION_MESSAGE);
        } else if (on && disk != null) {
            StringBuilder s = new StringBuilder();
            for (Volume v : disk.volumes) {
                if (v.fs == null) continue;
                String w = disk.editRefusal(v);
                s.append(w == null ? Lang.t("  modifiable : ") : Lang.t("  lecture seule : ")).append(v.name).append(" (").append(v.kind).append(')');
                if (w != null && !w.startsWith(Lang.t("les partitions"))) s.append(", ").append(w);
                s.append('\n');
            }
            String save = disk.saveRefusal() == null ? Lang.t("« Enregistrer les modifications » les écrira dans ") + disk.file.getName() + "."
                    : Lang.t("Ce format ne peut pas être modifié sur place : utiliser « Enregistrer sous une nouvelle image ».");
            status.setText(Lang.t("Mode édition : les modifications restent à part jusqu'à l'enregistrement."));
            if (!editNoticeShown) JOptionPane.showMessageDialog(this, Lang.t("Les modifications sont gardées à part, l'image n'est pas touchée tant que\n")
                    + Lang.t("vous n'enregistrez pas. ") + save + Lang.t("\nPensez à garder une copie de l'image d'origine.\n\n") + s,
                    Lang.t("Mode édition"), JOptionPane.INFORMATION_MESSAGE);
            editNoticeShown = true;
        }
        updateEditState();
    }

    /** After a change: re-reads the displayed folder and the partition's tree. */
    private void refreshAfterEdit(String select) {
        listings.clear();
        Node n = current;
        if (n == null) return;
        Volume v = n.vol;
        String path = n.dir.path;
        Node vn = volumeNode(v);
        if (vn != null) {
            try {
                vn.dir = v.fs.root();
            } catch (IOException e) {
                // the root stays the one from before
            }
            vn.loaded = false;
            load(vn);
            tree.expandPath(new TreePath(vn.getPath()));
        }
        current = null;
        navigate(v, path, select);
        if (current == null && vn != null) show(vn);
        updateEditState();
    }

    interface Task {
        String run(Extractor.Monitor m) throws IOException;
    }

    /** Runs a long task with a progress window, then calls after with the final message (or null on error). */
    private void runTask(String title, final long totalBytes, final Task task, final java.util.concurrent.Callable<Void> after) {
        final JDialog dlg = new JDialog(this, title, true);
        final JProgressBar bar = new JProgressBar(0, 1000);
        bar.setIndeterminate(totalBytes <= 0);
        final JLabel counts = new JLabel(Lang.t("Préparation...")), currentFile = new JLabel(" ");
        final AtomicBoolean cancel = new AtomicBoolean();
        final JButton stop = new JButton(Lang.t("Arrêter"));
        stop.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                cancel.set(true);
                stop.setEnabled(false);
            }
        });
        final Extractor.Monitor m = new Extractor.Monitor() {
            private long last;

            @Override public void progress(final long files, final long bytes, final String cur) {
                long now = System.currentTimeMillis();
                if (now - last < 100) return;
                last = now;
                SwingUtilities.invokeLater(new Runnable() {
                    @Override public void run() {
                        counts.setText((files > 0 ? files + Lang.t(" fichiers, ") : "") + Bin.size(bytes));
                        currentFile.setText(cur.length() > 70 ? "..." + cur.substring(cur.length() - 67) : cur);
                        if (totalBytes > 0) bar.setValue((int) Math.min(1000, bytes * 1000 / totalBytes));
                    }
                });
            }

            @Override public boolean cancelled() { return cancel.get(); }

            @Override public void message(String text) { }
        };
        final SwingWorker<String, Void> worker = new SwingWorker<String, Void>() {
            private boolean failed;

            @Override protected String doInBackground() {
                try {
                    return task.run(m);
                } catch (Extractor.Cancelled c) {
                    return Lang.t("Opération interrompue.");
                } catch (IOException e) {
                    failed = true;
                    return e.getMessage();
                } catch (RuntimeException e) {
                    failed = true;
                    return e.toString();
                }
            }

            @Override protected void done() {
                dlg.dispose();
                String result;
                try {
                    result = get();
                } catch (Exception e) {
                    result = e.toString();
                    failed = true;
                }
                if (failed) JOptionPane.showMessageDialog(Gui.this, result, title(), JOptionPane.ERROR_MESSAGE);
                status.setText(failed ? Lang.t("Erreur : ") + result : result);
                try {
                    if (after != null) after.call();
                } catch (Exception e) {
                    status.setText(Lang.t("Erreur : ") + e.getMessage());
                }
            }

            private String title() { return dlg.getTitle(); }
        };
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
        for (Component c : new Component[] { counts, Box.createVerticalStrut(6), currentFile, Box.createVerticalStrut(10), bar,
                Box.createVerticalStrut(12), stop }) {
            if (c instanceof javax.swing.JComponent) ((javax.swing.JComponent) c).setAlignmentX(Component.LEFT_ALIGNMENT);
            p.add(c);
        }
        dlg.setContentPane(p);
        dlg.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        dlg.setMinimumSize(new Dimension(560, 170));
        dlg.pack();
        dlg.setLocationRelativeTo(this);
        worker.execute();
        dlg.setVisible(true);
    }

    private boolean checkHere() {
        String w = editProblem();
        if (!editing()) w = Lang.t("activer d'abord le mode édition");
        if (w == null) return true;
        JOptionPane.showMessageDialog(this, Lang.t("Modification impossible : ") + w + ".", Lang.t("Mode édition"), JOptionPane.INFORMATION_MESSAGE);
        return false;
    }

    /** Answer remembered for "Replace all" or "Skip all". */
    private Editor.Choice always;

    private Editor.Choice askReplace(final String path, final boolean dir) {
        if (always != null) return always;
        final Editor.Choice[] r = new Editor.Choice[1];
        try {
            SwingUtilities.invokeAndWait(new Runnable() {
                @Override public void run() {
                    String[] opts = { Lang.t("Remplacer"), Lang.t("Ignorer"), Lang.t("Remplacer tout"), Lang.t("Ignorer tout"), Lang.t("Annuler") };
                    int c = JOptionPane.showOptionDialog(Gui.this, Lang.t("« ") + path + Lang.t(" » existe déjà dans la partition.\n")
                            + (dir ? Lang.t("C'est un dossier : le remplacer supprime tout son contenu.") : Lang.t("Le remplacer par le fichier ajouté ?")),
                            Lang.t("Élément existant"), JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, opts, opts[1]);
                    r[0] = c == 0 || c == 2 ? Editor.Choice.REPLACE : c == 1 || c == 3 ? Editor.Choice.SKIP : Editor.Choice.CANCEL;
                    if (c == 2 || c == 3) always = r[0];
                }
            });
        } catch (Exception e) {
            return Editor.Choice.CANCEL;
        }
        return r[0];
    }

    void addFiles(File[] files) {
        if (!checkHere()) return;
        if (files == null) {
            JFileChooser fc = new JFileChooser(lastDir);
            fc.setDialogTitle(Lang.t("Fichiers et dossiers à ajouter dans ") + current.vol.name + ":" + current.dir.path);
            fc.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
            fc.setMultiSelectionEnabled(true);
            fc.setApproveButtonText(Lang.t("Ajouter"));
            if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
            files = fc.getSelectedFiles();
            if (files.length > 0) lastDir = files[0].getParentFile();
        }
        if (files.length == 0) return;
        final File[] list = files;
        final FileSystem fs = current.vol.fs;
        final Entry dir = current.dir;
        final long total = Editor.totalSize(list);
        long free = fs.freeBytes();
        if (free >= 0 && total > free) {
            JOptionPane.showMessageDialog(this, Lang.t("Pas assez de place : ") + Bin.size(total) + Lang.t(" à ajouter, ") + Bin.size(free)
                    + Lang.t(" libres dans la partition."), Lang.t("Ajouter"), JOptionPane.WARNING_MESSAGE);
            return;
        }
        always = null;
        final String first = list[0].getName();
        runTask(Lang.t("Ajout dans ") + current.vol.name + ":" + dir.path, total, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                Editor ed = new Editor(fs, new Editor.Ask() {
                    @Override public Editor.Choice exists(String path, boolean d) { return askReplace(path, d); }
                }, m);
                try {
                    for (File f : list) ed.add(dir, f);
                } finally {
                    if (ed.files + ed.dirs > 0) SwingUtilities.invokeLater(new Runnable() {
                        @Override public void run() { updateEditState(); }
                    });
                }
                return ed.files + Lang.t(" fichiers et ") + ed.dirs + Lang.t(" dossiers ajoutés (") + Bin.size(ed.bytes) + ")"
                        + (ed.skipped > 0 ? ", " + ed.skipped + Lang.t(" ignorés") : "") + Lang.t(". Modifications non enregistrées.");
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                refreshAfterEdit(first);
                return null;
            }
        });
    }

    private void newFolder() {
        if (!checkHere()) return;
        String name = JOptionPane.showInputDialog(this, Lang.t("Nom du nouveau dossier :"), Lang.t("Nouveau dossier"), JOptionPane.PLAIN_MESSAGE);
        if (name == null || name.trim().isEmpty()) return;
        name = name.trim();
        try {
            current.vol.fs.mkdir(current.dir, name, System.currentTimeMillis() / 1000);
            status.setText(Lang.t("Dossier « ") + name + Lang.t(" » créé. Modifications non enregistrées."));
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), Lang.t("Nouveau dossier"), JOptionPane.ERROR_MESSAGE);
        }
        refreshAfterEdit(name);
    }

    private void renameSelection() {
        if (!checkHere()) return;
        List<Entry> sel = selection();
        if (sel.size() != 1) return;
        Entry e = sel.get(0);
        Object v = JOptionPane.showInputDialog(this, Lang.t("Nouveau nom de « ") + e.name + Lang.t(" » :"), Lang.t("Renommer"), JOptionPane.PLAIN_MESSAGE, null,
                null, e.name);
        if (v == null || v.toString().trim().isEmpty() || v.toString().trim().equals(e.name)) return;
        String name = v.toString().trim();
        try {
            current.vol.fs.rename(current.dir, e, name);
            status.setText(Lang.t("« ") + e.name + Lang.t(" » renommé en « ") + name + Lang.t(" ». Modifications non enregistrées."));
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, ex.getMessage(), Lang.t("Renommer"), JOptionPane.ERROR_MESSAGE);
            name = e.name;
        }
        refreshAfterEdit(name);
    }

    private void deleteSelection() {
        if (!checkHere()) return;
        final List<Entry> sel = selection();
        if (sel.isEmpty()) return;
        int dirs = 0;
        for (Entry e : sel) if (e.isDir()) dirs++;
        String what = sel.size() == 1 ? Lang.t("« ") + sel.get(0).name + Lang.t(" »") : sel.size() + Lang.t(" éléments");
        if (JOptionPane.showConfirmDialog(this, Lang.t("Supprimer ") + what + (dirs > 0 ? Lang.t(" avec tout le contenu des dossiers") : "") + Lang.t(" ?"),
                Lang.t("Supprimer"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        final FileSystem fs = current.vol.fs;
        final Entry dir = current.dir;
        runTask(Lang.t("Suppression"), 0, new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                int n = 0;
                for (Entry e : sel) {
                    m.progress(n, 0, e.path);
                    fs.delete(dir, e);
                    n++;
                }
                return n + Lang.t(" éléments supprimés. Modifications non enregistrées.");
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                refreshAfterEdit(null);
                return null;
            }
        });
    }

    private String currentLocation() {
        return current != null && current.vol != null && current.dir != null ? current.vol.name + ":" + current.dir.path : null;
    }

    void saveChanges() {
        if (disk == null || !disk.modified()) return;
        if (disk.saveRefusal() != null) {
            int c = JOptionPane.showConfirmDialog(this, Lang.t("Ce fichier ne peut pas être modifié sur place :\n") + disk.saveRefusal()
                    + Lang.t(".\n\nEnregistrer le disque modifié dans une nouvelle image ?"), Lang.t("Enregistrer"), JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.INFORMATION_MESSAGE);
            if (c == JOptionPane.OK_OPTION) saveAs();
            return;
        }
        if (JOptionPane.showConfirmDialog(this, Lang.t("Écrire les modifications dans ") + disk.file.getName() + Lang.t(" ?\n\n")
                + Lang.t("Le fichier image sera modifié. Si ce n'est pas déjà fait, gardez une copie\nde l'image d'origine avant de continuer."),
                Lang.t("Enregistrer les modifications"), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        final Disk d = disk;
        final String where = currentLocation();
        runTask(Lang.t("Enregistrement dans ") + d.file.getName(), d.pendingBytes(), new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                d.save(m);
                return Lang.t("Modifications enregistrées dans ") + d.file.getName() + ".";
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (!d.modified()) {
                    pendingLocation = where;
                    open(d.file);
                }
                return null;
            }
        });
    }

    private void saveAs() {
        if (disk == null) return;
        String base = disk.displayName().replaceFirst("\\.[^.]*$", "").replaceAll("[\\\\/:*?\"<>| ()]+", "_");
        JFileChooser fc = new JFileChooser(lastDir);
        fc.setDialogTitle(Lang.t("Nouvelle image (.vmdk pour VMware, VirtualBox et QEMU, .img pour une image brute)"));
        fc.setSelectedFile(new File(disk.home(),
                base + (disk.isDevice() ? ".img" : "_modifie.vmdk")));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        String n = f.getName().toLowerCase(java.util.Locale.ROOT);
        if (!n.endsWith(".vmdk") && !n.endsWith(".img") && !n.endsWith(".raw") && !n.endsWith(".bin")) f = new File(f.getPath() + ".img");
        if (f.exists() && JOptionPane.showConfirmDialog(this, f.getName() + Lang.t(" existe déjà. Le remplacer ?"), Lang.t("Enregistrer sous"),
                JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        final File out = f;
        final Disk d = disk;
        final String where = currentLocation();
        final boolean[] ok = new boolean[1];
        runTask(Lang.t("Enregistrement de ") + out.getName(), d.image.size(), new Task() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                d.saveAs(out, m);
                ok[0] = true;
                return Lang.t("Nouvelle image enregistrée : ") + out.getName() + ".";
            }
        }, new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                if (ok[0]) {
                    try {
                        d.discard();
                    } catch (IOException e) {
                        // the original image is closed right after anyway
                    }
                    pendingLocation = where;
                    open(out);
                }
                return null;
            }
        });
    }

    private void discardChanges() {
        if (disk == null || !disk.modified()) return;
        if (JOptionPane.showConfirmDialog(this, Lang.t("Oublier toutes les modifications non enregistrées ?"), Lang.t("Annuler les modifications"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        try {
            disk.discard();
        } catch (IOException e) {
            status.setText(Lang.t("Erreur : ") + e.getMessage());
        }
        pendingLocation = currentLocation();
        open(disk.file);
    }

    private boolean confirmLeaving() {
        if (ToolWindow.working() == null) return true;
        String[] choices = { Lang.t("Arrêter et quitter"), Lang.t("Annuler") };
        return JOptionPane.showOptionDialog(this, Lang.t("Un disque est en cours de copie ou d'écriture. Quitter l'arrête : une copie de disque en mauvais état pourra être reprise, une écriture devra être recommencée."), Lang.t("Copie en cours"),
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, choices, choices[1]) == 0;
    }

    /** Before closing the image: offers to save the changes. Returns false to keep it open. */
    private boolean confirmUnsaved() {
        if (mounted != null) {
            String[] choices = { Lang.t("Démonter"), Lang.t("Annuler") };
            int c = JOptionPane.showOptionDialog(this, Lang.t("Le disque « ") + mounted.name + Lang.t(" » est monté. Pour continuer, il faut le démonter ;\n")
                    + Lang.t("une copie de fichiers en cours serait interrompue."), Lang.t("Disque monté"),
                    JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, choices, choices[0]);
            if (c != 0) return false;
            unmount();
        }
        if (disk == null || !disk.modified()) return true;
        String[] opts = { Lang.t("Ne pas enregistrer"), Lang.t("Annuler") };
        int c = JOptionPane.showOptionDialog(this, Lang.t("Les modifications de ") + disk.displayName() + Lang.t(" n'ont pas été enregistrées.\n")
                + Lang.t("Les abandonner ? (Annuler, puis « Enregistrer les modifications » pour les garder.)"), Lang.t("Modifications non enregistrées"),
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, opts, opts[1]);
        return c == 0;
    }

    private void showHelp() {
        JTextArea a = new JTextArea(
                Lang.t("Ouvrir une image\n")
                + Lang.t("  Menu Fichier, Ouvrir une image, ou déposer le fichier dans la fenêtre.\n")
                + Lang.t("  Disques virtuels : VMDK et OVA (VMware), VDI (VirtualBox), VHD et VHDX (Hyper-V),\n")
                + Lang.t("  QCOW2 (QEMU), HDS (Parallels), instantanés compris, et image brute d'un disque,\n")
                + Lang.t("  d'une partition ou d'un système de fichiers. Le mot de passe d'une image chiffrée est\n")
                + Lang.t("  demandé à l'ouverture.\n")
                + Lang.t("  Un double clic sur une image de disque rangée dans le disque ouvert l'ouvre à son tour.\n")
                + Lang.t("  Images de CD et DVD : ISO, Nero (.nrg), BIN/CUE, image brute de CD.\n")
                + Lang.t("  Tables de partitions MBR et GPT. Systèmes de fichiers : HTFS et EAFS (SCO),\n")
                + "  NTFS, exFAT, FAT12, FAT16, FAT32, ext2, ext3, ext4, ISO 9660 (Joliet,\n"
                + Lang.t("  Rock Ridge) et UDF. Une piste audio de CD apparaît comme un fichier WAV.\n\n")
                + "Explorer\n"
                + Lang.t("  À gauche, les partitions du disque puis leurs dossiers. À droite, le contenu du dossier.\n")
                + Lang.t("  Un double clic entre dans un dossier ou va à la cible d'un lien symbolique.\n")
                + Lang.t("  Un clic sur un fichier en affiche le début, en texte ou en hexadécimal.\n")
                + Lang.t("  Le champ Emplacement accepte un chemin, par exemple root:/etc/default.\n\n")
                + "Extraire\n"
                + Lang.t("  Extraire la sélection copie les éléments choisis dans la liste. Sans sélection,\n")
                + Lang.t("  c'est le dossier affiché qui est copié, ou la partition entière si l'on est à sa racine.\n")
                + Lang.t("  Tout extraire crée un dossier par partition (0_boot, 2_root, p1_NTFS...) et y recopie\n")
                + Lang.t("  toute l'arborescence. Une liste CSV du contenu est écrite à côté de chaque dossier.\n\n")
                + Lang.t("Ce qui est adapté pendant l'extraction\n")
                + Lang.t("  Les caractères interdits sous Windows sont remplacés par un tiret bas.\n")
                + Lang.t("  Deux noms qui ne diffèrent que par les majuscules : le second reçoit un suffixe ~2.\n")
                + Lang.t("  Les liens symboliques vers un fichier sont remplacés par une copie de ce fichier\n")
                + Lang.t("  (réglable dans le menu Options). Les liens vers un dossier et les fichiers spéciaux\n")
                + Lang.t("  (périphériques, tubes) ne sont pas copiés. Tout cela est noté dans la liste CSV.\n\n")
                + Lang.t("Modifier (mode édition)\n")
                + Lang.t("  Activer « Mode édition » dans la barre d'outils ou le menu Édition. On peut alors, dans\n")
                + Lang.t("  les partitions FAT12, FAT16, FAT32, ext2, ext3 et ext4 : ajouter des fichiers et des\n")
                + Lang.t("  dossiers de l'ordinateur (bouton Ajouter, ou glisser-déposer dans la liste), créer un\n")
                + Lang.t("  dossier, renommer et supprimer. Les autres partitions (SCO, NTFS, exFAT) et les CD/DVD\n")
                + Lang.t("  restent en lecture seule.\n")
                + Lang.t("  Les modifications sont gardées à part : l'image n'est pas touchée tant qu'on ne choisit\n")
                + Lang.t("  pas « Enregistrer les modifications ». « Annuler les modifications » revient à l'image\n")
                + Lang.t("  d'origine. Gardez une copie de l'image avant d'enregistrer.\n")
                + Lang.t("  Images brutes, VMDK (simple, découpé ou plat), VDI et VHD : enregistrement dans le\n")
                + Lang.t("  fichier lui-même. Autres formats (QCOW2, VHDX, VMDK compressé, OVA, Parallels) :\n")
                + Lang.t("  « Enregistrer sous une nouvelle image » crée un nouveau fichier .vmdk ou .img.\n\n")
                + Lang.t("Monter en lecture seule (bouton Monter)\n")
                + Lang.t("  Fait apparaître le disque dans le Finder ou l'Explorateur, quel que soit son système\n")
                + Lang.t("  de fichiers : les autres programmes ouvrent ses fichiers directement. Il reste monté\n")
                + Lang.t("  tant que DiskImage Explorer est ouvert. Rien ne peut y être écrit.\n\n")
                + Lang.t("Menu Outils\n")
                + Lang.t("  Comparer avec une autre image : fichiers ajoutés, supprimés, modifiés ou déplacés.\n")
                + Lang.t("  Chercher dans le contenu : un texte ou des octets, dans les fichiers ou tout le disque.\n")
                + Lang.t("  Place occupée : les plus gros dossiers et fichiers, et les fichiers en double.\n")
                + Lang.t("  Contrôler les fichiers : sépare les fichiers intacts des fichiers abîmés.\n")
                + Lang.t("  Versions précédentes de Windows : le disque tel qu'il était à ses points de restauration.\n")
                + Lang.t("  Assembler plusieurs disques : RAID, LVM, Btrfs, ZFS, disques dynamiques. Les images des\n")
                + Lang.t("  autres disques sont ajoutées d'office quand elles sont dans le même dossier.\n")
                + Lang.t("  Copier un disque en mauvais état : les parties saines d'abord, avec reprise.\n")
                + Lang.t("  Écrire cette image sur un disque : EFFACE le disque choisi, après confirmation.\n\n")
                + Lang.t("Diagnostic du disque (menu Fichier, ou bouton Récupérer)\n")
                + Lang.t("  Donne le système installé, les partitions chiffrées, abîmées ou perdues, une image\n")
                + Lang.t("  incomplète et les fichiers effacés récupérables, avec un bouton pour chaque cas.\n\n")
                + Lang.t("Volumes chiffrés (BitLocker, LUKS, APFS)\n")
                + Lang.t("  Un volume chiffré porte un cadenas. Un clic dessus, ou Fichier, Déverrouiller un volume\n")
                + Lang.t("  chiffré, ouvre la demande. BitLocker : mot de passe du volume, clé de récupération de\n")
                + Lang.t("  48 chiffres ou fichier de clé .BEK ; le mot de passe de la session Windows ne convient\n")
                + Lang.t("  pas. LUKS : mot de passe ou fichier de clé. APFS : mot de passe d'un utilisateur ou\n")
                + Lang.t("  clé de secours. Rien n'est gardé et le disque reste chiffré. Le disque interne d'un\n")
                + Lang.t("  Mac à puce T2 ou Apple Silicon ne se déverrouille que sur ce Mac.\n")
                + Lang.t("  Créer image : une partition BitLocker ou LUKS déverrouillée est copiée déchiffrée ; une\n")
                + Lang.t("  partition verrouillée et le disque entier restent chiffrés dans l'image.\n\n")
                + Lang.t("Récupérer des fichiers effacés (bouton Récupérer)\n")
                + Lang.t("  Sur NTFS, FAT, exFAT, ext3 et ext4, les fichiers encore décrits par le disque\n")
                + Lang.t("  reviennent avec leur nom, leur dossier et leur date. La recherche parcourt ensuite\n")
                + Lang.t("  les zones libres du disque et reconnaît les autres fichiers à leur\n")
                + Lang.t("  contenu : images, documents, archives, programmes, images de disque, audio, vidéo.\n")
                + Lang.t("  Les fichiers retrouvés sont rangés par type dans « Fichiers retrouvés ».\n\n")
                + Lang.t("Partitions perdues (bouton Récupérer)\n")
                + Lang.t("  Pour une partition supprimée ou une table de partitions effacée ou endommagée.\n")
                + Lang.t("  La recherche rapide examine les endroits où une partition commence d'ordinaire, la\n")
                + Lang.t("  recherche approfondie tous les secteurs. Les copies de secours servent quand le début\n")
                + Lang.t("  d'une partition est détruit. Les partitions retrouvées s'ajoutent à la liste de gauche.\n")
                + Lang.t("  Une table GPT abîmée est remplacée d'office par sa copie de la fin du disque.\n\n")
                + Lang.t("Créer une image, convertir (bouton Créer image)\n")
                + Lang.t("  Copie le disque ou l'image ouverte, en entier ou une seule partition, dans un fichier\n")
                + Lang.t("  VMDK, VHD, VDI, QCOW2, VHDX, E01, IMG (image brute), IMG.GZ ou en morceaux de 4 Go.\n")
                + Lang.t("  L'image est relue pour vérification. Un secteur illisible est remplacé par des zéros\n")
                + Lang.t("  et signalé.\n\n")
                + Lang.t("Langue : menu Options, Langue / Language. Le choix s'applique au prochain lancement.\n\n")
                + Lang.t("Sans le mode édition, l'image n'est jamais modifiée. Un disque de l'ordinateur ne l'est que par\n« Réparer le disque » et « Écrire cette image sur un disque », après confirmation."), 24, 78);
        a.setEditable(false);
        a.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JOptionPane.showMessageDialog(this, new JScrollPane(a), Lang.t("Mode d'emploi"), JOptionPane.PLAIN_MESSAGE);
    }
}

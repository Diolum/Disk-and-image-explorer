package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.SwingUtilities;

/** Tells the whole files from the damaged ones, above all after deleted files were found, and copies them sorted. */
final class CheckWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private static final class Line {
        final Volume v;
        final Entry e;
        final Integrity.Result r;

        Line(Volume v, Entry e, Integrity.Result r) {
            this.v = v;
            this.e = e;
            this.r = r;
        }
    }

    private final JComboBox<Object> scope = new JComboBox<Object>(), kinds = new JComboBox<Object>();
    private final JButton extract = new JButton(Lang.t("Extraire la liste, triée..."));
    private final transient List<Volume> volumes;
    private final transient Volume volume;
    private final transient Entry folder;
    private final transient List<Line> all = new ArrayList<Line>();
    private final JTable table;
    private final Rows<Line> rows = new Rows<Line>(Lang.t("Résultat"), Lang.t("Nom"), Lang.t("Taille"), Lang.t("Détail"), Lang.t("Où")) {
        private static final long serialVersionUID = 1L;

        @Override Object cell(Line l, int c) {
            switch (c) {
                case 0: return Integrity.label(l.r.verdict);
                case 1: return l.e.name;
                case 2: return Long.valueOf(l.e.size);
                case 3: return l.r.why;
                default: return l.v.name + ":" + l.e.parentPath();
            }
        }
    };

    CheckWindow(Gui gui, Volume volume, Entry folder) {
        super(gui, Lang.t("Contrôler les fichiers"), Lang.t("Contrôler"));
        this.volume = volume;
        this.folder = folder;
        volumes = MountTree.mountable(gui.disk);
        scope.addItem(Lang.t("Tous les fichiers du disque"));
        for (Volume v : volumes) scope.addItem(Lang.t("Les fichiers de la partition ") + v.name);
        if (volume != null && volumes.contains(volume)) scope.setSelectedIndex(1 + volumes.indexOf(volume));
        if (folder != null && !folder.path.equals("/")) scope.addItem(Lang.t("Le dossier ") + folder.name + Lang.t(" et ses sous-dossiers"));
        options.add(line(new JLabel("<html>" + Lang.t("Chaque photo est décodée, chaque archive et chaque PDF décompressés, chaque somme de contrôle recalculée.") + "<br>"
                + Lang.t("Les formats sans somme de contrôle ne sont vérifiés que dans leur structure.") + "</html>")));
        options.add(line(new JLabel(Lang.t("Dans :")), scope));
        kinds.addItem(Lang.t("Tous les résultats"));
        for (Integrity.Verdict v : Integrity.Verdict.values()) kinds.addItem(Integrity.label(v));
        kinds.setEnabled(false);
        kinds.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { filter(); }
        });
        table = table(rows, new int[] { 130, 230, 80, 380, 200 }, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { show(rows.all.get(e.getID()).v, rows.all.get(e.getID()).e); }
        });
        JScrollPane s = new JScrollPane(table);
        s.setBorder(BorderFactory.createMatteBorder(1, 0, 1, 0, Theme.border()));
        getContentPane().add(s, BorderLayout.CENTER);
        extract.setToolTipText(Lang.t("Copie les fichiers affichés dans un dossier par résultat : intacts, abîmés..."));
        extract.setEnabled(false);
        extract.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { extract(); }
        });
        export.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { save(Lang.t("controle.csv"), csv()); }
        });
        buttons.add(kinds);
        buttons.add(extract);
        buttons.add(export);
        buttons.add(go);
    }

    void open() { open(go, 1040, 600); }

    @Override void start() {
        final int where = scope.getSelectedIndex();
        all.clear();
        rows.set(all);
        kinds.setSelectedIndex(0);
        for (javax.swing.JComponent c : new javax.swing.JComponent[] { kinds, extract, export }) c.setEnabled(false);
        long total = 0;
        if (where == 0) for (Volume v : volumes) total += Math.max(0, v.fs.usedBytes());
        else if (where <= volumes.size()) total = volumes.get(where - 1).fs.usedBytes();
        final int[] n = new int[Integrity.Verdict.values().length];
        run(total, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                final List<Line> waiting = new ArrayList<Line>();
                Sorting.Listener to = new Sorting.Listener() {
                    @Override public void checked(Volume v, Entry e, Integrity.Result r) {
                        n[r.verdict.ordinal()]++;
                        synchronized (waiting) {
                            waiting.add(new Line(v, e, r));
                            if (waiting.size() > 1) return;
                        }
                        SwingUtilities.invokeLater(new Runnable() {
                            @Override public void run() {
                                List<Line> l;
                                synchronized (waiting) {
                                    l = new ArrayList<Line>(waiting);
                                    waiting.clear();
                                }
                                all.addAll(l);
                                rows.add(l);
                            }
                        });
                    }
                };
                if (where == 0) for (Volume v : volumes) Sorting.run(v, v.fs.root(), m, to);
                else if (where <= volumes.size()) Sorting.run(volumes.get(where - 1), volumes.get(where - 1).fs.root(), m, to);
                else Sorting.run(volume, folder, m, to);
                return Sorting.summary(n);
            }
        }, new Runnable() {
            @Override public void run() {
                for (javax.swing.JComponent c : new javax.swing.JComponent[] { kinds, extract, export }) c.setEnabled(!all.isEmpty());
            }
        });
    }

    void choose(int kind) { kinds.setSelectedIndex(kind); }

    private void filter() {
        int k = kinds.getSelectedIndex() - 1;
        List<Line> l = new ArrayList<Line>();
        for (Line x : all) if (k < 0 || x.r.verdict.ordinal() == k) l.add(x);
        rows.set(l);
    }

    private static String folder(Integrity.Verdict v) {
        switch (v) {
            case INTACT: return Lang.t("1_intacts");
            case PLAUSIBLE: return Lang.t("2_structure_correcte");
            case UNKNOWN: return Lang.t("3_non_verifiables");
            default: return Lang.t("4_abimes");
        }
    }

    private void extract() {
        final List<Line> l = new ArrayList<Line>();
        for (int r : table.getSelectedRows()) l.add(rows.all.get(table.convertRowIndexToModel(r)));
        if (l.size() < 2) {
            l.clear();
            l.addAll(rows.all);
        }
        if (l.isEmpty()) return;
        JFileChooser fc = new JFileChooser(gui.disk.home());
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle(Lang.t("Dossier où copier les fichiers"));
        if (fc.showDialog(this, Lang.t("Choisir")) != JFileChooser.APPROVE_OPTION) return;
        extract(l, fc.getSelectedFile());
    }

    void extractAll(File out) { extract(new ArrayList<Line>(rows.all), out); }

    private void extract(final List<Line> l, final File out) {
        long total = 0;
        for (Line x : l) total += x.e.size;
        final Disk d = gui.disk;
        run(total, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                Extractor t = new Extractor(d, m);
                // Files that come from the same folder and have the same result are copied together.
                Map<File, List<Line>> places = new LinkedHashMap<File, List<Line>>();
                for (Line x : l) {
                    File to = new File(out, folder(x.r.verdict));
                    if (volumes.size() > 1) to = new File(to, x.v.folderName());
                    for (String p : x.e.parentPath().split("/")) if (!p.isEmpty()) to = new File(to, Extractor.portable(p, new java.util.HashSet<String>()));
                    if (places.get(to) == null) places.put(to, new ArrayList<Line>());
                    places.get(to).add(x);
                }
                for (Map.Entry<File, List<Line>> p : places.entrySet()) {
                    List<Entry> e = new ArrayList<Entry>();
                    for (Line x : p.getValue()) e.add(x.e);
                    t.extractEntries(p.getValue().get(0).v, e, p.getKey());
                }
                return t.files + Lang.t(" fichiers, ") + Bin.size(t.bytes) + Lang.t(" copiés, ") + t.errors.size() + Lang.t(" erreurs");
            }
        }, null);
    }

    private String csv() {
        StringBuilder s = new StringBuilder("\uFEFF").append(Lang.t("Résultat;Partition;Chemin;Taille;Détail")).append("\r\n");
        for (Line x : rows.all)
            s.append(Compare.cell(Integrity.label(x.r.verdict))).append(';').append(Compare.cell(x.v.name)).append(';').append(Compare.cell(x.e.path)).append(';').append(x.e.size).append(';')
                    .append(Compare.cell(x.r.why)).append("\r\n");
        return s.toString();
    }
}

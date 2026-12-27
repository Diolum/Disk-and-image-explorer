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
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.SwingWorker;

/** Compares the open disk with another image. */
final class CompareWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private final JLabel other = new JLabel(Lang.t("aucune image choisie"));
    private final JButton choose = new JButton(Lang.t("Choisir l'autre image...")), extract = new JButton(Lang.t("Extraire la sélection..."));
    private final JComboBox<Object> left = new JComboBox<Object>(), right = new JComboBox<Object>(), kinds = new JComboBox<Object>();
    private final JCheckBox contents = new JCheckBox(Lang.t("Lire les fichiers de même taille et de même date pour vérifier leur contenu"), true);
    private transient Disk second;
    private transient Compare result;
    private final JTable table;
    private final Rows<Compare.Item> rows = new Rows<Compare.Item>(Lang.t("Différence"), "Partition", Lang.t("Chemin"), Lang.t("Premier"), Lang.t("Second"), Lang.t("Détail")) {
        private static final long serialVersionUID = 1L;

        @Override Object cell(Compare.Item i, int c) {
            switch (c) {
                case 0: return Compare.label(i.kind);
                case 1: return i.volume();
                case 2: return i.path();
                case 3: return i.ea != null && i.ea.isFile() ? Long.valueOf(i.ea.size) : "";
                case 4: return i.eb != null && i.eb.isFile() ? Long.valueOf(i.eb.size) : "";
                default: return i.detail;
            }
        }
    };

    CompareWindow(Gui gui) {
        super(gui, Lang.t("Comparer deux disques"), Lang.t("Comparer"));
        options.add(line(new JLabel(Lang.t("Premier : ") + gui.disk.displayName()), left));
        options.add(line(new JLabel(Lang.t("Second :")), other, right, choose));
        options.add(line(contents));
        fill(left, gui.disk);
        right.setVisible(false);
        kinds.addItem(Lang.t("Toutes les différences"));
        for (Compare.Kind k : Compare.Kind.values()) kinds.addItem(Compare.label(k));
        kinds.setEnabled(false);
        table = table(rows, new int[] { 160, 70, 330, 80, 80, 260 }, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                Compare.Item i = rows.all.get(e.getID());
                if (i.ea != null) show(i.a, i.ea);
                else info.setText(Lang.t("Cet élément n'existe que sur le second disque : il peut être extrait."));
            }
        });
        JScrollPane s = new JScrollPane(table);
        s.setBorder(BorderFactory.createMatteBorder(1, 0, 1, 0, Theme.border()));
        getContentPane().add(s, BorderLayout.CENTER);
        choose.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { choose(); }
        });
        kinds.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { filter(); }
        });
        export.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { save("comparaison.csv", result.csv()); }
        });
        extract.setToolTipText(Lang.t("Copie les éléments choisis, pris sur le second disque quand ils y sont"));
        extract.setEnabled(false);
        extract.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { extract(); }
        });
        go.setEnabled(false);
        buttons.add(kinds);
        buttons.add(extract);
        buttons.add(export);
        buttons.add(go);
    }

    void open() { open(choose, 1040, 600); }

    private static void fill(JComboBox<Object> box, Disk d) {
        box.removeAllItems();
        box.addItem(Lang.t("Toutes les partitions"));
        for (Volume v : d.volumes) if (v.readable() && !Disk.locked(v)) box.addItem(v);
        box.setVisible(box.getItemCount() > 2);
    }

    private void choose() {
        if (busy()) return;
        JFileChooser fc = new JFileChooser(gui.disk.home());
        fc.setDialogTitle(Lang.t("Image à comparer"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) take(fc.getSelectedFile());
    }

    /** Opens the second image. */
    void take(final File f) {
        choose.setEnabled(false);
        info.setText(Lang.t("Ouverture de ") + f.getName() + "...");
        new SwingWorker<Disk, Void>() {
            @Override protected Disk doInBackground() throws Exception { return new Disk(f); }

            @Override protected void done() {
                choose.setEnabled(true);
                Disk d;
                try {
                    d = get();
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    if (c instanceof Secret.Needed) {
                        if (gui.askSecret(f.getName(), c.getMessage())) take(f);
                        else info.setText(" ");
                        return;
                    }
                    info.setText(" ");
                    JOptionPane.showMessageDialog(CompareWindow.this, c.getMessage() == null ? c.toString() : c.getMessage(), getTitle(), JOptionPane.ERROR_MESSAGE);
                    return;
                }
                release();
                if (!isDisplayable()) {
                    close(d);
                    return;
                }
                second = d;
                other.setText(d.displayName());
                fill(right, d);
                go.setEnabled(true);
                boolean closed = false;
                for (Volume v : d.volumes) closed |= Disk.locked(v);
                info.setText(closed ? Lang.t("Cette image contient un volume chiffré : il sera comparé tel quel, sans être déverrouillé.") : " ");
                rows.set(new ArrayList<Compare.Item>());
                getContentPane().validate();
            }
        }.execute();
    }

    @Override void start() {
        if (second == null) return;
        Object a = left.getSelectedItem(), b = right.getSelectedItem();
        final Volume va = a instanceof Volume ? (Volume) a : null, vb = b instanceof Volume ? (Volume) b : null;
        if ((va == null) != (vb == null) && left.getItemCount() > 2 && right.getItemCount() > 2) {
            JOptionPane.showMessageDialog(this, Lang.t("Choisissez une partition de chaque côté, ou toutes les partitions des deux."), getTitle(), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Volume one = va == null && vb != null ? (Volume) left.getItemAt(1) : va, two = vb == null && va != null ? (Volume) right.getItemAt(1) : vb;
        final Disk d = gui.disk, e = second;
        final boolean read = contents.isSelected();
        result = null;
        rows.set(new ArrayList<Compare.Item>());
        kinds.setEnabled(false);
        extract.setEnabled(false);
        export.setEnabled(false);
        choose.setEnabled(false);
        run(0, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                Compare c = Compare.run(d, one, e, two, read, m);
                result = c;
                return c.summary();
            }
        }, new Runnable() {
            @Override public void run() {
                choose.setEnabled(true);
                if (result == null) return;
                boolean some = !result.items.isEmpty();
                kinds.setEnabled(some);
                export.setEnabled(some);
                extract.setEnabled(some);
                filter();
                StringBuilder s = new StringBuilder("<html>").append(Gui.escape(result.summary()));
                for (String n : result.notes) s.append("<br>").append(Gui.escape(n));
                info.setToolTipText(s.append("</html>").toString());
            }
        });
    }

    private void filter() {
        if (result == null) return;
        int k = kinds.getSelectedIndex() - 1;
        List<Compare.Item> l = new ArrayList<Compare.Item>();
        for (Compare.Item i : result.items) if (k < 0 || i.kind.ordinal() == k) l.add(i);
        rows.set(l);
    }

    /** Copies the chosen items (all of them when none is selected), taken from the second disk if they exist there. */
    private void extract() {
        List<Compare.Item> l = new ArrayList<Compare.Item>();
        for (int r : table.getSelectedRows()) l.add(rows.all.get(table.convertRowIndexToModel(r)));
        if (l.isEmpty()) l.addAll(rows.all);
        final Map<Volume, List<Entry>> one = new LinkedHashMap<Volume, List<Entry>>(), two = new LinkedHashMap<Volume, List<Entry>>();
        for (Compare.Item i : l) {
            Entry e = i.eb != null ? i.eb : i.ea;
            if (e == null) continue;
            Map<Volume, List<Entry>> m = i.eb != null ? two : one;
            Volume v = i.eb != null ? i.b : i.a;
            if (m.get(v) == null) m.put(v, new ArrayList<Entry>());
            m.get(v).add(e);
        }
        if (one.isEmpty() && two.isEmpty()) return;
        JFileChooser fc = new JFileChooser();
        fc.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fc.setDialogTitle(Lang.t("Dossier où copier les fichiers"));
        if (fc.showDialog(this, Lang.t("Choisir")) != JFileChooser.APPROVE_OPTION) return;
        final File out = fc.getSelectedFile();
        final Disk d = gui.disk, e = second;
        run(0, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                long files = 0, bytes = 0, errors = 0;
                for (int k = 0; k < 2; k++) {
                    for (Map.Entry<Volume, List<Entry>> x : (k == 0 ? one : two).entrySet()) {
                        Extractor t = new Extractor(k == 0 ? d : e, m);
                        // One folder per item's own folder: two files of the same name do not end up in the same place.
                        Map<String, List<Entry>> byFolder = new LinkedHashMap<String, List<Entry>>();
                        for (Entry i : x.getValue()) {
                            if (byFolder.get(i.parentPath()) == null) byFolder.put(i.parentPath(), new ArrayList<Entry>());
                            byFolder.get(i.parentPath()).add(i);
                        }
                        for (Map.Entry<String, List<Entry>> y : byFolder.entrySet()) {
                            File to = new File(out, (k == 0 ? Lang.t("premier") : "second") + "_" + x.getKey().folderName());
                            for (String p : y.getKey().split("/")) if (!p.isEmpty()) to = new File(to, Extractor.portable(p, new java.util.HashSet<String>()));
                            if (!to.isDirectory() && !to.mkdirs()) throw new IOException(Lang.t("Dossier impossible à créer : ") + to);
                            t.extractEntries(x.getKey(), y.getValue(), to);
                        }
                        files += t.files;
                        bytes += t.bytes;
                        errors += t.errors.size();
                    }
                }
                return files + Lang.t(" fichiers, ") + Bin.size(bytes) + Lang.t(" copiés, ") + errors + Lang.t(" erreurs");
            }
        }, null);
    }

    private static void close(Disk d) {
        try {
            d.close();
        } catch (IOException e) {
            // closing: nothing to report
        }
    }

    private void release() {
        if (second != null) close(second);
        second = null;
        result = null;
    }

    @Override void closed() {
        super.closed();
        if (!busy()) release();
    }
}

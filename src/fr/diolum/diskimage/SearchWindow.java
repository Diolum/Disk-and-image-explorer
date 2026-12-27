package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

/** Looks for a text or for bytes inside the files, or in the raw disk. */
final class SearchWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private final JTextField what = new JTextField(30), names = new JTextField(14);
    private final JRadioButton text = new JRadioButton(Lang.t("Texte"), true), bytes = new JRadioButton(Lang.t("Octets en hexadécimal"));
    private final JCheckBox matchCase = new JCheckBox(Lang.t("Respecter les majuscules"));
    private final JComboBox<Object> scope = new JComboBox<Object>();
    private final transient Entry folder;
    private final transient Volume volume;
    private final Rows<ContentSearch.Hit> rows = new Rows<ContentSearch.Hit>(Lang.t("Où"), Lang.t("Nombre"), Lang.t("Extrait"), Lang.t("Position")) {
        private static final long serialVersionUID = 1L;

        @Override Object cell(ContentSearch.Hit h, int c) {
            switch (c) {
                case 0: return h.where();
                case 1: return Integer.valueOf(h.count);
                case 2: return "<html><nobr>" + html(h.excerpt[0]) + "<b>" + html(h.excerpt[1]) + "</b>" + html(h.excerpt[2]) + "</nobr></html>";
                default: return h.member != null ? "" : String.valueOf(h.offset);
            }
        }
    };

    /** volume and folder: where the main window is, or null. */
    SearchWindow(Gui gui, Volume volume, Entry folder) {
        super(gui, Lang.t("Chercher dans le contenu"), Lang.t("Chercher"));
        this.volume = volume;
        this.folder = folder;
        ButtonGroup g = new ButtonGroup();
        g.add(text);
        g.add(bytes);
        ActionListener kind = new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { matchCase.setEnabled(text.isSelected()); }
        };
        text.addActionListener(kind);
        bytes.addActionListener(kind);
        bytes.setToolTipText(Lang.t("Par exemple 55 AA, ou 4D 5A ?? 00 où ?? remplace n'importe quel octet"));
        names.setToolTipText(Lang.t("Vide pour tous les fichiers, ou par exemple *.txt"));
        scope.addItem(Lang.t("Tous les fichiers du disque"));
        if (volume != null && volume.readable()) {
            scope.addItem(Lang.t("Les fichiers de la partition ") + volume.name);
            if (folder != null && !folder.path.equals("/")) scope.addItem(Lang.t("Le dossier ") + folder.name + Lang.t(" et ses sous-dossiers"));
        }
        scope.addItem(Lang.t("Le disque brut, fichiers effacés compris"));
        scope.setSelectedIndex(scope.getItemCount() > 2 ? 1 : 0);
        options.add(line(new JLabel(Lang.t("Chercher :")), what, text, bytes));
        options.add(line(new JLabel(Lang.t("Dans :")), scope, new JLabel(Lang.t("Noms :")), names, matchCase));
        JTable t = table(rows, new int[] { 300, 60, 430, 90 }, new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                ContentSearch.Hit h = rows.all.get(e.getID());
                if (h.entry != null) show(h.volume, h.entry);
                else info.setText(Lang.t("Trouvé dans le disque brut : aucun fichier n'est associé à cette position."));
            }
        });
        JScrollPane s = new JScrollPane(t);
        s.setBorder(BorderFactory.createMatteBorder(1, 0, 1, 0, Theme.border()));
        getContentPane().add(s, BorderLayout.CENTER);
        info.setText(Lang.t("Le texte est cherché dans tous les codages courants, et dans les documents Office et les archives ZIP."));
        export.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { save(Lang.t("recherche.csv"), csv()); }
        });
        buttons.add(export);
        buttons.add(go);
    }

    /** At most a few hundred characters go to the screen: JLabel is slow on long HTML. */
    private static String html(String s) { return Gui.escape(s.length() > 200 ? s.substring(0, 200) : s).replace(" ", "&nbsp;"); }

    void open() { open(what, 940, 560); }

    /** For a search started from outside (tests, captures). */
    void search(String s, int where) {
        what.setText(s);
        scope.setSelectedIndex(where);
        start();
    }

    @Override void start() {
        final Matcher m;
        try {
            m = bytes.isSelected() ? Matcher.hex(what.getText()) : Matcher.text(what.getText(), matchCase.isSelected());
        } catch (IOException e) {
            JOptionPane.showMessageDialog(this, e.getMessage(), getTitle(), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final Pattern p = names.getText().trim().isEmpty() ? null : Gui.glob(names.getText().trim());
        final int where = scope.getSelectedIndex(), last = scope.getItemCount() - 1;
        final Disk d = gui.disk;
        rows.set(new ArrayList<ContentSearch.Hit>());
        export.setEnabled(false);
        long total = 0;
        if (where == last) total = d.image.size();
        else if (where == 1) total = volume.fs.usedBytes();
        else if (where == 0) for (Volume v : MountTree.mountable(d)) total += Math.max(0, v.fs.usedBytes());
        run(p != null && where != last ? 0 : total, new Work() {
            @Override public String run(Extractor.Monitor x) throws IOException {
                final List<ContentSearch.Hit> waiting = new ArrayList<ContentSearch.Hit>();
                ContentSearch s = new ContentSearch(m, p, x, new ContentSearch.Listener() {
                    @Override public void found(ContentSearch.Hit h) {
                        synchronized (waiting) {
                            waiting.add(h);
                            if (waiting.size() > 1) return;
                        }
                        SwingUtilities.invokeLater(new Runnable() {
                            @Override public void run() {
                                List<ContentSearch.Hit> l;
                                synchronized (waiting) {
                                    l = new ArrayList<ContentSearch.Hit>(waiting);
                                    waiting.clear();
                                }
                                rows.add(l);
                            }
                        });
                    }
                });
                if (where == last) s.raw(d, null);
                else if (where == 0) for (Volume v : MountTree.mountable(d)) s.files(v, v.fs.root());
                else s.files(volume, where == 1 ? volume.fs.root() : folder);
                return s.summary();
            }
        }, new Runnable() {
            @Override public void run() { export.setEnabled(!rows.all.isEmpty()); }
        });
    }

    private String csv() {
        StringBuilder s = new StringBuilder("\uFEFF").append(Lang.t("Où;Nombre;Position;Extrait")).append("\r\n");
        for (ContentSearch.Hit h : rows.all)
            s.append(Compare.cell(h.where())).append(';').append(h.count).append(';').append(h.member != null ? "" : String.valueOf(h.offset)).append(';')
                    .append(Compare.cell(h.text().trim())).append("\r\n");
        return s.toString();
    }
}

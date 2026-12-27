package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingWorker;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/** Writes the open image to a disk of the computer, once its name has been typed. */
final class WriteWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private final transient File image;
    private final transient long size;
    private final JComboBox<Object> disks = new JComboBox<Object>();
    private final JCheckBox internal = new JCheckBox(Lang.t("Montrer aussi les disques internes")), verify = new JCheckBox(Lang.t("Relire le disque après l'écriture"), true),
            backup = new JCheckBox(Lang.t("Garder d'abord une image du contenu actuel de ce disque"));
    private final JLabel about = new JLabel(" "), type = new JLabel(" ");
    private final JTextField typed = new JTextField(14);
    private transient List<PhysicalDisks.Info> all = new ArrayList<PhysicalDisks.Info>();
    private transient Map<String, List<String>> places = new HashMap<String, List<String>>();

    WriteWindow(Gui gui) {
        super(gui, Lang.t("Écrire une image sur un disque"), Lang.t("Effacer le disque et écrire l'image"));
        independent = true;
        image = gui.disk.file;
        size = gui.disk.image.size();
        options.add(line(new JLabel("<html><div style='width:560px'><b style='color:" + (Theme.dark ? "#ff6b6b" : "#b00020") + "'>"
                + Lang.t("Tout ce que contient le disque choisi sera effacé, sans retour possible.") + "</b><br>"
                + Lang.t("L'image <b>") + Gui.escape(gui.disk.displayName()) + "</b> (" + Bin.size(size) + ") " + Lang.t("y sera copiée secteur par secteur, avec ses partitions.") + "</div></html>")));
        options.add(line(new JLabel(Lang.t("Disque à effacer :")), disks, internal));
        JPanel center = new JPanel(new BorderLayout(0, 10));
        center.setBorder(BorderFactory.createEmptyBorder(6, 18, 6, 18));
        about.setVerticalAlignment(SwingConstants.TOP);
        center.add(about, BorderLayout.CENTER);
        JPanel south = new JPanel();
        south.setLayout(new javax.swing.BoxLayout(south, javax.swing.BoxLayout.Y_AXIS));
        south.add(line(backup));
        south.add(line(verify));
        south.add(line(type, typed));
        center.add(south, BorderLayout.SOUTH);
        getContentPane().add(center, BorderLayout.CENTER);
        go.setEnabled(false);
        go.setForeground(new Color(190, 0, 20));
        buttons.add(go);
        ActionListener show = new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { choice(); }
        };
        disks.addActionListener(show);
        internal.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { fill(); }
        });
        typed.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { ready(); }

            @Override public void removeUpdate(DocumentEvent e) { ready(); }

            @Override public void changedUpdate(DocumentEvent e) { ready(); }
        });
        load();
    }

    void open() {
        open(null, 760, 470);
        // Return must never start the writing.
        getRootPane().setDefaultButton(null);
    }

    private void load() {
        about.setText(Lang.t("Recherche des disques..."));
        new SwingWorker<Void, Void>() {
            private List<PhysicalDisks.Info> l;
            private Map<String, List<String>> p;

            @Override protected Void doInBackground() throws Exception {
                p = Mounts.list();
                l = PhysicalDisks.list();
                return null;
            }

            @Override protected void done() {
                try {
                    get();
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    about.setText(Lang.t("Liste impossible : ") + c.getMessage());
                    return;
                }
                all = l;
                places = p;
                fill();
            }
        }.execute();
    }

    /** For a list given from outside (tests, captures). */
    void fill(List<PhysicalDisks.Info> l, Map<String, List<String>> p) {
        all = l;
        places = p;
        fill();
    }

    private void fill() {
        disks.removeAllItems();
        for (PhysicalDisks.Info i : all) if ((i.removable || internal.isSelected()) && !i.virtual) disks.addItem(i);
        choice();
    }

    private PhysicalDisks.Info chosen() { return disks.getSelectedItem() instanceof PhysicalDisks.Info ? (PhysicalDisks.Info) disks.getSelectedItem() : null; }

    private void choice() {
        PhysicalDisks.Info i = chosen();
        typed.setText("");
        if (i == null) {
            about.setText(Lang.t("Aucun disque externe trouvé : branchez-en un, puis rouvrez cette fenêtre."));
            type.setText(" ");
            ready();
            return;
        }
        List<String> at = places.get(i.path);
        String no = DiskWriter.refusal(i, at, image, size);
        about.setText("<html><b>" + Gui.escape(i.name) + "</b><br>" + Bin.size(i.size) + ", " + Gui.escape(i.detail) + "<br>"
                + (at == null ? Lang.t("Aucune de ses partitions n'est montée par l'ordinateur.") : Lang.t("Contient : ") + "<b>" + Gui.escape(Mounts.text(at)) + "</b>")
                + (no != null ? "<br><br><b>" + Gui.escape(no) + "</b>" : i.size > size + (1 << 20) ? "<br>" + Lang.t("L'image est plus petite que le disque : le reste de la place sera inutilisé, mais les partitions pourront être agrandies.") : "") + "</html>");
        backup.setSelected(at != null);
        backup.setEnabled(no == null);
        typed.setEnabled(no == null);
        type.setText(Lang.t("Pour confirmer, tapez ") + DiskWriter.token(i) + Lang.t(" :"));
        ready();
    }

    private void ready() {
        if (busy()) return;
        PhysicalDisks.Info i = chosen();
        go.setEnabled(i != null && typed.isEnabled() && typed.getText().trim().equals(DiskWriter.token(i)) && DiskWriter.refusal(i, places.get(i.path), image, size) == null);
    }

    @Override void start() {
        final PhysicalDisks.Info i = chosen();
        if (i == null || !typed.getText().trim().equals(DiskWriter.token(i))) return;
        File keep = null;
        if (backup.isSelected()) {
            JFileChooser fc = new JFileChooser(image.getParentFile());
            fc.setDialogTitle(Lang.t("Où garder l'image du contenu actuel"));
            fc.setSelectedFile(new File(DiskWriter.token(i) + Lang.t("_avant") + ".img.gz"));
            if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            keep = fc.getSelectedFile();
            if (Imager.formatOf(keep) == null) keep = new File(keep.getPath() + ".img.gz");
            List<String> at = places.get(i.path);
            if (at != null) for (String p : at) if (keep.getAbsolutePath().startsWith(p)) {
                JOptionPane.showMessageDialog(this, Lang.t("Cette image serait effacée avec le disque : choisissez un autre endroit."), getTitle(), JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (keep.exists() && JOptionPane.showConfirmDialog(this, keep.getName() + Lang.t(" existe déjà. Le remplacer ?"), getTitle(), JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        }
        if (JOptionPane.showConfirmDialog(this, "<html><div style='width:380px'>" + Lang.t("Dernière vérification : <b>") + Gui.escape(i.label()) + "</b>, " + Gui.escape(i.detail) + Lang.t(", va être entièrement effacé. Continuer ?") + "</div></html>",
                getTitle(), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        final File first = keep;
        final boolean check = verify.isSelected();
        for (javax.swing.JComponent c : new javax.swing.JComponent[] { disks, internal, verify, backup, typed }) c.setEnabled(false);
        run((check ? 2 : 1) * size, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                if (first != null && !save(i, first, m)) return Lang.t("Mot de passe annulé : rien n'a été écrit.");
                DiskImage src = DiskImage.open(image);
                try {
                    if (!new DiskWriter(src, image, i).run(check, m)) return Lang.t("Mot de passe annulé : rien n'a été écrit.");
                } catch (Extractor.Cancelled e) {
                    return Lang.t("Interrompu : le disque est effacé et l'image n'y est pas entière.");
                } catch (PhysicalDisks.NeedAdmin e) {
                    throw new IOException(e.getMessage() + Lang.t(" Relancez le programme en tant qu'administrateur."));
                } finally {
                    src.close();
                }
                return check ? Lang.t("Image écrite, relue et vérifiée. Le disque peut être éjecté.") : Lang.t("Image écrite. Le disque peut être éjecté.");
            }
        }, new Runnable() {
            @Override public void run() {
                for (javax.swing.JComponent c : new javax.swing.JComponent[] { disks, internal, verify, backup, typed }) c.setEnabled(true);
                typed.setText("");
                JOptionPane.showMessageDialog(WriteWindow.this, info.getText(), getTitle(), JOptionPane.INFORMATION_MESSAGE);
                load();
            }
        });
    }

    /** The whole disk as it is, before it is written over; false if the password was not given. */
    private static boolean save(PhysicalDisks.Info i, File to, Extractor.Monitor m) throws IOException {
        DiskImage d;
        try {
            d = PhysicalDisks.open(new File(i.path));
        } catch (PhysicalDisks.NeedAdmin e) {
            if (!PhysicalDisks.usesHelper()) throw new IOException(e.getMessage() + Lang.t(" Relancez le programme en tant qu'administrateur."));
            if (PhysicalDisks.Helper.start() == null) return false;
            d = PhysicalDisks.open(new File(i.path));
        }
        try {
            Imager.create(d, 0, d.size(), null, Imager.formatOf(to), true, to, m);
        } finally {
            d.close();
        }
        return true;
    }
}

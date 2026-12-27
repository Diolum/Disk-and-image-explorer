package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.SwingWorker;

/** Chooses the other disks of a RAID or of a volume spread over several disks, to read them together. */
final class AssembleDialog extends JDialog {
    private static final long serialVersionUID = 1L;

    private final DefaultListModel<File> model = new DefaultListModel<File>();
    private boolean ok;

    /** The disks to open with the present one, or null if the user gave up. */
    static List<File> ask(Gui gui) {
        AssembleDialog d = new AssembleDialog(gui);
        d.setVisible(true);
        if (!d.ok) return null;
        List<File> l = new ArrayList<File>();
        for (int i = 0; i < d.model.size(); i++) l.add(d.model.get(i));
        return l;
    }

    AssembleDialog(final Gui gui) {
        super(gui, Lang.t("Assembler plusieurs disques"), true);
        final Disk disk = gui.disk;
        for (File f : disk.companions) model.addElement(f);
        StringBuilder t = new StringBuilder("<html><div style='width:470px'>");
        t.append(Lang.t("Un RAID, un groupe LVM, un volume Btrfs ou ZFS et les disques dynamiques de Windows peuvent s'étendre sur plusieurs disques : il faut les ouvrir ensemble. Rien n'y est écrit."));
        if (!disk.incomplete.isEmpty()) t.append("<br><br><b>").append(Lang.t("Il manque des disques :")).append("</b>");
        for (String s : disk.incomplete) t.append("<br>").append(Gui.escape(s));
        t.append("<br><br>").append(Lang.t("À ouvrir avec <b>")).append(Gui.escape(disk.displayName())).append("</b>, ").append(Lang.t("dans n'importe quel ordre :")).append("</div></html>");
        JLabel intro = new JLabel(t.toString());
        intro.setBorder(BorderFactory.createEmptyBorder(12, 14, 8, 14));
        final JList<File> list = new JList<File>(model);
        list.setCellRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean focus) {
                super.getListCellRendererComponent(l, v, i, sel, false);
                File f = (File) v;
                boolean device = PhysicalDisks.isDevice(f);
                setIcon(Icons.get(device ? "drive" : "diskimage", 16));
                setText(device ? f.getPath() : f.getName());
                setToolTipText(f.getPath());
                setBorder(BorderFactory.createEmptyBorder(3, 6, 3, 6));
                return this;
            }
        });
        JButton images = new JButton(Lang.t("Ajouter des images...")), remove = new JButton(Lang.t("Retirer")), read = new JButton(Lang.t("Lire ensemble")), cancel = new JButton(Lang.t("Annuler"));
        final JButton disks = new JButton(Lang.t("Ajouter un disque..."));
        images.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                JFileChooser fc = new JFileChooser(disk.home());
                fc.setMultiSelectionEnabled(true);
                fc.setDialogTitle(Lang.t("Images des autres disques"));
                if (fc.showOpenDialog(AssembleDialog.this) != JFileChooser.APPROVE_OPTION) return;
                for (File f : fc.getSelectedFiles()) if (!f.equals(disk.file) && !model.contains(f)) model.addElement(f);
            }
        });
        disks.setToolTipText(Lang.t("Un disque branché à cet ordinateur"));
        disks.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                disks.setEnabled(false);
                new SwingWorker<List<PhysicalDisks.Info>, Void>() {
                    @Override protected List<PhysicalDisks.Info> doInBackground() throws Exception { return PhysicalDisks.list(); }

                    @Override protected void done() {
                        disks.setEnabled(true);
                        JPopupMenu m = new JPopupMenu();
                        try {
                            for (final PhysicalDisks.Info i : get()) {
                                final File f = new File(i.path);
                                if (f.equals(disk.file) || model.contains(f)) continue;
                                m.add(new AbstractAction(i.label() + "  " + i.detail) {
                                    private static final long serialVersionUID = 1L;

                                    @Override public void actionPerformed(ActionEvent x) { model.addElement(f); }
                                });
                            }
                        } catch (Exception x) {
                            // no list: images remain
                        }
                        Widgets.stylePopup(m);
                        if (m.getComponentCount() > 0) m.show(disks, 0, disks.getHeight());
                    }
                }.execute();
            }
        });
        remove.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { for (File f : list.getSelectedValuesList()) model.removeElement(f); }
        });
        read.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) {
                ok = true;
                dispose();
            }
        });
        cancel.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { dispose(); }
        });
        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT)), right = new JPanel(new FlowLayout(FlowLayout.RIGHT)), south = new JPanel(new BorderLayout());
        for (JButton b : new JButton[] { images, disks, remove }) left.add(b);
        right.add(cancel);
        right.add(read);
        south.setBorder(BorderFactory.createEmptyBorder(4, 8, 6, 8));
        south.add(left, BorderLayout.WEST);
        south.add(right, BorderLayout.EAST);
        JScrollPane s = new JScrollPane(list);
        s.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createEmptyBorder(0, 14, 0, 14), s.getBorder()));
        getContentPane().add(intro, BorderLayout.NORTH);
        getContentPane().add(s, BorderLayout.CENTER);
        getContentPane().add(south, BorderLayout.SOUTH);
        getRootPane().setDefaultButton(read);
        setSize(680, 430);
        setLocationRelativeTo(gui);
    }
}

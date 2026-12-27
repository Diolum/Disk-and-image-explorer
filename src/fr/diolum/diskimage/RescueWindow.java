package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;

/** Copies a failing disk, with a picture of what is read, what is damaged and what remains. */
final class RescueWindow extends ToolWindow {
    private static final long serialVersionUID = 1L;

    private final JComboBox<Object> source = new JComboBox<Object>();
    private final JTextField dest = new JTextField(34);
    private final JSpinner tries = new JSpinner(new SpinnerNumberModel(3, 0, 100, 1));
    private final JLabel state = new JLabel(" ");
    private final JButton openCopy = new JButton(Lang.t("Ouvrir la copie"));
    private final Picture picture = new Picture();
    private transient volatile Rescue job;
    private volatile String phase = "";
    private final Timer timer = new Timer(400, new ActionListener() {
        @Override public void actionPerformed(ActionEvent e) { refresh(); }
    });

    /** The open disk, offered as a source: another access to it is opened for the copy. */
    private static final class Opened {
        final File file;
        final String name;

        Opened(Disk d) {
            file = d.file;
            name = d.displayName();
        }

        @Override public String toString() { return name + Lang.t(" (disque ouvert)"); }
    }

    RescueWindow(Gui gui) {
        super(gui, Lang.t("Copier un disque en mauvais état"), Lang.t("Commencer la copie"));
        independent = true;
        JButton choose = new JButton(Lang.t("Choisir..."));
        choose.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { choose(); }
        });
        options.add(line(new JLabel("<html>" + Lang.t("Les parties saines sont copiées d'abord ; les zones abîmées ensuite, de plus en plus près des secteurs morts.") + "<br>"
                + Lang.t("La copie peut être arrêtée et reprise : son avancement est noté à côté de l'image. Le disque n'est jamais modifié.") + "</html>")));
        options.add(line(new JLabel(Lang.t("Disque à copier :")), source));
        options.add(line(new JLabel(Lang.t("Image à créer ou à reprendre :")), dest, choose));
        options.add(line(new JLabel(Lang.t("Essais supplémentaires sur les secteurs qui résistent :")), tries));
        JPanel center = new JPanel(new BorderLayout(0, 8));
        center.setBorder(BorderFactory.createEmptyBorder(4, 16, 4, 16));
        center.add(picture, BorderLayout.CENTER);
        center.add(state, BorderLayout.SOUTH);
        getContentPane().add(center, BorderLayout.CENTER);
        openCopy.setEnabled(false);
        openCopy.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { RescueWindow.this.gui.openOther(new File(dest.getText().trim())); }
        });
        buttons.add(openCopy);
        buttons.add(go);
        if (gui.disk != null && !(gui.disk.file instanceof Inner)) source.addItem(new Opened(gui.disk));
        new SwingWorker<List<PhysicalDisks.Info>, Void>() {
            @Override protected List<PhysicalDisks.Info> doInBackground() throws Exception { return PhysicalDisks.list(); }

            @Override protected void done() {
                try {
                    for (PhysicalDisks.Info i : get()) source.addItem(i);
                } catch (Exception e) {
                    info.setText(Lang.t("Les disques de l'ordinateur n'ont pas pu être énumérés."));
                }
            }
        }.execute();
    }

    void open() { open(null, 860, 560); }

    private void choose() {
        JFileChooser fc = new JFileChooser(dest.getText().trim().isEmpty() ? null : new File(dest.getText().trim()).getParentFile());
        fc.setDialogTitle(Lang.t("Image à créer, ou copie commencée à reprendre"));
        fc.setSelectedFile(new File("disque.img"));
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (f.getName().indexOf('.') < 0) f = new File(f.getPath() + ".img");
        dest.setText(f.getPath());
    }

    private void say(String text, int kind) { JOptionPane.showMessageDialog(this, text, getTitle(), kind); }

    /** For a copy started from outside (tests, captures). */
    void begin(DiskImage src, int sector, File to, int extra) {
        dest.setText(to.getPath());
        copy(src, sector, to, extra);
    }

    @Override void start() {
        final Object s = source.getSelectedItem();
        if (s == null || dest.getText().trim().isEmpty()) {
            say(Lang.t("Choisissez le disque à copier et l'image à créer."), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        final File to = new File(dest.getText().trim()), from = s instanceof Opened ? ((Opened) s).file : new File(((PhysicalDisks.Info) s).path);
        if (to.getAbsoluteFile().equals(from.getAbsoluteFile())) {
            say(Lang.t("La destination doit être un autre fichier que l'image ouverte."), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (to.exists() && !Rescue.started(to) && JOptionPane.showConfirmDialog(this, to.getName() + Lang.t(" existe déjà et n'est pas une copie à reprendre. Le remplacer ?"), getTitle(),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) return;
        if (to.exists() && !Rescue.started(to) && !to.delete()) {
            say(Lang.t("Impossible de remplacer ") + to.getName(), JOptionPane.ERROR_MESSAGE);
            return;
        }
        final int extra = ((Number) tries.getValue()).intValue();
        go.setEnabled(false);
        info.setText(Lang.t("Ouverture du disque..."));
        new SwingWorker<DiskImage, Void>() {
            @Override protected DiskImage doInBackground() throws Exception { return DiskImage.open(from); }

            @Override protected void done() {
                go.setEnabled(true);
                info.setText(" ");
                final DiskImage d;
                try {
                    d = get();
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    if (c instanceof PhysicalDisks.NeedAdmin) gui.withRights(from.getPath(), c.getMessage(), new Runnable() {
                        @Override public void run() { start(); }
                    });
                    else say(c.getMessage() == null ? c.toString() : c.getMessage(), JOptionPane.ERROR_MESSAGE);
                    return;
                }
                File parent = to.getAbsoluteFile().getParentFile();
                long room = parent == null ? 0 : parent.getUsableSpace();
                if (!to.exists() && room > 0 && room < d.size() && JOptionPane.showConfirmDialog(RescueWindow.this, Lang.t("L'image peut occuper jusqu'à ") + Bin.size(d.size())
                        + Lang.t(", et il reste ") + Bin.size(room) + Lang.t(" à cet endroit.\nContinuer quand même ?"), getTitle(), JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION) {
                    try {
                        d.close();
                    } catch (IOException e) {
                        // nothing was read yet
                    }
                    return;
                }
                copy(d, d instanceof PhysicalDisks.Device ? ((PhysicalDisks.Device) d).info.sector : 512, to, extra);
            }
        }.execute();
    }

    private void copy(final DiskImage d, final int sector, final File to, final int extra) {
        openCopy.setEnabled(false);
        source.setEnabled(false);
        dest.setEnabled(false);
        timer.start();
        run(0, new Work() {
            @Override public String run(Extractor.Monitor m) throws IOException {
                Rescue r;
                try {
                    r = new Rescue(d, sector, to, m, new Rescue.Listener() {
                        @Override public void progress(String p, long pos) { phase = p; }
                    });
                } catch (IOException e) {
                    d.close();
                    throw e;
                }
                job = r;
                try {
                    r.run(extra);
                } catch (Extractor.Cancelled e) {
                    return Lang.t("Arrêtée. Pour la reprendre plus tard, choisir le même disque et la même image.");
                } finally {
                    r.close();
                }
                return r.total(Rescue.DONE) == r.size ? Lang.t("Terminé : le disque a été copié en entier.")
                        : Lang.t("Terminé. Une nouvelle copie vers la même image reprendra les secteurs illisibles.");
            }
        }, new Runnable() {
            @Override public void run() {
                timer.stop();
                refresh();
                source.setEnabled(true);
                dest.setEnabled(true);
                openCopy.setEnabled(job != null && job.total(Rescue.DONE) > 0);
                if (Rescue.started(to)) phase = "";
            }
        });
    }

    private void refresh() {
        Rescue r = job;
        if (r == null) return;
        state.setText(r.summary());
        if (busy()) info.setText(phase);
        picture.job = r;
        picture.repaint();
    }

    @Override void closed() {
        super.closed();
        timer.stop();
    }

    /** The disk from its first sector to its last, line after line. */
    private static final class Picture extends JComponent {
        private static final long serialVersionUID = 1L;
        private static final int CELL = 9, KEY = 24;
        private transient Rescue job;

        private static final Color[] COLORS = { new Color(52, 168, 83), new Color(190, 190, 195), new Color(245, 180, 0), new Color(240, 120, 0), new Color(215, 45, 45) };

        Picture() { setPreferredSize(new Dimension(700, 260)); }

        int columns() { return Math.max(1, getWidth() / CELL); }

        int lines() { return Math.max(1, (getHeight() - KEY) / CELL); }

        @Override protected void paintComponent(Graphics g) {
            int cols = columns(), lines = lines();
            char[] cells = job == null ? null : job.overview(cols * lines);
            for (int i = 0; i < cols * lines; i++) {
                int k = cells == null || i >= cells.length ? 1 : Math.max(0, "+?*/-".indexOf(cells[i]));
                g.setColor(cells == null ? Theme.border() : COLORS[k]);
                g.fillRect(i % cols * CELL, i / cols * CELL, CELL - 1, CELL - 1);
            }
            String[] names = { Lang.t("copié"), Lang.t("à lire"), Lang.t("refusé, à reprendre"), Lang.t("à lire secteur par secteur"), Lang.t("illisible") };
            int x = 0, y = lines * CELL + 8;
            g.setFont(getFont() != null ? getFont() : javax.swing.UIManager.getFont("Label.font"));
            for (int i = 0; i < names.length; i++) {
                g.setColor(COLORS[i]);
                g.fillRect(x, y, 10, 10);
                g.setColor(Theme.text());
                g.drawString(names[i], x + 15, y + 10);
                x += 34 + g.getFontMetrics().stringWidth(names[i]);
            }
        }
    }
}

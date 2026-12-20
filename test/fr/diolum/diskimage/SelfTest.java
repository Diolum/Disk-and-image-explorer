package fr.diolum.diskimage;

import java.awt.Component;
import java.awt.Container;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

/** Test de l'interface : pilote la fenêtre et enregistre des captures d'écran. Absent du jar diffusé. */
public final class SelfTest {
    private static File shots;

    private static void shot(String name) throws Exception {
        Thread.sleep(700);
        Rectangle r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        ImageIO.write(new Robot().createScreenCapture(r), "png", new File(shots, name));
        System.out.println("capture " + name);
    }

    private static void edt(Runnable r) throws Exception { SwingUtilities.invokeAndWait(r); }

    private static <T extends Component> void find(Container c, Class<T> type, List<T> out) {
        for (Component k : c.getComponents()) {
            if (type.isInstance(k)) out.add(type.cast(k));
            if (k instanceof Container) find((Container) k, type, out);
        }
    }

    private static JDialog dialog(String titleStart) {
        for (Window w : Window.getWindows())
            if (w instanceof JDialog && w.isShowing() && ((JDialog) w).getTitle().startsWith(titleStart)) return (JDialog) w;
        return null;
    }

    public static void main(final String[] a) throws Exception {
        final File image = new File(a[0]);
        shots = new File(a[1]);
        shots.mkdirs();
        final Gui[] g = new Gui[1];
        edt(new Runnable() {
            @Override public void run() {
                g[0] = new Gui();
                g[0].setVisible(true);
                g[0].open(image);
            }
        });
        for (int i = 0; i < 300 && g[0].disk == null; i++) Thread.sleep(100);
        if (g[0].disk == null) throw new IOException("image non ouverte");
        shot("1_ouverture.png");
        edt(new Runnable() {
            @Override public void run() { g[0].go(a[2]); }
        });
        shot("2_explorateur.png");
        if (a.length > 5) {
            final long t = System.nanoTime();
            edt(new Runnable() {
                @Override public void run() { g[0].go(a[5]); }
            });
            System.out.println("grand dossier affiché en " + (System.nanoTime() - t) / 1000000 + " ms");
            shot("3_grand_dossier.png");
        }
        // recherche
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() { g[0].search(); }
        });
        Thread.sleep(800);
        final JDialog sd = dialog("Rechercher");
        edt(new Runnable() {
            @Override public void run() {
                List<JTextField> f = new ArrayList<JTextField>();
                find(sd.getContentPane(), JTextField.class, f);
                f.get(0).setText(a[3]);
                f.get(0).postActionEvent();
            }
        });
        Thread.sleep(2500);
        shot("4_recherche.png");
        edt(new Runnable() {
            @Override public void run() { sd.dispose(); }
        });
        // extraction d'un dossier
        final File out = new File(a[4]);
        Volume ev = g[0].disk.rootVolume;
        for (Volume v : g[0].disk.volumes) if (ev == null && v.readable()) ev = v;
        if (a.length > 7) ev = g[0].disk.volume(a[7]);
        final Disk.Target t = g[0].disk.locate(ev, a.length > 6 ? a[6] : "/", true);
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() {
                g[0].runExtraction("Extraction", 0, out, new Gui.Job() {
                    @Override public void run(Extractor x) throws IOException {
                        List<Entry> l = new ArrayList<Entry>();
                        l.add(t.entry);
                        x.extractEntries(t.vol, l, out);
                    }
                });
            }
        });
        Thread.sleep(400);
        shot("5_extraction.png");
        for (int i = 0; i < 600 && dialog("Extraction") == null || (dialog("Extraction") != null && buttons("Arrêter") > 0); i++)
            Thread.sleep(100);
        shot("6_resultat.png");
        System.exit(0);
    }

    private static int buttons(String text) {
        int n = 0;
        for (Window w : Window.getWindows()) {
            if (!w.isShowing()) continue;
            List<JButton> b = new ArrayList<JButton>();
            find(w, JButton.class, b);
            for (JButton k : b) if (text.equals(k.getText())) n++;
        }
        return n;
    }
}

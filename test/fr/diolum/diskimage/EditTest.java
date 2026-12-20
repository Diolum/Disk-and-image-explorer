package fr.diolum.diskimage;

import java.awt.Component;
import java.awt.Container;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.Action;
import javax.swing.JDialog;
import javax.swing.SwingUtilities;

/** Test du mode édition de l'interface : ajout de fichiers, enregistrement, captures d'écran. */
public final class EditTest {
    private static File shots;

    private static void shot(String name) throws Exception {
        Thread.sleep(800);
        Rectangle r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
        ImageIO.write(new Robot().createScreenCapture(r), "png", new File(shots, name));
        System.out.println("capture " + name);
    }

    private static void edt(Runnable r) throws Exception { SwingUtilities.invokeAndWait(r); }

    private static void buttons(Container c, List<AbstractButton> out) {
        for (Component k : c.getComponents()) {
            if (k instanceof AbstractButton) out.add((AbstractButton) k);
            if (k instanceof Container) buttons((Container) k, out);
        }
    }

    /** Attend une boîte de dialogue dont le titre commence par title, fait une capture puis clique sur le bouton. */
    private static void press(String title, final String button, String capture) throws Exception {
        JDialog d = null;
        for (int i = 0; i < 100 && d == null; i++) {
            for (Window w : Window.getWindows())
                if (w instanceof JDialog && w.isShowing() && ((JDialog) w).getTitle().startsWith(title)) d = (JDialog) w;
            if (d == null) Thread.sleep(100);
        }
        if (d == null) throw new IllegalStateException("boîte absente : " + title);
        if (capture != null) shot(capture);
        final List<AbstractButton> l = new ArrayList<AbstractButton>();
        buttons(d.getContentPane(), l);
        edt(new Runnable() {
            @Override public void run() {
                for (AbstractButton b : l) if (button.equals(b.getText())) { b.doClick(); return; }
                throw new IllegalStateException("bouton absent : " + button);
            }
        });
    }

    public static void main(final String[] a) throws Exception {
        final File image = new File(a[0]);
        shots = new File(a[1]);
        shots.mkdirs();
        final File[] add = { new File(a[3]) };
        final Gui[] g = new Gui[1];
        edt(new Runnable() {
            @Override public void run() {
                g[0] = new Gui();
                g[0].setVisible(true);
                g[0].open(image);
            }
        });
        for (int i = 0; i < 300 && g[0].disk == null; i++) Thread.sleep(100);
        edt(new Runnable() {
            @Override public void run() { g[0].go(a[2]); }
        });
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() {
                g[0].editMode.putValue(Action.SELECTED_KEY, Boolean.TRUE);
                g[0].editMode.actionPerformed(new ActionEvent(g[0], 0, ""));
            }
        });
        press("Mode édition", "OK", "e1_mode_edition.png");
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() { g[0].addFiles(add); }
        });
        Thread.sleep(300);
        for (int i = 0; i < 200 && !g[0].disk.modified(); i++) Thread.sleep(100);
        Thread.sleep(1500);
        shot("e2_apres_ajout.png");
        SwingUtilities.invokeLater(new Runnable() {
            @Override public void run() { g[0].saveChanges(); }
        });
        press("Enregistrer", "OK", "e3_confirmation.png");
        Thread.sleep(3000);
        shot("e4_enregistre.png");
        System.out.println("modifié après enregistrement : " + g[0].disk.modified());
        System.exit(0);
    }
}

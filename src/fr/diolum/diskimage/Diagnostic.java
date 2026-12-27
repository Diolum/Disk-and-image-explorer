package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Looks at an open disk the way a technician would: which systems are on it, what is damaged, encrypted, missing or
 * recoverable, and for each point what to do with this program. Nothing is written to the disk.
 */
final class Diagnostic {
    private Diagnostic() { }

    /** What the program offers for a point of the report. */
    enum Tool { NONE, UNLOCK, PARTITIONS, REPAIR, DELETED }

    /** A point of the report. level: 0 good or for information, 1 worth knowing, 2 a problem. */
    static final class Point {
        final int level;
        final String text, advice;
        final Tool tool;
        final Volume volume;

        Point(int level, String text, String advice, Tool tool, Volume volume) {
            this.level = level;
            this.text = text;
            this.advice = advice;
            this.tool = tool;
            this.volume = volume;
        }
    }

    static List<Point> run(Disk d, Extractor.Monitor m) throws IOException {
        List<Point> out = new ArrayList<Point>();
        systems(d, out);
        if (d.missing > 0)
            out.add(new Point(2, Lang.t("L'image est incomplète : il manque ") + Bin.size(d.missing) + Lang.t(" à la fin."),
                    Lang.t("Refaire la copie du disque si c'est possible ; les fichiers situés dans la partie manquante sont perdus."), Tool.NONE, null));
        table(d, out);
        int unread = 0;
        for (Volume v : d.volumes) {
            if (v.fs instanceof CarvedFs) continue;
            if (volume(d, v, out)) unread++;
        }
        boolean nothing = unread > 0 && unread == d.volumes.size();
        int before = out.size();
        if (!d.isOptical()) lost(d, nothing, out, m);
        boolean found = out.size() > before;
        for (Volume v : new ArrayList<Volume>(d.volumes)) {
            if (!Deleted.supported(v)) continue;
            stop(m);
            if (m != null) m.progress(0, 0, Lang.t("Fichiers effacés de ") + v.name);
            try {
                int whole = 0;
                for (Deleted.Item i : Deleted.search(v.fs, m)) if (i.lost == 0) whole++;
                if (whole > 0)
                    out.add(new Point(0, Lang.t("Partition ") + v.name + Lang.t(" : ") + whole + (whole > 1 ? Lang.t(" fichiers effacés encore récupérables, avec leur nom.")
                            : Lang.t(" fichier effacé encore récupérable, avec son nom.")), null, Tool.DELETED, v));
            } catch (IOException | RuntimeException e) {
                // this point is left out of the report
            }
        }
        if (nothing && !found) {
            out.add(new Point(2, Lang.t("Rien n'est reconnu sur ce disque, et la recherche rapide n'a pas trouvé de partition perdue."),
                    Lang.t("Lancer la recherche approfondie des partitions perdues, qui examine tous les secteurs."), Tool.PARTITIONS, null));
            out.add(new Point(1, Lang.t("Si elle ne donne rien, les fichiers peuvent être reconnus à leur contenu."),
                    Lang.t("Lancer la recherche des fichiers effacés sur tout le disque."), Tool.DELETED, null));
        }
        Collections.sort(out, new Comparator<Point>() {
            @Override public int compare(Point a, Point b) { return b.level - a.level; }
        });
        boolean trouble = false;
        for (Point p : out) if (p.level > 0) trouble = true;
        if (!trouble) out.add(0, new Point(0, Lang.t("Aucun problème trouvé."), null, Tool.NONE, null));
        return out;
    }

    private static void stop(Extractor.Monitor m) throws IOException { if (m != null && m.cancelled()) throw new Extractor.Cancelled(); }

    private static void systems(Disk d, List<Point> out) {
        for (Volume v : d.volumes) if (v.system != null) out.add(new Point(0, Lang.t("Partition ") + v.name + Lang.t(" : ") + v.system + ".", null, Tool.NONE, v));
    }

    /** The partition table itself: a damaged copy, or a disk enlarged since it was written. */
    private static void table(Disk d, List<Point> out) {
        for (String n : d.notes)
            if (n.equals(Disk.gptRescued()) || n.equals(Disk.gptErased()) || n.equals(Disk.gptDoubtful()))
                out.add(new Point(2, n + ".", Lang.t("Le contenu se lit quand même ; « Réparer le disque » réécrit une table correcte."), Tool.REPAIR, null));
        try {
            for (int s : new int[] { 512, 4096 }) {
                byte[] h = d.image.read(s, 512);
                if (!Bin.latin1(h, 0, 8).equals("EFI PART")) continue;
                long last = d.image.size() / s - 1, other = Bin.u64(h, 32);
                if (other < last && other > 0)
                    out.add(new Point(1, Lang.t("La copie de secours de la table GPT n'est pas à la fin du disque : le disque a été agrandi de ") + Bin.size((last - other) * s)
                            + Lang.t(" après son partitionnement."), Lang.t("La place gagnée est inutilisée tant qu'une partition n'est pas agrandie."), Tool.NONE, null));
                break;
            }
        } catch (IOException e) {
            out.add(new Point(2, Lang.t("Le début du disque ne se lit pas : ") + e.getMessage(), null, Tool.NONE, null));
        }
    }

    /** Adds what there is to say about a volume; returns true if its contents cannot be read. */
    private static boolean volume(Disk d, Volume v, List<Point> out) {
        String name = Lang.t("Partition ") + v.name;
        if (Disk.locked(v)) {
            String no = Disk.unlockRefusal(v);
            out.add(new Point(1, name + Lang.t(" : chiffrée (") + v.fs.typeName() + ").", no != null ? Lang.t("Impossible à déverrouiller ici : ") + no + "."
                    : Lang.t("La déverrouiller avec son mot de passe ou sa clé pour lire son contenu."), no != null ? Tool.NONE : Tool.UNLOCK, v));
            return false;
        }
        if (v.fs == null) {
            if (v.kind.equals(Lang.t("données non reconnues"))) return true;
            if (v.kind.endsWith(Lang.t("(non reconnu)"))) {
                boolean empty = empty(d, v);
                out.add(new Point(empty ? 0 : 2, name + Lang.t(" : ") + v.kind + (empty ? Lang.t(", jamais formatée (vide).") : "."), empty ? null
                        : Lang.t("Son début est peut-être endommagé : la recherche des partitions perdues sait utiliser les copies de secours."),
                        empty ? Tool.NONE : Tool.PARTITIONS, v));
                return !empty;
            }
            return false;
        }
        try {
            v.fs.list(v.fs.root());
        } catch (IOException | RuntimeException e) {
            out.add(new Point(2, name + Lang.t(" : le dossier principal ne se lit pas (") + e.getMessage() + ").",
                    Lang.t("Essayer la recherche des fichiers effacés sur tout le disque."), Tool.DELETED, v));
            return true;
        }
        if (v.kind.endsWith(Lang.t(" (RAW : amorce de secours)")) || v.kind.endsWith(Lang.t(" (en-tête de secours)")))
            out.add(new Point(2, name + Lang.t(" : son secteur de démarrage est détruit, sa copie de secours est utilisée. Windows ou macOS ne la montent plus."),
                    Lang.t("« Réparer le disque » peut remettre la copie en place."), Tool.REPAIR, v));
        String s = v.fs.state();
        if (!s.isEmpty() && !s.startsWith(Lang.t("propre")))
            out.add(new Point(1, name + Lang.t(" : ") + s + ".", Lang.t("Les fichiers se lisent ; les dernières écritures avant l'arrêt peuvent manquer."), Tool.REPAIR, v));
        return false;
    }

    /** True when the start of an unreadable partition holds only zeros: it was never formatted. */
    private static boolean empty(Disk d, Volume v) {
        try {
            byte[] b = (v.own != null ? v.own : d.image).read(v.own != null ? 0 : v.startByte, (int) Math.min(v.sizeBytes, 1 << 20));
            for (byte x : b) if (x != 0) return false;
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Looks for partitions missing from the table, in the areas no partition covers, when that can be done quickly. */
    private static void lost(Disk d, boolean nothing, List<Point> out, final Extractor.Monitor m) throws IOException {
        long gap = d.image.size();
        for (Volume v : d.volumes) if (v.fs != null && v.own == null && v.startByte > 0) gap -= v.sizeBytes;
        if (gap < (8L << 20) && !nothing) return;
        for (Volume v : d.volumes) if (v.startByte == 0 && v.fs != null) return;   // a volume without a table
        if (gap > (d.isDevice() ? 16L << 30 : 256L << 30)) {
            out.add(new Point(1, Bin.size(gap) + Lang.t(" du disque ne sont dans aucune partition lisible."),
                    Lang.t("Une ancienne partition peut s'y trouver : lancer la recherche des partitions perdues."), Tool.PARTITIONS, null));
            return;
        }
        if (m != null) m.progress(0, 0, Lang.t("Recherche rapide des partitions perdues"));
        List<PartitionFinder.Hit> hits = PartitionFinder.search(d, false, new PartitionFinder.Monitor() {
            @Override public boolean cancelled() { return m != null && m.cancelled(); }

            @Override public void progress(long done, long total, int found) { }
        });
        stop(m);
        for (int i = 0; i < hits.size(); i++) {
            PartitionFinder.Hit h = hits.get(i);
            boolean last = i == hits.size() - 1;
            out.add(new Point(2, Lang.t("Partition perdue trouvée : ") + h.volumes.get(0).kind + ", " + Bin.size(h.bytes) + Lang.t(", au secteur ") + h.start / 512 + ".",
                    !last ? null : i == 0 ? Lang.t("La recherche des partitions perdues l'ajoute à la liste et permet d'en extraire les fichiers.")
                            : Lang.t("La recherche des partitions perdues les ajoute à la liste et permet d'en extraire les fichiers."), last ? Tool.PARTITIONS : Tool.NONE, null));
        }
    }

    /** True when no file of the disk can be reached and no password would change that. */
    static boolean nothingReadable(Disk d) {
        for (Volume v : d.volumes) if (v.fs != null) return false;
        return true;
    }

    /** The report as text, for the command line or to be copied. */
    static String text(List<Point> points) {
        String[] mark = { "  ", "! ", "!!" };
        StringBuilder s = new StringBuilder();
        for (Point p : points) {
            s.append(mark[p.level]).append(' ').append(p.text).append('\n');
            if (p.advice != null) s.append("     ").append(p.advice).append('\n');
        }
        return s.toString();
    }
}

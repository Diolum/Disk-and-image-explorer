package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** The commands that examine disks: compare, search the contents, measure the room taken, unmount. */
final class Commands {
    private Commands() { }

    private static boolean quick, bytes, matchCase, raw, duplicates;
    private static String name;
    /** Extra attempts on the bad sectors of a failing disk. */
    private static int tries = 3;

    private static final List<String> FLAGS = Arrays.asList("--rapide", "--octets", "--casse", "--brut", "--doublons");

    /** True when this argument is an option of these commands; it is remembered. */
    static boolean option(String[] args, int i) {
        String o = args[i];
        if (o.equals("--essais") && i + 1 < args.length && args[i + 1].matches("\\d{1,3}")) {
            tries = Integer.parseInt(args[i + 1]);
            return true;
        }
        if (o.equals("--nom") && i + 1 < args.length) {
            name = args[i + 1];
            return true;
        }
        if (!FLAGS.contains(o)) return false;
        if (o.equals("--rapide")) quick = true;
        if (o.equals("--octets")) bytes = true;
        if (o.equals("--casse")) matchCase = true;
        if (o.equals("--brut")) raw = true;
        if (o.equals("--doublons")) duplicates = true;
        return true;
    }

    /** Number of arguments an option takes up, itself included. */
    static int width(String option) { return option.equals("--nom") || option.equals("--essais") ? 2 : 1; }

    /** Runs one of these commands; false if it is none of them. */
    static boolean run(String cmd, List<String> a, String out, String part) throws IOException {
        if (cmd.equals("comparer") && a.size() >= 2 && a.size() <= 4)
            compare(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : part, a.size() > 3 ? a.get(3) : a.size() > 2 ? a.get(2) : part, out);
        else if (cmd.equals("chercher") && a.size() >= 2 && a.size() <= 4)
            search(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : part, a.size() > 3 ? a.get(3) : "/");
        else if (cmd.equals("place") && !a.isEmpty() && a.size() <= 3) space(a.get(0), a.size() > 1 ? a.get(1) : part, a.size() > 2 ? a.get(2) : "/");
        else if (cmd.equals("controler") && a.size() >= 1 && a.size() <= 3) integrity(a.get(0), a.size() > 1 ? a.get(1) : part, a.size() > 2 ? a.get(2) : "/", out);
        else if (cmd.equals("sauver") && a.size() == 2) rescue(a.get(0), a.get(1));
        else if (cmd.equals("ecrire") && a.size() == 2) write(a.get(0), a.get(1));
        else if (cmd.equals("versions") && a.size() == 1) versions(a.get(0));
        else if (cmd.equals("demonter") && a.size() == 1) unmount(a.get(0));
        else return false;
        return true;
    }

    private static void compare(String one, String two, String partOne, String partTwo, String out) throws IOException {
        Disk a = Main.open(one);
        try {
            Disk b = Main.open(two);
            try {
                Volume va = partOne == null ? null : Main.volume(a, partOne), vb = partTwo == null ? null : Main.volume(b, partTwo);
                Compare c = Compare.run(a, va, b, vb, !quick, new Main.Console());
                for (String n : c.notes) System.out.println(n);
                System.out.println();
                for (Compare.Item i : c.items)
                    System.out.println(mark(i.kind) + " " + i.volume() + ":" + i.path() + (i.detail.isEmpty() ? "" : "  (" + i.detail + ")"));
                if (!c.items.isEmpty()) System.out.println();
                System.out.println(c.summary());
                if (out != null) Files.write(new File(out).toPath(), c.csv().getBytes(StandardCharsets.UTF_8));
                if (!c.items.isEmpty()) {
                    System.out.flush();
                    System.exit(1);
                }
            } finally {
                b.close();
            }
        } finally {
            a.close();
        }
    }

    private static String mark(Compare.Kind k) {
        return k == Compare.Kind.ONLY_A ? "-" : k == Compare.Kind.ONLY_B ? "+" : k == Compare.Kind.CHANGED ? "*" : k == Compare.Kind.MOVED ? ">" : "!";
    }

    private static void search(String image, String what, String part, String path) throws IOException {
        Matcher x = bytes ? Matcher.hex(what) : Matcher.text(what, matchCase);
        Pattern names = name == null ? null : Gui.glob(name);
        Disk d = Main.open(image);
        try {
            ContentSearch s = new ContentSearch(x, names, new Main.Console(), new ContentSearch.Listener() {
                @Override public void found(ContentSearch.Hit h) {
                    System.out.println(h.where() + (h.entry == null ? " @ " + h.offset : h.count > 1 ? " (" + h.count + ")" : "") + "\t" + h.text().trim());
                }
            });
            if (raw) s.raw(d, part == null ? null : any(d, part));
            else if (part != null) {
                Disk.Target t = Main.find(d, Main.volume(d, part), path);
                s.files(t.vol, t.entry);
            } else for (Volume v : MountTree.mountable(d)) s.files(v, v.fs.root());
            System.err.println(s.summary());
        } finally {
            d.close();
        }
    }

    private static Volume any(Disk d, String part) throws IOException {
        Volume v = d.volume(part);
        if (v == null) throw new IOException(Lang.t("Partition inconnue : ") + part);
        return v;
    }

    private static void space(String image, String part, String path) throws IOException {
        Disk d = Main.open(image);
        try {
            Extractor.Monitor m = new Main.Console();
            List<Usage.Node> roots = new ArrayList<Usage.Node>();
            if (part != null) {
                Disk.Target t = Main.find(d, Main.volume(d, part), path);
                roots.add(Usage.measure(t.vol, t.entry, m));
            } else for (Volume v : MountTree.mountable(d)) roots.add(Usage.measure(v, v.fs.root(), m));
            if (duplicates) {
                List<Usage.Group> l = Usage.duplicates(roots, 1, m);
                long lost = 0;
                for (Usage.Group g : l) {
                    lost += g.wasted();
                    System.out.println(Bin.size(g.size) + " x " + g.files.size());
                    for (Usage.Node n : g.files) System.out.println("    " + n.volume.name + ":" + n.entry.path);
                }
                System.out.println(l.size() + (l.size() > 1 ? Lang.t(" groupes de fichiers identiques, ") : Lang.t(" groupe de fichiers identiques, ")) + Bin.size(lost) + Lang.t(" occupés pour rien."));
                return;
            }
            for (Usage.Node r : roots) {
                System.out.println(r.volume.name + ":" + r.entry.path + "  " + Bin.size(r.bytes) + ", " + r.files + Lang.t(" fichiers, ") + r.folders + Lang.t(" dossiers"));
                for (Usage.Node c : r.children) System.out.printf("  %10s  %5.1f %%  %s%s%n", Bin.size(c.bytes), r.bytes == 0 ? 0.0 : 100.0 * c.bytes / r.bytes, c.entry.name, c.entry.isDir() ? "/" : "");
            }
        } finally {
            d.close();
        }
    }

    private static void versions(String image) throws IOException {
        Disk d = Main.open(image);
        try {
            int n = 0;
            for (Volume v : d.volumes) {
                if (!(v.fs instanceof NtfsFs)) continue;
                for (Volume w : Vss.versions(d, v)) {
                    System.out.println(String.format("%-12s %s", w.name, w.kind));
                    n++;
                }
            }
            System.out.println(n == 0 ? Lang.t("Aucune version précédente gardée par Windows sur ce disque.")
                    : Lang.t("L'option --versions, ajoutée à une commande, permet de les lire comme des partitions."));
        } finally {
            d.close();
        }
    }

    private static void integrity(String image, String part, String path, String out) throws IOException {
        Disk d = Main.open(image);
        try {
            final StringBuilder csv = new StringBuilder("\uFEFF").append(Lang.t("Résultat;Partition;Chemin;Taille;Détail")).append("\r\n");
            final int[] n = new int[Integrity.Verdict.values().length];
            Sorting.Listener to = new Sorting.Listener() {
                @Override public void checked(Volume v, Entry e, Integrity.Result r) {
                    n[r.verdict.ordinal()]++;
                    if (r.verdict != Integrity.Verdict.UNKNOWN) System.out.println(String.format("%-20s %s:%s  (%s)", Integrity.label(r.verdict), v.name, e.path, r.why));
                    csv.append(Compare.cell(Integrity.label(r.verdict))).append(';').append(Compare.cell(v.name)).append(';').append(Compare.cell(e.path)).append(';').append(e.size).append(';')
                            .append(Compare.cell(r.why)).append("\r\n");
                }
            };
            Extractor.Monitor m = new Main.Console();
            if (part != null) {
                Disk.Target t = Main.find(d, Main.volume(d, part), path);
                Sorting.run(t.vol, t.entry, m, to);
            } else for (Volume v : MountTree.mountable(d)) Sorting.run(v, v.fs.root(), m, to);
            System.err.println(Sorting.summary(n));
            if (out != null) Files.write(new File(out).toPath(), csv.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            d.close();
        }
    }

    private static void rescue(String source, String dest) throws IOException {
        File f = new File(source), to = new File(dest);
        if (to.exists() && !Rescue.started(to)) throw new IOException(Lang.t("ce fichier existe déjà et n'est pas une copie à reprendre : ") + to);
        if (to.getAbsoluteFile().equals(f.getAbsoluteFile())) throw new IOException(Lang.t("la destination est la source"));
        DiskImage src = DiskImage.open(f);
        final Rescue[] r = new Rescue[1];
        final long[] last = new long[1];
        r[0] = new Rescue(src, src instanceof PhysicalDisks.Device ? ((PhysicalDisks.Device) src).info.sector : 512, to, null, new Rescue.Listener() {
            @Override public void progress(String phase, long pos) {
                long now = System.currentTimeMillis();
                if (now - last[0] < 1000) return;
                last[0] = now;
                System.err.println(phase + Lang.t(" : ") + r[0].summary());
            }
        });
        if (r[0].resumed) System.err.println(Lang.t("Reprise de la copie commencée : ") + r[0].summary());
        try {
            r[0].run(tries);
        } finally {
            System.out.println(r[0].summary());
            r[0].close();
        }
        for (long[] b : r[0].bad()) System.out.println(Lang.t("illisible : ") + b[1] + Lang.t(" octets à partir de ") + b[0]);
    }

    /** Without the confirmation, only says what would happen. */
    private static void write(String image, String disk) throws IOException {
        File f = new File(image);
        DiskImage src = DiskImage.open(f);
        try {
            PhysicalDisks.Info i = find(disk);
            DiskWriter w = new DiskWriter(src, f, i);
            List<String> places = Mounts.list().get(i.path);
            String no = DiskWriter.refusal(i, places, f, w.bytes);
            if (no != null) throw new IOException(no);
            System.out.println(Lang.t("Image  : ") + f.getName() + ", " + src.description() + ", " + Bin.size(src.size()));
            System.out.println(Lang.t("Disque : ") + i.path + ", " + i.label() + ", " + i.detail + (places == null ? "" : Lang.t(", monté : ") + Mounts.text(places)));
            System.out.println(Lang.t("TOUT CE QUE CONTIENT CE DISQUE SERA EFFACÉ, sans retour possible."));
            String c = Main.confirm();
            if (c == null || !c.equals(DiskWriter.token(i)) && !c.equals(i.path) && !c.equals(disk)) {
                System.out.println(Lang.t("Rien n'a été écrit. Pour confirmer : --confirmer ") + DiskWriter.token(i));
                if (c != null) System.exit(1);
                return;
            }
            if (w.run(Main.verifying(), new Main.Console())) System.out.println(Lang.t("Image écrite sur ") + i.path + (Main.verifying() ? Lang.t(", relue et vérifiée.") : "."));
            else System.out.println(Lang.t("Mot de passe annulé."));
        } finally {
            src.close();
        }
    }

    private static PhysicalDisks.Info find(String path) throws IOException {
        for (PhysicalDisks.Info i : PhysicalDisks.list()) if (i.path.equalsIgnoreCase(path) || i.path.replace("/dev/r", "/dev/").equals(path) || DiskWriter.token(i).equalsIgnoreCase(path)) return i;
        throw new IOException(Lang.t("Disque introuvable : ") + path + Lang.t(" (la commande disques les énumère)"));
    }

    private static void unmount(String path) throws IOException {
        PhysicalDisks.Info found = find(path);
        List<String> places = Mounts.list().get(found.path);
        if (places == null || places.isEmpty()) {
            System.out.println(Lang.t("Aucune partition de ce disque n'est montée."));
            return;
        }
        Mounts.unmount(found, places);
        System.out.println(Lang.t("Démonté : ") + Mounts.text(places));
    }
}

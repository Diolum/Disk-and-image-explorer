package fr.diolum.diskimage;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** Entry point: graphical interface with no argument, command line otherwise. */
public final class Main {
    public static final String NAME = "DiskImage Explorer";
    public static final String VERSION = "1.0";

    private Main() { }

    public static void main(String[] args) {
        args = english(Lang.fromArgs(args));
        if (args.length == 0) {
            Gui.launch(null, null);
            return;
        }
        String cmd = args[0].toLowerCase();
        List<String> a = new ArrayList<String>();
        boolean noLinks = false, md5 = false, replace = false, all = false, deep = false;
        String out = null, format = null, part = null;
        boolean skipFree = false;
        verify = true;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--sans-liens")) noLinks = true;
            else if (args[i].equals("--md5")) md5 = true;
            else if (args[i].equals("--remplacer")) replace = true;
            else if (args[i].equals("--sortie") && i + 1 < args.length) out = args[++i];
            else if (args[i].equals("--tout")) all = true;
            else if (args[i].equals("--format") && i + 1 < args.length) format = args[++i].toLowerCase();
            else if (args[i].equals("--partition") && i + 1 < args.length) part = args[++i];
            else if (args[i].equals("--sans-espace-libre")) skipFree = true;
            else if (args[i].equals("--sans-verification")) verify = false;
            else if (args[i].equals("--mot-de-passe") && i + 1 < args.length) password = args[++i].toCharArray();
            else if (args[i].equals("--demander-mot-de-passe")) askPassword = true;
            else if ((args[i].equals("--cle-bek") || args[i].equals("--fichier-cle")) && i + 1 < args.length) keyFile = new File(args[++i]);
            else if (args[i].equals("--approfondi")) deep = lostDeep = true;
            else if (args[i].equals("--partitions-perdues")) lost = true;
            else if (args[i].equals("--versions")) versions = true;
            else if (args[i].equals("--avec") && i + 1 < args.length) {
                if (with == null) with = new ArrayList<File>();
                with.add(new File(args[++i]));
            }
            else if (args[i].equals("--confirmer") && i + 1 < args.length) confirm = args[++i];
            else if (args[i].equals("--sauvegarde") && i + 1 < args.length) backupFile = args[++i];
            else if (args[i].equals("--taille") && i + 1 < args.length) growSize = args[++i];
            else if (args[i].equals("--agrandir-partition")) growPartition = true;
            else if (Commands.option(args, i)) i += Commands.width(args[i]) - 1;
            else a.add(args[i]);
        }
        Unpack.progress = new Unpack.Progress() {
            private int last;

            @Override public void unpacking(String name, int thousandths, long bytes) {
                if (thousandths / 100 == last) return;
                last = thousandths / 100;
                System.err.println(Lang.t("Décompression de ") + name + Lang.t(" : ") + last * 10 + " %, " + Bin.size(bytes));
            }

            @Override public boolean cancelled() { return false; }
        };
        try {
            if (cmd.equals("info") && a.size() == 1) info(a.get(0));
            else if (cmd.equals("ls") && a.size() >= 2) ls(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : "/");
            else if (cmd.equals("cat") && a.size() == 3) cat(a.get(0), a.get(1), a.get(2));
            else if (cmd.equals("liste") && a.size() >= 2) liste(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : null);
            else if ((cmd.equals("extraire") || cmd.equals("extract")) && a.size() >= 2)
                extract(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : null, a.size() > 3 ? a.get(3) : null, noLinks);
            else if (cmd.equals("diagnostic") && a.size() == 1) diagnostic(a.get(0));
            else if (cmd.equals("monter") && a.size() >= 1) mount(a.get(0), a.size() > 1 ? a.get(1) : null);
            else if ((cmd.equals("verifier") || cmd.equals("check")) && a.size() >= 1)
                verify(a.get(0), a.size() > 1 ? a.get(1) : null, md5);
            else if (cmd.equals("ajouter") && a.size() >= 4) edit(cmd, a, out, replace);
            else if ((cmd.equals("nouveau-dossier") || cmd.equals("supprimer")) && a.size() == 3) edit(cmd, a, out, replace);
            else if (cmd.equals("renommer") && a.size() == 4) edit(cmd, a, out, replace);
            else if (cmd.equals("enregistrer-sous") && a.size() == 2) edit(cmd, a, a.get(1), replace);
            else if ((cmd.equals("disques") || cmd.equals("disks")) && a.isEmpty()) disks();
            else if ((cmd.equals("outils") || cmd.equals("tools")) && a.isEmpty()) System.out.print(Tools.report());
            else if (cmd.equals("partitions") && a.size() == 1) partitions(a.get(0), deep);
            else if ((cmd.equals("image") || cmd.equals("convertir")) && a.size() == 2) image(a.get(0), a.get(1), format, part, skipFree, verify);
            else if (cmd.equals("recuperer") && a.size() >= 2) recover(a.get(0), a.get(1), a.size() > 2 ? a.get(2) : null, all);
            else if ((cmd.equals("reparer") || cmd.equals("repair")) && a.size() == 1) repair(a.get(0), out);
            else if ((cmd.equals("restaurer") || cmd.equals("restore")) && a.size() == 1) restoreBackup(a.get(0));
            else if ((cmd.equals("agrandir") || cmd.equals("grow")) && a.size() == 2 && growSize != null) grow(a.get(0), a.get(1), format);
            else if (Commands.run(cmd, a, out, part)) { /* done */ }
            else if (args.length <= 2 && (new File(args[0]).isFile() || new File(args[0]).isDirectory()
                    || PhysicalDisks.isDevice(new File(args[0])))) Gui.launch(new File(args[0]), args.length == 2 ? args[1] : null);
            else usage();
        } catch (IOException e) {
            System.err.println(Lang.t("Erreur : ") + e.getMessage());
            System.exit(1);
        }
    }

    /** English names of the commands and options, and the French name they stand for. */
    private static final String[][] ENGLISH = {
        { "list", "liste" }, { "extract", "extraire" }, { "verify", "verifier" }, { "diagnose", "diagnostic" }, { "mount", "monter" }, { "recover", "recuperer" }, { "convert", "convertir" },
        { "add", "ajouter" }, { "mkdir", "nouveau-dossier" }, { "delete", "supprimer" }, { "rename", "renommer" },
        { "save-as", "enregistrer-sous" }, { "disks", "disques" }, { "tools", "outils" },
        { "--no-links", "--sans-liens" }, { "--replace", "--remplacer" }, { "--output", "--sortie" }, { "--all", "--tout" },
        { "--no-free-space", "--sans-espace-libre" }, { "--no-verify", "--sans-verification" }, { "--password", "--mot-de-passe" },
        { "--ask-password", "--demander-mot-de-passe" }, { "--bek-key", "--cle-bek" }, { "--key-file", "--fichier-cle" }, { "--deep", "--approfondi" },
        { "--lost-partitions", "--partitions-perdues" },
        { "repair", "reparer" }, { "restore", "restaurer" }, { "--confirm", "--confirmer" }, { "--backup", "--sauvegarde" },
        { "compare", "comparer" }, { "search", "chercher" }, { "space", "place" }, { "unmount", "demonter" },
        { "--quick", "--rapide" }, { "--bytes", "--octets" }, { "--match-case", "--casse" }, { "--name", "--nom" }, { "--raw", "--brut" }, { "--duplicates", "--doublons" },
        { "test", "controler" }, { "--with", "--avec" }, { "write", "ecrire" }, { "rescue", "sauver" }, { "--retries", "--essais" },
        { "grow", "agrandir" }, { "--size", "--taille" }, { "--grow-partition", "--agrandir-partition" },
    };

    /** Replaces the English names of commands and options with their French names: both are accepted. */
    private static String[] english(String[] args) {
        String[] out = args.clone();
        for (int i = 0; i < out.length; i++) {
            for (String[] e : ENGLISH) {
                boolean option = e[0].startsWith("--");
                if (option ? out[i].equals(e[0]) : i == 0 && out[i].equalsIgnoreCase(e[0])) out[i] = e[1];
            }
        }
        return out;
    }

    /** With --partitions-perdues: every command opens the disk then adds the lost partitions to it (quick search). */
    private static boolean lost, lostDeep;
    /** With --versions: the former states that Windows kept of its volumes are added to the partitions. */
    private static boolean versions;
    /** With --avec, once per image: the other disks of a RAID or of a volume spread over several disks. */
    private static List<File> with;
    /** Password of the encrypted volumes (--mot-de-passe), or asked for at the keyboard (--demander-mot-de-passe). */
    private static char[] password;
    private static boolean askPassword;
    /** BitLocker key file (--cle-bek). */
    private static File keyFile;
    /** With "reparer": the disk's path typed again to confirm the write (--confirmer), and where to save the backup image (--sauvegarde). */
    private static String confirm, backupFile;
    private static boolean verify;

    static String confirm() { return confirm; }

    /** false with --sans-verification. */
    static boolean verifying() { return verify; }

    /** With "agrandir": the new size (--taille) and whether the last partition is enlarged too (--agrandir-partition). */
    private static String growSize;
    private static boolean growPartition;

    /** Opens an image or a disk for a command. */
    static Disk open(String image) throws IOException {
        Secret.give(password);
        Disk d;
        try {
            d = new Disk(Inner.locate(image), with);
        } catch (Secret.Needed e) {
            if (e.refused || !askPassword || System.console() == null) throw e;
            char[] typed = System.console().readPassword("%s ", e.getMessage() + Lang.t(" Mot de passe :"));
            Secret.give(typed);
            java.util.Arrays.fill(typed, '\0');
            d = new Disk(Inner.locate(image), with);
        }
        if (lost) for (PartitionFinder.Hit h : PartitionFinder.search(d, lostDeep, null)) d.adopt(h.volumes, null);
        unlock(d);
        if (versions) for (Volume v : new ArrayList<Volume>(d.volumes)) if (v.fs instanceof NtfsFs) d.adopt(Vss.versions(d, v), null);
        return d;
    }

    /** Copies a disk, an image or one of their partitions to a new image, in the requested format. */
    private static void image(String source, String dest, String format, String part, boolean skipFree, boolean verify) throws IOException {
        File out = new File(dest);
        if (format == null) format = Imager.formatOf(out);
        boolean known = false;
        for (String[] f : Imager.FORMATS) if (f[0].equals(format)) known = true;
        if (!known) throw new IOException(Lang.t("format inconnu : donner un fichier .vmdk, .vhd, .vdi, .qcow2, .vhdx, .img, .img.gz, .E01 ou .001, ou l'option --format"));
        if (out.getAbsoluteFile().equals(new File(source).getAbsoluteFile())) throw new IOException(Lang.t("la destination est la source"));
        Disk d = open(source);
        try {
            Volume v = part == null ? null : d.volume(part);
            if (part != null && v == null) throw new IOException(Lang.t("Partition inconnue : ") + part);
            if (v != null && Disk.locked(v) && (password != null || askPassword || keyFile != null))
                throw new IOException(Lang.t("le volume ") + v.name + Lang.t(" est resté verrouillé : son image serait encore chiffrée. Corriger le mot ")
                        + Lang.t("de passe ou la clé, ou retirer l'option pour copier le volume chiffré tel quel"));
            List<String> notes = new ArrayList<String>();
            String remark = Disk.imageRemark(v);
            if (remark != null) notes.add("Partition " + v.name + " " + remark);
            final long total = (v == null ? d.image.size() : v.sizeBytes) * (verify ? 2 : 1);
            System.out.println(Lang.t("Source : ") + (v == null ? d.displayName() + Lang.t(", disque entier") : "partition " + v.label()));
            Imager.Result r = Imager.create(d, v, skipFree, format, verify, out, new Extractor.Monitor() {
                private long last;

                @Override public void progress(long files, long bytes, String current) {
                    long now = System.currentTimeMillis();
                    if (now - last < 2000 || total <= 0) return;
                    last = now;
                    System.err.printf(Lang.t("\r%s : %d %%   "), current, bytes * 100 / total);
                }

                @Override public boolean cancelled() { return false; }

                @Override public void message(String text) { }
            }, notes);
            System.err.print("\r                                                                      \r");
            for (String n : notes) System.out.println(n);
            System.out.println(out.getPath() + Lang.t(" : ") + r.summary());
            System.out.println(Lang.t("MD5 du contenu : ") + r.md5 + Lang.t(", durée : ") + r.millis / 1000 + " s");
        } finally {
            d.close();
        }
    }

    /** Unlocks the encrypted volumes of the disk with the password given as an option or asked for at the keyboard. */
    private static void unlock(Disk d) {
        for (Volume v : new ArrayList<Volume>(d.volumes)) {
            if (!Disk.locked(v)) continue;
            if (keyFile != null && Disk.offersKeyFile(v)) {
                try {
                    d.unlock(v, keyFile);
                    System.err.println("Volume " + v.name + Lang.t(" déverrouillé."));
                    continue;
                } catch (IOException e) {
                    System.err.println("Volume " + v.name + Lang.t(" : ") + e.getMessage());
                }
            }
            char[] pw = password;
            if (pw == null && askPassword && System.console() != null) {
                String hint = Disk.passwordHint(v);
                pw = System.console().readPassword(Lang.t("Volume %s. %s%s%nSaisie : "), v.label(), Disk.unlockPrompt(v), hint == null ? "" : " " + hint);
            }
            if (pw == null) continue;
            try {
                d.unlock(v, pw);
                System.err.println("Volume " + v.name + Lang.t(" déverrouillé."));
            } catch (IOException e) {
                System.err.println("Volume " + v.name + Lang.t(" : ") + e.getMessage());
            } finally {
                if (pw != password) java.util.Arrays.fill(pw, '\0');   // what was typed at the keyboard does not stay in memory
            }
        }
    }

    /** The disk's partitions, then a search for those missing from the table. */
    private static void partitions(String image, boolean deep) throws IOException {
        Disk d = new Disk(new File(image));
        try {
            System.out.println(Lang.t("Partitions connues :"));
            for (Volume v : d.volumes)
                System.out.printf(Lang.t("  %-10s secteur %-11d %10s  %s %s%n"), v.name, v.startByte / 512, Bin.size(v.sizeBytes), v.kind, v.where());
            System.out.println(Lang.t("Recherche ") + (deep ? Lang.t("approfondie (tous les secteurs)") : Lang.t("rapide (débuts de partition habituels)")) + "...");
            long t = System.currentTimeMillis();
            List<PartitionFinder.Hit> hits = PartitionFinder.search(d, deep, null);
            if (hits.isEmpty()) System.out.println(Lang.t("Aucune partition perdue trouvée."));
            else System.out.println(Lang.t("Partitions perdues retrouvées :"));
            for (PartitionFinder.Hit h : hits) {
                for (Volume v : h.volumes)
                    System.out.printf(Lang.t("  %-10s secteur %-11d %10s  %s %s%n"), v.name, h.start / 512, Bin.size(v.sizeBytes), v.kind, v.where());
                if (h.remark != null) System.out.println("             " + h.remark);
            }
            if (PartitionFinder.lastUnreadable > 0) System.out.println(PartitionFinder.lastUnreadable + Lang.t(" zones illisibles ignorées"));
            System.out.println(Lang.t("Durée : ") + (System.currentTimeMillis() - t) / 1000 + Lang.t(" s. Pour les utiliser : ajouter --partitions-perdues")
                    + Lang.t(" aux commandes ls, extraire, liste..."));
        } finally {
            d.close();
        }
    }

    /** Shows the repairs that apply to a computer disk, and performs them with --confirmer. */
    private static void repair(String image, String out) throws IOException {
        Disk d = open(image);
        try {
            Repair r = Repair.plan(d);
            if (r == null) {
                boolean mightHelp = false;
                for (Volume v : d.volumes) if (v.fs == null) mightHelp = true;
                if (mightHelp && !lost)
                    System.out.println(Lang.t("Rien à réparer pour l'instant. Si le disque est abîmé, ajoutez --partitions-perdues")
                            + Lang.t(" (ou --partitions-perdues --approfondi) pour retrouver les partitions, puis relancez : les amorces")
                            + Lang.t(" détruites et les tables effacées ne sont réparables qu'après cette recherche."));
                else
                    System.out.println(Lang.t("Rien à réparer : la table de partitions et les amorces semblent intactes."));
                return;
            }
            System.out.println(Lang.t("Réparations proposées pour ") + d.displayName() + " (" + r.devicePath + ") :");
            int i = 1;
            for (Repair.Op o : r.ops) {
                System.out.println("  " + (i++) + ". " + o.title);
                if (o.detail != null && !o.detail.isEmpty()) System.out.println("       " + o.detail);
            }
            System.out.println();
            if (r.toDevice) {
                System.out.println(Lang.t("ATTENTION : écrire sur un disque est IRRÉVERSIBLE et peut détruire des données."));
                System.out.println(Lang.t("  - les partitions du disque sont démontées avant l'écriture ;"));
                System.out.println(Lang.t("  - une image de secours des secteurs écrasés est enregistrée avant toute écriture ;"));
                if (r.hasIrreversible())
                    System.out.println(Lang.t("  - une vérification du système de fichiers ne peut PAS être annulée par l'image de secours."));
            } else {
                System.out.println(Lang.t("ATTENTION : la réparation modifie le fichier image ; gardez-en une copie, ou utilisez --sortie pour écrire dans une nouvelle image."));
                System.out.println(Lang.t("  - une image de secours des secteurs écrasés est enregistrée avant toute écriture ;"));
            }
            System.out.println();
            boolean ok = confirm != null && (confirm.equals(r.devicePath) || confirm.equals(image) || confirm.equals(d.displayName())
                    || confirm.equals(new File(r.devicePath).getName()));
            if (!ok) {
                System.out.println(Lang.t("Pour confirmer, relancez avec : reparer ") + image + Lang.t(" --confirmer ") + r.devicePath
                        + (r.toDevice ? Lang.t(" [--sauvegarde <fichier>]") : Lang.t(" [--sortie nouvelle_image] [--sauvegarde <fichier>]")));
                return;
            }
            Repair.Log log = new Repair.Log() {
                @Override public void step(String message) { System.out.println(message); }

                @Override public boolean cancelled() { return false; }
            };
            if (r.toDevice) {
                File bk = new File(backupFile != null ? backupFile
                        : "secours_" + new File(r.devicePath).getName() + "_" + System.currentTimeMillis() + ".bin");
                r.apply(bk, log);
                System.out.println(Lang.t("Réparation terminée. Image de secours : ") + bk.getPath()
                        + Lang.t(" (pour revenir en arrière : restaurer ") + bk.getPath() + ")");
            } else {
                File saveAs = out != null ? new File(out) : null;
                if (saveAs == null && r.imageSaveRefusal() != null)
                    throw new IOException(Lang.t("cette image ne peut pas être modifiée sur place (") + r.imageSaveRefusal()
                            + Lang.t(") : ajoutez --sortie nouvelle_image.img ou .vmdk"));
                File bk = saveAs == null ? new File(backupFile != null ? backupFile
                        : "secours_" + new File(image).getName() + "_" + System.currentTimeMillis() + ".bin") : null;
                r.applyToImage(bk, saveAs, log);
                System.out.println(Lang.t("Réparation terminée.")
                        + (saveAs != null ? Lang.t(" Nouvelle image : ") + saveAs.getPath()
                                : Lang.t(" Image de secours : ") + bk.getPath() + Lang.t(" (pour revenir en arrière : restaurer ") + bk.getPath() + ")"));
            }
        } finally {
            d.close();
        }
    }

    /** Writes an enlarged copy of an image (VDI, VMDK, VHD, IMG), with the last partition enlarged on request. */
    private static void grow(String image, String out, String format) throws IOException {
        File o = new File(out);
        if (o.exists()) throw new IOException(Lang.t("le fichier existe déjà : ") + out);
        Disk d = open(image);
        try {
            Grow.Plan p = Grow.plan(d);
            if (p.blocking != null) throw new IOException(p.blocking);
            long size = Grow.parseSize(growSize);
            String fmt = format != null ? format : Imager.formatOf(o);
            if (fmt == null) fmt = Imager.formatOf(new File(image)) != null ? Imager.formatOf(new File(image)) : "vmdk";
            if (growPartition && !p.canGrowPartition()) throw new IOException(p.refusal != null ? p.refusal : Lang.t("aucune partition à agrandir"));
            if (!growPartition && p.canGrowPartition())
                System.out.println(Lang.t("La partition ") + p.last.name + Lang.t(" peut être agrandie avec --agrandir-partition."));
            if (!growPartition && p.refusal != null) System.out.println(p.refusal);
            System.out.println(Lang.t("Agrandissement de ") + Bin.size(p.oldSize) + Lang.t(" jusqu'à ") + Bin.size(size) + Lang.t(" vers ") + out + " (" + fmt + ")...");
            List<String> notes = new ArrayList<String>();
            Imager.Result r = Grow.apply(d, p, size, growPartition, fmt, o, null, notes);
            for (String n : notes) System.out.println(n);
            System.out.println(out + Lang.t(" : ") + r.summary());
        } finally {
            d.close();
        }
    }

    /** Writes a backup image (made by a repair) back to its disk. */
    private static void restoreBackup(String file) throws IOException {
        Repair.restore(new File(file), new Repair.Log() {
            @Override public void step(String message) { System.out.println(message); }

            @Override public boolean cancelled() { return false; }
        });
        System.out.println(Lang.t("Restauration terminée depuis ") + file);
    }

    /** What is on a disk, what is wrong with it, and what to do about it. */
    private static void diagnostic(String image) throws IOException {
        Disk d = open(image);
        try {
            System.out.println(Lang.t("Image : ") + d.image.description());
            System.out.print(Diagnostic.text(Diagnostic.run(d, null)));
        } finally {
            d.close();
        }
    }

    /** Mounts the disk, or one partition, in read-only mode; it stays mounted until Enter is pressed. */
    private static void mount(String image, String part) throws IOException {
        Disk d = open(image);
        try {
            List<Volume> l = MountTree.mountable(d);
            if (part != null) {
                Volume v = d.volume(part);
                if (v == null) throw new IOException(Lang.t("Partition inconnue : ") + part);
                if (v.fs == null || Disk.locked(v)) throw new IOException(Lang.t("Aucune partition lisible à monter."));
                l = java.util.Collections.singletonList(v);
            }
            final Object end = new Object();
            Mount m = new Mount(d, l, new Runnable() {
                @Override public void run() {
                    System.out.println(Lang.t("Disque démonté."));
                    System.exit(0);
                }
            });
            try {
                System.out.println(Lang.t("Disque monté en lecture seule : ") + m.place());
                if (PhysicalDisks.WINDOWS && Mount.windowsLimit() < Mount.WINDOWS_MOST)
                    System.out.println(Lang.t("Windows y refuse les fichiers de plus de ") + Bin.size(Mount.windowsLimit()) + Lang.t(" (la fenêtre du programme propose de lever cette limite)."));
                System.out.println(Lang.t("Appuyer sur Entrée pour le démonter."));
                // Started without a keyboard, it stays mounted until the program is stopped.
                if (System.in.read() < 0)
                    synchronized (end) {
                        end.wait();
                    }
            } catch (InterruptedException e) {
                // stopped: unmounted just below
            } finally {
                m.close();
            }
        } finally {
            d.close();
        }
    }

    /** Deleted-file search: free areas (or the whole disk with --tout, or one partition), copied to a folder. */
    private static void recover(String image, String outDir, String part, boolean all) throws IOException {
        Disk d = open(image);
        List<Carver.Zone> zones;
        List<String> notes = new ArrayList<String>();
        if (all) {
            zones = new ArrayList<Carver.Zone>();
            zones.add(new Carver.Zone(d.image, 0, d.image.size()));
        } else if (part != null) {
            zones = Carver.volumeZones(d.volume(part));
            if (zones == null) throw new IOException(Lang.t("espace libre inconnu pour cette partition (utiliser --tout)"));
        } else {
            zones = Carver.freeZones(d, notes);
        }
        for (String n : notes) System.out.println(n);
        long t = System.currentTimeMillis();
        File dir = new File(outDir);
        // First the files the file systems still describe, with their names; then the others, recognized by their contents.
        java.util.Map<DiskImage, List<Deleted.Item>> named = new java.util.IdentityHashMap<DiskImage, List<Deleted.Item>>();
        for (Volume v : d.volumes) {
            if ((part != null && v != d.volume(part)) || !Deleted.supported(v)) continue;
            List<Deleted.Item> found = Deleted.search(v.fs, null);
            if (found.isEmpty()) continue;
            named.put(v.fs.freeImage(), found);
            Volume w = new Volume(-1, 0, 0, new Deleted.Fs(found, v.name), "", v.name + "_" + Lang.t("avec leur nom"));
            Extractor x = new Extractor(d, new Console());
            x.extractEntries(w, w.fs.list(w.fs.root()), new File(dir, w.name));
            System.out.println(v.name + Lang.t(" : ") + found.size() + Lang.t(" fichiers effacés retrouvés avec leur nom, dont ") + ((Deleted.Fs) w.fs).whole()
                    + Lang.t(" a priori intacts"));
        }
        java.util.Set<String> fam = new java.util.HashSet<String>();
        for (String[] f : Carver.FAMILIES) fam.add(f[0]);
        Carver c = new Carver(fam);
        c.scan(zones, null);
        int n = 0;
        List<Carver.Found> others = c.results();
        for (java.util.Map.Entry<DiskImage, List<Deleted.Item>> e : named.entrySet()) others = Deleted.unnamed(others, e.getValue(), e.getKey());
        for (Carver.Found f : others) {
            File sub = new File(dir, f.ext);
            sub.mkdirs();
            java.io.OutputStream o = new java.io.BufferedOutputStream(new java.io.FileOutputStream(new File(sub, f.name())));
            try {
                byte[] buf = new byte[1 << 20];
                for (long p = 0; p < f.size; p += buf.length) {
                    int k = (int) Math.min(buf.length, f.size - p);
                    f.img.read(f.offset + p, buf, 0, k);
                    o.write(buf, 0, k);
                }
            } finally {
                o.close();
            }
            System.out.println(f.ext + "\t" + f.offset + "\t" + f.size + "\t" + f.name());
            n++;
        }
        if (c.unreadable > 0) System.out.println(c.unreadable + Lang.t(" zones illisibles ignorées"));
        System.out.println(n + Lang.t(" fichiers retrouvés en ") + (System.currentTimeMillis() - t) / 1000 + " s");
    }

    private static void disks() throws IOException {
        List<PhysicalDisks.Info> l = PhysicalDisks.list();
        if (l.isEmpty()) System.out.println(Lang.t("Aucun disque trouvé."));
        for (PhysicalDisks.Info i : l) System.out.printf("%-22s %10s  %s (%s)%n", i.path, Bin.size(i.size), i.name, i.detail);
    }

    private static void usage() {
        System.out.println(NAME + " " + VERSION + " (diolum.fr)");
        System.out.println(Lang.t("Explore, extrait et modifie les images de disque : disques virtuels (VMDK, OVA, VDI, VHD, VHDX,"));
        System.out.println(Lang.t("QCOW, QED, Parallels), images Apple (DMG, sparseimage, sparsebundle, ASIF), EnCase (E01), images brutes"));
        System.out.println(Lang.t("ou compressées (gz, xz, bz2, zst, zip), CD et DVD (ISO, NRG, BIN/CUE), et les disques de l'ordinateur"));
        System.out.println(Lang.t("(droits d'administrateur)."));
        System.out.println();
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar                              interface graphique"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar image [partition:/chemin]    interface graphique, image ouverte"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar info image                   partitions et systèmes trouvés"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar diagnostic image             problèmes du disque et ce qui peut être fait"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar ls image partition [chemin]  contenu d'un dossier"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar cat image partition chemin   contenu d'un fichier"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar liste image partition [fichier.csv]"));
        System.out.println(Lang.t("                                                             liste complète d'une partition"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar extraire image dossier [partition [chemin]] [--sans-liens]"));
        System.out.println(Lang.t("                                                             extraction (tout par défaut)"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar verifier image [partition]   relit tous les fichiers sans rien écrire"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar monter image [partition]     voir le disque dans le Finder ou l'Explorateur"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar comparer image1 image2 [partition1 [partition2]] [--rapide] [--sortie fichier.csv]"));
        System.out.println(Lang.t("                                                             fichiers ajoutés, supprimés, modifiés ou déplacés"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar chercher image texte [partition [dossier]] [--octets] [--casse] [--nom *.txt] [--brut]"));
        System.out.println(Lang.t("                                                             texte ou octets dans les fichiers, ou dans tout le"));
        System.out.println(Lang.t("                                                             disque avec --brut (fichiers effacés compris)"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar place image [partition [dossier]] [--doublons]"));
        System.out.println(Lang.t("                                                             ce qui occupe la place, fichiers en double"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar controler image [partition [dossier]] [--sortie fichier.csv]"));
        System.out.println(Lang.t("                                                             fichiers intacts et fichiers abîmés (photos, PDF,"));
        System.out.println(Lang.t("                                                             documents Office, archives, vidéos...)"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar versions image               versions précédentes gardées par Windows (points de"));
        System.out.println(Lang.t("                                                             restauration) ; --versions les ajoute aux autres commandes"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar sauver disque copie.img [--essais 3]"));
        System.out.println(Lang.t("                                                             copie d'un disque en mauvais état, les parties saines"));
        System.out.println(Lang.t("                                                             d'abord ; la même commande reprend une copie arrêtée"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar recuperer image dossier [partition] [--tout]"));
        System.out.println(Lang.t("                                                             fichiers effacés : avec leur nom (NTFS, FAT, exFAT, ext3, ext4),"));
        System.out.println(Lang.t("                                                             puis d'après leur contenu dans les zones libres"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar partitions image [--approfondi]"));
        System.out.println(Lang.t("                                                             partitions perdues (supprimées, table effacée ou"));
        System.out.println(Lang.t("                                                             endommagée) ; --partitions-perdues les ajoute aux"));
        System.out.println(Lang.t("                                                             autres commandes (ls, extraire, image...)"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar image source destination [--partition nom] [--format vmdk|vhd|vdi|qcow2|vhdx|img|img.gz|e01|001]"));
        System.out.println(Lang.t("                           [--sans-espace-libre] [--sans-verification]"));
        System.out.println(Lang.t("                                                             image d'un disque ou d'une partition, ou conversion"));
        System.out.println(Lang.t("                                                             d'une image (format d'après l'extension)"));
        System.out.println(Lang.t("  --demander-mot-de-passe, --mot-de-passe MOTDEPASSE ou --fichier-cle FICHIER, ajouté à une commande :"));
        System.out.println(Lang.t("                                                             déverrouille les volumes BitLocker, LUKS et APFS chiffrés"));
        System.out.println(Lang.t("                                                             (mot de passe ou clé de récupération de 48 chiffres)"));
        System.out.println(Lang.t("  --avec IMAGE, ajouté à une commande et répété pour chaque disque :"));
        System.out.println(Lang.t("                                                             les autres disques d'un RAID, d'un groupe LVM, d'un volume"));
        System.out.println(Lang.t("                                                             Btrfs ou ZFS ; sans lui, ils sont cherchés dans le dossier"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar disques                      disques de l'ordinateur (à ouvrir comme une image :"));
        System.out.println("                                                             /dev/rdisk2, \\\\.\\PhysicalDrive1, /dev/sdb)");
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar demonter disque              démonte les partitions d'un disque de l'ordinateur"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar outils                       éléments complémentaires absents et commandes pour les installer"));
        System.out.println();
        System.out.println(Lang.t("Réparation d'un disque de l'ordinateur ou d'une image (ÉCRITURE IRRÉVERSIBLE, voir le mode d'emploi) :"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar reparer disque_ou_image [--partitions-perdues]"));
        System.out.println(Lang.t("                                                             montre les réparations possibles (table, amorces, fsck)"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar reparer disque --confirmer disque [--sauvegarde fichier.bin]"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar reparer image --confirmer image [--sortie nouvelle_image] [--sauvegarde fichier.bin]"));
        System.out.println(Lang.t("                                                             effectue la réparation après une image de secours"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar restaurer fichier.bin        réécrit l'image de secours (annule)"));
        System.out.println();
        System.out.println(Lang.t("Écrire une image sur un disque (EFFACE TOUT CE QU'IL CONTIENT) :"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar ecrire image disque [--confirmer nom_du_disque] [--sans-verification]"));
        System.out.println(Lang.t("                                                             sans --confirmer, montre seulement ce qui serait fait"));
        System.out.println();
        System.out.println(Lang.t("Agrandir une image (VDI, VMDK, VHD, IMG), dans une nouvelle image :"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar agrandir image nouvelle_image --taille 40G [--agrandir-partition]"));
        System.out.println(Lang.t("                                                             --agrandir-partition agrandit aussi la dernière partition"));
        System.out.println();
        System.out.println(Lang.t("Modification (partitions FAT12, FAT16, FAT32, ext2, ext3, ext4) :"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar ajouter image partition dossier fichier... [--remplacer]"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar nouveau-dossier image partition chemin"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar supprimer image partition chemin"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar renommer image partition chemin nouveau_nom"));
        System.out.println(Lang.t("  java -jar DiskImageExplorer.jar enregistrer-sous image nouvelle_image.img|.vmdk"));
        System.out.println(Lang.t("Les modifications sont écrites dans l'image, ou dans une nouvelle image avec --sortie fichier.img|.vmdk."));
        System.out.println();
        System.out.println(Lang.t("Une image rangée dans une autre se désigne par image::partition:/chemin/de/l_image."));
        System.out.println(Lang.t("La partition se désigne par son nom (boot, root, u, p1, p2..., piste1, piste2...), son numéro de division SCO"));
        System.out.println(Lang.t("ou son étiquette."));
    }

    static Volume volume(Disk d, String name) throws IOException {
        Volume v = d.volume(name);
        if (v == null) throw new IOException(Lang.t("Partition inconnue : ") + name);
        if (!v.readable()) throw new IOException(Lang.t("La partition ") + v.name + Lang.t(" ne contient pas de système de fichiers lisible."));
        return v;
    }

    private static void info(String image) throws IOException {
        Disk d = open(image);
        try {
            for (String n : d.notes) System.out.println(n);
            System.out.println();
            System.out.println(String.format("%-4s %-8s %-32s %10s  %-20s %s", Lang.t("N°"), Lang.t("Nom"), "Type", Lang.t("Taille"),
                    Lang.t("Montage, étiquette"), Lang.t("État")));
            for (Volume v : d.volumes) {
                System.out.println(String.format("%-4s %-8s %-32s %10s  %-20s %s", v.index >= 0 ? String.valueOf(v.index) : "",
                        v.name, v.kind, Bin.size(v.sizeBytes), v.where(), v.fs == null ? "" : v.fs.state()));
            }
            boolean first = true;
            for (Volume v : d.volumes) {
                if (v.system == null) continue;
                if (first) System.out.println();
                first = false;
                System.out.println(v.name + Lang.t(" : ") + v.system);
            }
        } finally {
            d.close();
        }
    }

    static Disk.Target find(Disk d, Volume v, String path) throws IOException {
        Disk.Target t = d.locate(v, path, true);
        if (t == null) throw new IOException(Lang.t("Chemin introuvable : ") + path);
        return t;
    }

    private static void ls(String image, String part, String path) throws IOException {
        Disk d = open(image);
        try {
            Disk.Target t = find(d, volume(d, part), path);
            List<Entry> list = new ArrayList<Entry>();
            if (t.entry.isDir()) list.addAll(t.vol.fs.list(t.entry));
            else list.add(t.entry);
            for (Entry e : list) {
                System.out.println(String.format("%8d %-10s %3d %5d %5d %11d %s %s%s", e.id, e.mode < 0 ? String.valueOf(e.type) : e.modeString(), e.nlink, e.uid,
                        e.gid, e.size, Bin.date(e.mtime), e.name, e.link != null ? " -> " + e.link : ""));
            }
        } finally {
            d.close();
        }
    }

    private static void cat(String image, String part, String path) throws IOException {
        Disk d = open(image);
        try {
            Disk.Target t = find(d, volume(d, part), path);
            if (!t.entry.isFile()) throw new IOException(Lang.t("Ce n'est pas un fichier : ") + path);
            PrintStream out = System.out;
            t.vol.fs.copy(t.entry, out, Long.MAX_VALUE);
            out.flush();
        } finally {
            d.close();
        }
    }

    /** Progress shown on standard error, one line per second. */
    static final class Console implements Extractor.Monitor {
        private long last;

        @Override public void progress(long files, long bytes, String current) {
            long now = System.currentTimeMillis();
            if (now - last < 1000) return;
            last = now;
            System.err.println(files + Lang.t(" fichiers, ") + Bin.size(bytes) + "  " + current);
        }

        @Override public boolean cancelled() { return false; }

        @Override public void message(String text) { System.err.println(text); }
    }

    private static void summary(Extractor x) {
        System.err.println(x.dirs + Lang.t(" dossiers, ") + x.files + Lang.t(" fichiers, ") + x.links + Lang.t(" liens, ") + x.specials
                + Lang.t(" fichiers spéciaux, ") + Bin.size(x.bytes) + Lang.t(" copiés, ") + x.renamed + Lang.t(" noms adaptés, ")
                + x.errors.size() + Lang.t(" erreurs"));
    }

    private static void liste(String image, String part, String csv) throws IOException {
        Disk d = open(image);
        try {
            Volume v = volume(d, part);
            Extractor x = new Extractor(d, new Console());
            OutputStream os = csv == null ? System.out : Files.newOutputStream(new File(csv).toPath());
            PrintWriter w = new PrintWriter(new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8)));
            if (csv != null) w.print('﻿');
            x.listVolume(v, w);
            if (csv != null) w.close();
            summary(x);
        } finally {
            d.close();
        }
    }

    private static void extract(String image, String out, String part, String path, boolean noLinks) throws IOException {
        Disk d = open(image);
        try {
            Extractor x = new Extractor(d, new Console());
            x.copyLinkTargets = !noLinks;
            File dir = new File(out);
            if (part == null) {
                x.extractAll(dir);
            } else if (path == null) {
                x.extractVolume(volume(d, part), dir);
            } else {
                Disk.Target t = find(d, volume(d, part), path);
                List<Entry> one = new ArrayList<Entry>();
                one.add(t.entry);
                x.extractEntries(t.vol, one, dir);
            }
            summary(x);
            if (!x.errors.isEmpty()) System.exit(2);
        } finally {
            d.close();
        }
    }

    /** Reads every file back without writing anything to the disk, with their MD5 hash if asked. */
    private static void verify(String image, String part, final boolean md5) throws IOException {
        Disk d = open(image);
        try {
            long files = 0, bytes = 0, errors = 0;
            for (Volume v : d.volumes) {
                if (!v.readable() || (part != null && d.volume(part) != v)) continue;
                long[] n = new long[3];
                Ordered work = new Ordered(d.isDevice() || !v.fs.parallel() ? 1 : Ordered.threads());
                try {
                    verifyDir(v.fs, v.fs.root(), md5, n, work);
                    work.finish();
                } finally {
                    work.close();
                }
                System.err.println(v.name + Lang.t(" : ") + n[0] + Lang.t(" fichiers, ") + Bin.size(n[1]) + ", " + n[2] + Lang.t(" erreurs"));
                files += n[0];
                bytes += n[1];
                errors += n[2];
            }
            System.err.println(Lang.t("Total : ") + files + Lang.t(" fichiers, ") + Bin.size(bytes) + ", " + errors + Lang.t(" erreurs"));
            if (errors != 0) System.exit(2);
        } finally {
            d.close();
        }
    }

    /** What reading a file gave: its size, its MD5 hash if asked, or the error. */
    private static final class Read {
        long bytes;
        String md5, error;
    }

    private static Read read(FileSystem fs, Entry e, boolean md5) {
        final Read r = new Read();
        try {
            final MessageDigest md = md5 ? MessageDigest.getInstance("MD5") : null;
            fs.copy(e, new OutputStream() {
                @Override public void write(int b) {
                    if (md != null) md.update((byte) b);
                    r.bytes++;
                }

                @Override public void write(byte[] b, int off, int len) {
                    if (md != null) md.update(b, off, len);
                    r.bytes += len;
                }
            }, Long.MAX_VALUE);
            if (r.bytes != e.size) throw new IOException(Lang.t("taille lue ") + r.bytes + Lang.t(" au lieu de ") + e.size);
            if (md != null) {
                StringBuilder h = new StringBuilder();
                for (byte x : md.digest()) h.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
                r.md5 = h.toString();
            }
        } catch (Exception ex) {
            r.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        }
        return r;
    }

    private static void verifyDir(final FileSystem fs, final Entry dir, final boolean md5, final long[] n, Ordered work) throws IOException {
        List<Entry> list;
        try {
            list = fs.list(dir);
        } catch (final IOException ex) {
            work.then(new Ordered.Step<Void>() {
                @Override public void run(Void v) {
                    n[2]++;
                    System.err.println(Lang.t("Erreur : ") + dir.path + Lang.t(" : ") + ex.getMessage());
                }
            });
            return;
        }
        for (final Entry e : list) {
            if (e.isDir()) {
                verifyDir(fs, e, md5, n, work);
            } else if (e.isFile()) {
                work.add(new java.util.concurrent.Callable<Read>() {
                    @Override public Read call() { return read(fs, e, md5); }
                }, new Ordered.Step<Read>() {
                    @Override public void run(Read r) {
                        if (r.error != null) {
                            n[2]++;
                            System.err.println(Lang.t("Erreur : ") + e.path + Lang.t(" : ") + r.error);
                            return;
                        }
                        n[0]++;
                        n[1] += r.bytes;
                        if (r.md5 != null) System.out.println(r.md5 + "  " + e.path);
                    }
                });
            }
        }
    }

    /** Editing commands: the result is written into the image, or into a new image (--sortie). */
    private static void edit(String cmd, List<String> a, String out, final boolean replace) throws IOException {
        Disk d = new Disk(new File(a.get(0)));
        try {
            if (!cmd.equals("enregistrer-sous")) {
                if (d.editRefusal() != null) throw new IOException(d.editRefusal());
                Volume v = volume(d, a.get(1));
                FileSystem fs = v.fs;
                if (d.editRefusal(v) != null) throw new IOException(d.editRefusal(v));
                String path = a.get(2);
                if (cmd.equals("ajouter")) {
                    Disk.Target t = find(d, v, path);
                    if (!t.entry.isDir()) throw new IOException(Lang.t("Ce n'est pas un dossier : ") + path);
                    Editor ed = new Editor(fs, new Editor.Ask() {
                        @Override public Editor.Choice exists(String p, boolean dir) {
                            System.err.println((replace ? Lang.t("Remplacé : ") : Lang.t("Déjà présent, ignoré : ")) + p);
                            return replace ? Editor.Choice.REPLACE : Editor.Choice.SKIP;
                        }
                    }, new Console());
                    for (int i = 3; i < a.size(); i++) {
                        File f = new File(a.get(i));
                        if (!f.exists()) throw new IOException(Lang.t("Introuvable : ") + f);
                        ed.add(t.entry, f);
                    }
                    System.err.println(ed.files + Lang.t(" fichiers et ") + ed.dirs + Lang.t(" dossiers ajoutés, ") + Bin.size(ed.bytes)
                            + (ed.skipped > 0 ? ", " + ed.skipped + Lang.t(" ignorés") : ""));
                } else {
                    String norm = path.replaceAll("/+$", "");
                    int cut = norm.lastIndexOf('/');
                    String parent = cut <= 0 ? "/" : norm.substring(0, cut), name = norm.substring(cut + 1);
                    if (name.isEmpty()) throw new IOException(Lang.t("Chemin invalide : ") + path);
                    Disk.Target p = find(d, v, parent);
                    if (cmd.equals("nouveau-dossier")) {
                        fs.mkdir(p.entry, name, System.currentTimeMillis() / 1000);
                    } else {
                        Entry e = fs.child(p.entry, name);
                        if (e == null) throw new IOException(Lang.t("Chemin introuvable : ") + path);
                        if (cmd.equals("supprimer")) fs.delete(p.entry, e);
                        else fs.rename(p.entry, e, a.get(3));
                    }
                }
            }
            if (out != null) {
                d.saveAs(new File(out), null);
                System.err.println(Lang.t("Image enregistrée : ") + out);
            } else {
                if (d.saveRefusal() != null)
                    throw new IOException(d.saveRefusal() + Lang.t(" ; utilisez --sortie pour créer une nouvelle image"));
                d.save(null);
            }
        } finally {
            d.close();
        }
    }
}

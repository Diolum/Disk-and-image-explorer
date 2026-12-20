package fr.diolum.diskimage;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The few system programs the program calls on (Linux only: pkexec, and the fsck tools of "Repair the disk"),
 * whether each one is installed, and the command that installs it. Nothing is installed by the program itself.
 */
final class Tools {

    private Tools() {
    }

    /** One optional element. */
    static final class Item {
        final String id;
        final String name;
        final String purpose;
        /** False when the element does not exist for this system (shown for information only). */
        boolean applicable = true;
        boolean present;
        /** Linux package names, merged into a single install command with the other missing ones. */
        final List<String> packages = new ArrayList<String>();
        /** Other commands, run in this order (Homebrew, winget...). */
        final List<String> commands = new ArrayList<String>();
        /** A sentence shown under the element: an alternative, a download page, a precaution. */
        String note;

        Item(String id, String name, String purpose) {
            this.id = id;
            this.name = name;
            this.purpose = purpose;
        }

        boolean missing() { return applicable && !present; }
    }

    static final boolean MAC = PhysicalDisks.MAC;
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    static final boolean LINUX = !MAC && !WINDOWS;

    /** The Linux package manager: apt, dnf, pacman, zypper, or null when the distribution is not recognised. */
    static String packageManager() {
        String override = System.getProperty("diskimage.gestionnaire");
        if (override != null) return override;
        if (!LINUX) return null;
        String ids = "";
        File f = new File("/etc/os-release");
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
                for (String l; (l = r.readLine()) != null;) {
                    if (l.startsWith("ID=") || l.startsWith("ID_LIKE=")) ids += " " + l.substring(l.indexOf('=') + 1).replace("\"", "").toLowerCase(Locale.ROOT);
                }
            } catch (Exception e) {
                // Unreadable: fall back on the programs found below.
            }
        }
        if (ids.matches(".*\\b(debian|ubuntu|mint|raspbian)\\b.*")) return "apt";
        if (ids.matches(".*\\b(fedora|rhel|centos|rocky|almalinux)\\b.*")) return "dnf";
        if (ids.matches(".*\\b(arch|manjaro|endeavouros)\\b.*")) return "pacman";
        if (ids.matches(".*\\b(suse|opensuse|sles)\\b.*")) return "zypper";
        if (Repair.onPath("apt") != null) return "apt";
        if (Repair.onPath("dnf") != null) return "dnf";
        if (Repair.onPath("pacman") != null) return "pacman";
        if (Repair.onPath("zypper") != null) return "zypper";
        return null;
    }

    private static boolean all(String... programs) {
        if (Boolean.getBoolean("diskimage.sans-outils")) return false;
        for (String p : programs) if (Repair.onPath(p) == null) return false;
        return true;
    }

    /** Every element, with its state on this computer. */
    static List<Item> check() {
        String pm = packageManager();
        List<Item> list = new ArrayList<Item>();

        Item pk = new Item("pkexec", "pkexec", Lang.t("lecture des disques de l'ordinateur et « Réparer le disque » (droits d'administrateur)"));
        pk.applicable = LINUX;
        pk.present = LINUX && ("root".equals(System.getProperty("user.name")) || all("pkexec"));
        if ("apt".equals(pm)) pk.packages.add("pkexec");
        else if (pm != null) pk.packages.add("polkit");
        if (pk.applicable && !pk.present) pk.note = Lang.t("Sans pkexec, lancez le programme avec sudo pour lire un disque de l'ordinateur.");
        list.add(pk);

        Item e2 = new Item("e2fsprogs", "e2fsprogs (e2fsck)", Lang.t("vérifier une partition ext (Réparer le disque)"));
        e2.applicable = LINUX;
        e2.present = LINUX && all("e2fsck");
        if (pm != null) e2.packages.add("e2fsprogs");
        list.add(e2);

        Item nt = new Item("ntfs", "ntfs-3g (ntfsfix)", Lang.t("réparer une partition NTFS (Réparer le disque)"));
        nt.applicable = LINUX;
        nt.present = LINUX && all("ntfsfix");
        if ("dnf".equals(pm) || "zypper".equals(pm)) nt.packages.add("ntfsprogs");
        else if (pm != null) nt.packages.add("ntfs-3g");
        list.add(nt);

        Item ex = new Item("exfat", "exfatprogs (fsck.exfat)", Lang.t("vérifier une partition exFAT (Réparer le disque)"));
        ex.applicable = LINUX;
        ex.present = LINUX && all("fsck.exfat");
        if (pm != null) ex.packages.add("exfatprogs");
        list.add(ex);

        Item fat = new Item("fat", "dosfstools (fsck.fat)", Lang.t("vérifier une partition FAT (Réparer le disque)"));
        fat.applicable = LINUX;
        fat.present = LINUX && all("fsck.fat");
        if (pm != null) fat.packages.add("dosfstools");
        list.add(fat);

        Item hfs = new Item("hfs", "hfsprogs (fsck.hfsplus)", Lang.t("vérifier un volume Mac OS étendu, HFS+ (Réparer le disque)"));
        hfs.applicable = LINUX;
        hfs.present = LINUX && all("fsck.hfsplus");
        if ("apt".equals(pm)) hfs.packages.add("hfsprogs");
        else if ("dnf".equals(pm)) hfs.packages.add("hfsplus-tools");
        else if ("pacman".equals(pm)) {
            hfs.commands.add("yay -S hfsprogs");
            hfs.note = Lang.t("Paquet de l'AUR : yay ou un autre assistant AUR est nécessaire.");
        } else if ("zypper".equals(pm)) hfs.note = Lang.t("Pas de paquet officiel pour cette distribution.");
        list.add(hfs);

        // Only Linux needs anything: macOS has its own fsck_* tools, Windows has no such tools at all.
        for (java.util.Iterator<Item> it = list.iterator(); it.hasNext();) if (!it.next().applicable) it.remove();
        if (pm == null && LINUX) {
            for (Item i : list) if (i.missing() && i.packages.isEmpty() && i.commands.isEmpty() && i.note == null)
                i.note = Lang.t("Distribution non reconnue : installez le paquet de ce nom avec son gestionnaire de paquets.");
        }
        return list;
    }

    /** The missing elements among list. */
    static List<Item> missing(List<Item> list) {
        List<Item> m = new ArrayList<Item>();
        for (Item i : list) if (i.missing()) m.add(i);
        return m;
    }

    /** The commands that install the missing elements, in order: one line per command. */
    static List<String> commands(List<Item> missing) {
        Set<String> out = new LinkedHashSet<String>();
        List<String> pkgs = new ArrayList<String>();
        for (Item i : missing) pkgs.addAll(i.packages);
        if (!pkgs.isEmpty()) {
            String pm = packageManager();
            String prefix = "apt".equals(pm) ? "sudo apt install " : "dnf".equals(pm) ? "sudo dnf install "
                    : "pacman".equals(pm) ? "sudo pacman -S " : "zypper".equals(pm) ? "sudo zypper install " : "";
            StringBuilder sb = new StringBuilder(prefix);
            for (String p : new LinkedHashSet<String>(pkgs)) sb.append(p).append(' ');
            out.add(sb.toString().trim());
        }
        for (Item i : missing) out.addAll(i.commands);
        return new ArrayList<String>(out);
    }

    /** The name of this system, as shown to the user. */
    static String systemName() {
        if (WINDOWS) return "Windows";
        if (MAC) return "macOS";
        String pm = packageManager();
        return pm == null ? "Linux" : "Linux (" + pm + ")";
    }

    /** The elements the user chose not to be told about again at start-up. */
    static Set<String> hidden() {
        Set<String> s = new LinkedHashSet<String>();
        try {
            String v = java.util.prefs.Preferences.userRoot().node("fr/diolum/diskimage").get("outils.masques", "");
            for (String x : v.split(",")) if (!x.isEmpty()) s.add(x);
        } catch (Exception e) {
            // No preferences store: everything is shown.
        }
        return s;
    }

    /** Stops the start-up notice for these elements (it comes back if another element goes missing). */
    static void hide(List<Item> items) {
        Set<String> s = hidden();
        for (Item i : items) s.add(i.id);
        StringBuilder sb = new StringBuilder();
        for (String x : s) sb.append(sb.length() == 0 ? "" : ",").append(x);
        try {
            java.util.prefs.Preferences.userRoot().node("fr/diolum/diskimage").put("outils.masques", sb.toString());
        } catch (Exception e) {
            // Not remembered: the notice will show again next time.
        }
    }

    /** True when the start-up notice should show: something is missing that was not hidden. */
    static boolean worthTelling(List<Item> missing) {
        if (Boolean.getBoolean("diskimage.sans-avertissement-outils")) return false;
        Set<String> h = hidden();
        for (Item i : missing) if (!h.contains(i.id)) return true;
        return false;
    }

    /** The text printed by the "outils" command. */
    static String report() {
        List<Item> list = check();
        StringBuilder sb = new StringBuilder(Lang.t("Éléments complémentaires (")).append(systemName()).append(Lang.t(") :")).append('\n');
        for (Item i : list) {
            String state = !i.applicable ? Lang.t("sans objet") : i.present ? Lang.t("présent") : Lang.t("ABSENT");
            sb.append(String.format("  %-12s %-34s %s%n", state, i.name, i.purpose));
        }
        List<Item> m = missing(list);
        if (m.isEmpty()) {
            sb.append(Lang.t("Tout est installé.")).append('\n');
        } else {
            List<String> c = commands(m);
            if (!c.isEmpty()) {
                sb.append('\n').append(Lang.t("Pour installer ce qui manque :")).append('\n');
                for (String l : c) sb.append("  ").append(l).append('\n');
            }
            for (Item i : m) if (i.note != null) sb.append('\n').append(i.name).append(Lang.t(" : ")).append(i.note).append('\n');
        }
        if (WINDOWS) sb.append('\n').append(windowsNote()).append('\n');
        return sb.toString();
    }

    /** What replaces, on Windows, the Linux and macOS tools that do not exist there. */
    static String windowsNote() {
        return Lang.t("Sous Windows, les outils de vérification des systèmes de fichiers (e2fsck, fsck...) n'existent pas : « Réparer le disque » remet en place tables et amorces sans vérifier les fichiers.");
    }

}

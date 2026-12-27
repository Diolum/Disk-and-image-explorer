package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Recognizes the operating system installed on each partition (Windows from its registry, Linux, macOS, SCO, Android...),
 * and gives the partitions of a Linux system the place where that system mounts them.
 */
final class Systems {
    private final Disk disk;

    private Systems(Disk disk) { this.disk = disk; }

    /** Fills in the system field of the volumes. Never fails: an unreadable system is simply not named. */
    static void identify(Disk disk) {
        Systems s = new Systems(disk);
        for (Volume v : new ArrayList<Volume>(disk.volumes)) {
            if (v.fs == null || v.fs instanceof LockedFs || v.fs instanceof CarvedFs || v.system != null) continue;
            try {
                v.system = s.system(v);
            } catch (IOException | RuntimeException e) {
                v.system = null;
            }
        }
    }

    // ---------------------------------------------------------------- looking for files

    /** An item by its path from the root of the volume, whatever the case of the letters; null if it is not there. */
    private static Entry find(Volume v, String path) throws IOException {
        Entry e = v.fs.root();
        for (String name : path.split("/")) {
            if (!e.isDir()) return null;
            Entry next = null;
            for (Entry x : v.fs.list(e)) {
                if (x.name.equals(name)) {
                    next = x;
                    break;
                }
                if (next == null && x.name.equalsIgnoreCase(name)) next = x;
            }
            if (next == null) return null;
            e = next;
        }
        return e;
    }

    /** The start of a small text file, following links; null if it is not there. */
    private String text(Volume v, String path) throws IOException {
        Disk.Target t = disk.resolve(v, "/", path, 0);
        if (t == null || !t.entry.isFile()) return null;
        return new String(t.vol.fs.head(t.entry, 1 << 16), StandardCharsets.UTF_8);
    }

    private static String match(String text, String pattern) {
        if (text == null) return null;
        Matcher m = Pattern.compile(pattern, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static boolean has(List<Entry> root, String name) {
        for (Entry e : root) if (e.name.equalsIgnoreCase(name)) return true;
        return false;
    }

    private String system(Volume v) throws IOException {
        List<Entry> root = v.fs.list(v.fs.root());
        if (v == disk.rootVolume && v.fs instanceof ScoFs) return sco(v);
        if (has(root, "etc") && (has(root, "usr") || has(root, "bin") || has(root, "lib"))) {
            String s = unix(v);
            if (s != null) return s;
        }
        if (has(root, "System") && has(root, "Library") || has(root, "System")) {
            String s = mac(v);
            if (s != null) return s;
        }
        if (v.fs instanceof AmigaFs) return find(v, "S/Startup-Sequence") != null ? Lang.t("AmigaOS (volume amorçable)") : null;
        if (has(root, "Windows") || has(root, "WINNT")) {
            String s = windows(v, has(root, "Windows") ? "Windows" : "WINNT");
            if (s != null) return s;
        }
        if (has(root, "build.prop") || has(root, "system")) {
            String p = text(v, "/build.prop");
            if (p == null) p = text(v, "/system/build.prop");
            String version = match(p, "^ro\\.(?:system\\.)?build\\.version\\.release=(.+)$"), model = match(p, "^ro\\.product\\.(?:system\\.)?model=(.+)$");
            if (version != null) return "Android " + version + (model == null ? "" : ", " + model);
        }
        if (find(v, "sources/install.wim") != null || find(v, "sources/install.esd") != null) return Lang.t("Support d'installation de Windows");
        if (has(root, "config.txt") && (has(root, "bootcode.bin") || has(root, "start4.elf") || has(root, "start.elf"))) return Lang.t("Amorçage de Raspberry Pi");
        if (has(root, "io.sys") && has(root, "msdos.sys")) return "MS-DOS";
        if (has(root, "ibmbio.com") && has(root, "ibmdos.com")) return "PC DOS";
        return null;
    }

    // ---------------------------------------------------------------- Unix, Linux, macOS

    private String unix(Volume v) throws IOException {
        String s = match(text(v, "/etc/os-release"), "^PRETTY_NAME=\"?([^\"\\n]+)");
        if (s == null) s = match(text(v, "/usr/lib/os-release"), "^PRETTY_NAME=\"?([^\"\\n]+)");
        if (s == null) s = match(text(v, "/etc/lsb-release"), "^DISTRIB_DESCRIPTION=\"?([^\"\\n]+)");
        for (String f : new String[] { "redhat-release", "SuSE-release", "slackware-version", "gentoo-release", "arch-release", "release" })
            if (s == null) s = match(text(v, "/etc/" + f), "^\\s*(\\S.*)$");
        String deb = s == null ? match(text(v, "/etc/debian_version"), "^(\\S.*)$") : null;
        if (deb != null) s = "Debian " + deb;
        String bsd = s == null ? match(text(v, "/bin/freebsd-version"), "USERLAND_VERSION=\"([^\"]+)\"") : null;
        if (bsd != null) s = "FreeBSD " + bsd;
        String host = match(text(v, "/etc/hostname"), "^(\\S+)$");
        if (s == null && host == null && text(v, "/etc/fstab") == null) return null;
        if (s == null) s = Lang.t("Système Linux ou Unix");
        mounts(v, text(v, "/etc/fstab"));
        return host == null || host.equals("localhost") ? s : s + Lang.t(", machine « ") + host + Lang.t(" »");
    }

    private String sco(Volume v) throws IOException {
        Entry k = find(v, "opt/K/SCO/Unix");
        String version = null;
        if (k != null && k.isDir()) for (Entry e : v.fs.list(k)) if (e.isDir() && e.name.matches("\\d.*")) version = e.name;
        return version == null ? "SCO UNIX" : "SCO OpenServer " + version;
    }

    private String mac(Volume v) throws IOException {
        Entry e = find(v, "System/Library/CoreServices/SystemVersion.plist");
        if (e == null || !e.isFile()) return null;
        String p = new String(v.fs.head(e, 1 << 16), StandardCharsets.UTF_8);
        String name = match(p, "<key>ProductName</key>\\s*<string>([^<]+)"), version = match(p, "<key>ProductVersion</key>\\s*<string>([^<]+)"),
                build = match(p, "<key>ProductBuildVersion</key>\\s*<string>([^<]+)");
        return name == null ? null : name + (version == null ? "" : " " + version) + (build == null ? "" : " (" + build + ")");
    }

    /** The mount points written in /etc/fstab, matched with the partitions by identifier, label or device name. */
    private void mounts(Volume root, String fstab) {
        if (disk.rootVolume != null || fstab == null) return;
        disk.rootVolume = root;
        root.mount = "/";
        for (String line : fstab.split("\\r?\\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 3 || f[0].startsWith("#") || !f[1].startsWith("/") || f[1].equals("/")) continue;
            Volume v = device(f[0]);
            if (v != null && v != root && v.fs != null && v.mount == null) v.mount = f[1].replace("\\040", " ");
        }
    }

    private Volume device(String d) {
        for (Volume v : disk.volumes) {
            if (v.fs == null) continue;
            String id = v.fs.uuid();
            if (d.regionMatches(true, 0, "UUID=", 0, 5) && id != null && id.equalsIgnoreCase(d.substring(5).replace("\"", ""))) return v;
            if (d.regionMatches(true, 0, "LABEL=", 0, 6) && d.substring(6).replace("\"", "").equals(v.fs.label())) return v;
            // A logical volume: /dev/mapper/group-volume, where a dash in a name is doubled, or /dev/group/volume.
            if (d.startsWith("/dev/mapper/") && d.substring(12).replace("--", "-").equals(v.name)) return v;
            if (d.startsWith("/dev/") && d.substring(5).replace('/', '-').equals(v.name)) return v;
        }
        // An ordinary partition: /dev/sda2, /dev/nvme0n1p2, or PARTUUID=xxxxxxxx-02 on a disk with an MBR table.
        Matcher m = Pattern.compile("/dev/(?:[hsv]d[a-z]|(?:nvme\\d+n\\d+|mmcblk\\d+)p)(\\d+)|PARTUUID=[0-9a-fA-F]{8}-(\\d\\d)").matcher(d);
        if (!m.matches()) return null;
        String name = "p" + Integer.parseInt(m.group(1) != null ? m.group(1) : m.group(2), m.group(1) != null ? 10 : 16);
        for (Volume v : disk.volumes) if (v.name.equals(name)) return v;
        return null;
    }

    // ---------------------------------------------------------------- Windows

    private String windows(Volume v, String dir) throws IOException {
        Entry soft = find(v, dir + "/System32/config/SOFTWARE");
        if (soft == null || !soft.isFile()) {
            if (find(v, dir + "/SYSTEM.DAT") != null) return Lang.t("Windows 95, 98 ou Me");
            return find(v, dir + "/WIN.COM") != null ? Lang.t("Windows 3 ou antérieur") : null;
        }
        Hive h = Hive.open(v.fs, soft);
        String key = "Microsoft/Windows NT/CurrentVersion", name = h.value(key, "ProductName"), build = h.value(key, "CurrentBuild");
        if (build == null) build = h.value(key, "CurrentBuildNumber");
        if (name == null) return "Windows";
        // Windows 11 still calls itself "Windows 10" in its registry: only the build number tells them apart.
        if (build != null && build.matches("\\d{5}") && Integer.parseInt(build) >= 22000) name = name.replace("Windows 10", "Windows 11");
        String release = h.value(key, "DisplayVersion");
        if (release == null) release = h.value(key, "ReleaseId");
        if (release == null) release = h.value(key, "CSDVersion");
        String s = (name.contains("Windows") ? "" : "Windows ") + name + (release == null ? "" : " " + release) + (build == null ? "" : " (build " + build + ")");
        Entry sys = find(v, dir + "/System32/config/SYSTEM");
        if (sys != null && sys.isFile()) {
            Hive y = Hive.open(v.fs, sys);
            String set = y.value("Select", "Current"), pc = y.value("ControlSet00" + (set == null ? "1" : set) + "/Control/ComputerName/ComputerName", "ComputerName");
            if (pc != null && !pc.isEmpty()) s += Lang.t(", machine « ") + pc + Lang.t(" »");
        }
        return s;
    }

    /** Just enough of a Windows registry file ("hive") to read a value from its path. */
    private static final class Hive {
        private final FileSystem fs;
        private final Entry file;
        private final int root;

        private Hive(FileSystem fs, Entry file) throws IOException {
            this.fs = fs;
            this.file = file;
            byte[] h = fs.read(file, 0, 512);
            if (!Bin.latin1(h, 0, 4).equals("regf")) throw new IOException(Lang.t("registre Windows illisible"));
            root = Bin.i32(h, 36);
        }

        static Hive open(FileSystem fs, Entry file) throws IOException { return new Hive(fs, file); }

        /** The contents of a cell, given by its position after the first 4 KB of the file. */
        private byte[] cell(int at) throws IOException {
            if (at < 0) throw new IOException(Lang.t("registre Windows illisible"));
            int n = -Bin.i32(fs.read(file, 4096L + at, 4), 0);
            if (n < 8 || n > (1 << 20)) throw new IOException(Lang.t("registre Windows illisible"));
            return fs.read(file, 4096L + at + 4, n - 4);
        }

        private static String name(byte[] b, int o, int len, boolean oneByte) {
            return new String(b, o, len, oneByte ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_16LE);
        }

        private byte[] child(int list, String name, int depth) throws IOException {
            byte[] l = cell(list);
            String kind = Bin.latin1(l, 0, 2);
            int n = Bin.u16(l, 2), step = kind.equals("lf") || kind.equals("lh") ? 8 : 4;
            for (int i = 0; i < n; i++) {
                int at = Bin.i32(l, 4 + step * i);
                if (kind.equals("ri")) {
                    byte[] k = depth > 4 ? null : child(at, name, depth + 1);
                    if (k != null) return k;
                    continue;
                }
                byte[] k = cell(at);
                if (Bin.latin1(k, 0, 2).equals("nk") && name(k, 76, Bin.u16(k, 72), (Bin.u16(k, 2) & 0x20) != 0).equalsIgnoreCase(name)) return k;
            }
            return null;
        }

        /** A text or number value, or null if the key or the value does not exist. */
        String value(String path, String name) throws IOException {
            byte[] k = cell(root);
            for (String p : path.split("/")) {
                if (Bin.i32(k, 20) == 0) return null;
                k = child(Bin.i32(k, 28), p, 0);
                if (k == null) return null;
            }
            int n = Bin.i32(k, 36);
            if (n <= 0 || n > 10000) return null;
            byte[] l = cell(Bin.i32(k, 40));
            for (int i = 0; i < n; i++) {
                byte[] v = cell(Bin.i32(l, 4 * i));
                if (!Bin.latin1(v, 0, 2).equals("vk") || !name(v, 20, Bin.u16(v, 2), (Bin.u16(v, 16) & 1) != 0).equalsIgnoreCase(name)) continue;
                int len = Bin.i32(v, 4), type = Bin.i32(v, 12);
                byte[] d = len < 0 ? java.util.Arrays.copyOfRange(v, 8, 8 + Math.min(4, len & 0x7FFFFFFF)) : cell(Bin.i32(v, 8));
                if (type == 4) return d.length < 4 ? null : String.valueOf(Bin.u32(d, 0));
                if (type != 1 && type != 2) return null;
                String s = new String(d, 0, Math.min(len < 0 ? d.length : len, d.length) & ~1, StandardCharsets.UTF_16LE);
                int z = s.indexOf('\0');
                return (z < 0 ? s : s.substring(0, z)).trim();
            }
            return null;
        }
    }
}

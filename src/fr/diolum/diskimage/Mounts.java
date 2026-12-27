package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the computer itself has mounted: the partitions of a disk that show in the Finder, in the Explorer or in the file
 * manager. Unmounting them lets a disk be read while nothing else touches it, or be unplugged. The disk that holds the
 * system is never unmounted.
 */
final class Mounts {
    private Mounts() { }

    /** Mount points or drive letters, by path of the disk (see PhysicalDisks.Info.path). */
    static Map<String, List<String>> list() throws IOException {
        if (PhysicalDisks.MAC) return mac(PhysicalDisks.plist(PhysicalDisks.run(20, "diskutil", "list", "-plist")));
        if (PhysicalDisks.WINDOWS)
            return windows(PhysicalDisks.run(30, "powershell", "-NoProfile", "-NonInteractive", "-Command",
                    "Get-Partition | Where-Object { $_.DriveLetter } | ForEach-Object { '{0}|{1}' -f $_.DiskNumber,$_.DriveLetter }"));
        return linux(PhysicalDisks.run(20, "lsblk", "-n", "-P", "-o", "NAME,PKNAME,MOUNTPOINT"));
    }

    private static void add(Map<String, List<String>> m, String disk, String place) {
        if (place == null || place.isEmpty()) return;
        List<String> l = m.get(disk);
        if (l == null) m.put(disk, l = new ArrayList<String>());
        if (!l.contains(place)) l.add(place);
    }

    static Map<String, List<String>> mac(Map<String, Object> all) {
        Map<String, List<String>> out = new LinkedHashMap<String, List<String>>();
        // An APFS container is a disk of its own for macOS: its volumes belong to the disk that stores it.
        for (int pass = 0; pass < 2; pass++) {
            Object l = all.get("AllDisksAndPartitions");
            if (!(l instanceof List)) return out;
            for (Object o : (List<?>) l) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> d = (Map<?, ?>) o;
                String id = String.valueOf(d.get("DeviceIdentifier")), owner = id;
                Object stores = d.get("APFSPhysicalStores");
                if (stores instanceof List && !((List<?>) stores).isEmpty() && ((List<?>) stores).get(0) instanceof Map)
                    owner = whole(String.valueOf(((Map<?, ?>) ((List<?>) stores).get(0)).get("DeviceIdentifier")));
                if (pass == 1 && owner.equals(id)) continue;
                String disk = "/dev/r" + (pass == 0 ? id : owner);
                add(out, disk, text(d.get("MountPoint")));
                for (String k : new String[] { "Partitions", "APFSVolumes" })
                    if (d.get(k) instanceof List)
                        for (Object p : (List<?>) d.get(k)) if (p instanceof Map) add(out, disk, text(((Map<?, ?>) p).get("MountPoint")));
            }
        }
        return out;
    }

    private static String text(Object o) { return o == null ? null : String.valueOf(o); }

    /** disk4s2 gives disk4. */
    static String whole(String id) { return id.replaceFirst("^(disk\\d+).*", "$1"); }

    static Map<String, List<String>> windows(String text) {
        Map<String, List<String>> out = new LinkedHashMap<String, List<String>>();
        Matcher m = Pattern.compile("(?m)^\\s*(\\d+)\\|([A-Za-z])\\s*$").matcher(text);
        while (m.find()) add(out, "\\\\.\\PhysicalDrive" + m.group(1), m.group(2).toUpperCase(java.util.Locale.ROOT) + ":\\");
        return out;
    }

    static Map<String, List<String>> linux(String text) {
        Map<String, List<String>> out = new LinkedHashMap<String, List<String>>();
        Map<String, String> parent = new LinkedHashMap<String, String>();
        List<String[]> lines = new ArrayList<String[]>();
        Matcher m = Pattern.compile("(?m)^NAME=\"([^\"]*)\" PKNAME=\"([^\"]*)\" MOUNTPOINT=\"([^\"]*)\"").matcher(text);
        while (m.find()) {
            lines.add(new String[] { m.group(1), m.group(3).replace("\\x20", " ") });
            if (!m.group(2).isEmpty()) parent.put(m.group(1), m.group(2));
        }
        for (String[] l : lines) {
            String d = l[0];
            for (int i = 0; i < 8 && parent.containsKey(d); i++) d = parent.get(d);
            if (l[1].startsWith("/")) add(out, "/dev/" + d, l[1]);
        }
        return out;
    }

    /** null when the disk may be unmounted, otherwise the reason. */
    static String refusal(PhysicalDisks.Info i, List<String> places) {
        boolean system = i.system;
        String home = System.getProperty("java.home", "").replace('\\', '/');
        if (places != null)
            for (String p : places) {
                if (p.equals("/") || p.equals("/usr") || p.equals("/home") || p.equals("/boot") || p.startsWith("/System/Volumes")) system = true;
                if (PhysicalDisks.WINDOWS && System.getenv("SystemDrive") != null && p.startsWith(System.getenv("SystemDrive"))) system = true;
                // The program, or Java, runs from this disk: it would stop dead.
                if (!p.equals("/") && (home.startsWith(p.replace('\\', '/')) || program().startsWith(p)))
                    return Lang.t("Le programme lui-même est lancé depuis ce disque : il ne peut pas le démonter.");
            }
        return system ? Lang.t("Ce disque contient le système de l'ordinateur : il ne peut pas être démonté.") : null;
    }

    private static String program() {
        try {
            return new File(Mounts.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        } catch (Exception e) {
            return "";
        }
    }

    /** Unmounts every partition of the disk. The message of the system is passed on when something still uses it. */
    static void unmount(PhysicalDisks.Info i, List<String> places) throws IOException {
        String why = refusal(i, places);
        if (why != null) throw new IOException(why);
        if (PhysicalDisks.MAC) {
            String id = i.path.replaceFirst("^/dev/r?", "");
            for (String c : containers(id)) PhysicalDisks.run(60, "diskutil", "unmountDisk", c);
            PhysicalDisks.run(60, "diskutil", "unmountDisk", id);
        } else if (PhysicalDisks.WINDOWS) {
            String number = i.path.replaceAll("\\D", "");
            if (i.removable && places != null) {
                for (String p : places)
                    PhysicalDisks.run(30, "powershell", "-NoProfile", "-NonInteractive", "-Command",
                            "(New-Object -ComObject Shell.Application).NameSpace(17).ParseName('" + p + "').InvokeVerb('Eject'); Start-Sleep -Seconds 3");
                List<String> left = list().get(i.path);
                if (left == null || left.isEmpty()) return;
            }
            // Taken offline: it stays plugged in, without letters, until it is put back online.
            elevated("Set-Disk -Number " + number + " -IsOffline $true");
            List<String> left = list().get(i.path);
            if (left != null && !left.isEmpty()) throw new IOException(Lang.t("Windows n'a pas pu démonter le disque : fermez ce qui l'utilise puis réessayez."));
        } else {
            for (String dev : devices(i.path)) {
                try {
                    PhysicalDisks.run(60, "udisksctl", "unmount", "-b", dev);
                } catch (IOException e) {
                    PhysicalDisks.run(60, "umount", dev);
                }
            }
        }
    }

    /** Mounts the partitions of the disk again, those that the system knows how to read. */
    static void mount(PhysicalDisks.Info i) throws IOException {
        if (PhysicalDisks.MAC) {
            String id = i.path.replaceFirst("^/dev/r?", "");
            PhysicalDisks.run(60, "diskutil", "mountDisk", id);
            for (String c : containers(id)) PhysicalDisks.run(60, "diskutil", "mountDisk", c);
        } else if (PhysicalDisks.WINDOWS) {
            elevated("Set-Disk -Number " + i.path.replaceAll("\\D", "") + " -IsOffline $false");
        } else {
            String text = PhysicalDisks.run(20, "lsblk", "-n", "-r", "-o", "NAME,FSTYPE,MOUNTPOINT", i.path);
            for (String l : text.split("\n")) {
                String[] f = l.split(" ", -1);
                if (f.length >= 3 && !f[1].isEmpty() && !f[1].equals("swap") && f[2].isEmpty()) PhysicalDisks.run(60, "udisksctl", "mount", "-b", "/dev/" + f[0]);
            }
        }
    }

    /** Makes the system look again at a disk whose partitions have just changed; best effort. */
    static void refresh(PhysicalDisks.Info i) {
        String[][] c = PhysicalDisks.MAC ? new String[0][] : PhysicalDisks.WINDOWS
                ? new String[][] { { "powershell", "-NoProfile", "-NonInteractive", "-Command", "Update-Disk -Number " + i.path.replaceAll("\\D", "") } }
                : new String[][] { { "partprobe", i.path }, { "blockdev", "--rereadpt", i.path } };
        for (String[] x : c) {
            try {
                PhysicalDisks.run(30, x);
                return;
            } catch (IOException e) {
                // the system notices by itself in most cases
            }
        }
    }

    /** The APFS containers stored on this disk (disk5 for a container of disk4). */
    private static List<String> containers(String id) throws IOException {
        List<String> out = new ArrayList<String>();
        Object l = PhysicalDisks.plist(PhysicalDisks.run(20, "diskutil", "list", "-plist")).get("AllDisksAndPartitions");
        if (l instanceof List)
            for (Object o : (List<?>) l) {
                Object stores = o instanceof Map ? ((Map<?, ?>) o).get("APFSPhysicalStores") : null;
                if (!(stores instanceof List)) continue;
                for (Object s : (List<?>) stores)
                    if (s instanceof Map && whole(String.valueOf(((Map<?, ?>) s).get("DeviceIdentifier"))).equals(id)) out.add(String.valueOf(((Map<?, ?>) o).get("DeviceIdentifier")));
            }
        return out;
    }

    /** The mounted partitions of a Linux disk, the innermost first (an LVM volume before the partition that holds it). */
    private static List<String> devices(String path) throws IOException {
        List<String> out = new ArrayList<String>();
        for (String l : PhysicalDisks.run(20, "lsblk", "-n", "-p", "-r", "-o", "NAME,MOUNTPOINT", path).split("\n")) {
            String[] f = l.split(" ", 2);
            if (f.length == 2 && f[1].startsWith("/")) out.add(0, f[0]);
        }
        return out;
    }

    private static void elevated(String command) throws IOException {
        PhysicalDisks.run(120, "powershell", "-NoProfile", "-NonInteractive", "-Command",
                "Start-Process powershell -ArgumentList '-NoProfile -NonInteractive -Command " + command + "' -Verb RunAs -WindowStyle Hidden -Wait");
    }

    /** « /Volumes/CLE, /Volumes/DATA », or an empty text. */
    static String text(List<String> places) {
        StringBuilder s = new StringBuilder();
        if (places != null) for (String p : places) s.append(s.length() == 0 ? "" : ", ").append(p);
        return s.toString();
    }
}

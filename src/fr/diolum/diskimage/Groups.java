package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Disks that only make sense together: Linux RAID, groups of logical volumes and Btrfs volumes spread over several disks,
 * dynamic disks of Windows, ZFS pools. When the open image belongs to such a set, the images of the other disks are looked
 * for next to it, or given by hand.
 */
final class Groups {
    private Groups() { }

    /** The sets that a disk belongs to: an identifier, then what to say about it, a tab, and the number of its disks. */
    static Map<String, String> of(DiskImage img) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        List<long[]> regions;
        try {
            regions = regions(img);
        } catch (IOException | RuntimeException e) {
            return out;
        }
        windows(img, out);
        for (long[] r : regions) {
            try {
                Raid.Member m = Raid.member(img, r[0], r[1]);
                if (m != null) {
                    if (m.disks > 1 && m.level != 1) out.put("md:" + m.set, Raid.level(m.level) + Lang.t(" Linux") + (m.name.isEmpty() ? "" : Lang.t(" « ") + m.name + Lang.t(" »")) + ", " + m.disks + Lang.t(" disques") + "\t" + m.disks);
                    // The two halves of a mirror: one is enough, but its volumes may go on elsewhere.
                    if (m.level == 1) lvm(img, m.data, m.bytes, out);
                    continue;
                }
                lvm(img, r[0], r[1], out);
                String[] z = ZfsFs.group(img, r[0], r[1]);
                if (z != null && Integer.parseInt(z[2]) > 1) out.put("zfs:" + z[0], Lang.t("réserve ZFS ") + z[1] + ", " + (z[3] == null ? "" : Lang.t("au moins ")) + z[2] + Lang.t(" disques") + "\t" + z[2]);
                byte[] b = r[1] < 0x11000 ? new byte[4096] : img.read(r[0] + 0x10000, 4096);
                if (Bin.latin1(b, 64, 8).equals("_BHRfS_M") && Bin.u64(b, 136) > 1)
                    out.put("btrfs:" + Bin.latin1(b, 32, 16), "Btrfs" + (Bin.u8(b, 299) == 0 ? "" : Lang.t(" « ") + Schemes.cstr(b, 299, 256) + Lang.t(" »")) + ", " + Bin.u64(b, 136) + Lang.t(" disques") + "\t" + Bin.u64(b, 136));
            } catch (IOException | RuntimeException e) {
                // an unreadable area says nothing
            }
        }
        return out;
    }

    private static void windows(DiskImage img, Map<String, String> out) {
        try {
            String[] g = Ldm.group(img);
            if (g != null && Integer.parseInt(g[2]) > 1) out.put("ldm:" + g[0], Lang.t("disques dynamiques Windows ") + g[1] + ", " + g[2] + Lang.t(" disques") + "\t" + g[2]);
        } catch (IOException | RuntimeException e) {
            // no description to read
        }
    }

    private static void lvm(DiskImage img, long base, long bytes, Map<String, String> out) throws IOException {
        String[] g = Lvm.group(img, base, bytes);
        if (g != null && Integer.parseInt(g[2]) > 1) out.put("lvm:" + g[0], Lang.t("groupe LVM ") + g[1] + ", " + g[2] + Lang.t(" volumes physiques") + "\t" + g[2]);
    }

    /** The areas of a disk that can hold a member: its partitions, and the whole disk; start and length. */
    static List<long[]> regions(DiskImage img) throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        long size = img.size();
        out.add(new long[] { 0, size });
        byte[] mbr = img.read(0, 512);
        if (Bin.u16(mbr, 510) != 0xAA55) return out;
        long extended = 0;
        for (int i = 0; i < 4; i++) {
            int type = Bin.u8(mbr, 450 + 16 * i);
            long at = Bin.u32(mbr, 454 + 16 * i), n = Bin.u32(mbr, 458 + 16 * i);
            if (type == 0x05 || type == 0x0F || type == 0x85) extended = at;
            else if (type != 0 && type != 0xEE) add(out, at * 512, n * 512, size);
        }
        for (long e = extended, n = 0; e != 0 && n < 128 && e * 512 < size; n++) {
            byte[] b = img.read(e * 512, 512);
            if (Bin.u16(b, 510) != 0xAA55) break;
            if (b[450] != 0) add(out, (e + Bin.u32(b, 454)) * 512, Bin.u32(b, 458) * 512, size);
            e = b[466] == 0 ? 0 : extended + Bin.u32(b, 470);
        }
        for (int sector : new int[] { 512, 4096 }) {
            byte[] g = img.read(sector, 512);
            if (!Bin.latin1(g, 0, 8).equals("EFI PART") || Bin.u32(g, 84) != 128) continue;
            byte[] t = img.read(Bin.u64(g, 72) * sector, (int) Math.min(1024, Bin.u32(g, 80)) * 128);
            for (int o = 0; o < t.length; o += 128) if (Bin.u64(t, o + 32) > 0) add(out, Bin.u64(t, o + 32) * sector, (Bin.u64(t, o + 40) - Bin.u64(t, o + 32) + 1) * sector, size);
        }
        return out;
    }

    private static void add(List<long[]> l, long at, long n, long size) { if (at > 0 && n > 0 && at < size) l.add(new long[] { at, Math.min(n, size - at) }); }

    /** What was found around a disk. */
    static final class Found {
        /** The other disks, to be closed with the first. */
        final List<DiskImage> disks = new ArrayList<DiskImage>();
        final List<File> files = new ArrayList<File>();
        final List<DiskImage> arrays = new ArrayList<DiskImage>();
        final List<Raid.Member> first = new ArrayList<Raid.Member>();
        final List<String> notes = new ArrayList<String>();
        /** The sets that lack a disk, and what to say about them. */
        final List<String> incomplete = new ArrayList<String>();
    }

    /**
     * Finds the other disks of the sets that img belongs to, and puts the arrays back together. more: the images given by
     * hand, or null to look for them in the folder of the first.
     */
    static Found gather(DiskImage img, File f, List<File> more) {
        Found x = new Found();
        Map<String, String> mine = of(img);
        if (mine.isEmpty() && more == null) return x;
        Set<String> seen = new HashSet<String>();
        seen.add(f.getAbsolutePath());
        if (more == null) {
            more = new ArrayList<File>();
            File dir = PhysicalDisks.isDevice(f) ? null : f.getAbsoluteFile().getParentFile();
            File[] l = dir == null ? null : dir.listFiles();
            if (l != null) {
                java.util.Arrays.sort(l);
                for (File o : l) if (more.size() < 200 && o.isFile() && o.length() >= 1 << 20 && (Gui.isImageName(o.getName()) || o.getName().indexOf('.') < 0)) more.add(o);
            }
            for (File o : more) join(x, o, mine, seen);
        } else for (File o : more) join(x, o, null, seen);
        arrays(x, img, mine);
        List<DiskImage> all = new ArrayList<DiskImage>();
        all.add(img);
        all.addAll(x.disks);
        all.addAll(x.arrays);
        if (all.size() > 1) img.pool = new Joined(all);
        for (Map.Entry<String, String> e : mine.entrySet()) missing(x, img, e.getKey(), e.getValue());
        return x;
    }

    private static void join(Found x, File o, Map<String, String> wanted, Set<String> seen) {
        if (!seen.add(o.getAbsolutePath())) return;
        DiskImage d = null;
        boolean keep = false;
        try {
            // Unpacking everything that lies in the folder could take hours.
            if (wanted != null && Unpack.kind(o) != null) return;
            d = DiskImage.open(o);
            keep = wanted == null;
            if (!keep) for (String id : of(d).keySet()) keep |= wanted.containsKey(id);
            if (keep) {
                x.disks.add(new DiskImage.Cached(d));
                x.files.add(o);
            }
        } catch (IOException | RuntimeException e) {
            if (wanted == null) x.notes.add(o.getName() + Lang.t(" : ") + e.getMessage());
        } finally {
            if (!keep && d != null) close(d);
        }
    }

    static void close(DiskImage d) {
        try {
            d.close();
        } catch (IOException e) {
            // closing: nothing to report
        }
    }

    private static void arrays(Found x, DiskImage img, Map<String, String> mine) {
        List<Raid.Member> members = new ArrayList<Raid.Member>();
        List<DiskImage> all = new ArrayList<DiskImage>(Collections.singletonList(img));
        all.addAll(x.disks);
        for (DiskImage d : all) {
            try {
                for (long[] r : regions(d)) {
                    Raid.Member m = Raid.member(d, r[0], r[1]);
                    if (m != null) members.add(m);
                }
            } catch (IOException | RuntimeException e) {
                // this disk has nothing to give
            }
        }
        for (List<Raid.Member> set : Raid.sets(members)) {
            List<Raid.Member> l = Raid.best(set);
            Raid.Member m = l.get(0);
            String what = Raid.level(m.level) + Lang.t(" Linux") + (m.name.isEmpty() ? "" : Lang.t(" « ") + m.name + Lang.t(" »"));
            String lack = Raid.lack(l);
            if (lack != null) {
                if (mine.containsKey("md:" + m.set)) x.incomplete.add(what + Lang.t(" : ") + lack);
                continue;
            }
            try {
                x.arrays.add(Raid.build(l));
                Raid.Member here = m;
                for (Raid.Member k : l) if (k.img == img) here = k;
                x.first.add(here);
                if (m.level != 1) x.notes.add(what + Lang.t(" : ") + l.size() + Lang.t(" disques sur ") + m.disks + (l.size() < m.disks ? Lang.t(", ce qui manque est calculé") : ""));
            } catch (IOException e) {
                x.incomplete.add(what + Lang.t(" : ") + e.getMessage());
            }
        }
    }

    /** For the sets that are not arrays: are all the disks there? */
    private static void missing(Found x, DiskImage img, String id, String what) {
        if (id.startsWith("md:")) return;
        int here = 0;
        List<DiskImage> open = new ArrayList<DiskImage>(Collections.singletonList(img));
        open.addAll(x.disks);
        open.addAll(x.arrays);
        for (DiskImage d : open) if (of(d).containsKey(id)) here++;
        int tab = what.indexOf('\t'), all = Integer.parseInt(what.substring(tab + 1));
        what = what.substring(0, tab) + Lang.t(" : ") + here + (here > 1 ? Lang.t(" disques ouverts ensemble") : Lang.t(" disque ouvert"));
        if (here < all) x.incomplete.add(what);
        else x.notes.add(what);
    }
}

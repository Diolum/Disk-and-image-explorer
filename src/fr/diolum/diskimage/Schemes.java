package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Partition tables other than MBR and GPT: Apple (APM), BSD (disklabel and disklabel64), Sun (SPARC and x86),
 * SGI, Amiga (RDB), Atari (AHDI), as well as LVM2 logical volumes and Linux RAID (md) members.
 */
final class Schemes {
    private Schemes() { }

    /** A partition found: short name, start and size in bytes, displayed type, and its own image if it has one. */
    static final class Part {
        final String name, type;
        final long start, bytes;
        String label;
        DiskImage image;

        Part(String name, long start, long bytes, String type) {
            this.name = name;
            this.start = start;
            this.bytes = bytes;
            this.type = type;
        }
    }

    static String utf8z(byte[] b, int o, int n) {
        int e = o;
        while (e < o + n && e < b.length && b[e] != 0) e++;
        return new String(b, o, e - o, StandardCharsets.UTF_8);
    }

    static String cstr(byte[] b, int o, int n) {
        int e = o;
        while (e < o + n && b[e] != 0) e++;
        return new String(b, o, e - o, StandardCharsets.ISO_8859_1).trim();
    }

    // ---------------------------------------------------------------- Apple Partition Map

    static List<Part> apm(DiskImage img, long base, long limit) throws IOException {
        byte[] b0 = img.read(base, 512);
        if (b0[0] != 'E' || b0[1] != 'R') return null;
        int bs = Bin.u16be(b0, 2);
        if (bs != 512 && bs != 1024 && bs != 2048 && bs != 4096) bs = 512;
        int step = bs;
        byte[] e = img.read(base + bs, 512);
        if (e[0] != 'P' || e[1] != 'M') {
            step = 512;
            e = img.read(base + 512, 512);
            if (e[0] != 'P' || e[1] != 'M') return null;
        }
        int count = (int) Math.min(Bin.be32(e, 4), 256);
        List<Part> out = new ArrayList<Part>();
        for (int i = 0; i < count; i++) {
            e = img.read(base + (long) step * (i + 1), 512);
            if (e[0] != 'P' || e[1] != 'M') break;
            long start = Bin.be32(e, 8) * step, size = Bin.be32(e, 12) * step;
            String name = cstr(e, 16, 32), type = cstr(e, 48, 32);
            if (type.equals("Apple_partition_map") || type.equals("Apple_Free") || type.equals("Apple_Void")) continue;
            if (start + size > limit) size = Math.max(0, limit - start);
            Part p = new Part("p" + (i + 1), base + start, size, type);
            if (!name.isEmpty() && !name.equals("untitled")) p.label = name;
            out.add(p);
        }
        return out;
    }

    // ---------------------------------------------------------------- BSD disklabel

    private static final String[] BSD_FS = { Lang.t("inutilisée"), "swap", "Sixth Edition", "Seventh Edition", "System V", "V7 1K", "Eighth Edition",
            "BSD FFS", "MS-DOS", "BSD LFS", Lang.t("autre"), "HPFS", "ISO 9660", Lang.t("amorçage"), "Vinum", "RAIDFrame", "Filecore", "ext2", "NTFS",
            "?", "CCD", "jfs2", "Apple UFS", "HAMMER", "HAMMER2", "UDF", "?", "EFS", "ZFS" };

    /** A BSD disklabel in the second sector of the area (slice or whole disk). */
    static List<Part> bsd(DiskImage img, long base, long bytes, String prefix) throws IOException {
        if (bytes < 1024) return null;
        byte[] l = null;
        int at = 512;
        for (int o : new int[] { 512, 64, 576 }) {
            byte[] c = img.read(base + o, 512);
            long m = Bin.u32(c, 0);
            if (m == 0x82564557L || m == 0xC4464C59L) {
                l = c;
                at = o;
                break;
            }
        }
        if (l == null) return null;
        long magic = Bin.u32(l, 0);
        List<Part> out = new ArrayList<Part>();
        if (magic == 0x82564557L && Bin.u32(l, 132) == 0x82564557L) {
            int n = Math.min(Bin.u16(l, 138), 22);
            long rawOff = n > 2 ? Bin.u32(l, 148 + 2 * 16 + 4) : 0;
            for (int i = 0; i < n; i++) {
                if (i == 2) continue;
                int o = 148 + 16 * i;
                long size = Bin.u32(l, o), off = Bin.u32(l, o + 4);
                int fs = Bin.u8(l, o + 12);
                if (size == 0 || fs == 0 || off < rawOff) continue;
                out.add(new Part(prefix + (char) ('a' + i), base + (off - rawOff) * 512, size * 512, "BSD " + bsdType(fs)));
            }
            return out;
        }
        if (magic == 0xC4464C59L) {
            int n = (int) Math.min(Bin.u32(l, 12), 16);
            byte[] t = img.read(base + at + 200, 64 * n);
            for (int i = 0; i < n; i++) {
                if (i == 2) continue;
                long off = Bin.u64(t, 64 * i), size = Bin.u64(t, 64 * i + 8);
                int fs = Bin.u8(t, 64 * i + 16);
                if ((off == 0 && size == 0) || fs == 0) continue;
                out.add(new Part(prefix + (char) ('a' + i), base + off, size, "BSD " + bsdType(fs)));
            }
            return out;
        }
        return null;
    }

    private static String bsdType(int t) { return t < BSD_FS.length ? BSD_FS[t] : "type " + t; }

    // ---------------------------------------------------------------- Sun

    /** Sun (SPARC) label at sector 0, big-endian, partitions in cylinders. */
    static List<Part> sun(DiskImage img, long base, long limit) throws IOException {
        byte[] l = img.read(base, 512);
        if (Bin.u16be(l, 508) != 0xDABE) return null;
        int sum = 0;
        for (int i = 0; i < 512; i += 2) sum ^= Bin.u16be(l, i);
        if (sum != 0) return null;
        long nhead = Bin.u16be(l, 436), nsect = Bin.u16be(l, 438);
        List<Part> out = new ArrayList<Part>();
        for (int i = 0; i < 8; i++) {
            long cyl = Bin.be32(l, 444 + 8 * i), n = Bin.be32(l, 448 + 8 * i);
            int tag = Bin.u16be(l, 142 + 4 * i);
            if (n == 0 || tag == 5) continue; // 5 = whole disk
            out.add(new Part("s" + i, base + cyl * nhead * nsect * 512, n * 512, "Sun " + sunTag(tag)));
        }
        return out;
    }

    /** Solaris x86 VTOC, in sector 1 of an MBR partition of type 0xBF (or the old 0x82). */
    static List<Part> solarisX86(DiskImage img, long base, long bytes) throws IOException {
        if (bytes < 1024) return null;
        byte[] v = img.read(base + 512, 512);
        if (Bin.u32(v, 12) != 0x600DDEEEL) return null;
        int n = Math.min(Bin.u16(v, 30), 16);
        List<Part> out = new ArrayList<Part>();
        for (int i = 0; i < n; i++) {
            int o = 72 + 12 * i, tag = Bin.u16(v, o);
            long start = Bin.u32(v, o + 4), size = Bin.u32(v, o + 8);
            if (size == 0 || tag == 5) continue;
            out.add(new Part("s" + i, base + start * 512, size * 512, "Solaris " + sunTag(tag)));
        }
        return out;
    }

    private static String sunTag(int t) {
        switch (t) {
            case 1: return Lang.t("amorçage");
            case 2: return Lang.t("racine");
            case 3: return "swap";
            case 4: return "usr";
            case 6: return "stand";
            case 7: return "var";
            case 8: return "home";
            case 0x82: return "Linux swap";
            case 0x83: return "Linux";
            default: return "tag " + t;
        }
    }

    // ---------------------------------------------------------------- SGI

    static List<Part> sgi(DiskImage img, long base, long limit) throws IOException {
        byte[] h = img.read(base, 512);
        if (Bin.be32(h, 0) != 0x0BE5A941L) return null;
        List<Part> out = new ArrayList<Part>();
        for (int i = 0; i < 16; i++) {
            int o = 312 + 12 * i;
            long n = Bin.be32(h, o), first = Bin.be32(h, o + 4);
            int type = (int) Bin.be32(h, o + 8);
            if (n == 0 || type == 0 || type == 6 || type == 8) continue; // volume header, whole volume
            out.add(new Part("p" + i, base + first * 512, n * 512, "SGI " + sgiType(type)));
        }
        return out;
    }

    private static String sgiType(int t) {
        switch (t) {
            case 3: return "swap";
            case 4: return "BSD";
            case 5: return "System V";
            case 7: return "volume";
            case 10: return "XFS";
            case 11: return Lang.t("journal XFS");
            case 12: return "XLV";
            case 13: return "XVM";
            case 0x82: return "Linux swap";
            case 0x83: return "Linux";
            default: return "type " + t;
        }
    }

    // ---------------------------------------------------------------- Amiga RDB

    static List<Part> amiga(DiskImage img, long base, long limit) throws IOException {
        byte[] r = null;
        for (int i = 0; i < 16; i++) {
            byte[] b = img.read(base + i * 512L, 512);
            if (Bin.latin1(b, 0, 4).equals("RDSK")) {
                r = b;
                break;
            }
        }
        if (r == null) return null;
        List<Part> out = new ArrayList<Part>();
        long blk = Bin.be32(r, 28);
        for (int guard = 0; guard < 64 && blk != 0xFFFFFFFFL && blk != 0; guard++) {
            byte[] p = img.read(base + blk * 512, 512);
            if (!Bin.latin1(p, 0, 4).equals("PART")) break;
            int nl = Bin.u8(p, 36);
            String name = new String(p, 37, Math.min(nl, 30), StandardCharsets.ISO_8859_1);
            long sizeBlock = Bin.be32(p, 132) * 4, surfaces = Bin.be32(p, 140), perTrack = Bin.be32(p, 148);
            long low = Bin.be32(p, 164), high = Bin.be32(p, 168);
            long cyl = surfaces * perTrack * (sizeBlock == 0 ? 512 : sizeBlock);
            String dos = Bin.latin1(p, 192, 3);
            int ver = Bin.u8(p, 195);
            String type = dos.equals("DOS") ? "Amiga " + (ver == 0 ? "OFS" : ver == 1 ? "FFS" : Lang.t("FFS (variante ") + ver + ")") : "Amiga " + Bin.latin1(p, 192, 4).trim();
            Part part = new Part(name.isEmpty() ? "p" + (out.size() + 1) : name, base + low * cyl, (high - low + 1) * cyl, type);
            out.add(part);
            blk = Bin.be32(p, 16);
        }
        return out;
    }

    // ---------------------------------------------------------------- Atari AHDI

    static List<Part> atari(DiskImage img, long base, long limit) throws IOException {
        byte[] r = img.read(base, 512);
        List<Part> out = new ArrayList<Part>();
        for (int i = 0; i < 4; i++) {
            int o = 0x1C6 + 12 * i, flag = Bin.u8(r, o);
            String id = Bin.latin1(r, o + 1, 3);
            long start = Bin.be32(r, o + 4), size = Bin.be32(r, o + 8);
            if ((flag & 1) == 0) continue;
            if (!id.matches("[A-Z0-9]{3}")) return null;
            if (size == 0 || (start + size) * 512 > limit + 512) return null;
            if (id.equals("XGM")) {
                long ext = start;
                for (int guard = 0; guard < 64; guard++) {
                    byte[] x = img.read(base + ext * 512, 512);
                    int xo = 0x1C6;
                    if ((Bin.u8(x, xo) & 1) == 0) break;
                    out.add(new Part("p" + (out.size() + 1), base + (ext + Bin.be32(x, xo + 4)) * 512, Bin.be32(x, xo + 8) * 512,
                            "Atari " + Bin.latin1(x, xo + 1, 3)));
                    if ((Bin.u8(x, xo + 12) & 1) == 0 || !Bin.latin1(x, xo + 13, 3).equals("XGM")) break;
                    ext = start + Bin.be32(x, xo + 16);
                }
                continue;
            }
            out.add(new Part("p" + (out.size() + 1), base + start * 512, size * 512, "Atari " + id));
        }
        return out.isEmpty() ? null : out;
    }

    // ---------------------------------------------------------------- LVM2

    /** LVM2 physical volume: returns its (linear) logical volumes or null. */
    static List<Part> lvm(DiskImage img, long base, long bytes, List<String> notes) throws IOException {
        if (bytes < 4096) return null;
        byte[] label = null;
        long labelAt = 0;
        for (int s = 0; s < 4; s++) {
            byte[] b = img.read(base + s * 512L, 512);
            if (Bin.latin1(b, 0, 8).equals("LABELONE") && Bin.latin1(b, 24, 8).equals("LVM2 001")) {
                label = b;
                labelAt = s * 512L;
                break;
            }
        }
        if (label == null) return null;
        long pvh = labelAt + Bin.u32(label, 20);
        byte[] h = img.read(base + pvh, 512);
        int p = 40;
        while (p + 16 <= 512 && Bin.u64(h, p) != 0) p += 16;
        p += 16;
        String text = null;
        while (p + 16 <= 512 && Bin.u64(h, p) != 0) {
            long mdaOff = Bin.u64(h, p), mdaSize = Bin.u64(h, p + 8);
            byte[] m = img.read(base + mdaOff, 512);
            if (Bin.latin1(m, 4, 16).equals(" LVM2 x[5A%r0N*>")) {
                long off = Bin.u64(m, 40), size = Bin.u64(m, 48);
                if (size > 0 && size < (16 << 20)) {
                    byte[] t = new byte[(int) size];
                    if (off + size <= mdaSize) {
                        img.read(base + mdaOff + off, t, 0, t.length);
                    } else {
                        int first = (int) (mdaSize - off);
                        img.read(base + mdaOff + off, t, 0, first);
                        img.read(base + mdaOff + 512, t, first, t.length - first);
                    }
                    text = new String(t, StandardCharsets.UTF_8);
                    break;
                }
            }
            p += 16;
        }
        if (text == null) return new ArrayList<Part>();
        return lvmParse(img, base, text, notes);
    }

    /** A "name { ... }" block: the contents between the matching braces. */
    private static String block(String t, int open) {
        int depth = 0;
        for (int i = open; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '"') {
                i = t.indexOf('"', i + 1);
                if (i < 0) break;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return t.substring(open + 1, i);
            }
        }
        return "";
    }

    /** Direct sub-blocks: name to contents. */
    private static Map<String, String> children(String t) {
        Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        Matcher m = Pattern.compile("([A-Za-z0-9_.+-]+)\\s*\\{").matcher(t);
        int from = 0;
        while (m.find(from)) {
            int open = m.end() - 1;
            String body = block(t, open);
            out.put(m.group(1), body);
            from = open + body.length() + 2;
            if (from >= t.length()) break;
        }
        return out;
    }

    private static String value(String t, String key) {
        Matcher m = Pattern.compile("(?m)^\\s*" + Pattern.quote(key) + "\\s*=\\s*(\"[^\"]*\"|[^\\s#]+)").matcher(t);
        if (!m.find()) return null;
        String v = m.group(1);
        return v.startsWith("\"") ? v.substring(1, v.length() - 1) : v;
    }

    private static List<Part> lvmParse(DiskImage img, long base, String text, List<String> notes) {
        List<Part> out = new ArrayList<Part>();
        for (Map.Entry<String, String> vg : children(text).entrySet()) {
            String body = vg.getValue();
            String es = value(body, "extent_size");
            if (es == null) continue;
            long extent = Long.parseLong(es) * 512;
            Map<String, Long> peStart = new HashMap<String, Long>();
            Map<String, String> pvs = children(childBody(body, "physical_volumes"));
            for (Map.Entry<String, String> pv : pvs.entrySet()) {
                String ps = value(pv.getValue(), "pe_start");
                peStart.put(pv.getKey(), ps == null ? 2048 * 512L : Long.parseLong(ps) * 512);
            }
            for (Map.Entry<String, String> lv : children(childBody(body, "logical_volumes")).entrySet()) {
                String lb = lv.getValue();
                String name = vg.getKey() + "-" + lv.getKey();
                String status = lb.substring(0, Math.max(0, lb.indexOf('{') < 0 ? lb.length() : lb.indexOf('{')));
                if (!status.contains("\"VISIBLE\"")) continue; // an internal volume (metadata, spare...)
                List<long[]> runs = new ArrayList<long[]>();
                String problem = null;
                for (Map.Entry<String, String> seg : children(lb).entrySet()) {
                    if (!seg.getKey().startsWith("segment")) continue;
                    String sb = seg.getValue();
                    String type = value(sb, "type");
                    long startExt = Long.parseLong(value(sb, "start_extent")), count = Long.parseLong(value(sb, "extent_count"));
                    String sc = value(sb, "stripe_count");
                    if (!"striped".equals(type) || (sc != null && !sc.equals("1"))) {
                        problem = Lang.t("volume « ") + type + (sc != null && !sc.equals("1") ? String.format(Lang.t(" sur %s disques"), sc) : "") + Lang.t(" » non pris en charge");
                        break;
                    }
                    Matcher m = Pattern.compile("stripes\\s*=\\s*\\[\\s*\"([^\"]+)\"\\s*,\\s*(\\d+)").matcher(sb);
                    if (!m.find()) {
                        problem = Lang.t("segment illisible");
                        break;
                    }
                    Long pe = peStart.get(m.group(1));
                    if (pe == null || pvs.size() > 1) {
                        problem = Lang.t("volume réparti sur plusieurs disques physiques");
                        break;
                    }
                    runs.add(new long[] { startExt * extent, base + pe + Long.parseLong(m.group(2)) * extent, count * extent });
                }
                if (problem != null || runs.isEmpty()) {
                    notes.add("LVM " + name + Lang.t(" : ") + (problem == null ? Lang.t("vide") : problem));
                    out.add(new Part(name, base, 0, "LVM (" + (problem == null ? Lang.t("vide") : problem) + ")"));
                    continue;
                }
                Mapped mi = new Mapped(img, runs, name);
                Part part = new Part(name, runs.get(0)[1], mi.size(), Lang.t("volume LVM"));
                part.image = mi;
                out.add(part);
            }
        }
        return out;
    }

    private static String childBody(String body, String name) {
        Matcher m = Pattern.compile(Pattern.quote(name) + "\\s*\\{").matcher(body);
        return m.find() ? block(body, m.end() - 1) : "";
    }

    /** An image made of pieces of another image (LVM logical volume). */
    static final class Mapped extends DiskImage {
        private final DiskImage src;
        private final long[] logical, physical, length;
        private final long size;
        private final String name;

        Mapped(DiskImage src, List<long[]> runs, String name) {
            this.src = src;
            this.name = name;
            int n = runs.size();
            logical = new long[n];
            physical = new long[n];
            length = new long[n];
            long s = 0;
            for (int i = 0; i < n; i++) {
                logical[i] = runs.get(i)[0];
                physical[i] = runs.get(i)[1];
                length[i] = runs.get(i)[2];
                s = Math.max(s, logical[i] + length[i]);
            }
            size = s;
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume logique ") + name; }

        /**
         * The sectors this mapping redirects, as {targetOnSource, bytesFrom, length}: where a backup copy is read
         * instead of the destroyed original. The base run (the partition read in place) is the longest one that
         * starts at logical offset 0; every other run overrides a piece of it with a copy taken elsewhere on the
         * disk. Writing each copy to its target restores the original. Empty when the mapping redirects nothing.
         */
        List<long[]> redirects() {
            long base = -1, best = -1;
            for (int i = 0; i < logical.length; i++) if (logical[i] == 0 && length[i] > best) { best = length[i]; base = physical[i]; }
            List<long[]> out = new ArrayList<long[]>();
            if (base < 0) return out;
            for (int i = 0; i < logical.length; i++) {
                long target = base + logical[i];
                if (physical[i] != target) out.add(new long[] { target, physical[i], length[i] });
            }
            return out;
        }

        private int find(long pos) {
            for (int i = 0; i < logical.length; i++) if (pos >= logical[i] && pos < logical[i] + length[i]) return i;
            return -1;
        }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int i = find(pos);
                int n;
                if (i < 0) {
                    n = len;
                    for (int k = 0; k < logical.length; k++) if (logical[k] > pos) n = (int) Math.min(n, logical[k] - pos);
                    java.util.Arrays.fill(buf, off, off + n, (byte) 0);
                } else {
                    n = (int) Math.min(len, logical[i] + length[i] - pos);
                    src.read(physical[i] + pos - logical[i], buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public String writeRefusal() { return src.writeRefusal(); }

        @Override public void write(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int i = find(pos);
                if (i < 0) throw new IOException(Lang.t("écriture hors du volume logique"));
                int n = (int) Math.min(len, logical[i] + length[i] - pos);
                src.write(physical[i] + pos - logical[i], buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() { }
    }

    // ---------------------------------------------------------------- Linux RAID (md)

    /** A Linux RAID 1 member: the data area; null if it is not an md RAID member. */
    static Part md(DiskImage img, long base, long bytes, String name) throws IOException {
        if (bytes < 128 * 1024) return null;
        long[] at = { 4096, 0, (bytes - 8192) & ~4095L };
        for (long a : at) {
            byte[] s = img.read(base + a, 256);
            if (Bin.u32(s, 0) != 0xA92B4EFCL || Bin.u32(s, 4) != 1) continue;
            int level = Bin.i32(s, 72);
            String setName = cstr(s, 32, 32);
            long dataOff = Bin.u64(s, 128) * 512, dataSize = Bin.u64(s, 136) * 512;
            Part p = new Part(name, base + dataOff, Math.min(dataSize, bytes - dataOff), level == 1 ? Lang.t("RAID 1 Linux") : Lang.t("RAID Linux niveau ") + level);
            p.label = setName.isEmpty() ? null : setName;
            return level == 1 ? p : new Part(name, base, bytes, Lang.t("RAID Linux niveau ") + level + Lang.t(" (membre seul, non lisible)"));
        }
        long sb90 = ((bytes & ~65535L) - 65536);
        if (sb90 > 0) {
            byte[] s = img.read(base + sb90, 64);
            if (Bin.u32(s, 0) == 0xA92B4EFCL && Bin.u32(s, 4) == 0) {
                int level = Bin.i32(s, 28);
                if (level == 1) return new Part(name, base, sb90, Lang.t("RAID 1 Linux (0.90)"));
                return new Part(name, base, bytes, Lang.t("RAID Linux niveau ") + level + Lang.t(" (membre seul, non lisible)"));
            }
        }
        return null;
    }
}

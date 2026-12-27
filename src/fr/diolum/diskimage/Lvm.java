package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Linux logical volumes (LVM2). A physical volume carries, in plain text, the description of the whole group: this class
 * rebuilds every logical volume whose pieces are on the open disk. Supported: linear and striped volumes, mirrors (one
 * healthy copy is enough), thin volumes and their snapshots (Proxmox, containers), and the origin of a cached volume.
 */
final class Lvm {
    private final DiskImage img;
    private final long base;
    private final List<String> notes;
    private String vg;
    private long extent;
    /** Where the data of each physical volume starts; null for those that are not on this disk. */
    private final Map<String, Long> start = new HashMap<String, Long>();
    private Map<String, String> volumes;
    private final Map<String, DiskImage> done = new HashMap<String, DiskImage>();
    private final Map<String, Thin.Pool> pools = new HashMap<String, Thin.Pool>();

    /** Why a volume cannot be rebuilt. */
    private static final class Missing extends IOException {
        private static final long serialVersionUID = 1L;

        Missing(String why) { super(why); }
    }

    private Lvm(DiskImage img, long base, List<String> notes) {
        this.img = img;
        this.base = base;
        this.notes = notes;
    }

    /** The group that the physical volume at base belongs to: { identifier, name, number of physical volumes }, or null. */
    static String[] group(DiskImage img, long base, long bytes) throws IOException {
        if (bytes < 4096) return null;
        byte[] h = header(img, base);
        String t = h == null ? null : newest(img, base, h);
        if (t == null) return null;
        for (Map.Entry<String, String> g : children(t).entrySet())
            if (value(g.getValue(), "extent_size") != null)
                return new String[] { String.valueOf(value(g.getValue(), "id")), g.getKey(), String.valueOf(children(childBody(g.getValue(), "physical_volumes")).size()) };
        return null;
    }

    /** The most recent valid text among the one or two copies kept at the start and at the end of the volume. */
    private static String newest(DiskImage img, long base, byte[] h) throws IOException {
        int p = 40;
        while (p + 16 <= 512 && Bin.u64(h, p) != 0) p += 16;
        String text = null;
        long best = -1;
        for (p += 16; p + 16 <= 512 && Bin.u64(h, p) != 0; p += 16) {
            String t = text(img, base + Bin.u64(h, p), Bin.u64(h, p + 8));
            if (t == null) continue;
            Matcher m = Pattern.compile("(?m)^\\s*seqno\\s*=\\s*(\\d+)").matcher(t);
            long n = m.find() ? Long.parseLong(m.group(1)) : 0;
            if (n > best) {
                best = n;
                text = t;
            }
        }
        return text;
    }

    /** The logical volumes of the physical volume placed at base; an empty list if its text is damaged, null if it is not one. */
    static List<Schemes.Part> read(DiskImage img, long base, long bytes, List<String> notes) throws IOException {
        if (bytes < 4096) return null;
        byte[] h = header(img, base);
        if (h == null) return null;
        String id = Bin.latin1(h, 0, 32);
        String text = newest(img, base, h);
        List<Schemes.Part> out = new ArrayList<Schemes.Part>();
        if (text == null) return out;
        for (Map.Entry<String, String> g : children(text).entrySet()) {
            if (value(g.getValue(), "extent_size") == null) continue;
            new Lvm(spread(img, base, g.getValue()) ? img.pool : img, base, notes).group(g.getKey(), g.getValue(), id, out);
        }
        return out;
    }

    /** True when the group also takes up other disks opened with this one. */
    private static boolean spread(DiskImage img, long base, String body) throws IOException {
        if (img.pool == null) return false;
        Map<String, String> pvs = children(childBody(body, "physical_volumes"));
        int here = 1;
        for (long at : partitions(img)) if (at != base && header(img, at) != null) here++;
        return pvs.size() > here;
    }

    /** The header of the physical volume at base: its identifier, its size, then where everything is. null: not one. */
    private static byte[] header(DiskImage img, long base) throws IOException {
        for (int s = 0; s < 4; s++) {
            byte[] b = img.read(base + s * 512L, 512);
            if (Bin.latin1(b, 0, 8).equals("LABELONE") && Bin.latin1(b, 24, 8).equals("LVM2 001"))
                return img.read(base + s * 512L + Bin.u32(b, 20), 512);
        }
        return null;
    }

    /** Where the partitions of the disk start, for a group extended over a second partition of the same disk. */
    private static List<Long> partitions(DiskImage img) throws IOException {
        List<Long> out = new ArrayList<Long>();
        if (img instanceof Joined) {
            Joined j = (Joined) img;
            for (int i = 0; i < j.count(); i++) {
                if (i > 0) out.add(i * Joined.STEP);
                for (long at : partitions(j.disk(i))) out.add(i * Joined.STEP + at);
            }
            return out;
        }
        byte[] mbr = img.read(0, 512);
        long extended = 0;
        for (int i = 0; i < 4; i++) {
            int type = Bin.u8(mbr, 450 + 16 * i);
            long at = Bin.u32(mbr, 454 + 16 * i);
            if (type == 0x05 || type == 0x0F || type == 0x85) extended = at;
            else if (type != 0) out.add(at * 512);
        }
        for (long e = extended, n = 0; e != 0 && n < 128 && e * 512 < img.size(); n++) {
            byte[] b = img.read(e * 512, 512);
            if (Bin.u16(b, 510) != 0xAA55) break;
            if (b[450] != 0) out.add((e + Bin.u32(b, 454)) * 512);
            e = b[466] == 0 ? 0 : extended + Bin.u32(b, 470);
        }
        byte[] g = img.read(512, 512);
        if (Bin.latin1(g, 0, 8).equals("EFI PART") && Bin.u32(g, 84) == 128) {
            byte[] t = img.read(Bin.u64(g, 72) * 512, (int) Math.min(1024, Bin.u32(g, 80)) * 128);
            for (int o = 0; o < t.length; o += 128) if (Bin.u64(t, o + 32) > 0) out.add(Bin.u64(t, o + 32) * 512);
        }
        return out;
    }

    private static String text(DiskImage img, long at, long room) throws IOException {
        byte[] m = img.read(at, 512);
        if (!Bin.latin1(m, 4, 16).equals(" LVM2 x[5A%r0N*>")) return null;
        long off = Bin.u64(m, 40), size = Bin.u64(m, 48);
        if (size <= 0 || size >= (16 << 20) || off < 512 || off >= room) return null;
        byte[] t = new byte[(int) size];
        // The area is used as a ring: a text can go on at its start.
        int first = (int) Math.min(size, room - off);
        img.read(at + off, t, 0, first);
        if (first < size) img.read(at + 512, t, first, t.length - first);
        return new String(t, StandardCharsets.UTF_8);
    }

    private void group(String name, String body, String id, List<Schemes.Part> out) {
        vg = name;
        extent = Long.parseLong(value(body, "extent_size")) * 512;
        Map<String, String> pvs = children(childBody(body, "physical_volumes"));
        Map<String, Long> here = new HashMap<String, Long>();
        if (pvs.size() > 1) {
            try {
                for (long at : partitions(img)) {
                    byte[] h = at == base || at + 4096 > img.size() ? null : header(img, at);
                    if (h != null) here.put(Bin.latin1(h, 0, 32), at);
                }
            } catch (IOException | RuntimeException e) {
                here.clear();
            }
        }
        here.put(id, base);
        for (Map.Entry<String, String> pv : pvs.entrySet()) {
            String i = value(pv.getValue(), "id"), ps = value(pv.getValue(), "pe_start");
            Long at = pvs.size() == 1 ? Long.valueOf(base) : i == null ? null : here.get(i.replace("-", ""));
            start.put(pv.getKey(), at == null ? null : at + (ps == null ? 2048 * 512L : Long.parseLong(ps) * 512));
            if (at != null && at < base) {
                // The group is listed once, with the first of its partitions.
                notes.add(Lang.t("Cette partition prolonge le groupe LVM ") + vg + Lang.t(", déjà lu depuis une autre partition"));
                return;
            }
        }
        volumes = children(childBody(body, "logical_volumes"));
        for (Map.Entry<String, String> lv : volumes.entrySet()) {
            String lb = lv.getValue(), full = vg + "-" + lv.getKey();
            int brace = lb.indexOf('{');
            // An internal volume (metadata, spare, one side of a mirror...) has no VISIBLE status.
            if (!(brace < 0 ? lb : lb.substring(0, brace)).contains("\"VISIBLE\"")) continue;
            if ("thin-pool".equals(type(lb))) {
                notes.add("LVM " + full + Lang.t(" : réserve de volumes légers (thin pool)"));
                continue;
            }
            try {
                DiskImage d = volume(lv.getKey(), 0);
                Schemes.Part part = new Schemes.Part(full, base, d.size(), Lang.t("volume LVM"));
                if (d instanceof Schemes.Mapped) part = new Schemes.Part(full, ((Schemes.Mapped) d).first(), d.size(), Lang.t("volume LVM"));
                part.image = d;
                out.add(part);
            } catch (IOException | RuntimeException e) {
                String why = e instanceof Missing ? e.getMessage() : Lang.t("description illisible");
                notes.add("LVM " + full + Lang.t(" : ") + why);
                out.add(new Schemes.Part(full, base, 0, "LVM (" + why + ")"));
            }
        }
    }

    private static String type(String lv) {
        for (Map.Entry<String, String> s : children(lv).entrySet()) if (s.getKey().startsWith("segment")) return value(s.getValue(), "type");
        return null;
    }

    // ---------------------------------------------------------------- one logical volume

    private DiskImage volume(String name, int depth) throws IOException {
        DiskImage d = done.get(name);
        if (d != null) return d;
        String body = volumes.get(name);
        if (body == null || depth > 8) throw new Missing(Lang.t("description illisible"));
        List<Object[]> parts = new ArrayList<Object[]>();
        for (Map.Entry<String, String> s : children(body).entrySet()) {
            if (!s.getKey().startsWith("segment")) continue;
            String t = s.getValue();
            long from = Long.parseLong(value(t, "start_extent")) * extent, size = Long.parseLong(value(t, "extent_count")) * extent;
            parts.add(new Object[] { from, size, segment(name, t, size, depth) });
        }
        if (parts.isEmpty()) throw new Missing(Lang.t("vide"));
        // Pieces placed directly on the physical volume make a single map; it can also be written to.
        List<long[]> runs = new ArrayList<long[]>();
        boolean plain = true;
        for (Object[] p : parts) {
            if (p[2] instanceof long[]) runs.add(new long[] { (Long) p[0], ((long[]) p[2])[0], (Long) p[1] });
            else plain = false;
        }
        if (plain) d = new Schemes.Mapped(img, runs, vg + "-" + name);
        else d = new Pieces(parts, img, vg + "-" + name);
        done.put(name, d);
        return d;
    }

    /** What a segment is made of: a position on the physical volume, or another image. */
    private Object segment(String name, String s, long size, int depth) throws IOException {
        String type = value(s, "type");
        if ("striped".equals(type) || "linear".equals(type)) {
            List<Object[]> at = list(s, "stripes");
            if (at.isEmpty()) throw new Missing(Lang.t("segment illisible"));
            long[] pos = new long[at.size()];
            for (int i = 0; i < pos.length; i++) {
                String pv = (String) at.get(i)[0];
                Long from = start.get(pv);
                if (from == null) throw new Missing(Lang.t("volume réparti sur plusieurs disques physiques"));
                pos[i] = from + (Long) at.get(i)[1] * extent;
            }
            if (pos.length == 1) return pos;
            return new Striped(img, pos, Long.parseLong(value(s, "stripe_size")) * 512, size, name);
        }
        if ("mirror".equals(type) || "raid1".equals(type)) {
            // Copies of the same data: the first one that is on this disk will do.
            Missing why = null;
            for (Object[] m : list(s, type.equals("mirror") ? "mirrors" : "raids")) {
                String side = (String) m[0];
                if (side.contains("_rmeta_")) continue;
                try {
                    return new ReadOnly(volume(side, depth + 1), Lang.t("ce volume LVM est un miroir : le modifier ici désaccorderait ses copies"));
                } catch (Missing e) {
                    why = e;
                }
            }
            throw why != null ? why : new Missing(Lang.t("segment illisible"));
        }
        if (type != null && (type.startsWith("raid4") || type.startsWith("raid5") || type.startsWith("raid6") || type.startsWith("raid10"))) return raid(s, type, size, depth);
        if ("thin".equals(type)) {
            String pool = value(s, "thin_pool");
            Thin.Pool p = pools.get(pool);
            if (p == null) {
                String t = volumes.get(pool);
                String seg = t == null ? null : children(t).get("segment1");
                if (seg == null) throw new Missing(Lang.t("segment illisible"));
                p = new Thin.Pool(volume(value(seg, "metadata"), depth + 1), volume(value(seg, "pool"), depth + 1), Long.parseLong(value(seg, "chunk_size")) * 512);
                pools.put(pool, p);
            }
            return new Thin(p, Long.parseLong(value(s, "device_id")), size, vg + "-" + name);
        }
        if ("cache".equals(type) || "writecache".equals(type)) {
            notes.add("LVM " + vg + "-" + name + Lang.t(" : volume avec cache, lu sans lui ; les dernières écritures peuvent manquer"));
            return new ReadOnly(volume(value(s, "origin"), depth + 1), Lang.t("ce volume LVM a un cache : il ne peut pas être modifié ici"));
        }
        throw new Missing(Lang.t("volume « ") + type + Lang.t(" » non pris en charge"));
    }

    private static final List<String> TURNS = java.util.Arrays.asList("la", "ra", "ls", "rs");

    /** The RAID levels of LVM are those of Linux RAID, over volumes instead of disks. */
    private Object raid(String s, String type, long size, int depth) throws IOException {
        List<Raid.Member> l = new ArrayList<Raid.Member>();
        List<Object[]> sides = list(s, "raids");
        String turn = type.indexOf('_') < 0 ? "" : type.substring(type.indexOf('_') + 1);
        int level = type.startsWith("raid10") ? 10 : type.charAt(4) - '0', disks = 0;
        for (Object[] m : sides) if (!((String) m[0]).contains("_rmeta_")) disks++;
        int layout = level == 10 ? type.equals("raid10") || type.equals("raid10_near") ? 0x102 : -1
                : level == 4 ? 0 : level == 5 ? turn.isEmpty() ? 2 : turn.equals("n") ? 5 : TURNS.indexOf(turn)
                : turn.isEmpty() || turn.equals("zr") ? 8 : turn.equals("nr") ? 9 : turn.equals("nc") ? 10 : -1;
        if (layout < 0) throw new Missing(Lang.t("volume « ") + type + Lang.t(" » non pris en charge"));
        int role = 0;
        for (Object[] m : sides) {
            String side = (String) m[0];
            if (side.contains("_rmeta_")) continue;
            Raid.Member x = new Raid.Member();
            x.name = "";
            x.level = level;
            x.layout = layout;
            x.disks = disks;
            x.role = role++;
            x.chunk = value(s, "stripe_size") == null ? 65536 : Long.parseLong(value(s, "stripe_size")) * 512;
            try {
                x.img = volume(side, depth + 1);
            } catch (Missing e) {
                continue;
            }
            x.bytes = x.img.size();
            l.add(x);
        }
        if (l.isEmpty() || Raid.lack(l) != null) throw new Missing(Lang.t("volume réparti sur plusieurs disques physiques"));
        return new ReadOnly(Raid.build(l), Lang.t("un RAID reconstitué est en lecture seule"));
    }

    // ---------------------------------------------------------------- the images behind the volumes

    /** A volume that must not be changed through this program. */
    static final class ReadOnly extends DiskImage {
        private final DiskImage src;
        private final String why;

        ReadOnly(DiskImage src, String why) {
            this.src = src;
            this.why = why;
        }

        @Override public long size() { return src.size(); }

        @Override public String description() { return src.description(); }

        @Override public String writeRefusal() { return why; }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException { src.read(pos, buf, off, len); }

        @Override public void close() { }
    }

    /** A volume whose segments are of different kinds. */
    private static final class Pieces extends DiskImage {
        private final long[] from, to, direct;
        private final DiskImage[] image;
        private final DiskImage img;
        private final String name;
        private long size;
        private String why;

        Pieces(List<Object[]> parts, DiskImage img, String name) {
            int n = parts.size();
            this.img = img;
            this.name = name;
            from = new long[n];
            to = new long[n];
            direct = new long[n];
            image = new DiskImage[n];
            for (int i = 0; i < n; i++) {
                Object[] p = parts.get(i);
                from[i] = (Long) p[0];
                to[i] = from[i] + (Long) p[1];
                size = Math.max(size, to[i]);
                if (p[2] instanceof long[]) direct[i] = ((long[]) p[2])[0];
                else image[i] = (DiskImage) p[2];
                if (image[i] != null && why == null) why = image[i].writeRefusal();
            }
            if (why == null) why = Lang.t("ce volume LVM est fait de morceaux de sortes différentes : il est en lecture seule ici");
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume logique ") + name; }

        @Override public String writeRefusal() { return why; }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int i = 0;
                long next = Long.MAX_VALUE;
                while (i < from.length && !(pos >= from[i] && pos < to[i])) {
                    if (from[i] > pos) next = Math.min(next, from[i]);
                    i++;
                }
                int n = (int) Math.min(len, (i < from.length ? to[i] : next) - pos);
                if (i == from.length) Arrays.fill(buf, off, off + n, (byte) 0);
                else if (image[i] != null) image[i].read(pos - from[i], buf, off, n);
                else img.read(direct[i] + pos - from[i], buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }
    }

    /** Stripes taken in turn from several areas. */
    private static final class Striped extends DiskImage {
        private final DiskImage img;
        private final long[] at;
        private final long stripe, size;
        private final String name;

        Striped(DiskImage img, long[] at, long stripe, long size, String name) {
            this.img = img;
            this.at = at;
            this.stripe = stripe;
            this.size = size;
            this.name = name;
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume logique ") + name; }

        @Override public String writeRefusal() { return null; }

        @Override public void close() { }

        private long where(long pos) {
            long s = pos / stripe;
            return at[(int) (s % at.length)] + s / at.length * stripe + pos % stripe;
        }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int n = (int) Math.min(len, stripe - pos % stripe);
                if (pos >= size) Arrays.fill(buf, off, off + n, (byte) 0);
                else img.read(where(pos), buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void write(long pos, byte[] buf, int off, int len) throws IOException {
            if (pos + len > size) throw new IOException(Lang.t("écriture hors du volume logique"));
            while (len > 0) {
                int n = (int) Math.min(len, stripe - pos % stripe);
                img.write(where(pos), buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }
    }

    /**
     * A thin volume: its blocks are given space only when they are written, and shared with its snapshots. The place of
     * each block is found in a B-tree kept in the pool's metadata.
     */
    private static final class Thin extends DiskImage {

        /** What the thin volumes of a pool have in common. */
        static final class Pool {
            private final DiskImage meta, data;
            private final long chunk, root;
            private final Map<Long, byte[]> nodes = new LinkedHashMap<Long, byte[]>(64, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 1024; }
            };

            Pool(DiskImage meta, DiskImage data, long chunk) throws IOException {
                this.meta = meta;
                this.data = data;
                byte[] s = meta.read(0, 512);
                if (Bin.u64(s, 32) != 27022010L) throw new Missing(Lang.t("métadonnées de volumes légers (thin) illisibles"));
                this.chunk = Bin.u32(s, 336) > 0 ? Bin.u32(s, 336) * 512 : chunk;
                root = Bin.u64(s, 320);
            }

            private byte[] node(long n) throws IOException {
                synchronized (nodes) {
                    byte[] b = nodes.get(n);
                    if (b != null) return b;
                }
                byte[] b = meta.read(n * 4096, 4096);
                if (Bin.u64(b, 8) != n || Bin.u32(b, 16) > Bin.u32(b, 20) || Bin.u32(b, 20) > 252)
                    throw new IOException(Lang.t("métadonnées de volumes légers (thin) illisibles"));
                synchronized (nodes) {
                    nodes.put(n, b);
                }
                return b;
            }

            /** Value found for a key in a tree, -1 if it is not there. */
            long find(long tree, long key) throws IOException {
                for (int depth = 0; depth < 32; depth++) {
                    byte[] b = node(tree);
                    int n = (int) Bin.u32(b, 16), values = 32 + 8 * (int) Bin.u32(b, 20), lo = 0, hi = n;
                    while (lo < hi) {
                        int mid = lo + hi >>> 1;
                        if (Bin.u64(b, 32 + 8 * mid) <= key) lo = mid + 1;
                        else hi = mid;
                    }
                    if (lo == 0) return -1;
                    long v = Bin.u64(b, values + 8 * (lo - 1));
                    if ((Bin.u32(b, 4) & 2) != 0) return Bin.u64(b, 32 + 8 * (lo - 1)) == key ? v : -1;
                    tree = v;
                }
                throw new IOException(Lang.t("métadonnées de volumes légers (thin) illisibles"));
            }
        }

        private final Pool pool;
        private final long size, map;
        private final String name;

        Thin(Pool pool, long device, long size, String name) throws IOException {
            this.pool = pool;
            this.size = size;
            this.name = name;
            map = pool.find(pool.root, device);
            if (map < 0) throw new Missing(Lang.t("métadonnées de volumes légers (thin) illisibles"));
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume logique ") + name; }

        @Override public String writeRefusal() { return Lang.t("un volume LVM léger (thin) est en lecture seule"); }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int n = (int) Math.min(len, pool.chunk - pos % pool.chunk);
                long v = pos >= size ? -1 : pool.find(map, pos / pool.chunk);
                if (v < 0) Arrays.fill(buf, off, off + n, (byte) 0);
                else pool.data.read((v >>> 24) * pool.chunk + pos % pool.chunk, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }
    }

    // ---------------------------------------------------------------- the text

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
        Map<String, String> out = new LinkedHashMap<String, String>();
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

    private static String childBody(String body, String name) {
        Matcher m = Pattern.compile("(?m)^\\s*" + Pattern.quote(name) + "\\s*\\{").matcher(body);
        return m.find() ? block(body, m.end() - 1) : "";
    }

    private static String value(String t, String key) {
        Matcher m = Pattern.compile("(?m)^\\s*" + Pattern.quote(key) + "\\s*=\\s*(\"[^\"]*\"|[^\\s#]+)").matcher(t);
        if (!m.find()) return null;
        String v = m.group(1);
        return v.startsWith("\"") ? v.substring(1, v.length() - 1) : v;
    }

    /** A list of names, each followed or not by a number: stripes = ["pv0", 0, "pv1", 128]. */
    private static List<Object[]> list(String t, String key) {
        List<Object[]> out = new ArrayList<Object[]>();
        Matcher m = Pattern.compile("(?m)^\\s*" + key + "\\s*=\\s*\\[([^\\]]*)\\]").matcher(t);
        if (!m.find()) return out;
        Matcher i = Pattern.compile("\"([^\"]+)\"(?:\\s*,\\s*(\\d+))?").matcher(m.group(1));
        while (i.find()) out.add(new Object[] { i.group(1), i.group(2) == null ? 0L : Long.valueOf(i.group(2)) });
        return out;
    }
}

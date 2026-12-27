package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The previous versions that Windows keeps of an NTFS volume (volume shadow copies): restore points and backups. Before a
 * 16 KB block of the volume is overwritten, Windows puts its old contents aside in "System Volume Information"; a former
 * state of the volume is therefore the present one, with the blocks that were put aside since then.
 */
final class Vss {
    private Vss() { }

    private static final int BLOCK = 0x4000;
    private static final byte[] MARK = { 0x6B, (byte) 0x87, 0x08, 0x38, 0x76, (byte) 0xC1, 0x48, 0x4E, (byte) 0xB7, (byte) 0xAE, 0x04, 0x04, 0x6E, 0x6C, (byte) 0xC7, 0x52 };

    /** A block put aside: where it is now, or, for a block that was only moved, under which place the next version knows it. */
    private static final class Aside {
        long original, moved, at;
        boolean forward, overlay;
        /** For an overlay: which of the 32 sectors of the block it holds. */
        int sectors;
        Aside over;
    }

    /** One former state of the volume, read like a disk image. */
    static final class Snapshot extends DiskImage {
        private final DiskImage volume;
        private final long base;
        long size, created;
        private long list, bitmap, previousBitmap;
        /** The next one in time, null for the most recent. */
        private Snapshot newer;
        private Map<Long, Aside> blocks;
        private Set<Long> moves;
        private byte[] unused, unusedBefore;

        private Snapshot(DiskImage volume, long base) {
            this.volume = volume;
            this.base = base;
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("version précédente du volume, ") + Bin.date(created); }

        @Override public String writeRefusal() { return Lang.t("une version précédente est en lecture seule"); }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException { read(pos, buf, off, len, this); }

        private void read(long pos, byte[] buf, int off, int len, Snapshot asked) throws IOException {
            load();
            while (len > 0) {
                int in = (int) (pos % BLOCK), n = Math.min(len, BLOCK - in);
                long start = pos - in;
                Aside b = blocks.get(start / BLOCK), o = b == null ? null : b.overlay ? b : b.over;
                if (b != null && b.overlay) b = null;
                // Overlays only count for the version they belong to.
                if (o != null && asked == this) {
                    int s = in / 512;
                    boolean held = (o.sectors >>> s & 1) != 0;
                    int e = s;
                    while (e < 32 && (o.sectors >>> e & 1) != 0 == held) e++;
                    n = Math.min(n, e * 512 - in);
                    if (held) {
                        volume.read(base + o.at + in, buf, off, n);
                        pos += n;
                        off += n;
                        len -= n;
                        continue;
                    }
                }
                if (b != null && !(b.forward && newer != null)) volume.read(base + (b.forward ? b.moved : b.at) + in, buf, off, n);
                else if (newer != null) newer.read(b != null ? b.moved + in : pos, buf, off, n, asked);
                else if (asked == this && !moves.contains(start / BLOCK) && unused(unused, start / BLOCK) && (unusedBefore == null || unused(unusedBefore, start / BLOCK)))
                    Arrays.fill(buf, off, off + n, (byte) 0);
                else volume.read(base + pos, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        private static boolean unused(byte[] map, long block) { return block / 8 < map.length && (map[(int) (block / 8)] >>> (int) (block % 8) & 1) != 0; }

        /** Reads the list of blocks put aside, at the first use. */
        private synchronized void load() throws IOException {
            if (blocks != null) return;
            Map<Long, Aside> m = new HashMap<Long, Aside>(), reverse = new HashMap<Long, Aside>();
            Set<Long> seen = new HashSet<Long>();
            for (long at = list; at != 0 && seen.add(at);) {
                byte[] b = block(volume, base, at, 3);
                for (int i = 128; i + 32 <= BLOCK; i += 32) {
                    Aside x = new Aside();
                    x.original = Bin.u64(b, i);
                    x.moved = Bin.u64(b, i + 8);
                    x.at = Bin.u64(b, i + 16);
                    int flags = Bin.i32(b, i + 24);
                    x.sectors = Bin.i32(b, i + 28);
                    x.forward = (flags & 1) != 0;
                    x.overlay = (flags & 2) != 0;
                    if ((flags & 4) != 0 || x.original == 0 && x.moved == 0 && x.at == 0) continue;
                    add(m, reverse, x);
                }
                at = Bin.u64(b, 40);
            }
            unused = bitmap(bitmap);
            unusedBefore = previousBitmap == 0 ? null : bitmap(previousBitmap);
            moves = new HashSet<Long>(reverse.keySet());
            blocks = m;
        }

        /** The blocks are listed in the order of the events: a later one may complete, move or replace an earlier one. */
        private static void add(Map<Long, Aside> m, Map<Long, Aside> reverse, Aside x) {
            if (!x.overlay) {
                Aside r = reverse.remove(x.original / BLOCK);
                if (r != null) x.original = r.original;
            }
            if (x.forward && x.original == x.moved) return;
            Aside old = m.get(x.original / BLOCK);
            if (old != null && x.overlay) {
                Aside o = old.overlay ? old : old.over;
                if (o != null) o.sectors |= x.sectors;
                else old.over = x;
                return;
            }
            if (old != null) {
                x.over = old.overlay ? old : old.over;
                old.over = null;
            }
            m.put(x.original / BLOCK, x);
            if (x.forward) reverse.put(x.moved / BLOCK, x);
        }

        private byte[] bitmap(long at) throws IOException {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            Set<Long> seen = new HashSet<Long>();
            while (at != 0 && seen.add(at)) {
                byte[] b = block(volume, base, at, 6);
                o.write(b, 128, BLOCK - 128);
                at = Bin.u64(b, 40);
            }
            return o.toByteArray();
        }
    }

    private static byte[] block(DiskImage d, long base, long at, int type) throws IOException {
        byte[] b = d.read(base + at, BLOCK);
        if (!marked(b) || Bin.i32(b, 20) != type) throw new IOException(Lang.t("version précédente endommagée : bloc inattendu à ") + at);
        return b;
    }

    private static boolean marked(byte[] b) {
        for (int i = 0; i < MARK.length; i++) if (b[i] != MARK[i]) return false;
        return true;
    }

    /** The former states of the volume that starts at base, the oldest first; an empty list when there is none. */
    static List<Snapshot> find(DiskImage volume, long base, long size) throws IOException {
        List<Snapshot> out = new ArrayList<Snapshot>();
        if (size < 0x10000) return out;
        byte[] h = volume.read(base + 0x1E00, 512);
        if (!marked(h) || Bin.i32(h, 20) != 1) return out;
        Map<String, Snapshot> byId = new HashMap<String, Snapshot>();
        Set<Long> seen = new HashSet<Long>();
        for (long at = Bin.u64(h, 48); at > 0 && at < size && seen.add(at);) {
            byte[] b = block(volume, base, at, 2);
            for (int i = 128; i + 128 <= BLOCK; i += 128) {
                long type = Bin.u64(b, i);
                if (type != 2 && type != 3) continue;
                String id = Bin.latin1(b, i + 16, 16);
                Snapshot s = byId.get(id);
                if (s == null) byId.put(id, s = new Snapshot(volume, base));
                if (type == 2) {
                    s.size = Math.min(size, Bin.u64(b, i + 8));
                    s.created = Bin.u64(b, i + 48) / 10000000L - 11644473600L;
                } else {
                    s.list = Bin.u64(b, i + 8);
                    s.bitmap = Bin.u64(b, i + 48);
                    s.previousBitmap = Bin.u64(b, i + 72);
                }
            }
            at = Bin.u64(b, 40);
        }
        for (Snapshot s : byId.values()) if (s.size > 0 && s.list > 0) out.add(s);
        Collections.sort(out, new Comparator<Snapshot>() {
            @Override public int compare(Snapshot a, Snapshot b) { return Long.compare(a.created, b.created); }
        });
        for (int i = 0; i + 1 < out.size(); i++) out.get(i).newer = out.get(i + 1);
        return out;
    }

    /** True for a volume whose former states Windows may have kept; false for one of these states itself. */
    static boolean possible(Volume v) { return v.fs instanceof NtfsFs && !v.name.matches(".*_v\\d+"); }

    /** The former states of a volume, ready to be added to the list of partitions. */
    static List<Volume> versions(Disk d, Volume v) throws IOException {
        List<Volume> out = new ArrayList<Volume>();
        DiskImage img = v.own != null ? v.own : d.image;
        int n = 0;
        for (Snapshot s : find(img, v.own != null ? 0 : v.startByte, v.sizeBytes)) {
            n++;
            DiskImage view = new DiskImage.Cached(s);
            FileSystem fs = Disk.probe(view, 0, s.size);
            if (fs == null) continue;
            Volume w = new Volume(-1, v.startByte, s.size, fs, fs.typeName() + Lang.t(", version du ") + Bin.date(s.created), v.name + "_v" + n);
            w.own = view;
            w.label = v.label;
            out.add(w);
        }
        return out;
    }
}

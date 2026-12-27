package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Deleted files of ext3 and ext4, with their name. Linux wipes the description of a deleted file, but every change goes
 * through the journal first: it holds copies of the inode tables and of the folders as they were some time ago. A file is
 * found again when one of these copies shows it before its deletion. The names also remain in the folders themselves, in
 * the room given to the entry before the one removed.
 */
final class ExtDeleted {
    private static final long JOURNAL = 0xC03B3998L;

    private final ExtFs fs;
    private final Extractor.Monitor m;
    private final int bs;
    /** For each block of the volume, its former copies: { transaction, place on the volume }, the oldest first. */
    private final Map<Long, List<long[]>> copies = new HashMap<Long, List<long[]>>();
    /** Copies whose first four bytes were hidden because they looked like the journal's own mark. */
    private final Set<Long> masked = new HashSet<Long>();

    /** A name seen for an inode, in which folder, and when (transaction; 0 when it was read in the folder itself). */
    private static final class Name {
        long folder, seen;
        String name;
        /** The entry was in use, not removed, where it was read. */
        boolean used;
    }

    private final Map<Long, List<Name>> names = new HashMap<Long, List<Name>>();
    /** Path of the folders that still exist, by inode. */
    private final Map<Long, String> folders = new HashMap<Long, String>();

    ExtDeleted(ExtFs fs, Extractor.Monitor m) {
        this.fs = fs;
        this.m = m;
        bs = fs.bs;
    }

    List<Deleted.Item> search() throws IOException {
        List<Deleted.Item> out = new ArrayList<Deleted.Item>();
        if (fs.journalInode() != 0) {
            journal(fs.inode(fs.journalInode()));
            // Without a journal copy, no contents can be found: the folders are not worth reading.
            if (!copies.isEmpty()) versions(out);
        } else tables(out);
        if (!out.isEmpty()) {
            tree();
            for (Deleted.Item i : out) ((Item) i).name();
        }
        return out;
    }

    private void step() throws IOException { if (m != null && m.cancelled()) throw new Extractor.Cancelled(); }

    // ---------------------------------------------------------------- journal

    private static long be32(byte[] b, int o) { return Bin.be32(b, o) & 0xFFFFFFFFL; }

    /** Lists the copies that the journal holds, whether they were already put back in place or not. */
    private void journal(ExtFs.Inode ino) throws IOException {
        List<Long> at = new ArrayList<Long>();
        for (ExtFs.Extent e : fs.extents(ino)) for (long k = 0; k < e.count; k++) at.add(e.physical == 0 ? 0 : e.physical + k);
        if (at.isEmpty()) return;
        byte[] s = fs.img.read(fs.block(at.get(0), 0), bs);
        if (be32(s, 0) != JOURNAL || be32(s, 12) != bs) return;
        int first = (int) be32(s, 20), end = (int) Math.min(be32(s, 16), at.size()), features = be32(s, 4) == 4 ? (int) be32(s, 40) : 0;
        boolean wide = (features & 2) != 0, sum2 = (features & 8) != 0, sum3 = (features & 16) != 0;
        int tag = sum3 ? 16 : (wide ? 12 : 8) + (sum2 ? 2 : 0), tail = sum2 || sum3 ? 4 : 0;
        if ((features & 32) != 0) end -= (int) Math.min(end - first, be32(s, 84) == 0 ? 256 : be32(s, 84));
        if (first < 1 || first >= end) return;
        byte[] head = new byte[16];
        for (int j = first; j < end; j++) {
            if ((j & 255) == 0) step();
            if (at.get(j) == 0) continue;
            fs.img.read(fs.block(at.get(j), 0), head, 0, 16);
            if (be32(head, 0) != JOURNAL || be32(head, 4) != 1) continue;
            byte[] d = fs.img.read(fs.block(at.get(j), 0), bs);
            long transaction = be32(d, 8);
            int data = j;
            for (int p = 12; p + tag <= bs - tail;) {
                long target = be32(d, p) | (sum3 ? be32(d, p + 8) : wide ? be32(d, p + 8) : 0) << 32;
                int flags = sum3 ? (int) be32(d, p + 4) : Bin.u16be(d, p + 6);
                if (!wide) target &= 0xFFFFFFFFL;
                p += tag + ((flags & 2) == 0 ? 16 : 0);
                if (++data >= end) data = first;
                long place = at.get(data);
                fs.img.read(fs.block(place, 0), head, 0, 16);
                // A block of the journal itself: what followed this list was overwritten by a later transaction.
                if (be32(head, 0) == JOURNAL) break;
                if (target < fs.blocksCount && (flags & 4) == 0) {
                    List<long[]> l = copies.get(target);
                    if (l == null) copies.put(target, l = new ArrayList<long[]>(2));
                    l.add(new long[] { transaction, place });
                    if ((flags & 1) != 0) masked.add(place);
                }
                if ((flags & 8) != 0) break;
            }
        }
        for (List<long[]> l : copies.values())
            Collections.sort(l, new Comparator<long[]>() {
                @Override public int compare(long[] a, long[] b) { return Long.compare(a[0], b[0]); }
            });
    }

    private byte[] copy(long place) throws IOException {
        byte[] b = fs.img.read(fs.block(place, 0), bs);
        if (masked.contains(place)) {
            b[0] = (byte) 0xC0;
            b[1] = 0x3B;
            b[2] = 0x39;
            b[3] = (byte) 0x98;
        }
        return b;
    }

    // ---------------------------------------------------------------- inodes

    /** A deleted file, or a deleted folder, as it was at a given transaction. */
    private final class Item extends Deleted.Item {
        final ExtFs.Inode ino;
        final long when;

        Item(ExtFs.Inode ino, long when) {
            this.ino = ino;
            this.when = when;
            size = ino.size;
            mtime = ino.mtime;
        }

        @Override void copy(OutputStream out, long max) throws IOException { fs.copyInode(ino, out, max); }

        void name() {
            Name n = best(ino.num, when);
            name = n == null ? "inode_" + ino.num : n.name;
            folder = n == null ? "/" + Lang.t("nom inconnu") : path(n.folder, when, 0);
        }
    }

    /** The former contents of an index block: the last copy made before the deletion that still points to something. */
    private ExtFs.IndexSource indexAt(final long when) {
        return new ExtFs.IndexSource() {
            @Override public byte[] block(long number) throws IOException {
                byte[] now = fs.img.read(fs.block(number, 0), bs);
                List<long[]> l = copies.get(number);
                if (l == null) return now;
                boolean tree = Bin.u16(now, 0) == 0xF30A;
                for (int i = l.size() - 1; i >= 0; i--) {
                    byte[] b = ExtDeleted.this.copy(l.get(i)[1]);
                    if (Bin.u16(b, 0) == 0xF30A ? Bin.u16(b, 2) > 0 : !tree && some(b)) if (l.get(i)[0] <= when || i == 0) return b;
                }
                return now;
            }
        };
    }

    private static boolean some(byte[] b) {
        for (byte x : b) if (x != 0) return true;
        return false;
    }

    private static boolean mapped(ExtFs.Inode i) {
        if ((i.flags & 0x80000) != 0) return Bin.u16(i.block, 0) == 0xF30A && Bin.u16(i.block, 2) > 0;
        return some(i.block);
    }

    /** Finds, among the copies of the inode tables, the files and folders that no longer exist. */
    private void versions(List<Deleted.Item> out) throws IOException {
        List<Long> blocks = new ArrayList<Long>(copies.keySet());
        Collections.sort(blocks);
        int per = bs / fs.inodeSize;
        long tableBlocks = ((long) fs.inodesPerGroup * fs.inodeSize + bs - 1) / bs;
        TreeMap<Long, Long> tables = new TreeMap<Long, Long>();
        for (long g = 0; g < fs.groupCount(); g++) {
            if ((g & 1023) == 0) step();
            tables.put(fs.inodeTable(g), g);
        }
        for (long blk : blocks) {
            Map.Entry<Long, Long> t = tables.floorEntry(blk);
            if (t == null || blk >= t.getKey() + tableBlocks) continue;
            step();
            long firstInode = t.getValue() * fs.inodesPerGroup + (blk - t.getKey()) * per + 1;
            byte[] now = fs.img.read(fs.block(blk, 0), bs);
            List<long[]> l = copies.get(blk);
            // After a crash, the newest copy in the journal is more recent than the table itself.
            if (fs.needsRecovery()) now = copy(l.get(l.size() - 1)[1]);
            List<byte[]> old = new ArrayList<byte[]>();
            for (long[] c : l) old.add(copy(c[1]));
            for (int k = 0; k < per; k++) {
                long num = firstInode + k;
                if (num < 11 || num > fs.inodesCount) continue;
                ExtFs.Inode present = fs.inode(num, slice(now, k));
                boolean alive = present.mode != 0 && present.nlink > 0 && present.dtime == 0;
                // The last good state of each file that had this number: the generation tells one from the next.
                Map<Long, Item> last = new HashMap<Long, Item>();
                for (int i = 0; i < old.size(); i++) {
                    ExtFs.Inode x = fs.inode(num, slice(old.get(i), k));
                    if (alive && x.generation == present.generation || x.dtime != 0 || x.size <= 0 || !mapped(x)) continue;
                    if (x.kind() != 0x8000 && x.kind() != 0x4000) continue;
                    last.put(x.generation, new Item(x, l.get(i)[0]));
                }
                for (Item i : last.values()) take(i, out);
            }
        }
    }

    private byte[] slice(byte[] b, int k) { return java.util.Arrays.copyOfRange(b, k * fs.inodeSize, (k + 1) * fs.inodeSize); }

    private void take(Item i, List<Deleted.Item> out) {
        i.ino.index = indexAt(i.when);
        try {
            if ((i.ino.flags & 0x10000000) == 0) {
                for (ExtFs.Extent e : fs.extents(i.ino)) {
                    if (e.physical + e.count > fs.blocksCount) return;
                    if (e.physical != 0) i.where.add(new long[] { fs.block(e.physical, 0), e.count * bs });
                }
                if (i.where.isEmpty()) return;
            }
            if (i.ino.kind() == 0x4000) gone(i);
            else out.add(i);
        } catch (IOException e) {
            // an index block that no longer says anything: the file cannot be put back together
        }
    }

    /** ext2 has no journal; some systems left the block list of a deleted inode in place. */
    private void tables(List<Deleted.Item> out) throws IOException {
        int per = bs / fs.inodeSize;
        for (long g = 0; g < fs.groupCount(); g++) {
            long table = fs.inodeTable(g);
            for (int b = 0; b * per < fs.inodesPerGroup; b++) {
                if ((b & 63) == 0) step();
                byte[] t = fs.img.read(fs.block(table + b, 0), bs);
                if (!some(t)) continue;
                for (int k = 0; k < per; k++) {
                    ExtFs.Inode x = fs.inode(g * fs.inodesPerGroup + b * per + k + 1, slice(t, k));
                    if (x.num < 11 || x.dtime == 0 || x.size <= 0 || !mapped(x) || x.kind() != 0x8000 && x.kind() != 0x4000) continue;
                    take(new Item(x, Long.MAX_VALUE), out);
                }
            }
        }
    }

    // ---------------------------------------------------------------- names

    /** Walks the existing folders, for their paths and for the names left in them. */
    private void tree() throws IOException {
        java.util.ArrayDeque<long[]> todo = new java.util.ArrayDeque<long[]>();
        folders.put(2L, "/");
        todo.add(new long[] { 2 });
        while (!todo.isEmpty()) {
            step();
            long num = todo.poll()[0];
            String path = folders.get(num);
            ExtFs.Inode d;
            try {
                d = fs.inode(num);
                if (d.kind() != 0x4000 || (d.flags & 0x10000000) != 0) continue;
                for (ExtFs.Extent e : fs.extents(d))
                    for (long k = 0; k < e.count && e.physical != 0; k++) {
                        List<long[]> below = new ArrayList<long[]>();
                        read(fs.img.read(fs.block(e.physical + k, 0), bs), num, 0, below);
                        for (long[] b : below) {
                            if (folders.containsKey(b[0])) continue;
                            String n = null;
                            for (Name x : names.get(b[0])) if (x.folder == num && x.used && x.seen == 0) n = x.name;
                            folders.put(b[0], path.equals("/") ? "/" + n : path + "/" + n);
                            todo.add(b);
                        }
                        former(e.physical + k, num);
                    }
            } catch (IOException e) {
                // an unreadable folder: the others remain
            }
        }
    }

    /** The names in the journal's copies of a folder's block. */
    private void former(long block, long folder) throws IOException {
        List<long[]> l = copies.get(block);
        if (l == null) return;
        for (long[] c : l) read(copy(c[1]), folder, c[0], null);
    }

    /** The names in a deleted folder, if its blocks still hold them. */
    private void gone(Item d) throws IOException {
        boolean first = true;
        for (long[] w : d.where)
            for (long p = w[0]; p < w[0] + w[1]; p += bs) {
                byte[] b = fs.img.read(p, bs);
                if (first && (Bin.u32(b, 0) != d.ino.num || Bin.u8(b, 6) != 1 || b[8] != '.')) b = null;
                first = false;
                if (b != null) read(b, d.ino.num, d.when, null);
                former((p - fs.base) / bs, d.ino.num);
            }
    }

    /** Reads the entries of a block of a folder: those in use, and the removed ones hidden behind them. */
    private void read(byte[] b, long folder, long seen, List<long[]> below) {
        for (int p = 0; p + 8 <= b.length;) {
            int rec = Bin.u16(b, p + 4), used = 8 + (Bin.u8(b, p + 6) + 3 & ~3);
            if (rec < 8 || (rec & 3) != 0 || p + rec > b.length) return;
            boolean valid = entry(b, p, p + rec);
            if (valid) {
                String n = add(b, p, folder, seen, true);
                if (below != null && Bin.u8(b, p + 7) == 2 && n != null) below.add(new long[] { Bin.u32(b, p) });
            }
            for (int q = p + (valid ? used : Bin.u32(b, p) == 0 && Bin.u8(b, p + 6) > 0 ? used : 8); q + 12 <= p + rec; q += 4) {
                if (!entry(b, q, p + rec) || Bin.u8(b, q + 7) == 0) continue;
                add(b, q, folder, seen, false);
                q += 8 + (Bin.u8(b, q + 6) + 3 & ~3) - 4;
            }
            p += rec;
        }
    }

    private boolean entry(byte[] b, int p, int end) {
        long ino = Bin.u32(b, p);
        int rec = Bin.u16(b, p + 4), n = Bin.u8(b, p + 6);
        if (ino < 2 || ino > fs.inodesCount || n == 0 || rec < 8 + n || (rec & 3) != 0 || p + 8 + n > end || Bin.u8(b, p + 7) > 7) return false;
        for (int i = 0; i < n; i++) if (b[p + 8 + i] == 0 || b[p + 8 + i] == '/') return false;
        return true;
    }

    private String add(byte[] b, int p, long folder, long seen, boolean used) {
        String s = new String(b, p + 8, Bin.u8(b, p + 6), StandardCharsets.UTF_8);
        if (s.equals(".") || s.equals("..")) return null;
        long ino = Bin.u32(b, p);
        List<Name> l = names.get(ino);
        if (l == null) names.put(ino, l = new ArrayList<Name>(2));
        for (Name x : l) if (x.folder == folder && x.name.equals(s) && x.used == used && x.seen == seen) return s;
        Name n = new Name();
        n.folder = folder;
        n.seen = seen;
        n.name = s;
        n.used = used;
        l.add(n);
        return s;
    }

    /** The most likely name of a file that existed at this transaction. */
    private Name best(long ino, long when) {
        List<Name> l = names.get(ino);
        if (l == null) return null;
        Name best = null;
        long mark = Long.MIN_VALUE;
        for (Name n : l) {
            // In use now: the name of the file that took over this number.
            if (n.used && n.seen == 0) continue;
            long distance = n.seen == 0 ? 1L << 40 : Math.abs(when - n.seen);
            long k = (n.used && n.seen <= when ? 1L << 50 : 0) - distance;
            if (k > mark) {
                mark = k;
                best = n;
            }
        }
        return best;
    }

    private String path(long folder, long when, int depth) {
        String p = folders.get(folder);
        if (p != null) return p;
        Name n = depth > 64 ? null : best(folder, when);
        if (n == null) return "/" + Lang.t("dossier inconnu") + "_" + folder;
        String up = path(n.folder, when, depth + 1);
        return up.equals("/") ? "/" + n.name : up + "/" + n.name;
    }
}

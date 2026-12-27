package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** BFS, the file system of BeOS, Haiku and Zeta; little-endian on PC, big-endian on PowerPC. */
final class BeFs extends Runs {
    private final boolean be;
    private final int block, shift, agShift;
    private final long blocks, usedBlocks, rootInode;
    private final String label;
    private final boolean dirty;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        if (bytes < 8192) return null;
        for (int o : new int[] { 512, 0 }) {
            try {
                byte[] b = img.read(start + o, 512);
                boolean big = Bin.be32(b, 32) == 0x42465331L;
                if (!big && Bin.u32(b, 32) != 0x42465331L) continue;
                BeFs fs = new BeFs(img, start, bytes, b, big);
                fs.top();
                return fs;
            } catch (IOException | RuntimeException e) {
                // not there
            }
        }
        return null;
    }

    private long u32(byte[] b, int o) { return be ? Bin.be32(b, o) : Bin.u32(b, o); }

    private long u64(byte[] b, int o) { return be ? Bin.be64(b, o) : Bin.u64(b, o); }

    private int u16(byte[] b, int o) { return be ? Bin.u16be(b, o) : Bin.u16(b, o); }

    private BeFs(DiskImage img, long base, long bytes, byte[] b, boolean be) throws IOException {
        super(img, base, bytes);
        this.be = be;
        block = (int) u32(b, 40);
        shift = (int) u32(b, 44);
        blocks = u64(b, 48);
        usedBlocks = u64(b, 56);
        agShift = (int) u32(b, 76);
        if (u32(b, 68) != 0xDD121031L || u32(b, 112) != 0x15B6830EL || block < 1024 || block > 8192 || block != 1 << shift || agShift < 1 || agShift > 48) throw damaged();
        int n = 0;
        while (n < 32 && b[n] != 0) n++;
        label = n == 0 ? null : new String(b, 0, n, StandardCharsets.UTF_8);
        // The log still holds changes when its two ends differ.
        dirty = u64(b, 96) != u64(b, 104);
        rootInode = run(b, 116);
    }

    /** First block of a run: group, start in the group, length. */
    private long run(byte[] b, int o) { return (u32(b, o) << agShift) + u16(b, o + 4); }

    private byte[] inode(long n) throws IOException {
        byte[] b = at(n * block, block);
        if (u32(b, 0) != 0x3BBE0AD9L) throw damaged();
        return b;
    }

    private Node node(long n) throws IOException {
        byte[] b = inode(n);
        Node x = new Node();
        x.id = n;
        x.uid = (int) u32(b, 12);
        x.gid = (int) u32(b, 16);
        x.mode = (int) u32(b, 20) & 0xFFFF;
        x.mtime = u64(b, 36) >> 16;
        x.size = u64(b, 208);
        if ((x.mode & 0170000) == 0120000) {
            if ((u32(b, 24) & 0x40) != 0) x.target = new String(all(x, 4096), StandardCharsets.UTF_8);
            else {
                int k = 0;
                while (k < 144 && b[72 + k] != 0) k++;
                x.target = new String(b, 72, k, StandardCharsets.UTF_8);
                x.size = k;
            }
            int z = x.target.indexOf('\0');
            if (z >= 0) x.target = x.target.substring(0, z);
        }
        return x;
    }

    @Override Node top() throws IOException {
        Node n = node(rootInode);
        if ((n.mode & 0170000) != 040000) throw damaged();
        return n;
    }

    @Override List<long[]> runs(Node n) throws IOException {
        byte[] b = inode(n.id);
        List<long[]> l = new ArrayList<long[]>();
        long end = u64(b, 208);
        if (!take(b, 72, 12, l, end) && u16(b, 176 + 6) > 0 && !list(run(b, 176), u16(b, 176 + 6), l, end) && u16(b, 192 + 6) > 0) {
            byte[] d = at(run(b, 192) * block, u16(b, 192 + 6) * block);
            for (int o = 0; o + 8 <= d.length; o += 8) if (u16(d, o + 6) == 0 || list(run(d, o), u16(d, o + 6), l, end)) break;
        }
        return l;
    }

    private boolean list(long first, int n, List<long[]> out, long end) throws IOException {
        byte[] b = at(first * block, n * block);
        return take(b, 0, b.length / 8, out, end);
    }

    /** Adds the runs of an array; true once the whole file is covered. */
    private boolean take(byte[] b, int o, int n, List<long[]> out, long end) {
        for (int i = 0; i < n; i++, o += 8) {
            int length = u16(b, o + 6);
            if (length == 0) return true;
            add(out, run(b, o) * block, (long) length * block);
            long[] last = out.get(out.size() - 1);
            if (last[0] + last[2] >= end) return true;
        }
        return false;
    }

    /** A folder is a sorted tree of names, kept in its contents; its leaves are linked. */
    @Override List<Object[]> names(Node dir) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        byte[] t = all(dir, 256 << 20);
        if (t.length < 40 || u32(t, 0) != 0x69F6C2E8L) throw damaged();
        int size = (int) u32(t, 4);
        long p = u64(t, 16);
        if (size < 64 || size > 1 << 20) throw damaged();
        for (int depth = 0; ; depth++) {
            if (p < 0 || p + size > t.length || depth > 32) throw damaged();
            int o = (int) p;
            // A leaf has no node for the greater names.
            if (u64(t, o + 16) == -1) break;
            p = u16(t, o + 24) == 0 ? u64(t, o + 16) : u64(t, values(t, o));
        }
        Set<Long> seen = new HashSet<Long>();
        while (p >= 0 && p + size <= t.length && seen.add(p)) {
            int o = (int) p, count = u16(t, o + 24), values = values(t, o), at = o + 28, index = values - 2 * count, done = 0;
            if (values + 8 * count > o + size) throw damaged();
            for (int i = 0; i < count; i++) {
                int end = u16(t, index + 2 * i);
                if (end < done || at + end > o + size) throw damaged();
                String name = new String(t, at + done, end - done, StandardCharsets.UTF_8);
                done = end;
                if (name.equals(".") || name.equals("..")) continue;
                Node x = null;
                try {
                    x = node(u64(t, values + 8 * i));
                } catch (IOException e) {
                    // shown as unreadable
                }
                out.add(new Object[] { name, x });
            }
            p = u64(t, o + 8);
        }
        return out;
    }

    /** After the names of a node come the end of each of them, then the values. */
    private int values(byte[] t, int o) { return o + (28 + u16(t, o + 26) + 7) / 8 * 8 + 2 * u16(t, o + 24); }

    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        long size = (blocks + 8L * block - 1) / (8L * block) * block;
        if (size > 1 << 28) return null;
        byte[] map = at(block, (int) size);
        bitmap(out, map, 0, block, blocks, false);
        return out;
    }

    @Override public String typeName() { return "BeFS"; }

    @Override public String label() { return label; }

    @Override public long usedBytes() { return usedBlocks * block; }

    @Override public String state() { return dirty ? Lang.t("non démonté proprement") : Lang.t("propre"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "BeFS (BeOS, Haiku)" + (be ? Lang.t(" (gros-boutiste)") : "") });
        if (label != null) l.add(new String[] { Lang.t("Nom du volume"), label });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocks * block) });
        l.add(new String[] { Lang.t("Taille de bloc"), block + Lang.t(" octets") });
        return l;
    }
}

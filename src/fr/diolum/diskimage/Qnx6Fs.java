package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The Power-Safe file system of QNX 6 (car radios and navigation, industrial machines). Two states are kept: the last one is read. */
final class Qnx6Fs extends Runs {
    private final boolean be;
    private final int block;
    private final long blocks, inodes, offset;
    private final Node table, map, longNames;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 65536) return null;
            byte[] a = img.read(start + 8192, 512);
            boolean big = Bin.be32(a, 0) == 0x68191122L;
            if (!big && Bin.u32(a, 0) != 0x68191122L) return null;
            Qnx6Fs fs = new Qnx6Fs(img, start, bytes, a, big);
            // The second one is after the last block.
            long at = 8192 + 4096 + fs.blocks * fs.block;
            if (at + 512 <= bytes) {
                byte[] b = img.read(start + at, 512);
                if (fs.u32(b, 0) == 0x68191122L && (fs.u64(b, 8) > fs.u64(a, 8) && sound(b, big) || !sound(a, big))) fs = new Qnx6Fs(img, start, bytes, b, big);
            }
            fs.top();
            return fs;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The checksum of a state: a CRC-32 that starts from zero and goes from the highest bit. */
    private static boolean sound(byte[] b, boolean big) {
        int crc = 0;
        for (int i = 8; i < 512; i++) {
            crc ^= b[i] << 24;
            for (int k = 0; k < 8; k++) crc = crc < 0 ? crc << 1 ^ 0x04C11DB7 : crc << 1;
        }
        return crc == (int) (big ? Bin.be32(b, 4) : Bin.u32(b, 4));
    }

    private long u32(byte[] b, int o) { return be ? Bin.be32(b, o) : Bin.u32(b, o); }

    private long u64(byte[] b, int o) { return be ? Bin.be64(b, o) : Bin.u64(b, o); }

    private int u16(byte[] b, int o) { return be ? Bin.u16be(b, o) : Bin.u16(b, o); }

    private Qnx6Fs(DiskImage img, long base, long bytes, byte[] b, boolean be) throws IOException {
        super(img, base, bytes);
        this.be = be;
        block = (int) u32(b, 48);
        inodes = u32(b, 52);
        blocks = u32(b, 60);
        if (block < 512 || block > 65536 || (block & block - 1) != 0) throw damaged();
        offset = 8192 + 4096;
        table = tree(b, 72);
        map = tree(b, 152);
        longNames = tree(b, 232);
    }

    /** One of the hidden files of the superblock. */
    private Node tree(byte[] b, int o) throws IOException {
        Node n = new Node();
        n.size = u64(b, o);
        n.runs = pointers(b, o + 8, b[o + 72] & 0xFF, n.size);
        return n;
    }

    private List<long[]> pointers(byte[] b, int o, int levels, long size) throws IOException {
        List<long[]> l = new ArrayList<long[]>();
        long need = (size + block - 1) / block;
        if (levels > 5) throw damaged();
        for (int i = 0; i < 16 && need > 0; i++) need = place(u32(b, o + 4 * i), levels, need, l);
        return l;
    }

    /** Adds what a pointer leads to; returns how many blocks are still missing. */
    private long place(long p, int levels, long need, List<long[]> out) throws IOException {
        if (levels == 0) {
            if (p == 0xFFFFFFFFL) out.add(new long[] { out.isEmpty() ? 0 : out.get(out.size() - 1)[0] + out.get(out.size() - 1)[2], -1, block });
            else add(out, offset + p * block, block);
            return need - 1;
        }
        if (p == 0xFFFFFFFFL) {
            long all = 1;
            for (int i = 0; i < levels; i++) all *= block / 4;
            all = Math.min(all, need);
            out.add(new long[] { out.isEmpty() ? 0 : out.get(out.size() - 1)[0] + out.get(out.size() - 1)[2], -1, all * block });
            return need - all;
        }
        byte[] b = at(offset + p * block, block);
        for (int i = 0; i < block / 4 && need > 0; i++) need = place(u32(b, 4 * i), levels - 1, need, out);
        return need;
    }

    private byte[] inode(long n) throws IOException {
        if (n < 1 || n > inodes) throw new IOException(Lang.t("numéro d'inode invalide : ") + n);
        byte[] b = new byte[128];
        read(table, (n - 1) * 128, b, 0, 128);
        return b;
    }

    private Node node(long n) throws IOException {
        byte[] b = inode(n);
        Node x = new Node();
        x.id = n;
        x.size = u64(b, 0);
        x.uid = (int) u32(b, 8);
        x.gid = (int) u32(b, 12);
        x.mtime = u32(b, 20);
        x.mode = u16(b, 32);
        if (x.mode == 0) throw damaged();
        if ((x.mode & 0170000) == 0120000) x.target = new String(all(x, 4096), StandardCharsets.UTF_8);
        return x;
    }

    @Override Node top() throws IOException {
        Node n = node(1);
        if ((n.mode & 0170000) != 040000) throw damaged();
        return n;
    }

    @Override List<long[]> runs(Node n) throws IOException {
        byte[] b = inode(n.id);
        return pointers(b, 36, b[100] & 0xFF, n.size);
    }

    @Override List<Object[]> names(Node dir) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        byte[] b = all(dir, 256 << 20);
        for (int o = 0; o + 32 <= b.length; o += 32) {
            long n = u32(b, o);
            int size = b[o + 4] & 0xFF;
            if (n == 0 || size == 0) continue;
            String s;
            if (size <= 27) s = new String(b, o + 5, size, StandardCharsets.UTF_8);
            else {
                // Names over 27 characters are in a file of their own, one per block.
                byte[] t = new byte[Math.min(block, 512)];
                read(longNames, u32(b, o + 8) * block, t, 0, t.length);
                s = new String(t, 2, Math.min(u16(t, 0), t.length - 2), StandardCharsets.UTF_8);
            }
            if (s.equals(".") || s.equals("..")) continue;
            Node x = null;
            try {
                x = node(n);
            } catch (IOException e) {
                // shown as unreadable
            }
            out.add(new Object[] { s, x });
        }
        return out;
    }

    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        bitmap(out, all(map, 256 << 20), offset, block, blocks, false);
        return out;
    }

    @Override public String typeName() { return "QNX6"; }

    @Override public long usedBytes() { return used(blocks * block); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), Lang.t("QNX6 (Power-Safe)") + (be ? Lang.t(" (gros-boutiste)") : "") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocks * block) });
        l.add(new String[] { Lang.t("Taille de bloc"), block + Lang.t(" octets") });
        l.add(new String[] { "Inodes", String.valueOf(inodes) });
        return l;
    }
}

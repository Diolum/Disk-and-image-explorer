package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** The file system of QNX 4: the attributes of a file are in the folder that holds it, and blocks are counted from one. */
final class Qnx4Fs extends Runs {
    private static final int BLOCK = 512;
    private final Node root, map;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 8192) return null;
            byte[] b = img.read(start + BLOCK, 4 * 64);
            // The first four files are always the same ones.
            if (b[0] != '/' || b[1] != 0 || !name(b, 64, 16).equals(".inodes") || !name(b, 128, 16).equals(".boot")) return null;
            Qnx4Fs fs = new Qnx4Fs(img, start, bytes, b);
            return (fs.root.mode & 0170000) == 040000 ? fs : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Qnx4Fs(DiskImage img, long base, long bytes, byte[] b) throws IOException {
        super(img, base, bytes);
        root = node(b, 0, 8);
        Node m = null;
        for (Object[] x : names(root)) if (x[0].equals(".bitmap")) m = (Node) x[1];
        map = m;
    }

    private static String name(byte[] b, int o, int max) {
        int n = 0;
        while (n < max && b[o + n] != 0) n++;
        return new String(b, o, n, StandardCharsets.UTF_8);
    }

    private Node node(byte[] b, int o, long id) throws IOException {
        Node x = new Node();
        x.id = id;
        x.size = Bin.u32(b, o + 16);
        x.mtime = Bin.u32(b, o + 36);
        x.mode = Bin.u16(b, o + 50);
        x.uid = Bin.u16(b, o + 52);
        x.gid = Bin.u16(b, o + 54);
        x.links = Bin.u16(b, o + 56);
        List<long[]> l = new ArrayList<long[]>();
        int count = Bin.u16(b, o + 48);
        long blocks = Bin.u32(b, o + 24);
        if (blocks > 0) add(l, (Bin.u32(b, o + 20) - 1) * BLOCK, blocks * BLOCK);
        long next = Bin.u32(b, o + 28);
        for (int turn = 0; next != 0 && l.size() < count && turn < 100000; turn++) {
            byte[] t = at((next - 1) * BLOCK, BLOCK);
            if (!Bin.latin1(t, 496, 7).equals("IamXblk")) throw damaged();
            for (int i = 0; i < (t[8] & 0xFF) && i < 60; i++) add(l, (Bin.u32(t, 16 + 8 * i) - 1) * BLOCK, Bin.u32(t, 20 + 8 * i) * BLOCK);
            next = Bin.u32(t, 0);
        }
        x.runs = l;
        if ((x.mode & 0170000) == 0120000) x.target = new String(all(x, 4096), StandardCharsets.UTF_8);
        return x;
    }

    @Override Node top() { return root; }

    @Override List<long[]> runs(Node n) { return n.runs; }

    @Override List<Object[]> names(Node dir) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        byte[] b = all(dir, 64 << 20);
        for (int o = 0; o + 64 <= b.length; o += 64) {
            int state = b[o + 63];
            if (b[o] == 0 || (state & 0x09) == 0) continue;
            // A long name, or a second name for the same file, points to where the attributes are.
            boolean link = (state & 0x08) != 0;
            String s = name(b, o, link ? 48 : 16);
            if (s.equals(".") || s.equals("..") || s.equals("/")) continue;
            Node x = null;
            try {
                if (link) {
                    long at = Bin.u32(b, o + 48);
                    int k = b[o + 52] & 0xFF;
                    x = node(at((at - 1) * BLOCK, BLOCK), k % 8 * 64, at * 8 + k);
                } else {
                    long[] r = null;
                    for (long[] y : dir.runs) if (y[0] <= o && y[0] + y[2] > o) r = y;
                    x = node(b, o, r == null ? 0 : (r[1] + o - r[0]) / 64 + 8);
                }
            } catch (IOException e) {
                // shown as unreadable
            }
            out.add(new Object[] { s, x });
        }
        return out;
    }

    @Override public List<long[]> freeExtents() throws IOException {
        if (map == null) return null;
        List<long[]> out = new ArrayList<long[]>();
        byte[] b = all(map, 64 << 20);
        bitmap(out, b, 0, BLOCK, Math.min(8L * b.length, bytes / BLOCK), false);
        return out;
    }

    @Override public String typeName() { return "QNX4"; }

    @Override public long usedBytes() { return used(bytes); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "QNX4" });
        l.add(new String[] { Lang.t("Taille"), Bin.size(bytes) });
        return l;
    }
}

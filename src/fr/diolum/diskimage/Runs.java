package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What the small read-only file systems have in common (HPFS, BeFS, QNX): a file is a list of places on the disk. They only
 * have to give that list; reading it, copying it and showing its attributes is done here.
 */
abstract class Runs extends FileSystem {
    final DiskImage img;
    final long base, bytes;

    Runs(DiskImage img, long base, long bytes) {
        this.img = img;
        this.base = base;
        this.bytes = bytes;
    }

    /** A file or a folder of the disk. */
    static class Node {
        long id, size, mtime;
        int mode, links = 1, uid, gid, device = -1;
        String target;
        /** Where its contents are: { position in the file, place in the volume (-1: a hole), length }, in order; read when needed. */
        List<long[]> runs;
        /** Contents kept with the attributes; known once runs has been asked for. */
        byte[] inside;
    }

    /** Fills runs. */
    abstract List<long[]> runs(Node n) throws IOException;

    /** The names of a folder with what they lead to; { name, Node } or { name, null } when it cannot be read. */
    abstract List<Object[]> names(Node dir) throws IOException;

    abstract Node top() throws IOException;

    static IOException damaged() { return new IOException(Lang.t("structure incohérente")); }

    final byte[] at(long place, int n) throws IOException {
        if (place < 0 || place + n > bytes) throw new IOException(Lang.t("adresse de bloc hors limites"));
        return img.read(base + place, n);
    }

    /** Adds a run at the end of a list, joined with the last one when they follow each other. */
    static void add(List<long[]> l, long place, long n) {
        long[] last = l.isEmpty() ? null : l.get(l.size() - 1);
        if (last != null && last[1] >= 0 && last[1] + last[2] == place) last[2] += n;
        else l.add(new long[] { last == null ? 0 : last[0] + last[2], place, n });
    }

    final void read(Node n, long pos, byte[] out, int off, int len) throws IOException {
        List<long[]> l;
        synchronized (n) {
            if (n.runs == null) n.runs = runs(n);
            l = n.runs;
        }
        if (n.inside != null) {
            Arrays.fill(out, off, off + len, (byte) 0);
            if (pos < n.inside.length) System.arraycopy(n.inside, (int) pos, out, off, (int) Math.min(len, n.inside.length - pos));
            return;
        }
        int a = 0, b = l.size();
        while (a < b) {
            int m = (a + b) >>> 1;
            if (l.get(m)[0] + l.get(m)[2] <= pos) a = m + 1;
            else b = m;
        }
        while (len > 0) {
            if (a >= l.size()) throw new IOException(Lang.t("le fichier est plus long que la place qu'il occupe : sa fin manque"));
            long[] r = l.get(a++);
            long in = pos - r[0];
            int k = (int) Math.min(len, in < 0 ? -in : r[2] - in);
            if (in < 0) a--;
            if (in < 0 || r[1] < 0) Arrays.fill(out, off, off + k, (byte) 0);
            else {
                if (r[1] + in + k > bytes) throw new IOException(Lang.t("adresse de bloc hors limites"));
                img.read(base + r[1] + in, out, off, k);
            }
            pos += k;
            off += k;
            len -= k;
        }
    }

    final byte[] all(Node n, int max) throws IOException {
        byte[] b = new byte[(int) Math.min(Math.max(0, n.size), max)];
        read(n, 0, b, 0, b.length);
        return b;
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public Entry root() throws IOException { return entry("", "/", top()); }

    private Entry entry(String name, String path, Node n) {
        char t = itemType(n.mode);
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? n.size : 0, n.mtime, n.mode & 07777, n.uid, n.gid, n.links, n.id, n.target, n.device, n);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        List<Entry> l = new ArrayList<Entry>();
        for (Object[] x : names((Node) dir.handle)) {
            String s = (String) x[0];
            if (x[1] != null) l.add(entry(s, dir.childPath(s), (Node) x[1]));
            else l.add(new Entry(this, s, dir.childPath(s), '?', 0, 0, -1, 0, 0, 0, 0, null, -1, null));
        }
        return l;
    }

    @Override byte[] read(Entry file, long pos, int n) throws IOException {
        Node f = (Node) file.handle;
        byte[] b = new byte[n];
        read(f, pos, b, 0, (int) Math.max(0, Math.min(n, f.size - pos)));
        return b;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        Node f = (Node) file.handle;
        long left = Math.min(f.size, max), pos = 0;
        byte[] buf = buffer(left);
        while (left > 0) {
            int k = (int) Math.min(buf.length, left);
            if (!before(out, k)) {
                read(f, pos, buf, 0, k);
                out.write(buf, 0, k);
            }
            pos += k;
            left -= k;
        }
    }

    @Override public DiskImage freeImage() { return img; }

    /** Free places from a bitmap: unit bytes per bit, a bit set to one means free or used. */
    final void bitmap(List<long[]> out, byte[] map, long place, long unit, long count, boolean oneIsFree) {
        for (long i = 0; i < count && i >> 3 < map.length; i++)
            if ((map[(int) (i >> 3)] & 1 << (i & 7)) != 0 == oneIsFree) addRun(out, base + place + i * unit, unit);
    }

    final long used(long total) {
        long free = 0;
        try {
            List<long[]> l = freeExtents();
            if (l == null) return 0;
            for (long[] r : l) free += r[1];
        } catch (IOException | RuntimeException e) {
            return 0;
        }
        return total - free;
    }
}

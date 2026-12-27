package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * IBM's JFS, in the version shared by Linux and OS/2. Everything is described by B+ trees: the extents of a file, the
 * names of a folder, and the inodes themselves, which are allocated by groups of 32 and found through a map.
 */
final class JfsFs extends FileSystem {
    private static final int PAGE = 4096, INODE = 512, ROOT = 2;
    private final DiskImage img;
    private final long base, size;
    private final int bsize, flags, state;
    private final String label, id;
    /** The inode map: a control page, then one page for each group of 4096 inodes. */
    private final List<long[]> map;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        for (long at : new long[] { 32768, 61440 }) {
            try {
                if (at + 4096 > bytes) continue;
                byte[] s = img.read(start + at, 184);
                if (!Bin.latin1(s, 0, 4).equals("JFS1")) continue;
                JfsFs fs = new JfsFs(img, start, s);
                if (fs.root().isDir()) return fs;
            } catch (IOException | RuntimeException e) {
                // try the backup superblock
            }
        }
        return null;
    }

    private JfsFs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        bsize = (int) Bin.u32(s, 16);
        if (bsize < 512 || bsize > 4096 || (bsize & (bsize - 1)) != 0) throw new IOException(Lang.t("JFS invalide"));
        size = Bin.u64(s, 8) * Bin.u32(s, 24);
        flags = Bin.i32(s, 36);
        state = Bin.i32(s, 40);
        String l = Schemes.cstr(s, 152, 16).trim();
        if (l.isEmpty()) l = Schemes.cstr(s, 101, 11).trim();
        label = l;
        id = uuid(s, 136);
        // Inode 16 of the aggregate, always at the same place, is the inode map; its spare copy is named in the superblock.
        List<long[]> m;
        try {
            m = extents(img.read(base + 0xB000 + 16 * INODE, INODE));
            if (m.isEmpty()) throw new IOException(Lang.t("JFS invalide"));
        } catch (IOException e) {
            m = extents(img.read(base + address(s, 48) * bsize + 16 * INODE, INODE));
        }
        map = m;
    }

    /** A block address: 40 bits, the high eight in the byte that follows a 24-bit length. */
    private static long address(byte[] b, int o) { return (long) Bin.u8(b, o + 3) << 32 | Bin.u32(b, o + 4); }

    private static int length(byte[] b, int o) { return Bin.i32(b, o) & 0xFFFFFF; }

    // ---------------------------------------------------------------- inodes and extents

    private byte[] inode(long n) throws IOException {
        byte[] at = new byte[8];
        read(map, ((n >> 12) + 1) * PAGE + 3072 + (n >> 5 & 127) * 8, at, 0, 8, Long.MAX_VALUE);
        long addr = address(at, 0);
        if (addr == 0) throw new IOException(Lang.t("numéro d'inode invalide : ") + n);
        byte[] r = img.read(base + addr * bsize + (n & 31) * INODE, INODE);
        if (Bin.u32(r, 8) != n) throw new IOException(Lang.t("numéro d'inode invalide : ") + n);
        return r;
    }

    /** The extents of an inode as {first block of the file, address (-1: allocated, never written), number of blocks}. */
    private List<long[]> extents(byte[] inode) throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        extents(inode, 224, 0, out);
        return out;
    }

    private void extents(byte[] b, int o, int depth, List<long[]> out) throws IOException {
        int kind = b[o + 16], next = Bin.u16(b, o + 18);
        if (depth > 8 || o + 16 * next > b.length) throw new IOException(Lang.t("arbre JFS endommagé"));
        for (int i = 2; i < next; i++) {
            int e = o + 16 * i;
            long first = (long) Bin.u8(b, e + 3) << 32 | Bin.u32(b, e + 4), addr = address(b, e + 8);
            if ((kind & 2) != 0) out.add(new long[] { first, (b[e] & 8) != 0 ? -1 : addr, length(b, e + 8) });
            else extents(img.read(base + addr * bsize, PAGE), 0, depth + 1, out);
        }
    }

    private void read(List<long[]> ext, long pos, byte[] out, int off, int len, long limit) throws IOException {
        while (len > 0) {
            long block = pos / bsize, next = Long.MAX_VALUE;
            long[] in = null;
            for (long[] e : ext) {
                if (block >= e[0] && block < e[0] + e[2]) in = e;
                else if (e[0] > block) next = Math.min(next, e[0]);
            }
            int n;
            if (in == null) {
                n = next == Long.MAX_VALUE ? len : (int) Math.min(len, next * bsize - pos);
                Arrays.fill(out, off, off + n, (byte) 0);
            } else {
                n = (int) Math.min(len, (in[0] + in[2]) * bsize - pos);
                if (in[1] < 0) Arrays.fill(out, off, off + n, (byte) 0);
                else img.read(base + in[1] * bsize + (pos - in[0] * bsize), out, off, n);
            }
            pos += n;
            off += n;
            len -= n;
        }
    }

    private Entry entry(String path, String name, long n) throws IOException {
        byte[] r = inode(n);
        int mode = Bin.i32(r, 52);
        char t = itemType(mode);
        long bytes = Bin.u64(r, 24);
        String link = null;
        if (t == 'l') {
            byte[] b;
            if (bytes <= 256) {
                b = Arrays.copyOfRange(r, 256, 256 + (int) bytes);
            } else {
                b = new byte[(int) Math.min(bytes, 4096)];
                read(extents(r), 0, b, 0, b.length, bytes);
            }
            link = new String(b, StandardCharsets.UTF_8);
        }
        int rdev = -1;
        if (t == 'c' || t == 'b') {
            long d = Bin.u32(r, 256);
            rdev = (int) ((d >> 8 & 0xFFF) << 8 | (d & 0xFF));
        }
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? bytes : 0, Bin.u32(r, 72), mode & 07777, Bin.u32(r, 44), Bin.u32(r, 48),
                (int) Bin.u32(r, 40), n, link, rdev, r);
    }

    // ---------------------------------------------------------------- folders

    /** Adds the names of a leaf: slots of 32 bytes, a sorted table of their numbers, long names spread over several slots. */
    private void leaf(byte[] b, int o, int table, int count, List<Object[]> out) {
        // The first slot of a name has room for 11 characters when the folder keeps an index, for 13 otherwise.
        int head = (flags & 0x00200000) != 0 ? 11 : 13;
        for (int i = 0; i < count; i++) {
            int s = Bin.u8(b, table + i), p = o + 32 * s;
            if (p + 32 > b.length) continue;
            long ino = Bin.u32(b, p);
            int next = b[p + 4], len = Bin.u8(b, p + 5);
            StringBuilder name = new StringBuilder();
            for (int k = 0; k < Math.min(len, head); k++) name.append((char) Bin.u16(b, p + 6 + 2 * k));
            for (int guard = 0; name.length() < len && next > 0 && guard < 128; guard++) {
                p = o + 32 * next;
                if (p + 32 > b.length) break;
                int n = Math.min(15, len - name.length());
                for (int k = 0; k < n; k++) name.append((char) Bin.u16(b, p + 2 + 2 * k));
                next = b[p];
            }
            out.add(new Object[] { ino, name.toString() });
        }
    }

    private List<Object[]> names(byte[] inode) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        int count = Bin.u8(inode, 224 + 17);
        if ((inode[224 + 16] & 2) != 0) {
            leaf(inode, 224, 224 + 24, count, out);
            return out;
        }
        if (count == 0) return out;
        // Down to the first leaf, then from one leaf to the next.
        long at = address(inode, 224 + 32 * Bin.u8(inode, 224 + 24));
        java.util.Set<Long> seen = new java.util.HashSet<Long>();
        while (at != 0) {
            if (!seen.add(at)) throw new IOException(Lang.t("arbre JFS endommagé"));
            byte[] p = img.read(base + at * bsize, PAGE);
            int table = 32 * Bin.u8(p, 21);
            if ((p[16] & 2) == 0) {
                if (Bin.u8(p, 17) == 0) throw new IOException(Lang.t("arbre JFS endommagé"));
                at = address(p, 32 * Bin.u8(p, table));
                continue;
            }
            leaf(p, 0, table, Bin.u8(p, 17), out);
            at = Bin.u64(p, 0);
        }
        return out;
    }

    /** Linux stores each byte of a UTF-8 name as one character unless told otherwise: put them back together. */
    private static String readable(String s) {
        byte[] b = new byte[s.length()];
        boolean high = false;
        for (int i = 0; i < b.length; i++) {
            char c = s.charAt(i);
            if (c > 0xFF) return s;
            high |= c > 0x7F;
            b[i] = (byte) c;
        }
        if (!high) return s;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return s;
        }
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "JFS"; }

    @Override public String label() { return label.isEmpty() ? null : label; }

    @Override String uuid() { return id; }

    @Override long length() { return size; }

    @Override public Entry root() throws IOException { return entry("/", "", ROOT); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        List<Entry> out = new ArrayList<Entry>();
        for (Object[] n : names((byte[]) dir.handle)) {
            String name = readable((String) n[1]);
            try {
                out.add(entry(dir.childPath(name), name, (Long) n[0]));
            } catch (IOException e) {
                out.add(new Entry(this, name, dir.childPath(name), '?', 0, 0, -1, 0, 0, 0, (Long) n[0], null, -1, null));
            }
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        List<long[]> ext = extents((byte[]) file.handle);
        long left = Math.min(file.size, max), pos = 0;
        byte[] buf = buffer(left);
        while (left > 0) {
            int k = (int) Math.min(buf.length, left);
            if (!before(out, k)) {
                read(ext, pos, buf, 0, k, file.size);
                out.write(buf, 0, k);
            }
            pos += k;
            left -= k;
        }
    }

    @Override public long usedBytes() { return 0; }

    @Override public String state() { return state == 0 ? Lang.t("propre") : Lang.t("non démonté proprement"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "JFS" + ((flags & 0x40000000) != 0 ? " (OS/2)" : "") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(size) });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
        l.add(new String[] { Lang.t("Taille de bloc"), bsize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }
}

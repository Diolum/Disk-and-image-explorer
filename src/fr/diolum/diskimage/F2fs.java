package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * F2FS, the file system made for flash memory: internal storage of most Android phones, memory cards, some Linux
 * systems. Nothing is modified in place, so inodes move all the time: a table (the NAT) says where each one is. The
 * last valid checkpoint tells which of the two copies of each part of that table is current.
 */
final class F2fs extends FileSystem {
    private static final int BLOCK = 4096, IN_INODE = 923, IN_NODE = 1018, NATS = 455;
    private static final long COMPRESSED = 0xFFFFFFFEL, NEW = 0xFFFFFFFFL;
    private final DiskImage img;
    private final long base, blocks, natAt, rootNid, usedBlocks;
    private final int segment, features, flags;
    private final String label, id;
    private final byte[] natBitmap;
    /** The latest moves of inodes, written in the checkpoint and not yet in the table: number, then address. */
    private final Map<Long, Long> moved = new HashMap<Long, Long>();

    static FileSystem probe(DiskImage img, long start, long bytes) {
        for (long at : new long[] { 1024, 1024 + BLOCK }) {
            try {
                if (at + 3072 > bytes) continue;
                byte[] s = img.read(start + at, 2560);
                if (Bin.u32(s, 0) != 0xF2F52010L) continue;
                F2fs fs = new F2fs(img, start, s);
                if (fs.root().isDir()) return fs;
            } catch (IOException | RuntimeException e) {
                // try the second superblock
            }
        }
        return null;
    }

    private F2fs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        if (Bin.u32(s, 16) != 12) throw new IOException(Lang.t("F2FS : taille de bloc non prise en charge"));
        segment = 1 << Bin.i32(s, 20);
        blocks = Bin.u64(s, 36);
        natAt = Bin.u32(s, 84);
        rootNid = Bin.u32(s, 96);
        id = uuid(s, 108);
        features = Bin.i32(s, 2180);
        int n = 0;
        while (n < 512 && Bin.u16(s, 124 + 2 * n) != 0) n++;
        label = new String(s, 124, 2 * n, StandardCharsets.UTF_16LE);
        long cp = Bin.u32(s, 76);
        byte[] a = checkpoint(cp), b = checkpoint(cp + segment);
        if (a == null && b == null) throw new IOException(Lang.t("F2FS : aucun point de contrôle valide"));
        boolean second = a == null || (b != null && Bin.u64(b, 0) > Bin.u64(a, 0));
        byte[] c = second ? b : a;
        if (second) cp += segment;
        flags = Bin.i32(c, 132);
        usedBlocks = Bin.u64(c, 16);
        int sit = Bin.i32(c, 156), nat = Bin.i32(c, 160), from = 192;
        if ((flags & 0x400) != 0) from += 4;
        else if (Bin.u32(s, 1664) == 0) from += sit;
        if (from + nat > BLOCK) throw new IOException(Lang.t("F2FS : point de contrôle invalide"));
        natBitmap = Arrays.copyOfRange(c, from, from + nat);
        // The journal of the table is in the summary of the "hot data" segment, itself packed or not.
        long total = Bin.u32(c, 136);
        byte[] j;
        if ((flags & 4) != 0) j = block(cp + Bin.u32(c, 140));
        else j = Arrays.copyOfRange(block(cp + total - ((flags & 1) != 0 ? 6 : 3) - 1), 3584, BLOCK);
        int count = Math.min(Bin.u16(j, 0), 38);
        for (int i = 0; i < count; i++) moved.put(Bin.u32(j, 2 + 13 * i), Bin.u32(j, 2 + 13 * i + 9));
    }

    /** A checkpoint is valid when its checksum is right and its first and last blocks bear the same version. */
    private byte[] checkpoint(long at) throws IOException {
        byte[] c = block(at);
        long total = Bin.u32(c, 136);
        if (!sum(c) || total < 2 || total > segment) return null;
        byte[] last = block(at + total - 1);
        return sum(last) && Bin.u64(last, 0) == Bin.u64(c, 0) ? c : null;
    }

    private static boolean sum(byte[] c) {
        int at = Bin.i32(c, 164);
        if (at < 192 || at > BLOCK - 4) return false;
        int crc = 0xF2F52010;
        for (int i = 0; i < at; i++) {
            crc ^= c[i] & 0xFF;
            for (int k = 0; k < 8; k++) crc = crc >>> 1 ^ ((crc & 1) != 0 ? 0xEDB88320 : 0);
        }
        return crc == Bin.i32(c, at);
    }

    private byte[] block(long n) throws IOException {
        if (n <= 0 || n >= blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
        return img.read(base + n * BLOCK, BLOCK);
    }

    // ---------------------------------------------------------------- nodes

    /** The block that holds a node (an inode, or a list of addresses). */
    private byte[] node(long nid) throws IOException {
        Long at = moved.get(nid);
        if (at == null) {
            long part = nid / NATS, where = natAt + (part / segment) * 2 * segment + part % segment;
            if (part >> 3 >= natBitmap.length) throw new IOException(Lang.t("numéro d'inode invalide : ") + nid);
            if ((natBitmap[(int) (part >> 3)] & 0x80 >> (part & 7)) != 0) where += segment;
            at = Bin.u32(img.read(base + where * BLOCK + nid % NATS * 9 + 5, 4), 0);
        }
        byte[] b = block(at);
        if (Bin.u32(b, 4072) != nid) throw new IOException(Lang.t("numéro d'inode invalide : ") + nid);
        return b;
    }

    /** An inode, with what is needed to find its contents. */
    private static final class Ino {
        long nid, size;
        byte[] raw;
        int inline, extra, xattr, cluster;
        /** Number of addresses in the inode, and in each list. */
        int here, each;
    }

    private Ino inode(long nid) throws IOException {
        Ino i = new Ino();
        i.nid = nid;
        i.raw = node(nid);
        byte[] r = i.raw;
        if (Bin.u32(r, 4076) != nid) throw new IOException(Lang.t("numéro d'inode invalide : ") + nid);
        i.size = Bin.u64(r, 16);
        i.inline = Bin.u8(r, 3);
        boolean flexible = (features & 0x40) != 0, attributes = (i.inline & 0x20) != 0;
        i.extra = attributes ? Bin.u16(r, 360) / 4 : 0;
        i.xattr = flexible && attributes ? Bin.u16(r, 362) : (i.inline & 5) != 0 ? 50 : 0;
        i.here = IN_INODE - i.extra - i.xattr;
        i.each = IN_NODE;
        if ((Bin.i32(r, 80) & 4) != 0 && (features & 0x2000) != 0 && i.extra >= 9) {
            i.cluster = 1 << Bin.u8(r, 393);
            i.here = i.here / i.cluster * i.cluster;
            i.each = i.each / i.cluster * i.cluster;
        }
        return i;
    }

    /** Goes through the addresses of a file from its start, keeping the last list read. */
    private final class Addresses {
        private final Ino i;
        private long from = -1;
        private byte[] list;

        Addresses(Ino i) { this.i = i; }

        long get(long n) throws IOException {
            if (n < i.here) return Bin.u32(i.raw, 360 + 4 * (i.extra + (int) n));
            n -= i.here;
            long first = n / i.each;
            if (first != from) {
                list = list(first);
                from = first;
            }
            return list == null ? 0 : Bin.u32(list, 4 * (int) (n % i.each));
        }

        /** The n-th list of addresses: two direct ones, then through one and two levels. null: a hole. */
        private byte[] list(long n) throws IOException {
            long nid, p = IN_NODE;
            if (n < 2) return child(i.raw, 4052 + 4 * (int) n);
            n -= 2;
            if (n < 2 * p) {
                byte[] a = child(i.raw, 4052 + 4 * (2 + (int) (n / p)));
                return a == null ? null : child(a, 4 * (int) (n % p));
            }
            n -= 2 * p;
            nid = n / p;
            if (nid >= p) throw new IOException(Lang.t("adresse de bloc hors limites"));
            byte[] a = child(i.raw, 4052 + 16);
            if (a != null) a = child(a, 4 * (int) nid);
            return a == null ? null : child(a, 4 * (int) (n % p));
        }

        private byte[] child(byte[] b, int o) throws IOException {
            long nid = Bin.u32(b, o);
            return nid == 0 ? null : node(nid);
        }
    }

    private void contents(Ino i, OutputStream out, long total) throws IOException {
        if ((Bin.u8(i.raw, 2) & 4) != 0) throw new IOException(Lang.t("fichier chiffré (fscrypt), contenu illisible"));
        if ((i.inline & 2) != 0) {
            out.write(i.raw, 360 + 4 * (i.extra + 1), (int) Math.min(total, 4L * (IN_INODE - i.xattr - i.extra - 1)));
            return;
        }
        Addresses a = new Addresses(i);
        long count = (total + BLOCK - 1) / BLOCK;
        byte[] buf = null;
        for (long n = 0; n < count;) {
            if (i.cluster > 0 && n % i.cluster == 0 && a.get(n) == COMPRESSED) {
                if (before(out, Math.min((long) i.cluster * BLOCK, total - n * BLOCK))) {
                    n += i.cluster;
                    continue;
                }
                byte[] d = cluster(i, a, n);
                out.write(d, 0, (int) Math.min(d.length, total - n * BLOCK));
                n += i.cluster;
                continue;
            }
            long at = a.get(n);
            boolean hole = at == 0 || at == NEW;
            int run = 1, most = i.cluster > 0 ? i.cluster - (int) (n % i.cluster) : 256;
            while (run < most && n + run < count && (hole ? a.get(n + run) == at : a.get(n + run) == at + run)) run++;
            int len = (int) Math.min((long) run * BLOCK, total - n * BLOCK);
            if (before(out, len)) {
                n += run;
                continue;
            }
            if (buf == null || buf.length < len) buf = new byte[len];
            if (hole) Arrays.fill(buf, 0, len, (byte) 0);
            else if (at + run > blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
            else img.read(base + at * BLOCK, buf, 0, len);
            out.write(buf, 0, len);
            n += run;
        }
    }

    /** A group of blocks compressed together: a 24-byte header, then the data. */
    private byte[] cluster(Ino i, Addresses a, long n) throws IOException {
        byte[] in = new byte[(i.cluster - 1) * BLOCK];
        int k = 0;
        while (k < i.cluster - 1) {
            long at = a.get(n + 1 + k);
            if (at == 0 || at == NEW) break;
            System.arraycopy(block(at), 0, in, k++ * BLOCK, BLOCK);
        }
        int len = Bin.i32(in, 0), full = i.cluster * BLOCK, method = Bin.u8(i.raw, 392);
        if (len <= 0 || len > k * BLOCK - 24) throw new IOException(Lang.t("données compressées endommagées"));
        byte[] d = new byte[full];
        if (method == 0 || method == 3) Codecs.lzo1x(in, 24, len, d, 0, full);
        else if (method == 1) Codecs.lz4(in, 24, len, d, 0, full);
        else if (method == 2) d = Zstd.decompress(in, 24, len, full);
        else throw new IOException(Lang.t("compression F2FS inconnue : ") + method);
        return d.length == full ? d : Arrays.copyOf(d, full);
    }

    // ---------------------------------------------------------------- folders

    private Entry entry(String path, String name, Ino i) throws IOException {
        byte[] r = i.raw;
        int mode = Bin.u16(r, 0);
        char t = itemType(mode);
        String link = null;
        int rdev = -1;
        if (t == 'l') {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            try {
                contents(i, b, Math.min(i.size, 4096));
                link = b.toString("UTF-8");
            } catch (IOException e) {
                link = "?";
            }
        } else if (t == 'c' || t == 'b') {
            long old = Bin.u32(r, 360 + 4 * i.extra), d = old != 0 ? old : Bin.u32(r, 364 + 4 * i.extra);
            rdev = (int) ((d >> 8 & 0xFFF) << 8 | (d & 0xFF));
        }
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? i.size : 0, Bin.u64(r, 48), mode & 07777, Bin.u32(r, 4), Bin.u32(r, 8),
                (int) Bin.u32(r, 12), i.nid, link, rdev, i);
    }

    /** Names of a block: a bitmap of the slots in use, 11 bytes for each name, then the texts in slots of 8 bytes. */
    private static void names(byte[] b, int bitmap, int entries, int texts, int slots, List<Object[]> out) {
        for (int s = 0; s < slots;) {
            if ((b[bitmap + (s >> 3)] & 1 << (s & 7)) == 0) {
                s++;
                continue;
            }
            int e = entries + 11 * s, len = Bin.u16(b, e + 8), used = Math.max(1, (len + 7) / 8);
            if (len > 0 && len <= 255 && s + used <= slots) out.add(new Object[] { Bin.u32(b, e + 4), new String(b, texts + 8 * s, len, StandardCharsets.UTF_8) });
            s += used;
        }
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        List<Object[]> names = new ArrayList<Object[]>();
        if ((d.inline & 4) != 0) {
            int at = 360 + 4 * (d.extra + 1), room = 4 * (IN_INODE - d.xattr - d.extra - 1), slots = room * 8 / (19 * 8 + 1), bitmap = (slots + 7) / 8;
            int entries = at + room - 19 * slots;
            if (bitmap <= entries - at) names(d.raw, at, entries, entries + 11 * slots, slots, names);
        } else {
            Addresses a = new Addresses(d);
            for (long n = 0; n < (d.size + BLOCK - 1) / BLOCK; n++) {
                long at = a.get(n);
                if (at != 0 && at != NEW) names(block(at), 0, 30, 2384, 214, names);
            }
        }
        boolean hidden = (Bin.u8(d.raw, 2) & 4) != 0;
        List<Entry> out = new ArrayList<Entry>();
        for (Object[] n : names) {
            String name = (String) n[1];
            if (name.equals(".") || name.equals("..")) continue;
            // In an encrypted folder (Android), the names themselves are unreadable.
            if (hidden) name = Lang.t("chiffré_") + n[0];
            try {
                out.add(entry(dir.childPath(name), name, inode((Long) n[0])));
            } catch (IOException e) {
                out.add(new Entry(this, name, dir.childPath(name), '?', 0, 0, -1, 0, 0, 0, (Long) n[0], null, -1, null));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "F2FS"; }

    @Override public String label() { return label.isEmpty() ? null : label; }

    @Override String uuid() { return id; }

    @Override long length() { return blocks * 4096; }

    @Override public Entry root() throws IOException { return entry("/", "", inode(rootNid)); }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || file.handle == null) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        contents((Ino) file.handle, out, Math.min(file.size, max));
    }

    @Override public long usedBytes() { return usedBlocks * BLOCK; }

    @Override public String state() { return (flags & 1) != 0 ? Lang.t("propre") : Lang.t("non démonté proprement"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "F2FS" });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocks * BLOCK) });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(usedBytes()) });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }
}

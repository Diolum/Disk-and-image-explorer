package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * SquashFS 4 (embedded Linux, live CDs, firmware): a read-only compressed file system.
 * Compression: gzip, LZMA, LZO, XZ, LZ4, Zstandard.
 */
final class SquashFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final int blockSize, comp;
    private final long inodeTable, dirTable, fragTable, idTable, rootRef, bytesUsed, mkfsTime, inodes;
    private final int nIds, nFrags;
    private long[] ids;
    private final Map<Long, byte[]> metaCache = new java.util.concurrent.ConcurrentHashMap<Long, byte[]>();
    /** Fragment blocks hold the ends of many files: the last ones are kept decompressed. */
    private final Map<Long, byte[]> fragments = new java.util.LinkedHashMap<Long, byte[]>(32, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 32; }
    };

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            byte[] s = img.read(start, 96);
            if (Bin.u32(s, 0) != 0x73717368L || Bin.u16(s, 28) != 4) return null;
            return new SquashFs(img, start, s);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private SquashFs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        inodes = Bin.u32(s, 4);
        mkfsTime = Bin.u32(s, 8);
        blockSize = (int) Bin.u32(s, 12);
        nFrags = (int) Bin.u32(s, 16);
        comp = Bin.u16(s, 20);
        nIds = Bin.u16(s, 26);
        rootRef = Bin.u64(s, 32);
        bytesUsed = Bin.u64(s, 40);
        idTable = Bin.u64(s, 48);
        inodeTable = Bin.u64(s, 64);
        dirTable = Bin.u64(s, 72);
        fragTable = Bin.u64(s, 80);
    }

    private String compName() {
        switch (comp) {
            case 1: return "gzip";
            case 2: return "LZMA";
            case 3: return "LZO";
            case 4: return "XZ";
            case 5: return "LZ4";
            case 6: return "Zstandard";
            default: return "type " + comp;
        }
    }

    private byte[] decompress(byte[] in, int max) throws IOException {
        switch (comp) {
            case 1: return Codecs.inflate(in, 0, in.length, max, false);
            case 2: return Codecs.lzmaAlone(in, 0, in.length, max);
            case 3: {
                byte[] o = new byte[max];
                return java.util.Arrays.copyOf(o, Codecs.lzo1x(in, 0, in.length, o, 0, max));
            }
            case 4: return Codecs.xz(in, 0, in.length, max);
            case 5: {
                byte[] o = new byte[max];
                return java.util.Arrays.copyOf(o, Codecs.lz4(in, 0, in.length, o, 0, max));
            }
            case 6: return Zstd.decompress(in, 0, in.length, max);
            default: throw new IOException(Lang.t("compression SquashFS ") + compName() + Lang.t(" non prise en charge"));
        }
    }

    /** A metadata block (8 KB at most) at absolute position pos; returns {data, size on disk}. */
    private byte[] meta(long pos, int[] stored) throws IOException {
        byte[] h = img.read(base + pos, 2);
        int hdr = Bin.u16(h, 0), len = hdr & 0x7FFF;
        stored[0] = 2 + len;
        byte[] c = metaCache.get(pos);
        if (c != null) return c;
        byte[] raw = img.read(base + pos + 2, len);
        c = (hdr & 0x8000) != 0 ? raw : decompress(raw, 8192);
        if (metaCache.size() > 4096) metaCache.clear();
        metaCache.put(pos, c);
        return c;
    }

    /** Reads len bytes of metadata starting at (block, offset) in the table that begins at table. */
    private byte[] metaRead(long table, long block, int offset, int len) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(len);
        long pos = table + block;
        int[] st = new int[1];
        while (out.size() < len) {
            byte[] m = meta(pos, st);
            int n = Math.min(m.length - offset, len - out.size());
            if (n <= 0 && st[0] <= 2) throw new IOException(Lang.t("métadonnées SquashFS illisibles"));
            if (n > 0) out.write(m, offset, n);
            offset = 0;
            pos += st[0];
        }
        return out.toByteArray();
    }

    private long id(int idx) throws IOException {
        if (ids == null) {
            ids = new long[nIds];
            int blocks = (nIds * 4 + 8191) / 8192;
            byte[] ptr = img.read(base + idTable, 8 * blocks);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            int[] st = new int[1];
            for (int b = 0; b < blocks; b++) {
                byte[] m = meta(Bin.u64(ptr, 8 * b), st);
                all.write(m, 0, m.length);
            }
            byte[] a = all.toByteArray();
            for (int k = 0; k < nIds && 4 * k + 4 <= a.length; k++) ids[k] = Bin.u32(a, 4 * k);
        }
        return idx < ids.length ? ids[idx] : 0;
    }

    // ---------------------------------------------------------------- inodes

    private static final class Ino {
        int type, mode;
        long uid, gid, mtime, number, size, nlink;
        long startBlock, frag = 0xFFFFFFFFL, fragOff;
        long[] blocks;
        int dirOffset;
        String link;
        int rdev = -1;
    }

    private Ino inode(long ref) throws IOException {
        long block = ref >>> 16;
        int off = (int) (ref & 0xFFFF);
        byte[] h = metaRead(inodeTable, block, off, 64);
        Ino i = new Ino();
        i.type = Bin.u16(h, 0);
        i.mode = Bin.u16(h, 2);
        i.uid = id(Bin.u16(h, 4));
        i.gid = id(Bin.u16(h, 6));
        i.mtime = Bin.u32(h, 8);
        i.number = Bin.u32(h, 12);
        switch (i.type) {
            case 1:
                i.startBlock = Bin.u32(h, 16);
                i.nlink = Bin.u32(h, 20);
                i.size = Bin.u16(h, 24);
                i.dirOffset = Bin.u16(h, 26);
                break;
            case 8:
                i.nlink = Bin.u32(h, 16);
                i.size = Bin.u32(h, 20);
                i.startBlock = Bin.u32(h, 24);
                i.dirOffset = Bin.u16(h, 34);
                break;
            case 2:
            case 9: {
                int listOff;
                if (i.type == 2) {
                    i.startBlock = Bin.u32(h, 16);
                    i.frag = Bin.u32(h, 20);
                    i.fragOff = Bin.u32(h, 24);
                    i.size = Bin.u32(h, 28);
                    i.nlink = 1;
                    listOff = 32;
                } else {
                    i.startBlock = Bin.u64(h, 16);
                    i.size = Bin.u64(h, 24);
                    i.nlink = Bin.u32(h, 40);
                    i.frag = Bin.u32(h, 44);
                    i.fragOff = Bin.u32(h, 48);
                    listOff = 56;
                }
                long n = i.frag == 0xFFFFFFFFL ? (i.size + blockSize - 1) / blockSize : i.size / blockSize;
                byte[] l = metaRead(inodeTable, block, off, listOff + (int) (4 * n));
                i.blocks = new long[(int) n];
                for (int k = 0; k < n; k++) i.blocks[k] = Bin.u32(l, listOff + 4 * k);
                break;
            }
            case 3:
            case 10: {
                i.nlink = Bin.u32(h, 16);
                int len = (int) Bin.u32(h, 20);
                byte[] l = metaRead(inodeTable, block, off, 24 + len);
                i.link = new String(l, 24, len, StandardCharsets.UTF_8);
                i.size = len;
                break;
            }
            case 4:
            case 5:
            case 11:
            case 12:
                i.nlink = Bin.u32(h, 16);
                i.rdev = (int) Bin.u32(h, 20);
                break;
            default:
                i.nlink = Bin.u32(h, 16);
        }
        return i;
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "SquashFS"; }

    private Entry entry(Entry dir, String name, Ino i) {
        char t;
        switch (i.type) {
            case 1: case 8: t = 'd'; break;
            case 3: case 10: t = 'l'; break;
            case 4: case 11: t = 'b'; break;
            case 5: case 12: t = 'c'; break;
            case 6: case 13: t = 'p'; break;
            case 7: case 14: t = 's'; break;
            default: t = '-';
        }
        int rdev = i.rdev < 0 ? -1 : ((i.rdev >> 8) & 0xFFF) * 256 + (i.rdev & 0xFF);
        return new Entry(this, name, dir == null ? "/" : dir.childPath(name), t, t == '-' || t == 'l' ? i.size : 0, i.mtime, i.mode & 07777,
                i.uid, i.gid, (int) Math.max(1, i.nlink), i.number, i.link, rdev, i);
    }

    @Override public Entry root() throws IOException { return entry(null, "", inode(rootRef)); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        List<Entry> out = new ArrayList<Entry>();
        int len = (int) d.size - 3;
        if (len <= 0) return out;
        byte[] b = metaRead(dirTable, d.startBlock, d.dirOffset, len);
        int p = 0;
        while (p + 12 <= len) {
            int count = (int) Bin.u32(b, p) + 1;
            long start = Bin.u32(b, p + 4);
            p += 12;
            for (int k = 0; k < count && p + 8 <= len; k++) {
                int off = Bin.u16(b, p), nameSize = Bin.u16(b, p + 6) + 1;
                String name = new String(b, p + 8, nameSize, StandardCharsets.UTF_8);
                p += 8 + nameSize;
                out.add(entry(dir, name, inode((start << 16) | off)));
            }
        }
        return out;
    }

    private byte[] block(long pos, long sizeField, int expect) throws IOException {
        int len = (int) (sizeField & 0xFFFFFF);
        if (len == 0) return new byte[expect];
        byte[] raw = img.read(base + pos, len);
        if ((sizeField & 0x1000000) != 0) return raw;
        return decompress(raw, Math.max(expect, blockSize));
    }

    private byte[] fragment(long pos, long sizeField) throws IOException {
        synchronized (fragments) {
            byte[] f = fragments.get(pos);
            if (f != null) return f;
        }
        byte[] f = block(pos, sizeField, blockSize);
        synchronized (fragments) {
            fragments.put(pos, f);
        }
        return f;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        Ino i = (Ino) file.handle;
        if (i.blocks == null) return;
        long left = Math.min(i.size, max), pos = i.startBlock;
        for (long b : i.blocks) {
            if (left <= 0) break;
            if (before(out, Math.min(left, blockSize))) {
                left -= Math.min(left, blockSize);
                pos += b & 0xFFFFFF;
                continue;
            }
            byte[] d = block(pos, b, blockSize);
            int n = (int) Math.min(left, Math.min(d.length, blockSize));
            out.write(d, 0, n);
            if (n < blockSize && left > n) {
                byte[] z = new byte[(int) Math.min(blockSize - n, left - n)];
                out.write(z);
                left -= z.length;
            }
            left -= n;
            pos += b & 0xFFFFFF;
        }
        if (left > 0 && i.frag != 0xFFFFFFFFL) {
            int blk = (int) (i.frag / 512), e = (int) (i.frag % 512);
            byte[] ptr = img.read(base + fragTable + 8L * blk, 8);
            byte[] entry = metaRead(Bin.u64(ptr, 0), 0, 16 * e, 16);
            byte[] f = fragment(Bin.u64(entry, 0), Bin.u32(entry, 8));
            int n = (int) Math.min(left, f.length - i.fragOff);
            out.write(f, (int) i.fragOff, n);
            left -= n;
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "SquashFS 4 (compression " + compName() + ")" });
        l.add(new String[] { Lang.t("Taille de bloc"), blockSize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(bytesUsed) });
        l.add(new String[] { "Inodes, fragments", inodes + ", " + nFrags });
        if (mkfsTime > 0) l.add(new String[] { Lang.t("Créé le"), Bin.date(mkfsTime) });
        return l;
    }

    @Override public long usedBytes() { return bytesUsed; }
}

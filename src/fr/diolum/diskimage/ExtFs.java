package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Linux ext2, ext3 and ext4 file systems: reading and editing.
 *
 * The volume is split into block groups. Each group has its own inode table, located by the group descriptor
 * table placed after the superblock. An inode gives a file's contents either by block addresses (12 direct then
 * three levels of indirection, as in ext2 and ext3) or by a tree of "extents" (ext4), each extent naming a run
 * of consecutive blocks.
 */
public final class ExtFs extends FileSystem {
    private static final int ROOT = 2;
    private static final int INCOMPAT_RECOVER = 0x4, INCOMPAT_META_BG = 0x10, INCOMPAT_EXTENTS = 0x40,
            INCOMPAT_64BIT = 0x80, INCOMPAT_FLEX_BG = 0x200, INCOMPAT_INLINE_DATA = 0x8000;
    private static final int FL_ENCRYPT = 0x800, FL_EXTENTS = 0x80000, FL_INLINE = 0x10000000;

    final DiskImage img;
    final long base, blocksCount, inodesCount;
    private final long wtime;
    private long freeBlocks;
    final int bs, inodeSize, inodesPerGroup;
    private final int blocksPerGroup, firstDataBlock, descSize, incompat, roCompat,
            compat, fsState, firstMetaBg;
    private final String volumeName;
    /** A copy of the superblock, kept up to date as changes are made. */
    private final byte[] sb;

    /** An inode read from the disk. */
    static final class Inode {
        long num, size, uid, gid, mtime, blocks, fileAcl;
        int mode, nlink, flags;
        byte[] block = new byte[60];
        /** Small contents that go on after the first 60 bytes, in an extended attribute of the inode; null when there are none. */
        byte[] more;
        long generation, dtime;
        /** For a deleted file: gives its index blocks as they were before it was deleted. */
        IndexSource index;

        int kind() { return mode & 0xF000; }
    }

    /** Where the index blocks of a file come from, when it is not the disk as it is now. */
    interface IndexSource {
        byte[] block(long number) throws IOException;
    }

    private byte[] index(Inode i, long number) throws IOException { return i.index != null ? i.index.block(number) : img.read(block(number, 0), bs); }

    private ExtFs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        sb = s.clone();
        int log = (int) Bin.u32(s, 24);
        if (log > 6) throw new IOException(Lang.t("taille de bloc ext invalide"));
        bs = 1024 << log;
        inodesCount = Bin.u32(s, 0);
        firstDataBlock = (int) Bin.u32(s, 20);
        blocksPerGroup = (int) Bin.u32(s, 32);
        inodesPerGroup = (int) Bin.u32(s, 40);
        wtime = Bin.u32(s, 48);
        fsState = Bin.u16(s, 58);
        int rev = (int) Bin.u32(s, 76);
        inodeSize = rev == 0 ? 128 : Bin.u16(s, 88);
        compat = (int) Bin.u32(s, 92);
        incompat = (int) Bin.u32(s, 96);
        roCompat = (int) Bin.u32(s, 100);
        boolean b64 = (incompat & INCOMPAT_64BIT) != 0;
        int ds = b64 ? Bin.u16(s, 254) : 32;
        descSize = ds < 32 ? 32 : ds;
        blocksCount = Bin.u32(s, 4) | (b64 ? Bin.u32(s, 336) << 32 : 0);
        freeBlocks = Bin.u32(s, 12) | (b64 ? Bin.u32(s, 344) << 32 : 0);
        firstMetaBg = (int) Bin.u32(s, 260);
        int n = 0;
        while (n < 16 && s[120 + n] != 0) n++;
        volumeName = new String(s, 120, n, StandardCharsets.UTF_8);
        if (inodesPerGroup <= 0 || blocksPerGroup <= 0 || inodeSize < 128 || inodeSize > bs || (inodeSize & (inodeSize - 1)) != 0)
            throw new IOException(Lang.t("superbloc ext invalide"));
        if (inode(ROOT).kind() != 0x4000) throw new IOException(Lang.t("la racine ext n'est pas un dossier"));
    }

    public static ExtFs probe(DiskImage img, long base, long maxBytes) {
        try {
            if (base < 0 || base + 2048 > img.size()) return null;
            byte[] s = img.read(base + 1024, 1024);
            if (Bin.u16(s, 56) != 0xEF53) return null;
            return new ExtFs(img, base, s);
        } catch (IOException e) {
            return null;
        }
    }

    @Override String uuid() { return uuid(sb, 104); }

    @Override List<Deleted.Item> deleted(Extractor.Monitor m) throws IOException { return new ExtDeleted(this, m).search(); }

    @Override long length() { return blocksCount * bs; }

    @Override boolean parallel() { return true; }

    @Override public String typeName() {
        if ((incompat & (INCOMPAT_EXTENTS | INCOMPAT_64BIT | INCOMPAT_FLEX_BG | INCOMPAT_INLINE_DATA)) != 0) return "ext4";
        return (compat & 4) != 0 ? "ext3" : "ext2";
    }

    @Override public String label() { return volumeName.isEmpty() ? null : volumeName; }

    @Override public String state() {
        if ((incompat & INCOMPAT_RECOVER) != 0) return Lang.t("non démonté proprement (journal non rejoué)");
        return (fsState & 1) != 0 ? Lang.t("propre") : Lang.t("non démonté proprement");
    }

    @Override public long usedBytes() { return Math.max(0, blocksCount - freeBlocks) * bs; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocksCount * bs) + " (" + blocksCount + Lang.t(" blocs de ") + bs + Lang.t(" octets)") });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(usedBytes()) });
        if (label() != null) l.add(new String[] { Lang.t("Étiquette"), label() });
        l.add(new String[] { Lang.t("Dernière écriture"), Bin.date(wtime) });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }

    // ---------------------------------------------------------------- inodes

    long block(long b, int off) { return base + b * bs + off; }

    /** With sparse_super, only groups 0, 1 and the powers of 3, 5 and 7 keep a copy of the superblock. */
    private boolean hasSuper(long g) {
        if ((roCompat & 1) == 0 || g <= 1) return true;
        for (long p : new long[] { 3, 5, 7 }) {
            long x = p;
            while (x < g) x *= p;
            if (x == g) return true;
        }
        return false;
    }

    private long descriptorPos(long g) {
        long perBlock = bs / descSize;
        if ((incompat & INCOMPAT_META_BG) != 0 && g / perBlock >= firstMetaBg) {
            long first = g / perBlock * perBlock;
            long blk = firstDataBlock + first * blocksPerGroup + (hasSuper(first) ? 1 : 0);
            return block(blk, (int) ((g % perBlock) * descSize));
        }
        return block(firstDataBlock + 1, 0) + g * descSize;
    }

    Inode inode(long n) throws IOException {
        if (n < 1 || n > inodesCount) throw new IOException(Lang.t("numéro d'inode invalide (") + n + ")");
        long g = (n - 1) / inodesPerGroup, idx = (n - 1) % inodesPerGroup;
        return inode(n, img.read(block(inodeTable(g), 0) + idx * inodeSize, inodeSize));
    }

    /** First block of the inode table of a group. */
    long inodeTable(long g) throws IOException {
        byte[] d = img.read(descriptorPos(g), descSize);
        return Bin.u32(d, 8) | (descSize >= 64 ? Bin.u32(d, 0x28) << 32 : 0);
    }

    long groupCount() { return (inodesCount + inodesPerGroup - 1) / inodesPerGroup; }

    /** Number of the inode that holds the journal, 0 when there is none on this disk. */
    long journalInode() { return (compat & 4) != 0 && Bin.u32(sb, 228) == 0 ? Bin.u32(sb, 224) : 0; }

    boolean needsRecovery() { return (incompat & INCOMPAT_RECOVER) != 0; }

    /** Reads an inode from its bytes. */
    Inode inode(long n, byte[] r) {
        Inode i = new Inode();
        i.num = n;
        i.dtime = Bin.u32(r, 20);
        i.generation = Bin.u32(r, 100);
        i.mode = Bin.u16(r, 0);
        i.uid = Bin.u16(r, 2) | (long) Bin.u16(r, 120) << 16;
        i.size = Bin.u32(r, 4) | Bin.u32(r, 108) << 32;
        i.mtime = Bin.u32(r, 16);
        i.gid = Bin.u16(r, 24) | (long) Bin.u16(r, 122) << 16;
        i.nlink = Bin.u16(r, 26);
        i.blocks = Bin.u32(r, 28);
        i.flags = (int) Bin.u32(r, 32);
        i.fileAcl = Bin.u32(r, 104) | (long) Bin.u16(r, 118) << 32;
        System.arraycopy(r, 40, i.block, 0, 60);
        if ((i.flags & FL_INLINE) != 0 && r.length > 132) i.more = inline(r);
        return i;
    }

    /** The end of small contents: the "system.data" attribute among those kept in the inode, after its fixed part. */
    private static byte[] inline(byte[] r) {
        int first = 128 + Bin.u16(r, 128) + 4;
        if (first + 16 > r.length || Bin.u32(r, first - 4) != 0xEA020000L) return null;
        for (int e = first; e + 16 <= r.length && Bin.u32(r, e) != 0; e += 16 + (Bin.u8(r, e) + 3 & ~3)) {
            int n = Bin.u8(r, e), size = (int) Bin.u32(r, e + 8), at = first + Bin.u16(r, e + 2);
            if (Bin.u8(r, e + 1) == 7 && n == 4 && e + 20 <= r.length && Bin.latin1(r, e + 16, 4).equals("data"))
                return size < 0 || at + size > r.length ? null : Arrays.copyOfRange(r, at, at + size);
        }
        return null;
    }

    // ---------------------------------------------------------------- contents

    /** A run of consecutive blocks: logical block, physical block (0 = empty), count. */
    static final class Extent {
        final long logical, physical, count;

        Extent(long logical, long physical, long count) {
            this.logical = logical;
            this.physical = physical;
            this.count = count;
        }
    }

    private void extentTree(Inode ino, byte[] b, int off, int depth, List<Extent> out) throws IOException {
        if (Bin.u16(b, off) != 0xF30A) throw new IOException(Lang.t("arbre d'extents endommagé"));
        int entries = Bin.u16(b, off + 2), d = Bin.u16(b, off + 6);
        if (depth > 8 || d > 5) throw new IOException(Lang.t("arbre d'extents trop profond"));
        for (int i = 0; i < entries; i++) {
            int e = off + 12 + 12 * i;
            if (e + 12 > b.length) break;
            if (d == 0) {
                long lblk = Bin.u32(b, e);
                int len = Bin.u16(b, e + 4);
                boolean uninit = len > 32768;
                if (uninit) len -= 32768;
                long start = Bin.u32(b, e + 8) | (long) Bin.u16(b, e + 6) << 32;
                out.add(new Extent(lblk, uninit ? 0 : start, len));
            } else {
                long leaf = Bin.u32(b, e + 4) | (long) Bin.u16(b, e + 8) << 32;
                if (leaf >= blocksCount) throw new IOException(Lang.t("bloc d'index hors limites"));
                extentTree(ino, index(ino, leaf), 0, depth + 1, out);
            }
        }
    }

    private void indirect(Inode ino, long blk, int level, long[] logical, long limit, List<Extent> out) throws IOException {
        long span = 1;
        for (int i = 0; i < level; i++) span *= bs / 4;
        if (blk == 0) {
            logical[0] += span;
            return;
        }
        if (blk >= blocksCount) throw new IOException(Lang.t("bloc d'index hors limites"));
        byte[] b = index(ino, blk);
        for (int i = 0; i < bs / 4 && logical[0] < limit; i++) {
            long p = Bin.u32(b, 4 * i);
            if (level == 1) {
                if (p != 0) out.add(new Extent(logical[0], p, 1));
                logical[0]++;
            } else {
                indirect(ino, p, level - 1, logical, limit, out);
            }
        }
    }

    List<Extent> extents(Inode ino) throws IOException {
        List<Extent> l = new ArrayList<Extent>();
        long blocks = (ino.size + bs - 1) / bs;
        if ((ino.flags & FL_EXTENTS) != 0) {
            extentTree(ino, ino.block, 0, 0, l);
        } else {
            for (int i = 0; i < 12 && i < blocks; i++) {
                long p = Bin.u32(ino.block, 4 * i);
                if (p != 0) l.add(new Extent(i, p, 1));
            }
            long[] logical = { 12 };
            for (int lvl = 1; lvl <= 3 && logical[0] < blocks; lvl++) indirect(ino, Bin.u32(ino.block, 48 + 4 * (lvl - 1)), lvl, logical, blocks, l);
        }
        Collections.sort(l, new Comparator<Extent>() {
            @Override public int compare(Extent a, Extent b) { return Long.compare(a.logical, b.logical); }
        });
        // Blocks adjacent on the disk as in the file: joined to be read in one go.
        List<Extent> m = new ArrayList<Extent>();
        for (Extent e : l) {
            Extent last = m.isEmpty() ? null : m.get(m.size() - 1);
            if (last != null && last.physical != 0 && e.physical == last.physical + last.count
                    && e.logical == last.logical + last.count) {
                m.set(m.size() - 1, new Extent(last.logical, last.physical, last.count + e.count));
            } else {
                m.add(e);
            }
        }
        return m;
    }

    void copyInode(Inode ino, OutputStream out, long max) throws IOException {
        long total = Math.min(ino.size, max);
        if (total <= 0) return;
        if ((ino.flags & FL_ENCRYPT) != 0) throw new IOException(Lang.t("fichier chiffré (fscrypt), contenu illisible"));
        if ((ino.flags & FL_INLINE) != 0) {
            // A small file stored in the inode itself (the bytes past 60 are in an extended attribute).
            int first = (int) Math.min(60, total);
            if (total > first + (ino.more == null ? 0 : ino.more.length)) throw new IOException(Lang.t("contenu gardé dans l'inode, incomplet"));
            out.write(ino.block, 0, first);
            if (total > first) out.write(ino.more, 0, (int) (total - first));
            return;
        }
        byte[] buf = buffer(total);
        long pos = 0;
        for (Extent e : extents(ino)) {
            long start = e.logical * (long) bs;
            if (start >= total) break;
            pos = zeros(out, pos, Math.min(start, total), buf);
            long end = Math.min(total, (e.logical + e.count) * (long) bs);
            while (pos < end) {
                int n = (int) Math.min(buf.length, end - pos);
                if (before(out, n)) {
                    pos += n;
                    continue;
                }
                if (e.physical == 0) Arrays.fill(buf, 0, n, (byte) 0);
                else {
                    long phys = e.physical + (pos - start) / bs;
                    if (phys >= blocksCount) throw new IOException(Lang.t("adresse de bloc hors limites"));
                    img.read(block(phys, (int) ((pos - start) % bs)), buf, 0, n);
                }
                out.write(buf, 0, n);
                pos += n;
            }
        }
        zeros(out, pos, total, buf);
    }

    private static long zeros(OutputStream out, long pos, long to, byte[] buf) throws IOException {
        if (pos >= to) return pos;
        Arrays.fill(buf, (byte) 0);
        while (pos < to) {
            int n = (int) Math.min(buf.length, to - pos);
            out.write(buf, 0, n);
            pos += n;
        }
        return pos;
    }

    byte[] content(Inode ino, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        copyInode(ino, b, max);
        return b.toByteArray();
    }

    /** A link's target: stored in the inode when it is under 60 bytes, otherwise in a block. */
    private String linkTarget(Inode ino) throws IOException {
        int n = (int) Math.min(ino.size, 4096);
        long dataBlocks = ino.blocks - (ino.fileAcl != 0 ? bs / 512 : 0);
        if ((ino.flags & FL_INLINE) != 0 && n <= 60 || ((ino.flags & FL_EXTENTS) == 0 && n < 60 && dataBlocks == 0))
            return new String(ino.block, 0, Math.min(n, 60), StandardCharsets.UTF_8);
        return new String(content(ino, n), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- directories

    @Override public Entry root() throws IOException { return entry("/", "", inode(ROOT)); }

    private Entry entry(String path, String name, Inode i) {
        char type;
        String link = null;
        int rdev = -1;
        switch (i.kind()) {
            case 0x4000: type = 'd'; break;
            case 0x8000: type = '-'; break;
            case 0xA000:
                type = 'l';
                try {
                    link = linkTarget(i);
                } catch (IOException e) {
                    link = "?";
                }
                break;
            case 0x2000: case 0x6000:
                type = i.kind() == 0x2000 ? 'c' : 'b';
                long dev = Bin.u32(i.block, 0) != 0 ? Bin.u32(i.block, 0) : Bin.u32(i.block, 4);
                rdev = (int) (((dev >> 8) & 0xFF) << 8 | (dev & 0xFF));
                break;
            case 0x1000: type = 'p'; break;
            case 0xC000: type = 's'; break;
            default: type = '?';
        }
        return new Entry(this, name, path, type, i.size, i.mtime, i.mode & 07777, i.uid, i.gid,
                i.nlink, i.num, link, rdev, i);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (!(dir.handle instanceof Inode)) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        Inode di = inode(((Inode) dir.handle).num);   // re-read: the directory may have changed since
        byte[] d;
        int start = 0;
        if ((di.flags & FL_INLINE) != 0) {
            // The entries that do not fit in there go on in the attribute, as in a second block.
            d = di.more == null ? di.block : Arrays.copyOf(di.block, 60 + di.more.length);
            if (di.more != null) System.arraycopy(di.more, 0, d, 60, di.more.length);
            start = 4;   // the first 4 bytes give the parent directory
        } else {
            d = content(di, 256L << 20);
        }
        List<Entry> l = new ArrayList<Entry>();
        boolean small = (di.flags & FL_INLINE) != 0;
        for (int b = 0, chunk; b < d.length; b += chunk) {
            chunk = !small ? bs : b == 0 ? 60 : d.length;
            int p = b == 0 ? start : b, end = Math.min(d.length, b + chunk);
            while (p + 8 <= end) {
                long ino = Bin.u32(d, p);
                int rec = Bin.u16(d, p + 4), nlen = Bin.u8(d, p + 6);
                if (rec < 8 || p + rec > end) break;
                if (ino != 0 && nlen > 0 && 8 + nlen <= rec) {
                    String name = new String(d, p + 8, nlen, StandardCharsets.UTF_8);
                    if (!name.equals(".") && !name.equals("..")) {
                        Entry e;
                        try {
                            e = entry(dir.childPath(name), name, inode(ino));
                        } catch (IOException ex) {
                            e = new Entry(this, name, dir.childPath(name), '?', 0, 0, 0, 0, 0, 0, ino, null, -1, null);
                        }
                        l.add(e);
                    }
                }
                p += rec;
            }
        }
        return l;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || !(file.handle instanceof Inode)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        copyInode((Inode) file.handle, out, max);
    }

    // ================================================================ editing

    private static final int RO_SPARSE = 1, RO_LARGE_FILE = 2, RO_BTREE = 4, RO_HUGE = 8, RO_GDT_CSUM = 0x10, RO_DIR_NLINK = 0x20,
            RO_EXTRA_ISIZE = 0x40, RO_CSUM = 0x400, RO_VERITY = 0x8000, RO_ORPHAN = 0x10000;
    private static final int IN_FILETYPE = 0x2, IN_CSUM_SEED = 0x2000, IN_LARGEDIR = 0x4000, IN_ENCRYPT = 0x10000;
    private static final int BG_INODE_UNINIT = 1, BG_BLOCK_UNINIT = 2;
    private static final int FL_INDEX = 0x1000, FL_HUGE = 0x40000;

    @Override public String editRefusal() {
        if ((incompat & INCOMPAT_RECOVER) != 0)
            return Lang.t("le journal de cette partition ext n'a pas été rejoué (système arrêté brutalement) : la monter une fois sous Linux, ou lancer e2fsck, avant de la modifier");
        if ((fsState & 2) != 0) return Lang.t("la partition ext est marquée comme contenant des erreurs : lancer e2fsck avant de la modifier");
        int okIn = IN_FILETYPE | INCOMPAT_RECOVER | INCOMPAT_META_BG | INCOMPAT_EXTENTS | INCOMPAT_64BIT | INCOMPAT_FLEX_BG
                | IN_CSUM_SEED | IN_LARGEDIR | INCOMPAT_INLINE_DATA | IN_ENCRYPT;
        int okRo = RO_SPARSE | RO_LARGE_FILE | RO_BTREE | RO_HUGE | RO_GDT_CSUM | RO_DIR_NLINK | RO_EXTRA_ISIZE | RO_CSUM | RO_VERITY | RO_ORPHAN;
        if ((incompat & ~okIn) != 0 || (roCompat & ~okRo) != 0)
            return Lang.t("cette partition ext utilise des options non prises en charge pour la modification (quotas, bigalloc, casefold...)");
        if ((roCompat & RO_CSUM) != 0 && Bin.u8(sb, 0x175) != 1) return Lang.t("type de somme de contrôle ext inconnu");
        return null;
    }

    private void editable() throws IOException {
        String w = editRefusal();
        if (w != null) throw new IOException(w);
    }

    @Override public long freeBytes() { return freeBlocks * bs; }

    // ---------------------------------------------------------------- checksums

    private static final int[] CRC32C = new int[256];
    private static final int[] CRC16 = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i, d = i;
            for (int k = 0; k < 8; k++) {
                c = (c & 1) != 0 ? (c >>> 1) ^ 0x82F63B78 : c >>> 1;
                d = (d & 1) != 0 ? (d >>> 1) ^ 0xA001 : d >>> 1;
            }
            CRC32C[i] = c;
            CRC16[i] = d;
        }
    }

    /** CRC32C without the final inversion, like the Linux kernel for ext4. */
    static int crc32c(int crc, byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) crc = (crc >>> 8) ^ CRC32C[(crc ^ b[i]) & 0xFF];
        return crc;
    }

    static int crc16(int crc, byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) crc = ((crc >>> 8) ^ CRC16[(crc ^ b[i]) & 0xFF]) & 0xFFFF;
        return crc;
    }

    private static byte[] le32b(long v) { return new byte[] { (byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24) }; }

    private static void put16(byte[] b, int o, long v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
    }

    private static void put32(byte[] b, int o, long v) {
        put16(b, o, v);
        put16(b, o + 2, v >> 16);
    }

    private boolean csum() { return (roCompat & RO_CSUM) != 0; }

    private int seed() {
        if ((incompat & IN_CSUM_SEED) != 0) return Bin.i32(sb, 0x270);
        return crc32c(-1, sb, 104, 16);
    }

    private int inodeSeed(long inum, byte[] raw) {
        int c = crc32c(seed(), le32b(inum), 0, 4);
        return crc32c(c, raw, 0x64, 4);
    }

    // ---------------------------------------------------------------- superblock and groups

    private void writeSuper() throws IOException {
        put32(sb, 48, System.currentTimeMillis() / 1000);
        if (csum()) put32(sb, 0x3FC, crc32c(-1, sb, 0, 0x3FC));
        img.write(base + 1024, sb, 0, 1024);
    }

    private void addFree(long blocks, long inodes) {
        freeBlocks += blocks;
        put32(sb, 12, freeBlocks);
        if ((incompat & INCOMPAT_64BIT) != 0) put32(sb, 344, freeBlocks >>> 32);
        put32(sb, 16, Bin.u32(sb, 16) + inodes);
    }

    private long groups() { return (blocksCount - firstDataBlock + blocksPerGroup - 1) / blocksPerGroup; }

    /** A block group's descriptor. */
    private final class Group {
        final long num, pos;
        final byte[] d;

        Group(long g) throws IOException {
            num = g;
            pos = descriptorPos(g);
            d = img.read(pos, descSize);
        }

        private long get(int lo, int hi, boolean wide) {
            long v = wide ? Bin.u32(d, lo) : Bin.u16(d, lo);
            if (descSize >= 64) v |= (wide ? Bin.u32(d, hi) : (long) Bin.u16(d, hi)) << (wide ? 32 : 16);
            return v;
        }

        private void set16(int lo, int hi, long v) {
            put16(d, lo, v);
            if (descSize >= 64) put16(d, hi, v >>> 16);
        }

        long blockBitmap() { return get(0, 0x20, true); }

        long inodeBitmap() { return get(4, 0x24, true); }

        long inodeTable() { return get(8, 0x28, true); }

        long freeBlocks() { return get(0x0C, 0x2C, false); }

        long freeInodes() { return get(0x0E, 0x2E, false); }

        long usedDirs() { return get(0x10, 0x30, false); }

        int flags() { return Bin.u16(d, 0x12); }

        long itableUnused() { return get(0x1C, 0x32, false); }

        void freeBlocks(long v) { set16(0x0C, 0x2C, v); }

        void freeInodes(long v) { set16(0x0E, 0x2E, v); }

        void usedDirs(long v) { set16(0x10, 0x30, v); }

        void itableUnused(long v) { set16(0x1C, 0x32, v); }

        void blockBitmapCsum(byte[] bm) {
            if (!csum()) return;
            int c = crc32c(seed(), bm, 0, blocksPerGroup / 8);
            set16(0x18, 0x38, c & 0xFFFFFFFFL);
        }

        void inodeBitmapCsum(byte[] bm) {
            if (!csum()) return;
            int c = crc32c(seed(), bm, 0, inodesPerGroup / 8);
            set16(0x1A, 0x3A, c & 0xFFFFFFFFL);
        }

        void write() throws IOException {
            if (csum()) {
                put16(d, 0x1E, 0);
                int c = crc32c(seed(), le32b(num), 0, 4);
                c = crc32c(c, d, 0, descSize);
                put16(d, 0x1E, c & 0xFFFF);
            } else if ((roCompat & RO_GDT_CSUM) != 0) {
                int c = crc16(0xFFFF, sb, 104, 16);
                c = crc16(c, le32b(num), 0, 4);
                c = crc16(c, d, 0, 0x1E);
                if (descSize > 0x20) c = crc16(c, d, 0x20, descSize - 0x20);
                put16(d, 0x1E, c);
            }
            img.write(pos, d, 0, descSize);
        }
    }

    // ---------------------------------------------------------------- free blocks

    @Override public DiskImage freeImage() { return img; }

    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        long ng = groups();
        for (long gi = 0; gi < ng; gi++) {
            Group g = new Group(gi);
            long first = firstDataBlock + gi * (long) blocksPerGroup;
            if (g.freeBlocks() == 0) continue;
            boolean uninit = (g.flags() & BG_BLOCK_UNINIT) != 0;
            byte[] bm = uninit ? null : img.read(block(g.blockBitmap(), 0), bs);
            for (int i = 0; i < blocksPerGroup; i++) {
                if (first + i >= blocksCount) break;
                if (uninit || (bm[i >> 3] & (1 << (i & 7))) == 0) addRun(out, block(first + i, 0), bs);
            }
        }
        return out;
    }

    /** Reserves n blocks, preferably from group goal on, in runs as long as possible. */
    private List<Long> allocBlocks(long n, long goal) throws IOException {
        List<Long> out = new ArrayList<Long>();
        long ng = groups();
        for (long k = 0; k < ng && out.size() < n; k++) {
            Group g = new Group((goal + k) % ng);
            if ((g.flags() & BG_BLOCK_UNINIT) != 0 || g.freeBlocks() == 0) continue;
            byte[] bm = img.read(block(g.blockBitmap(), 0), bs);
            long first = firstDataBlock + g.num * (long) blocksPerGroup;
            int got = 0;
            for (int i = 0; i < blocksPerGroup && out.size() < n; i++) {
                if (first + i >= blocksCount) break;
                if ((bm[i >> 3] & (1 << (i & 7))) == 0) {
                    bm[i >> 3] |= (byte) (1 << (i & 7));
                    out.add(first + i);
                    got++;
                }
            }
            if (got == 0) continue;
            img.write(block(g.blockBitmap(), 0), bm, 0, bs);
            g.freeBlocks(g.freeBlocks() - got);
            g.blockBitmapCsum(bm);
            g.write();
            addFree(-got, 0);
        }
        if (out.size() < n) {
            freeBlocks(out);
            throw new IOException(Lang.t("espace libre insuffisant dans la partition"));
        }
        return out;
    }

    private void freeBlocks(List<Long> list) throws IOException {
        List<Long> sorted = new ArrayList<Long>(list);
        Collections.sort(sorted);
        int i = 0;
        while (i < sorted.size()) {
            long g = (sorted.get(i) - firstDataBlock) / blocksPerGroup;
            Group gr = new Group(g);
            byte[] bm = img.read(block(gr.blockBitmap(), 0), bs);
            long first = firstDataBlock + g * blocksPerGroup;
            int n = 0;
            while (i < sorted.size() && (sorted.get(i) - firstDataBlock) / blocksPerGroup == g) {
                int bit = (int) (sorted.get(i) - first);
                if ((bm[bit >> 3] & (1 << (bit & 7))) != 0) {
                    bm[bit >> 3] &= (byte) ~(1 << (bit & 7));
                    n++;
                }
                i++;
            }
            img.write(block(gr.blockBitmap(), 0), bm, 0, bs);
            gr.freeBlocks(gr.freeBlocks() + n);
            gr.blockBitmapCsum(bm);
            gr.write();
            addFree(n, 0);
        }
    }

    // ---------------------------------------------------------------- inodes

    private long inodePos(long n) throws IOException {
        long g = (n - 1) / inodesPerGroup, idx = (n - 1) % inodesPerGroup;
        return block(new Group(g).inodeTable(), 0) + idx * inodeSize;
    }

    private byte[] rawInode(long n) throws IOException { return img.read(inodePos(n), inodeSize); }

    private void writeInode(long n, byte[] r) throws IOException {
        if (csum()) {
            boolean hi = inodeSize > 128 && Bin.u16(r, 0x80) >= 4;
            put16(r, 0x7C, 0);
            if (hi) put16(r, 0x82, 0);
            int c = crc32c(inodeSeed(n, r), r, 0, inodeSize);
            put16(r, 0x7C, c & 0xFFFF);
            if (hi) put16(r, 0x82, (c >>> 16) & 0xFFFF);
        }
        img.write(inodePos(n), r, 0, inodeSize);
    }

    private long allocInode(long goal, boolean dir) throws IOException {
        long ng = groups();
        for (long k = 0; k < ng; k++) {
            Group g = new Group((goal + k) % ng);
            if ((g.flags() & BG_INODE_UNINIT) != 0 || g.freeInodes() == 0) continue;
            byte[] bm = img.read(block(g.inodeBitmap(), 0), bs);
            for (int i = 0; i < inodesPerGroup; i++) {
                long num = g.num * inodesPerGroup + i + 1;
                if (num < firstIno()) continue;
                if ((bm[i >> 3] & (1 << (i & 7))) != 0) continue;
                bm[i >> 3] |= (byte) (1 << (i & 7));
                img.write(block(g.inodeBitmap(), 0), bm, 0, bs);
                g.freeInodes(g.freeInodes() - 1);
                if (dir) g.usedDirs(g.usedDirs() + 1);
                if ((roCompat & (RO_CSUM | RO_GDT_CSUM)) != 0 && i >= inodesPerGroup - g.itableUnused())
                    g.itableUnused(inodesPerGroup - i - 1);
                g.inodeBitmapCsum(bm);
                g.write();
                addFree(0, -1);
                return num;
            }
        }
        throw new IOException(Lang.t("plus aucun inode libre dans la partition"));
    }

    private int firstIno() { return Bin.u32(sb, 76) == 0 ? 11 : (int) Bin.u32(sb, 84); }

    private void freeInode(long n, boolean dir) throws IOException {
        Group g = new Group((n - 1) / inodesPerGroup);
        int i = (int) ((n - 1) % inodesPerGroup);
        byte[] bm = img.read(block(g.inodeBitmap(), 0), bs);
        if ((bm[i >> 3] & (1 << (i & 7))) == 0) return;
        bm[i >> 3] &= (byte) ~(1 << (i & 7));
        img.write(block(g.inodeBitmap(), 0), bm, 0, bs);
        g.freeInodes(g.freeInodes() + 1);
        if (dir && g.usedDirs() > 0) g.usedDirs(g.usedDirs() - 1);
        g.inodeBitmapCsum(bm);
        g.write();
        addFree(0, 1);
    }

    private long groupOf(long inum) { return (inum - 1) / inodesPerGroup; }

    private static void times(byte[] r, long t) {
        put32(r, 8, t);
        put32(r, 12, t);
        put32(r, 16, t);
    }

    private byte[] newInode(int mode, long t, byte[] parentRaw) {
        byte[] r = new byte[inodeSize];
        put16(r, 0, mode);
        put16(r, 2, Bin.u16(parentRaw, 2));
        put16(r, 120, Bin.u16(parentRaw, 120));
        put16(r, 24, Bin.u16(parentRaw, 24));
        put16(r, 122, Bin.u16(parentRaw, 122));
        times(r, t);
        put32(r, 0x64, new java.util.Random().nextInt());
        if (inodeSize >= 160) {
            put16(r, 0x80, 32);
            put32(r, 0x90, t);
        }
        return r;
    }

    // ---------------------------------------------------------------- block addresses of an inode

    /** An inode's service blocks: nodes of the extent tree or indirection blocks. */
    private void metaBlocks(Inode ino, List<Long> out) throws IOException {
        if ((ino.flags & FL_INLINE) != 0) return;
        if ((ino.flags & FL_EXTENTS) != 0) {
            metaExtents(ino.block, 0, out);
            return;
        }
        for (int lvl = 1; lvl <= 3; lvl++) metaIndirect(Bin.u32(ino.block, 48 + 4 * (lvl - 1)), lvl, out);
    }

    private void metaExtents(byte[] b, int off, List<Long> out) throws IOException {
        if (Bin.u16(b, off) != 0xF30A || Bin.u16(b, off + 6) == 0) return;
        int entries = Bin.u16(b, off + 2);
        for (int i = 0; i < entries; i++) {
            int e = off + 12 + 12 * i;
            long leaf = Bin.u32(b, e + 4) | (long) Bin.u16(b, e + 8) << 32;
            if (leaf == 0 || leaf >= blocksCount) throw new IOException(Lang.t("bloc d'index hors limites"));
            out.add(leaf);
            metaExtents(img.read(block(leaf, 0), bs), 0, out);
        }
    }

    private void metaIndirect(long blk, int level, List<Long> out) throws IOException {
        if (blk == 0) return;
        if (blk >= blocksCount) throw new IOException(Lang.t("bloc d'index hors limites"));
        out.add(blk);
        if (level == 1) return;
        byte[] b = img.read(block(blk, 0), bs);
        for (int i = 0; i < bs / 4; i++) metaIndirect(Bin.u32(b, 4 * i), level - 1, out);
    }

    /** An inode's data blocks, in file order (holes are skipped). */
    private List<Long> dataBlocks(Inode ino) throws IOException {
        List<Long> l = new ArrayList<Long>();
        if ((ino.flags & FL_INLINE) != 0) return l;
        for (Extent e : extentsAll(ino)) if (e.physical != 0) for (long k = 0; k < e.count; k++) l.add(e.physical + k);
        return l;
    }

    /** Like extents(), but without stopping at the file size (uninitialized extents count). */
    private List<Extent> extentsAll(Inode ino) throws IOException {
        if ((ino.flags & FL_EXTENTS) != 0) {
            List<Extent> l = new ArrayList<Extent>();
            extentTreeAll(ino.block, 0, 0, l);
            return l;
        }
        List<Extent> l = new ArrayList<Extent>();
        for (int i = 0; i < 12; i++) {
            long p = Bin.u32(ino.block, 4 * i);
            if (p != 0) l.add(new Extent(i, p, 1));
        }
        long[] logical = { 12 };
        long limit = 12 + (long) (bs / 4) + (long) (bs / 4) * (bs / 4) + (long) (bs / 4) * (bs / 4) * (bs / 4);
        for (int lvl = 1; lvl <= 3; lvl++) indirect(ino, Bin.u32(ino.block, 48 + 4 * (lvl - 1)), lvl, logical, limit, l);
        return l;
    }

    private void extentTreeAll(byte[] b, int off, int depth, List<Extent> out) throws IOException {
        if (Bin.u16(b, off) != 0xF30A) throw new IOException(Lang.t("arbre d'extents endommagé"));
        int entries = Bin.u16(b, off + 2), d = Bin.u16(b, off + 6);
        if (depth > 8) throw new IOException(Lang.t("arbre d'extents trop profond"));
        for (int i = 0; i < entries; i++) {
            int e = off + 12 + 12 * i;
            if (d == 0) {
                int len = Bin.u16(b, e + 4);
                if (len > 32768) len -= 32768;
                out.add(new Extent(Bin.u32(b, e), Bin.u32(b, e + 8) | (long) Bin.u16(b, e + 6) << 32, len));
            } else {
                long leaf = Bin.u32(b, e + 4) | (long) Bin.u16(b, e + 8) << 32;
                extentTreeAll(img.read(block(leaf, 0), bs), 0, depth + 1, out);
            }
        }
    }

    private boolean useExtents() { return (incompat & INCOMPAT_EXTENTS) != 0; }

    /**
     * Gives the inode (raw copy r) the block list data, placed at positions 0, 1, 2... of the file.
     * The old service blocks are freed, the new ones reserved. Updates i_blocks.
     */
    private void remap(long inum, byte[] r, List<Long> data) throws IOException {
        Inode old = inode(inum, r);
        List<Long> oldMeta = new ArrayList<Long>();
        metaBlocks(old, oldMeta);
        if (!oldMeta.isEmpty()) freeBlocks(oldMeta);
        int flags = old.flags & ~FL_INDEX;
        boolean ext = (old.flags & FL_EXTENTS) != 0;
        byte[] blk = new byte[60];
        long meta;
        if (ext) {
            flags |= FL_EXTENTS;
            meta = buildExtents(inum, r, data, blk);
        } else {
            flags &= ~FL_EXTENTS;
            meta = buildIndirect(data, blk, groupOf(inum));
        }
        put32(r, 32, flags);
        System.arraycopy(blk, 0, r, 40, 60);
        long sectors = (data.size() + meta + (old.fileAcl != 0 ? 1 : 0)) * (long) (bs / 512);
        put32(r, 28, sectors);
        put16(r, 0x74, sectors >>> 32);
    }

    private static void extHeader(byte[] b, int o, int entries, int max, int depth) {
        put16(b, o, 0xF30A);
        put16(b, o + 2, entries);
        put16(b, o + 4, max);
        put16(b, o + 6, depth);
        put32(b, o + 8, 0);
    }

    private static void extEntry(byte[] b, int o, long logical, long len, long phys) {
        put32(b, o, logical);
        put16(b, o + 4, len);
        put16(b, o + 6, phys >>> 32);
        put32(b, o + 8, phys);
    }

    private long buildExtents(long inum, byte[] r, List<Long> data, byte[] blk) throws IOException {
        List<long[]> runs = new ArrayList<long[]>();
        for (int i = 0; i < data.size(); i++) {
            long[] last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
            if (last != null && data.get(i) == last[1] + last[2] && last[2] < 32768) last[2]++;
            else runs.add(new long[] { i, data.get(i), 1 });
        }
        if (runs.size() <= 4) {
            extHeader(blk, 0, runs.size(), 4, 0);
            for (int i = 0; i < runs.size(); i++) extEntry(blk, 12 + 12 * i, runs.get(i)[0], runs.get(i)[2], runs.get(i)[1]);
            return 0;
        }
        int per = (bs - 12) / 12;
        int leaves = (runs.size() + per - 1) / per;
        if (leaves > 4) throw new IOException(Lang.t("fichier trop fragmenté pour cet outil (plus de ") + 4 * per + Lang.t(" morceaux)"));
        List<Long> lb = allocBlocks(leaves, groupOf(inum));
        extHeader(blk, 0, leaves, 4, 1);
        for (int l = 0; l < leaves; l++) {
            byte[] b = new byte[bs];
            int from = l * per, to = Math.min(runs.size(), from + per);
            extHeader(b, 0, to - from, per, 0);
            for (int i = from; i < to; i++) extEntry(b, 12 + 12 * (i - from), runs.get(i)[0], runs.get(i)[2], runs.get(i)[1]);
            if (csum()) put32(b, 12 + 12 * per, crc32c(inodeSeed(inum, r), b, 0, 12 + 12 * per));
            img.write(block(lb.get(l), 0), b, 0, bs);
            put32(blk, 12 + 12 * l, runs.get(from)[0]);
            put32(blk, 16 + 12 * l, lb.get(l));
            put16(blk, 20 + 12 * l, lb.get(l) >>> 32);
        }
        return leaves;
    }

    /** ext2/ext3-style addresses: 12 direct then three levels of indirection. */
    private long buildIndirect(List<Long> data, byte[] blk, long goal) throws IOException {
        int per = bs / 4;
        long n = data.size();
        for (int i = 0; i < 12 && i < n; i++) put32(blk, 4 * i, data.get(i));
        long rest = Math.max(0, n - 12), need = 0;
        long[] spans = { per, (long) per * per, (long) per * per * per };
        long left = rest;
        for (int lvl = 1; lvl <= 3 && left > 0; lvl++) {
            long c = Math.min(left, spans[lvl - 1]);
            need += countIndirect(c, lvl, per);
            left -= c;
        }
        if (left > 0) throw new IOException(Lang.t("fichier trop grand"));
        List<Long> meta = need == 0 ? new ArrayList<Long>() : allocBlocks(need, goal);
        int[] mi = { 0 };
        long pos = 12;
        for (int lvl = 1; lvl <= 3 && pos < n; lvl++) {
            long c = Math.min(n - pos, spans[lvl - 1]);
            put32(blk, 48 + 4 * (lvl - 1), fillIndirect(data, pos, c, lvl, per, meta, mi));
            pos += c;
        }
        return need;
    }

    private static long countIndirect(long count, int level, int per) {
        if (level == 1) return 1;
        long span = 1;
        for (int i = 1; i < level; i++) span *= per;
        long children = (count + span - 1) / span, total = 1;
        for (long k = 0; k < children; k++) total += countIndirect(Math.min(span, count - k * span), level - 1, per);
        return total;
    }

    private long fillIndirect(List<Long> data, long pos, long count, int level, int per, List<Long> meta, int[] mi) throws IOException {
        long me = meta.get(mi[0]++);
        byte[] b = new byte[bs];
        if (level == 1) {
            for (int i = 0; i < count; i++) put32(b, 4 * i, data.get((int) (pos + i)));
        } else {
            long span = 1;
            for (int i = 1; i < level; i++) span *= per;
            for (int k = 0; k * span < count; k++)
                put32(b, 4 * k, fillIndirect(data, pos + k * span, Math.min(span, count - k * span), level - 1, per, meta, mi));
        }
        img.write(block(me, 0), b, 0, bs);
        return me;
    }

    // ---------------------------------------------------------------- directories

    /** A directory entry: inode number, type and name (in UTF-8 bytes). */
    private static final class DirEnt {
        long ino;
        int type;
        byte[] name;

        DirEnt(long ino, int type, byte[] name) {
            this.ino = ino;
            this.type = type;
            this.name = name;
        }

        String text() { return new String(name, StandardCharsets.UTF_8); }
    }

    private List<DirEnt> readDir(long inum, byte[] r) throws IOException {
        Inode di = inode(inum, r);
        if ((di.flags & FL_INLINE) != 0) throw new IOException(Lang.t("dossier « inline » : modification non prise en charge"));
        if ((di.flags & FL_ENCRYPT) != 0) throw new IOException(Lang.t("dossier chiffré : modification impossible"));
        if ((di.flags & FL_HUGE) != 0) throw new IOException(Lang.t("dossier non modifiable (huge_file)"));
        byte[] d = content(di, 256L << 20);
        List<DirEnt> l = new ArrayList<DirEnt>();
        for (int b = 0; b < d.length; b += bs) {
            int p = b, end = Math.min(d.length, b + bs);
            while (p + 8 <= end) {
                long ino = Bin.u32(d, p);
                int rec = Bin.u16(d, p + 4), nlen = Bin.u8(d, p + 6), type = Bin.u8(d, p + 7);
                if (rec < 8 || p + rec > end) break;
                if (ino != 0 && nlen > 0 && 8 + nlen <= rec) l.add(new DirEnt(ino, type, Arrays.copyOfRange(d, p + 8, p + 8 + nlen)));
                p += rec;
            }
        }
        if (l.size() < 2 || !l.get(0).text().equals(".") || !l.get(1).text().equals(".."))
            throw new IOException(Lang.t("dossier ext endommagé (entrées . et .. absentes)"));
        return l;
    }

    private int dirTail() { return csum() ? 12 : 0; }

    /** Rewrites a directory in linear form (no index), adding blocks as needed. */
    private void writeDir(long inum, byte[] r, List<DirEnt> ents) throws IOException {
        int room = bs - dirTail();
        List<byte[]> blocks = new ArrayList<byte[]>();
        byte[] cur = null;
        int pos = 0, lastRec = -1;
        for (DirEnt e : ents) {
            int len = (8 + e.name.length + 3) & ~3;
            if (cur == null || pos + len > room) {
                if (cur != null) put16(cur, lastRec + 4, room - lastRec);
                cur = new byte[bs];
                blocks.add(cur);
                pos = 0;
            }
            put32(cur, pos, e.ino);
            put16(cur, pos + 4, len);
            cur[pos + 6] = (byte) e.name.length;
            cur[pos + 7] = (byte) ((incompat & IN_FILETYPE) != 0 ? e.type : 0);
            System.arraycopy(e.name, 0, cur, pos + 8, e.name.length);
            lastRec = pos;
            pos += len;
        }
        put16(cur, lastRec + 4, room - lastRec);
        Inode di = inode(inum, r);
        List<Long> phys = dataBlocks(di);
        boolean contiguous = true;
        List<Extent> ex = extentsAll(di);
        long expect = 0;
        for (Extent e : ex) {
            if (e.logical != expect || e.physical == 0) contiguous = false;
            expect = e.logical + e.count;
        }
        while (blocks.size() < phys.size()) {
            byte[] b = new byte[bs];
            put16(b, 4, room);
            blocks.add(b);
        }
        if (blocks.size() > phys.size() || !contiguous || (di.flags & FL_INDEX) != 0) {
            if (blocks.size() > phys.size()) phys.addAll(allocBlocks(blocks.size() - phys.size(), groupOf(inum)));
            remap(inum, r, phys);
        }
        long size = (long) blocks.size() * bs;
        put32(r, 4, size);
        put32(r, 108, size >>> 32);
        long now = System.currentTimeMillis() / 1000;
        put32(r, 12, now);
        put32(r, 16, now);
        int seed = csum() ? inodeSeed(inum, r) : 0;
        for (int i = 0; i < blocks.size(); i++) {
            byte[] b = blocks.get(i);
            if (csum()) {
                int t = bs - 12;
                put32(b, t, 0);
                put16(b, t + 4, 12);
                b[t + 6] = 0;
                b[t + 7] = (byte) 0xDE;
                put32(b, t + 8, crc32c(seed, b, 0, t));
            }
            img.write(block(phys.get(i), 0), b, 0, bs);
        }
        writeInode(inum, r);
    }

    private static int typeOf(int mode) {
        switch (mode & 0xF000) {
            case 0x8000: return 1;
            case 0x4000: return 2;
            case 0x2000: return 3;
            case 0x6000: return 4;
            case 0x1000: return 5;
            case 0xC000: return 6;
            case 0xA000: return 7;
            default: return 0;
        }
    }

    private static Inode handle(Entry e) throws IOException {
        if (!(e.handle instanceof Inode)) throw new IOException(Lang.t("élément illisible : ") + e.path);
        return (Inode) e.handle;
    }

    private byte[] nameBytes(String name, List<DirEnt> ents) throws IOException {
        checkName(name, 255, "");
        byte[] n = name.getBytes(StandardCharsets.UTF_8);
        for (DirEnt e : ents) if (Arrays.equals(e.name, n)) throw new IOException(Lang.t("un élément porte déjà ce nom : ") + name);
        return n;
    }

    @Override public Entry mkdir(Entry dir, String name, long mtime) throws IOException {
        editable();
        long pnum = handle(dir).num;
        byte[] pr = rawInode(pnum);
        List<DirEnt> ents = readDir(pnum, pr);
        byte[] n = nameBytes(name, ents);
        long inum = allocInode(groupOf(pnum), true);
        byte[] r = newInode(0x41ED, mtime, pr);
        put16(r, 26, 2);
        List<DirEnt> self = new ArrayList<DirEnt>();
        self.add(new DirEnt(inum, 2, ".".getBytes(StandardCharsets.UTF_8)));
        self.add(new DirEnt(pnum, 2, "..".getBytes(StandardCharsets.UTF_8)));
        if (useExtents()) {
            put32(r, 32, FL_EXTENTS);
            extHeader(r, 40, 0, 4, 0);
        }
        writeDir(inum, r, self);
        ents.add(new DirEnt(inum, 2, n));
        pr = rawInode(pnum);
        int links = Bin.u16(pr, 26);
        if (links >= 64999 && (roCompat & RO_DIR_NLINK) != 0) links = 1;
        else if (links != 1) links++;
        put16(pr, 26, links);
        writeDir(pnum, pr, ents);
        writeSuper();
        return child(dir, name);
    }

    @Override public Entry addFile(Entry dir, String name, InputStream in, long size, long mtime) throws IOException {
        editable();
        long pnum = handle(dir).num;
        byte[] pr = rawInode(pnum);
        List<DirEnt> ents = readDir(pnum, pr);
        byte[] n = nameBytes(name, ents);
        long count = (size + bs - 1) / bs;
        if (!useExtents() && count > 12 + (long) (bs / 4) * (1 + bs / 4 + (long) (bs / 4) * (bs / 4)))
            throw new IOException(Lang.t("fichier trop grand pour cette partition : ") + name);
        long inum = allocInode(groupOf(pnum), false);
        List<Long> data = allocBlocks(count, groupOf(inum));
        byte[] buf = new byte[1 << 20];
        int i = 0;
        long left = size;
        while (i < data.size()) {
            int j = i + 1;
            while (j < data.size() && data.get(j) == data.get(j - 1) + 1 && (j - i) < buf.length / bs) j++;
            int want = (int) Math.min((long) (j - i) * bs, left), got = 0;
            while (got < want) {
                int k = in.read(buf, got, want - got);
                if (k < 0) throw new IOException(Lang.t("fichier source plus court que prévu : ") + name);
                got += k;
            }
            Arrays.fill(buf, want, (j - i) * bs, (byte) 0);
            img.write(block(data.get(i), 0), buf, 0, (j - i) * bs);
            left -= want;
            i = j;
        }
        byte[] r = newInode(0x81A4, mtime, pr);
        put16(r, 26, 1);
        put32(r, 4, size);
        put32(r, 108, size >>> 32);
        if (useExtents()) {
            put32(r, 32, FL_EXTENTS);
            extHeader(r, 40, 0, 4, 0);
        }
        remap(inum, r, data);
        writeInode(inum, r);
        if (size >= (1L << 31) && (roCompat & RO_LARGE_FILE) == 0) put32(sb, 100, roCompat | RO_LARGE_FILE);
        ents.add(new DirEnt(inum, 1, n));
        writeDir(pnum, rawInode(pnum), ents);
        writeSuper();
        return child(dir, name);
    }

    /** Frees an inode and its blocks, or removes a link if it has several. A directory's contents are deleted first. */
    private void release(long inum) throws IOException {
        byte[] r = rawInode(inum);
        Inode ino = inode(inum, r);
        boolean dir = ino.kind() == 0x4000;
        if (dir) {
            List<DirEnt> ents = readDir(inum, r);
            for (int k = 2; k < ents.size(); k++) release(ents.get(k).ino);
            r = rawInode(inum);
            ino = inode(inum, r);
        } else if (ino.nlink > 1) {
            put16(r, 26, ino.nlink - 1);
            put32(r, 12, System.currentTimeMillis() / 1000);
            writeInode(inum, r);
            return;
        }
        if ((ino.flags & FL_HUGE) != 0) throw new IOException(Lang.t("fichier non modifiable (huge_file)"));
        boolean mapped = ino.kind() == 0x8000 || dir;
        if (ino.kind() == 0xA000) mapped = (ino.flags & FL_EXTENTS) != 0 || ino.blocks - (ino.fileAcl != 0 ? bs / 512 : 0) > 0;
        if ((ino.flags & FL_INLINE) != 0) mapped = false;
        if (mapped) {
            List<Long> all = dataBlocks(ino);
            metaBlocks(ino, all);
            if (!all.isEmpty()) freeBlocks(all);
        }
        if (ino.fileAcl != 0) {
            byte[] x = img.read(block(ino.fileAcl, 0), bs);
            long refs = Bin.u32(x, 4);
            if (refs > 1) {
                put32(x, 4, refs - 1);
                if (csum()) {
                    put32(x, 0x10, 0);
                    byte[] bn = new byte[8];
                    put32(bn, 0, ino.fileAcl);
                    put32(bn, 4, ino.fileAcl >>> 32);
                    put32(x, 0x10, crc32c(crc32c(seed(), bn, 0, 8), x, 0, bs));
                }
                img.write(block(ino.fileAcl, 0), x, 0, bs);
            } else {
                List<Long> one = new ArrayList<Long>();
                one.add(ino.fileAcl);
                freeBlocks(one);
            }
        }
        long now = System.currentTimeMillis() / 1000;
        put16(r, 26, 0);
        put32(r, 20, now);
        put32(r, 12, now);
        put32(r, 28, 0);
        put16(r, 0x74, 0);
        writeInode(inum, r);
        freeInode(inum, dir);
    }

    @Override public void delete(Entry dir, Entry e) throws IOException {
        editable();
        long pnum = handle(dir).num;
        byte[] pr = rawInode(pnum);
        List<DirEnt> ents = readDir(pnum, pr);
        byte[] n = e.name.getBytes(StandardCharsets.UTF_8);
        DirEnt found = null;
        for (int k = 2; k < ents.size(); k++) if (Arrays.equals(ents.get(k).name, n)) found = ents.get(k);
        if (found == null) throw new IOException(Lang.t("élément introuvable : ") + e.path);
        boolean isDir = (rawInodeMode(found.ino) & 0xF000) == 0x4000;
        release(found.ino);
        ents.remove(found);
        pr = rawInode(pnum);
        if (isDir) {
            int links = Bin.u16(pr, 26);
            if (links > 2) put16(pr, 26, links - 1);
        }
        writeDir(pnum, pr, ents);
        writeSuper();
    }

    private int rawInodeMode(long inum) throws IOException { return Bin.u16(img.read(inodePos(inum), 2), 0); }

    @Override public void rename(Entry dir, Entry e, String name) throws IOException {
        editable();
        if (name.equals(e.name)) return;
        long pnum = handle(dir).num;
        byte[] pr = rawInode(pnum);
        List<DirEnt> ents = readDir(pnum, pr);
        byte[] n = nameBytes(name, ents);
        byte[] old = e.name.getBytes(StandardCharsets.UTF_8);
        DirEnt found = null;
        for (int k = 2; k < ents.size(); k++) if (Arrays.equals(ents.get(k).name, old)) found = ents.get(k);
        if (found == null) throw new IOException(Lang.t("élément introuvable : ") + e.path);
        found.name = n;
        writeDir(pnum, pr, ents);
        byte[] r = rawInode(found.ino);
        put32(r, 12, System.currentTimeMillis() / 1000);
        writeInode(found.ino, r);
        writeSuper();
    }
}

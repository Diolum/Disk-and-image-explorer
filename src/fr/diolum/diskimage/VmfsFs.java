package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * VMFS 5 and 6, the file system of VMware ESXi servers (datastores), read-only.
 *
 * The disk first carries a volume manager (VMware LVM, signature 0xC001D00D at 1 MB) that assembles physical
 * extents into a logical volume. The volume starts, at 2 MB, with the file system descriptor. Files are described
 * by "file descriptors" stored in the .fdc.sf resource; their data are file blocks (FB, SFB or LFB on VMFS6),
 * sub-blocks of .sbc.sf, or go through pointer blocks (.pbc.sf, .pb2.sf) at one or two levels. Small files are
 * stored in the descriptor itself. Directories are a list of entries on VMFS5, hash-table blocks on VMFS6.
 */
final class VmfsFs extends FileSystem {
    private static final long LVM_MAGIC = 0xC001D00DL, VMFS_MAGIC = 0x2FABF15EL, VMFSL_MAGIC = 0x2FABF15FL;
    private static final int FS_HEADER = 0x200000;
    private static final int T_FB = 1, T_SB = 2, T_PB = 3, T_FD = 4, T_PB2 = 5, T_LFB = 7;
    private static final int ZLA_FB = 1, ZLA_SB = 2, ZLA_PB = 3, ZLA_PB2 = 5, ZLA_PB_DOUBLE = 0x10D0, ZLA_RESIDENT = 0x10D1;
    private static final int D_DIR = 2, D_REG = 3, D_SYMLINK = 4, D_SYS = 5, D_RDM = 6;
    private static final long ROOT = 0x00000004L, FBB = 0x00400004L, FDC = 0x00800004L, PBC = 0x00C00004L, SBC = 0x01000004L,
            PB2 = 0x01800004L;

    private final DiskImage img;
    private final long base;
    private final boolean vmfs5, local, dense;
    private final int major, minor, mdAlignment;
    private final long fileBlockSize, subBlockSize, fdcCGOffset, fdcCPG, pb2VolAddr, pb2FDAddr, sddVolAddr, sddFDAddr, created;
    private final int sfbToLfbShift, fbShift, sbShift;
    private final int fdSize, fdDataSize, fdMetaOffset, fdDataOffset, fdAddrsOffset, fdMaxAddrs, ptrShift, sfbSize;
    private final String label, uuid, lvmNote;
    private final Res[] res = new Res[8];
    private final Map<Long, byte[]> ptrCache = new LinkedHashMap<Long, byte[]>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 256; }
    };
    private final Map<Long, Fd> fdCache = new LinkedHashMap<Long, Fd>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, Fd> e) { return size() > 4096; }
    };

    // ---------------------------------------------------------------- detection

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < FS_HEADER + 512) return null;
            long m = Bin.u32(img.read(start + FS_HEADER, 4), 0);
            if (m == VMFS_MAGIC || m == VMFSL_MAGIC) return new VmfsFs(img, start, null);
            if (Bin.u32(img.read(start + 0x100000, 4), 0) != LVM_MAGIC) return null;
            Lvm lvm = new Lvm(img, start);
            if (lvm.volume == null) return null;
            long vm = Bin.u32(lvm.volume.read(FS_HEADER, 4), 0);
            if (vm != VMFS_MAGIC && vm != VMFSL_MAGIC) return null;
            return new VmfsFs(lvm.volume, 0, lvm.note);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The reason a VMFS disk is not read (volume over several disks), or null. */
    static String refusal(DiskImage img, long start) {
        try {
            if (Bin.u32(img.read(start + 0x100000, 4), 0) != LVM_MAGIC) return null;
            Lvm lvm = new Lvm(img, start);
            return lvm.volume == null ? lvm.note : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private VmfsFs(DiskImage img, long base, String lvmNote) throws IOException {
        this.img = img;
        this.base = base;
        this.lvmNote = lvmNote;
        byte[] d = img.read(base + FS_HEADER, 0x170);
        local = Bin.u32(d, 0) == VMFSL_MAGIC;
        major = (int) Bin.u32(d, 4);
        minor = Bin.u8(d, 8);
        uuid = String.format("%08x-%08x-%04x-%02x%02x%02x%02x%02x%02x", Bin.u32(d, 9), Bin.u32(d, 13), Bin.u16(d, 17),
                Bin.u8(d, 19), Bin.u8(d, 20), Bin.u8(d, 21), Bin.u8(d, 22), Bin.u8(d, 23), Bin.u8(d, 24));
        long config = Bin.u32(d, 0x19);
        dense = (config & 4) != 0;
        label = cstr(d, 0x1d, 128);
        fileBlockSize = Bin.u64(d, 0xa1);
        created = Bin.u32(d, 0xa9);
        fdcCGOffset = Bin.u32(d, 0xd1);
        fdcCPG = Bin.u32(d, 0xd5);
        subBlockSize = Bin.u32(d, 0xd9);
        pb2VolAddr = Bin.u64(d, 0xe1);
        pb2FDAddr = Bin.u32(d, 0xe9);
        sddVolAddr = Bin.u64(d, 0x105);
        sddFDAddr = Bin.u32(d, 0x10d);
        int md = (int) Bin.u32(d, 0x134);
        sfbToLfbShift = Bin.u16(d, 0x138);
        if (fileBlockSize <= 0 || Long.bitCount(fileBlockSize) != 1 || subBlockSize <= 0 || Long.bitCount(subBlockSize) != 1)
            throw new IOException(Lang.t("descripteur VMFS invalide"));
        fbShift = Long.numberOfTrailingZeros(fileBlockSize);
        sbShift = Long.numberOfTrailingZeros(subBlockSize);
        vmfs5 = major < 24;
        if (vmfs5) {
            mdAlignment = 512;
            fdSize = 2048;
            fdDataSize = 1024;
            fdMetaOffset = 512;
            fdDataOffset = 1024;
            fdAddrsOffset = 1024;
            fdMaxAddrs = 256;
            ptrShift = 10;
            sfbSize = 0;
        } else {
            if (md < 512 || Integer.bitCount(md) != 1) throw new IOException(Lang.t("descripteur VMFS6 invalide"));
            mdAlignment = md;
            fdSize = 2 * md;
            fdDataSize = md - 512;
            fdMetaOffset = md;
            fdDataOffset = fdSize - fdDataSize;
            int addrsSize = md <= 0x1000 ? 2560 : md >> 1;
            fdAddrsOffset = fdSize - addrsSize;
            fdMaxAddrs = md <= 0x1000 ? 320 : md >> 4;
            ptrShift = Integer.numberOfTrailingZeros(md < 0x10000 ? 8192 : md >> 3);
            sfbSize = (int) Math.min(0x2000, 0x20000000L / fileBlockSize);
        }
        if (pb2VolAddr != 0) res[T_PB2] = new Res(T_PB2, vmfs5 ? pb2FDAddr : PB2, 0);
        res[T_PB] = new Res(T_PB, PBC, 0);
        if (vmfs5) {
            res[T_FB] = new Res(T_FB, FBB, 0);
        } else {
            res[T_LFB] = new Res(T_LFB, FBB, 0);
            res[T_FB] = new Res(T_FB, FBB, res[T_LFB].childMetaOffset);
        }
        res[T_FD] = new Res(T_FD, FDC, 0);
        res[T_SB] = new Res(T_SB, SBC, 0);
        Fd root = fd(ROOT);
        if (!root.isDir()) throw new IOException(Lang.t("racine VMFS illisible"));
    }

    // ---------------------------------------------------------------- file descriptors

    /** A "file descriptor": lock, metadata, then block addresses or resident data. */
    private final class Fd {
        final long addr;
        final byte[] raw;
        final int type, zla, mode, shift;
        final long size, blockSize, mtime, uid, gid;

        Fd(long addr, byte[] raw, boolean system) {
            this.addr = addr;
            this.raw = raw;
            int m = fdMetaOffset;
            type = (int) Bin.u32(raw, m + 0x0c);
            size = Bin.u64(raw, m + 0x14);
            blockSize = Bin.u64(raw, m + 0x1c);
            mtime = Bin.u32(raw, m + 0x2c);
            uid = Bin.u32(raw, m + 0x38);
            gid = Bin.u32(raw, m + 0x3c);
            mode = (int) Bin.u32(raw, m + 0x40);
            zla = (int) Bin.u32(raw, m + 0x44);
            int s = Bin.u8(raw, m + 0x89);
            int fromSize = blockSize > 0 ? Long.numberOfTrailingZeros(blockSize) : 0;
            shift = s == 0 || (system && major <= 19) ? fromSize : s;
        }

        long descAddr() { return Bin.u32(raw, fdMetaOffset); }

        boolean isDir() { return type == D_DIR || (type == D_SYS && (mode & 0170000) == 0040000); }

        long block(int i) {
            if (i < 0 || i >= fdMaxAddrs) return 0;
            return vmfs5 ? Bin.u32(raw, fdAddrsOffset + 4 * i) : Bin.u64(raw, fdAddrsOffset + 8 * i);
        }

        long ptr(byte[] pb, long i) {
            int o = (int) (i * (vmfs5 ? 4 : 8));
            if (o < 0 || o + (vmfs5 ? 4 : 8) > pb.length) return 0;
            return vmfs5 ? Bin.u32(pb, o) : Bin.u64(pb, o);
        }

        /** Address of the block that holds byte offset of the file (0 for a hole). */
        long blockAddress(long offset) throws IOException {
            long n = offset >>> shift;
            long mask = (1L << ptrShift) - 1;
            switch (zla) {
                case ZLA_FB:
                case ZLA_SB:
                    return n < fdMaxAddrs ? block((int) n) : 0;
                case ZLA_PB:
                case ZLA_PB2: {
                    long p = block((int) (n >>> ptrShift));
                    return p == 0 ? 0 : ptr(pointerBlock(p), n & mask);
                }
                case ZLA_PB_DOUBLE: {
                    long p = block((int) (n >>> (2 * ptrShift)));
                    if (p == 0) return 0;
                    long q = ptr(pointerBlock(p), (n >>> ptrShift) & mask);
                    return q == 0 ? 0 : ptr(pointerBlock(q), n & mask);
                }
                default:
                    throw new IOException(Lang.t("organisation de fichier VMFS inconnue (") + Integer.toHexString(zla) + ")");
            }
        }

        /** Position on the volume of byte offset of the file; -1 if the area reads as zeros. */
        long resolve(long offset) throws IOException {
            long b = blockAddress(offset);
            if (b == 0) return -1;
            int t = (int) (b & 7);
            long blockOffset;
            Res r = t < res.length ? res[t] : null;
            if (r != null && r.ready) blockOffset = r.resolve(b);
            else if (t == T_FB && vmfs5) blockOffset = ((b >>> 6) & 0x3FFFFFFL) << shift;
            else if (t == T_FB) blockOffset = ((((b >>> 15) & 0x7FFFFFFFL) * sfbSize) + ((b >>> 51) & 0x1FFF)) << shift;
            else throw new IOException(Lang.t("bloc VMFS de type ") + t + Lang.t(" inattendu"));
            long inBlock;
            boolean tbz;
            if (vmfs5) {
                inBlock = offset & (blockSize - 1);
                tbz = t == T_FB && (b & 0x20) != 0;
            } else if (t == T_LFB) {
                inBlock = offset & ((1L << (sfbToLfbShift + fbShift)) - 1);
                tbz = ((b >>> 7) & 0xFF) != 0;
            } else if (t == T_FB) {
                inBlock = offset & ((1L << fbShift) - 1);
                tbz = ((b >>> 7) & 0xFF) != 0;
            } else if (t == T_SB) {
                inBlock = offset & ((1L << sbShift) - 1);
                tbz = false;
            } else {
                throw new IOException(Lang.t("bloc VMFS de type ") + t + Lang.t(" inattendu"));
            }
            return tbz ? -1 : blockOffset + inBlock;
        }

        /** Reads len bytes of the file starting at pos. */
        void read(long pos, byte[] buf, int off, int len) throws IOException {
            if (zla == ZLA_RESIDENT) {
                Arrays.fill(buf, off, off + len, (byte) 0);
                int n = (int) Math.max(0, Math.min(len, Math.min(size, fdDataSize) - pos));
                if (n > 0) System.arraycopy(raw, fdDataOffset + (int) pos, buf, off, n);
                return;
            }
            long bs = blockSize > 0 ? blockSize : 1L << shift;
            while (len > 0) {
                int n = (int) Math.min(len, bs - pos % bs);
                long at = resolve(pos);
                if (at < 0) Arrays.fill(buf, off, off + n, (byte) 0);
                else img.read(base + at, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        byte[] read(long pos, int len) throws IOException {
            byte[] b = new byte[len];
            read(pos, b, 0, len);
            return b;
        }
    }

    private byte[] pointerBlock(long addr) throws IOException {
        byte[] b = ptrCache.get(addr);
        if (b == null) {
            Res r = res[(int) (addr & 7)];
            if (r == null || !r.ready) throw new IOException(Lang.t("bloc de pointeurs VMFS illisible"));
            b = r.read(addr);
            ptrCache.put(addr, b);
        }
        return b;
    }

    private Fd fd(long addr) throws IOException {
        Fd f = fdCache.get(addr);
        if (f == null) {
            if ((addr & 7) != T_FD) throw new IOException(Lang.t("adresse de fichier VMFS invalide"));
            f = new Fd(addr, res[T_FD].read(addr), false);
            fdCache.put(addr, f);
        }
        return f;
    }

    /** Position of a system file, to start before .fdc.sf is open (Res3_GetSFDOffset). */
    private long sfdOffset(long addr) {
        long resource = (addr >>> 22) & 0x3FF;
        if (!vmfs5) {
            long cg = (((((long) mdAlignment) << 10) + 0x3FFFFF) & ~0xFFFFFL) + fdcCGOffset;
            long size = 2L * mdAlignment;
            return cg + fdcCPG * size + resource * size;
        }
        if (!dense) {
            if (addr == pb2FDAddr && pb2VolAddr != 0) return pb2VolAddr;
            if (addr == sddFDAddr && sddVolAddr != 0) return sddVolAddr;
        }
        long cg = fileBlockSize * ((fileBlockSize + 0x3FFFFF) / fileBlockSize) + fdcCGOffset;
        return cg + fdcCPG * 1024 + (resource << 11);
    }

    // ---------------------------------------------------------------- resource files

    /** A resource file (.fbb.sf, .fdc.sf, .sbc.sf, .pbc.sf, .pb2.sf): clusters of resource groups. */
    private final class Res {
        final int type;
        final Fd fd;
        final long rpc, cpg, cgOffset, resourceSize, cgSize, flags, childMetaOffset, prpc, pcpg, pcgSize;
        final long headerSize, dataOffset, clusterSize;
        final int rpcShift;
        boolean ready;

        Res(int type, long addr, long metaOffset) throws IOException {
            this.type = type;
            byte[] raw = img.read(base + sfdOffset(addr), fdSize);
            fd = new Fd(addr, raw, true);
            if (fd.descAddr() != addr || fd.type != D_SYS) throw new IOException(Lang.t("fichier système VMFS introuvable"));
            byte[] m = fd.read(metaOffset, 0x58);
            rpc = Bin.u32(m, 0);
            cpg = Bin.u32(m, 4);
            cgOffset = Bin.u32(m, 8);
            resourceSize = Bin.u32(m, 0x0c);
            cgSize = Bin.u32(m, 0x10);
            flags = Bin.u32(m, 0x28);
            childMetaOffset = Bin.u32(m, 0x34);
            prpc = Bin.u32(m, 0x38);
            pcpg = Bin.u32(m, 0x3c);
            pcgSize = Bin.u32(m, 0x40);
            if (!vmfs5 && Bin.u32(m, 0x20) != 0x72666D64L) throw new IOException(Lang.t("ressource VMFS6 invalide"));
            if (rpc < 0 || cpg <= 0 || resourceSize < 0 || resourceSize > (64 << 20)) throw new IOException(Lang.t("ressource VMFS invalide"));
            rpcShift = rpc == 0 ? 0 : Long.numberOfTrailingZeros(rpc);
            headerSize = vmfs5 ? 1024 : 2L * mdAlignment;
            dataOffset = cpg * headerSize;
            clusterSize = rpc * resourceSize;
            ready = true;
        }

        /** Cluster and resource named by an address. */
        long[] parse(long a) {
            switch (type) {
                case T_FB:
                    if (vmfs5) {
                        long block = (a >>> 6) & 0x3FFFFFFL;
                        return rpc == 0 ? new long[] { 0, block } : new long[] { block / rpc, block % rpc };
                    }
                    return new long[] { (a >>> 15) & 0x7FFFFFFFL, (a >>> 51) & 0x1FFF };
                case T_SB:
                    if (vmfs5) {
                        long r = (a >>> 28) & 0xF;
                        if (dense) r |= (a & 0x18) << 1;
                        return new long[] { (a >>> 6) & 0x3FFFFF, r };
                    }
                    return new long[] { (a >>> 6) & 0xFFFFFFFFFL, (a >>> 56) & 0xFF };
                case T_PB:
                case T_PB2:
                    if (vmfs5) return new long[] { (a >>> 6) & 0x3FFFFF, (a >>> 28) & 0xF };
                    return new long[] { (a >>> 6) & 0xFFFFFFFFFL, (a >>> 56) & 0xFF };
                case T_FD:
                    return new long[] { (a >>> 6) & 0xFFFF, (a >>> 22) & 0x3FF };
                case T_LFB: {
                    long block = (a >>> 15) & 0x7FFFFFFFL;
                    return new long[] { block >>> rpcShift, block & (rpc - 1) };
                }
                default:
                    return new long[] { 0, 0 };
            }
        }

        /** Position on the volume of the resource named by an address. */
        long resolve(long a) throws IOException {
            long[] cr = parse(a);
            if (type == T_FB && vmfs5) return ((a >>> 6) & 0x3FFFFFFL) * fd.blockSize;
            if (type == T_FB) return ((cr[0] * rpc) + cr[1]) << fbShift;
            if (type == T_LFB) return ((cr[0] << rpcShift) + cr[1]) << (fbShift + sfbToLfbShift);
            long group = cr[0] / cpg, inGroup = cr[0] % cpg;
            long offset = cgOffset + group * cgSize + inGroup * clusterSize + dataOffset + cr[1] * resourceSize;
            long at = fd.resolve(offset);
            if (at < 0) throw new IOException(Lang.t("ressource VMFS absente"));
            return at;
        }

        byte[] read(long a) throws IOException { return img.read(base + resolve(a), (int) resourceSize); }
    }

    // ---------------------------------------------------------------- directories

    private List<Object[]> entries(Fd dir) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        if (vmfs5) {
            int n = (int) Math.min(dir.size / 0x8c, 1 << 20);
            byte[] all = dir.read(0, (int) Math.min(dir.size, 0x8cL * n));
            for (int i = 0; i < n; i++) {
                int o = i * 0x8c;
                long addr = Bin.u32(all, o + 4);
                if (addr == 0) continue;
                out.add(new Object[] { cstr(all, o + 0x0c, 128), addr });
            }
            return out;
        }
        byte[] h = dir.read(0, 0x5f8);
        long version = Bin.u32(h, 0);
        if (version != 0xF50001L && version != 0xFDC001L) throw new IOException(Lang.t("dossier VMFS6 invalide"));
        long remaining = Bin.u32(h, 4);
        int maps = (int) Math.min(Bin.u32(h, 0x0c), 128);
        for (int e : new int[] { 0x3B8, 0x4D8 }) if (Bin.u32(h, e + 4) != 0) remaining--;
        int md = mdAlignment, perMap = 2 * md - 0x80;
        for (int i = 0; i < maps && remaining > 0; i++) {
            long mapBlock = Bin.u32(h, 0x10 + 4 * i);
            byte[] map = dir.read(0x10000 + mapBlock * md, md);
            for (int k = 0x40; k < md && remaining > 0; k++) {
                for (int half = 0; half < 2 && remaining > 0; half++) {
                    int entry = half == 0 ? (map[k] >> 4) & 0xF : map[k] & 0xF;
                    if ((entry & 3) != 1) continue;
                    long blockIdx = (long) i * perMap + (k - 0x40) * 2 + half;
                    long at = 0x10000 + blockIdx * md;
                    if (at + md > dir.size) continue;
                    byte[] blk = dir.read(at, md);
                    int slots = Bin.u16(blk, 4);
                    for (int s = 0; s < slots && remaining > 0; s++) {
                        if (((blk[8 + (s >> 3)] >> (s & 7)) & 1) != 0) continue;
                        int o = 0x40 + s * 0x120;
                        if (o + 0x120 > md) break;
                        out.add(new Object[] { cstr(blk, o + 0x18, 256), Bin.u32(blk, o + 4) });
                        remaining--;
                    }
                }
            }
        }
        return out;
    }

    private Entry entry(String parentPath, String name, Fd f) throws IOException {
        String path = parentPath == null ? "/" : (parentPath.equals("/") ? "" : parentPath) + "/" + name;
        char t;
        String link = null;
        if (f.isDir()) t = 'd';
        else if (f.type == D_SYMLINK) {
            t = 'l';
            link = new String(f.read(0, (int) Math.min(f.size, 4096)), StandardCharsets.UTF_8);
        } else if (f.type == D_RDM) t = 'b';
        else t = '-';
        return new Entry(this, name, path, t, f.size, f.mtime, f.mode & 07777, f.uid, f.gid, 1, f.addr, link, -1, f);
    }

    @Override public String typeName() { return (vmfs5 ? "VMFS 5" : "VMFS 6") + (local ? " (VMFS-L)" : ""); }

    @Override public Entry root() throws IOException { return entry(null, "", fd(ROOT)); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Fd d = (Fd) dir.handle;
        List<Entry> out = new ArrayList<Entry>();
        for (Object[] e : entries(d)) {
            String name = (String) e[0];
            if (name.isEmpty() || name.equals(".") || name.equals("..")) continue;
            try {
                out.add(entry(dir.path, name, fd((Long) e[1])));
            } catch (IOException ex) {
                // unreadable entry: skipped
            }
        }
        Collections.sort(out, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) { return a.name.compareTo(b.name); }
        });
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        Fd f = (Fd) file.handle;
        long total = Math.min(f.size, max);
        byte[] buf = buffer(total);
        for (long p = 0; p < total; p += buf.length) {
            int n = (int) Math.min(buf.length, total - p);
            if (before(out, n)) continue;
            f.read(p, buf, 0, n);
            out.write(buf, 0, n);
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() + " (version " + major + "." + minor + ")" });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
        l.add(new String[] { Lang.t("Taille des blocs"), Bin.size(fileBlockSize) + Lang.t(", sous-blocs de ") + Bin.size(subBlockSize) });
        l.add(new String[] { Lang.t("Identifiant"), uuid });
        if (created > 0) l.add(new String[] { Lang.t("Création"), Bin.date(created) });
        if (lvmNote != null) l.add(new String[] { Lang.t("Gestionnaire de volumes"), lvmNote });
        return l;
    }

    @Override public long usedBytes() { return -1; }

    @Override public String label() { return label.isEmpty() ? null : label; }

    private static String cstr(byte[] b, int o, int max) {
        int n = 0;
        while (n < max && o + n < b.length && b[o + n] != 0) n++;
        return new String(b, o, n, StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- VMware LVM

    /** The VMFS volume manager: physical extents of the disk assembled into a logical volume. */
    static final class Lvm {
        DiskImage volume;
        String note;

        Lvm(DiskImage img, long base) throws IOException {
            long h = base + 0x100000;
            byte[] m = img.read(h, 0xD6);
            if (Bin.u32(m, 0) != LVM_MAGIC) throw new IOException(Lang.t("pas de LVM VMFS"));
            int major = (int) Bin.u32(m, 4);
            long numVolumes = Bin.u32(m, 0x66), numPEs = Bin.u32(m, 0x6a), numPEMaps = Bin.u32(m, 0xbe);
            long extOffset = Bin.u64(m, 0xc2);
            int mdAlign = (int) Bin.u32(m, 0xca);
            int devMeta, maxVolumes, peBitmap;
            if (major < 6) {
                devMeta = 512;
                maxVolumes = 512;
                peBitmap = 1024;
            } else {
                if (mdAlign <= 0) throw new IOException(Lang.t("LVM VMFS invalide"));
                devMeta = mdAlign;
                maxVolumes = 1;
                peBitmap = Math.max(mdAlign, 1024);
            }
            long reserved = (1024L - maxVolumes) * 512 - 256L * 32;
            long offSd = devMeta + (long) maxVolumes * 512 + reserved;
            long offPeBitmap = offSd + 256L * 32;
            if (numVolumes < 1 || numVolumes > maxVolumes) throw new IOException(Lang.t("LVM VMFS sans volume"));
            byte[] vol = img.read(h + devMeta, 512);
            long logicalSize = Bin.u64(vol, 0);
            String name = cstr(vol, 0x14, 64);
            long volumeID = Bin.u32(vol, 0x70);
            long firstPE = Bin.u64(vol, 0x78);
            long numDevs = Bin.u32(vol, 0x90);
            note = "LVM " + major + ", volume " + (name.isEmpty() ? Lang.t("sans nom") : name) + ", " + Bin.size(logicalSize);
            if (numDevs > 1 || firstPE != 0) {
                note = Lang.t("volume VMFS réparti sur ") + Math.max(numDevs, 2) + Lang.t(" disques (non pris en charge)");
                return;
            }
            // Physical extents: tables of 8192 entries of 128 bytes, each preceded by a bitmap.
            List<long[]> runs = new ArrayList<long[]>();
            long tableSize = 8192L * 128;
            long mapsHere = numPEMaps == 0 ? 1 : numPEMaps, bitmapBase = h + offPeBitmap, nextExt = extOffset;
            long idx = 0;
            outer:
            while (true) {
                for (long i = 0; i < mapsHere; i++) {
                    long table = bitmapBase + i * (peBitmap + tableSize) + peBitmap;
                    long count = Math.min(numPEs - idx, 8192);
                    if (count <= 0) break outer;
                    byte[] t = img.read(table, (int) (count * 128));
                    for (int k = 0; k < count; k++) {
                        int o = k * 128;
                        if (t[o] == 0 || Bin.u32(t, o + 5) != volumeID) continue;
                        runs.add(new long[] { Bin.u64(t, o + 0x11), base + Bin.u64(t, o + 9), Bin.u64(t, o + 0x19) });
                    }
                    idx += count;
                    if (idx >= numPEs) break outer;
                }
                if (nextExt == 0) break;
                byte[] e = img.read(base + nextExt, 0x18);
                if (Bin.u32(e, 0) != LVM_MAGIC) break;
                mapsHere = Bin.u32(e, 4);
                bitmapBase = base + nextExt + offPeBitmap;
                nextExt = Bin.u64(e, 0x10);
            }
            Collections.sort(runs, new Comparator<long[]>() {
                @Override public int compare(long[] a, long[] b) { return Long.compare(a[0], b[0]); }
            });
            long expect = 0;
            for (long[] r : runs) {
                if (r[0] != expect) {
                    note = Lang.t("volume VMFS incomplet (extents manquants)");
                    return;
                }
                expect += r[2];
            }
            if (runs.isEmpty()) return;
            volume = new Schemes.Mapped(img, runs, name.isEmpty() ? "VMFS" : name);
        }
    }
}

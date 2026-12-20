package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Enlarges an NTFS volume kept in a file (the copy of a partition) up to the size of the file, without outside
 * tools, the way ntfsresize does it: nothing moves; the boot sector gets the new size, $Bitmap one bit per new
 * cluster (in clusters taken at the start of the new space when it needs more room), $BadClus the new length, and
 * the backup boot sector goes to the last sector. The volume is then marked for checking and its journal emptied,
 * so that Windows runs chkdsk at its next start.
 */
final class NtfsGrow {

    private static final int AT_FILE_NAME = 0x30, AT_DATA = 0x80, AT_VOLUME_INFORMATION = 0x70, AT_INDEX_ROOT = 0x90,
            AT_INDEX_ALLOCATION = 0xA0, AT_END = -1;
    private static final int REC_LOGFILE = 2, REC_VOLUME = 3, REC_ROOT = 5, REC_BITMAP = 6, REC_BADCLUS = 8;

    private final RandomAccessFile f;
    private final byte[] boot = new byte[512];
    private final int sector, spc, cluster, record;
    private final long oldClusters;
    private List<long[]> mftRuns, mirrorRuns;
    /** How many of the first records $MFTMirr copies (4, or a whole cluster of them when clusters are large). */
    private long mirrorRecords;

    private NtfsGrow(RandomAccessFile f) throws IOException {
        this.f = f;
        f.seek(0);
        f.readFully(boot);
        if (!Bin.latin1(boot, 3, 8).equals("NTFS    ")) throw new IOException(Lang.t("pas de système de fichiers NTFS"));
        sector = Bin.u16(boot, 11);
        int s = Bin.u8(boot, 13);
        spc = s <= 0x80 ? s : 1 << (256 - s);
        cluster = sector * spc;
        int r = boot[64];
        record = r > 0 ? r * cluster : 1 << -r;
        if (sector < 256 || cluster <= 0 || record < 512 || record > 65536) throw new IOException(Lang.t("secteur d'amorce NTFS invalide"));
        oldClusters = Bin.u64(boot, 40) / spc;
        long mftLcn = Bin.u64(boot, 48);
        mftRuns = new ArrayList<long[]>();
        mftRuns.add(new long[] { 0, mftLcn, (record * 16L + cluster - 1) / cluster });
        byte[] r0 = readRecord(0);
        int a = find(r0, AT_DATA, null);
        if (a < 0 || r0[a + 8] == 0) throw new IOException(Lang.t("MFT illisible"));
        mftRuns = runs(r0, a);
        byte[] r1 = readRecord(1);
        int m = find(r1, AT_DATA, null);
        if (m >= 0 && r1[m + 8] != 0) {
            mirrorRuns = runs(r1, m);
            mirrorRecords = Bin.u64(r1, m + 48) / record;
        }
    }

    /**
     * Enlarges the NTFS volume in file up to the file's length, keeping one sector at the end for the backup boot
     * sector. Returns the new size of the volume in bytes.
     */
    static long grow(File file) throws IOException {
        RandomAccessFile f = new RandomAccessFile(file, "rw");
        try {
            return new NtfsGrow(f).run(f.length());
        } finally {
            f.close();
        }
    }

    // ---------------------------------------------------------------- records

    private long clusterPos(List<long[]> runs, long vcn) throws IOException {
        for (long[] r : runs) if (vcn >= r[0] && vcn < r[0] + r[2] && r[1] >= 0) return (r[1] + vcn - r[0]) * cluster;
        throw new IOException(Lang.t("MFT illisible"));
    }

    /** Byte positions of the pieces of a record (a record can straddle two runs when clusters are small). */
    private long[] recordPieces(long n) throws IOException {
        long start = n * record;
        if (record >= cluster) {
            long[] p = new long[record / cluster];
            for (int i = 0; i < p.length; i++) p[i] = clusterPos(mftRuns, start / cluster + i);
            return p;
        }
        return new long[] { clusterPos(mftRuns, start / cluster) + start % cluster };
    }

    private byte[] readRecord(long n) throws IOException {
        byte[] b = new byte[record];
        long[] pieces = recordPieces(n);
        int len = record / pieces.length;
        for (int i = 0; i < pieces.length; i++) {
            f.seek(pieces[i]);
            f.readFully(b, i * len, len);
        }
        if (!unfix(b)) throw new IOException(Lang.t("enregistrement MFT ") + n + Lang.t(" endommagé"));
        return b;
    }

    private void writeRecord(long n, byte[] b) throws IOException { writeFixed(n, fix(b)); }

    /** Writes a record already prepared with its update sequence, and its copy in $MFTMirr when it has one. */
    private void writeFixed(long n, byte[] w) throws IOException {
        long[] pieces = recordPieces(n);
        int len = record / pieces.length;
        for (int i = 0; i < pieces.length; i++) {
            f.seek(pieces[i]);
            f.write(w, i * len, len);
        }
        if (n < mirrorRecords) {
            long start = n * record;
            for (int i = 0; i < pieces.length; i++) {
                long off = start + (long) i * len;
                f.seek(clusterPos(mirrorRuns, off / cluster) + off % cluster);
                f.write(w, i * len, len);
            }
        }
    }

    /** Puts back the last two bytes of each sector, set aside in the update sequence array. */
    private boolean unfix(byte[] b) {
        int usa = Bin.u16(b, 4), count = Bin.u16(b, 6);
        if (count < 2 || usa + 2 * count > b.length) return false;
        int stride = b.length / (count - 1);
        int check = Bin.u16(b, usa);
        for (int i = 1; i < count; i++) {
            int pos = i * stride - 2;
            if (Bin.u16(b, pos) != check) return false;
            b[pos] = b[usa + 2 * i];
            b[pos + 1] = b[usa + 2 * i + 1];
        }
        return true;
    }

    /** The inverse: a new sequence number at the end of each sector, the real bytes kept in the array. */
    private static byte[] fix(byte[] in) {
        byte[] b = in.clone();
        int usa = Bin.u16(b, 4), count = Bin.u16(b, 6);
        int stride = b.length / (count - 1);
        int usn = Bin.u16(b, usa) + 1;
        if (usn == 0 || usn == 0xFFFF) usn = 1;
        Bin.p16(b, usa, usn);
        Bin.p16(in, usa, usn);
        for (int i = 1; i < count; i++) {
            int pos = i * stride - 2;
            b[usa + 2 * i] = b[pos];
            b[usa + 2 * i + 1] = b[pos + 1];
            Bin.p16(b, pos, usn);
        }
        return b;
    }

    /** Offset of the first attribute of this type (and name, null for none) in a record, or -1. */
    private static int find(byte[] r, int type, String name) {
        int p = Bin.u16(r, 20);
        while (p + 16 <= r.length) {
            int t = Bin.i32(r, p);
            long len = Bin.u32(r, p + 4);
            if (t == AT_END || len < 16 || p + len > r.length) break;
            if (t == type) {
                int nl = Bin.u8(r, p + 9);
                String n = nl == 0 ? null : new String(r, p + Bin.u16(r, p + 10), nl * 2, java.nio.charset.StandardCharsets.UTF_16LE);
                if (name == null ? n == null : name.equals(n)) return p;
            }
            p += (int) len;
        }
        return -1;
    }

    /** The runs of a non-resident attribute: {vcn, lcn or -1 for a hole, length}. */
    private static List<long[]> runs(byte[] b, int a) {
        List<long[]> l = new ArrayList<long[]>();
        int p = a + Bin.u16(b, a + 32), end = a + (int) Bin.u32(b, a + 4);
        long vcn = Bin.u64(b, a + 16), lcn = 0;
        while (p < end && b[p] != 0) {
            int h = Bin.u8(b, p++), ls = h & 15, os = h >> 4;
            long count = 0;
            for (int i = 0; i < ls; i++) count |= (long) Bin.u8(b, p + i) << (8 * i);
            p += ls;
            if (os == 0) {
                l.add(new long[] { vcn, -1, count });
            } else {
                long d = 0;
                for (int i = 0; i < os; i++) d |= (long) Bin.u8(b, p + i) << (8 * i);
                if ((b[p + os - 1] & 0x80) != 0 && os < 8) d -= 1L << (8 * os);
                p += os;
                lcn += d;
                l.add(new long[] { vcn, lcn, count });
            }
            vcn += count;
        }
        return l;
    }

    /** The mapping pairs of a run list (length, then offset from the previous run; nothing for a hole). */
    private static byte[] encode(List<long[]> runs) {
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        long prev = 0;
        for (long[] r : runs) {
            int ls = bytes(r[2], false);
            if (r[1] < 0) {
                o.write(ls);
                for (int i = 0; i < ls; i++) o.write((int) (r[2] >> (8 * i)));
            } else {
                long d = r[1] - prev;
                int os = bytes(d, true);
                o.write(os << 4 | ls);
                for (int i = 0; i < ls; i++) o.write((int) (r[2] >> (8 * i)));
                for (int i = 0; i < os; i++) o.write((int) (d >> (8 * i)));
                prev = r[1];
            }
        }
        o.write(0);
        return o.toByteArray();
    }

    /** Bytes needed for v, signed (offsets) or not (lengths, which are positive but still stored as signed). */
    private static int bytes(long v, boolean signed) {
        for (int n = 1; n < 8; n++) {
            long min = -(1L << (8 * n - 1)), max = (1L << (8 * n - 1)) - 1;
            if (v >= min && v <= max) return n;
        }
        return 8;
    }

    /** Replaces the mapping pairs of the non-resident attribute at a, moving what follows it in the record. */
    private byte[] replaceRuns(byte[] r, int a, List<long[]> runs, long recNo) throws IOException {
        byte[] mp = encode(runs);
        int mpOff = Bin.u16(r, a + 32);
        int oldLen = (int) Bin.u32(r, a + 4);
        int newLen = (mpOff + mp.length + 7) & ~7;
        int inUse = (int) Bin.u32(r, 24), allocated = (int) Bin.u32(r, 28);
        int newInUse = inUse - oldLen + newLen;
        if (newInUse > allocated) throw new IOException(Lang.t("enregistrement MFT ") + recNo + Lang.t(" plein : agrandissement NTFS impossible ici"));
        byte[] out = new byte[r.length];
        System.arraycopy(r, 0, out, 0, a + mpOff);
        System.arraycopy(mp, 0, out, a + mpOff, mp.length);
        System.arraycopy(r, a + oldLen, out, a + newLen, inUse - (a + oldLen));
        Bin.p32(out, a + 4, newLen);
        Bin.p32(out, 24, newInUse);
        // The update sequence array and the tail of the record (past bytes in use) keep their place.
        int usa = Bin.u16(r, 4), count = Bin.u16(r, 6);
        System.arraycopy(r, usa, out, usa, 2 * count);
        return out;
    }

    private void writeRuns(List<long[]> runs, byte[] data) throws IOException {
        long pos = 0;
        for (long[] r : runs) {
            long bytes = r[2] * cluster;
            if (r[1] >= 0 && pos < data.length) {
                byte[] chunk = new byte[(int) bytes];
                System.arraycopy(data, (int) pos, chunk, 0, (int) Math.min(bytes, data.length - pos));
                f.seek(r[1] * cluster);
                f.write(chunk);
            }
            pos += bytes;
        }
    }

    private byte[] readRuns(List<long[]> runs, long size) throws IOException {
        byte[] out = new byte[(int) size];
        long pos = 0;
        for (long[] r : runs) {
            long bytes = Math.min(r[2] * cluster, size - pos);
            if (bytes <= 0) break;
            if (r[1] >= 0) {
                f.seek(r[1] * cluster);
                f.readFully(out, (int) pos, (int) bytes);
            }
            pos += bytes;
        }
        return out;
    }

    private static void bits(byte[] bm, long from, long to, boolean on) {
        for (long i = from; i < to; i++) {
            if (on) bm[(int) (i >> 3)] |= 1 << (i & 7);
            else bm[(int) (i >> 3)] &= ~(1 << (i & 7));
        }
    }

    // ---------------------------------------------------------------- growing

    private long run(long fileBytes) throws IOException {
        long newClusters = (fileBytes - sector) / cluster;
        if (newClusters <= oldClusters) return oldClusters * cluster;

        byte[] vol = readRecord(REC_VOLUME);
        int vi = find(vol, AT_VOLUME_INFORMATION, null);
        if (vi < 0 || vol[vi + 8] != 0) throw new IOException(Lang.t("informations du volume NTFS illisibles"));
        int viv = vi + Bin.u16(vol, vi + 20);
        if ((Bin.u16(vol, viv + 10) & 1) != 0)
            throw new IOException(Lang.t("le volume NTFS est marqué à vérifier : démarrer Windows une fois (chkdsk) avant de l'agrandir"));

        // $Bitmap: one bit per cluster, its size rounded up to 8 bytes; the bits past the end are set.
        byte[] bmr = readRecord(REC_BITMAP);
        int ba = find(bmr, AT_DATA, null);
        if (ba < 0 || bmr[ba + 8] == 0) throw new IOException(Lang.t("$Bitmap NTFS illisible"));
        List<long[]> bmRuns = runs(bmr, ba);
        long oldBmBytes = Bin.u64(bmr, ba + 48);
        long allocClusters = Bin.u64(bmr, ba + 40) / cluster;
        long newBmBytes = ((newClusters + 7) / 8 + 7) & ~7L;
        if (newBmBytes > Integer.MAX_VALUE) throw new IOException(Lang.t("volume NTFS trop grand"));
        byte[] bm = Arrays.copyOf(readRuns(bmRuns, oldBmBytes), (int) newBmBytes);
        bits(bm, oldClusters, newClusters, false);
        bits(bm, newClusters, newBmBytes * 8, true);
        long needClusters = (newBmBytes + cluster - 1) / cluster;
        if (needClusters > allocClusters) {
            // The extra clusters of $Bitmap are taken at the start of the new space.
            long add = needClusters - allocClusters;
            bmRuns.add(new long[] { allocClusters, oldClusters, add });
            bits(bm, oldClusters, oldClusters + add, true);
            bmr = replaceRuns(bmr, ba, bmRuns, REC_BITMAP);
            Bin.p64(bmr, ba + 24, needClusters - 1);
            Bin.p64(bmr, ba + 40, needClusters * cluster);
        }
        Bin.p64(bmr, ba + 48, newBmBytes);
        Bin.p64(bmr, ba + 56, newBmBytes);
        int fn = find(bmr, AT_FILE_NAME, null);
        if (fn >= 0 && bmr[fn + 8] == 0) {
            int v = fn + Bin.u16(bmr, fn + 20);
            Bin.p64(bmr, v + 0x28, Bin.u64(bmr, ba + 40));
            Bin.p64(bmr, v + 0x30, newBmBytes);
        }
        writeRuns(bmRuns, bm);
        writeRecord(REC_BITMAP, bmr);
        updateRootEntry(REC_BITMAP, Bin.u64(bmr, ba + 40), newBmBytes);

        // $BadClus:$Bad covers the whole volume, as a hole.
        byte[] bad = readRecord(REC_BADCLUS);
        int bd = find(bad, AT_DATA, "$Bad");
        if (bd >= 0 && bad[bd + 8] != 0) {
            List<long[]> br = runs(bad, bd);
            long covered = 0;
            for (long[] r : br) covered = Math.max(covered, r[0] + r[2]);
            if (covered < newClusters) {
                long[] last = br.isEmpty() ? null : br.get(br.size() - 1);
                if (last != null && last[1] < 0) last[2] += newClusters - covered;
                else br.add(new long[] { covered, -1, newClusters - covered });
                bad = replaceRuns(bad, bd, br, REC_BADCLUS);
            }
            Bin.p64(bad, bd + 24, newClusters - 1);
            Bin.p64(bad, bd + 40, newClusters * cluster);
            Bin.p64(bad, bd + 48, newClusters * cluster);
            writeRecord(REC_BADCLUS, bad);
        }

        // Marked for checking (in the MFT and its mirror), journal emptied: Windows runs chkdsk at its next start.
        Bin.p16(vol, viv + 10, Bin.u16(vol, viv + 10) | 1);
        writeRecord(REC_VOLUME, vol);
        byte[] log = readRecord(REC_LOGFILE);
        int la = find(log, AT_DATA, null);
        if (la >= 0 && log[la + 8] != 0) {
            List<long[]> lr = runs(log, la);
            byte[] ff = new byte[cluster];
            Arrays.fill(ff, (byte) 0xFF);
            for (long[] r : lr) {
                if (r[1] < 0) continue;
                f.seek(r[1] * cluster);
                for (long i = 0; i < r[2]; i++) f.write(ff);
            }
        }

        // Boot sector and its backup in the last sector.
        Bin.p64(boot, 40, newClusters * spc);
        f.seek(0);
        f.write(boot);
        f.seek(fileBytes / sector * sector - sector);
        f.write(boot);
        return newClusters * cluster + sector;
    }

    /** Updates the sizes copied into the root folder's index entry for a record (a system file). */
    private void updateRootEntry(long rec, long alloc, long data) throws IOException {
        byte[] root = readRecord(REC_ROOT);
        int ir = find(root, AT_INDEX_ROOT, "$I30");
        if (ir < 0) return;
        int v = ir + Bin.u16(root, ir + 20);
        int blockSize = (int) Bin.u32(root, v + 8);
        if (patchEntries(root, v + 16, rec, alloc, data)) writeRecord(REC_ROOT, root);
        int ia = find(root, AT_INDEX_ALLOCATION, "$I30");
        if (ia < 0 || root[ia + 8] == 0) return;
        List<long[]> runs = runs(root, ia);
        long size = Bin.u64(root, ia + 48);
        for (long off = 0; off + blockSize <= size; off += blockSize) {
            long vcn = off / cluster;
            long pos = blockSize >= cluster ? clusterPos(runs, vcn) : clusterPos(runs, vcn) + off % cluster;
            byte[] blk = new byte[blockSize];
            boolean contiguous = true;
            for (int i = 1; i < (blockSize + cluster - 1) / cluster; i++) if (clusterPos(runs, vcn + i) != pos + (long) i * cluster) contiguous = false;
            if (!contiguous) continue;
            f.seek(pos);
            f.readFully(blk);
            if (!Bin.latin1(blk, 0, 4).equals("INDX") || !unfix(blk)) continue;
            if (patchEntries(blk, 0x18, rec, alloc, data)) {
                f.seek(pos);
                f.write(fix(blk));
            }
        }
    }

    /** In an index node header at h, sets the sizes of the entries pointing to record rec. */
    private static boolean patchEntries(byte[] b, int h, long rec, long alloc, long data) {
        int p = h + (int) Bin.u32(b, h), end = h + (int) Bin.u32(b, h + 4);
        boolean changed = false;
        while (p + 16 <= end && p + 16 <= b.length) {
            int len = Bin.u16(b, p + 8), keyLen = Bin.u16(b, p + 10), flags = Bin.u16(b, p + 12);
            if (len < 16) break;
            if ((flags & 2) != 0) break;
            if ((Bin.u64(b, p) & 0xFFFFFFFFFFFFL) == rec && keyLen >= 0x40) {
                Bin.p64(b, p + 16 + 0x28, alloc);
                Bin.p64(b, p + 16 + 0x30, data);
                changed = true;
            }
            p += len;
        }
        return changed;
    }
}

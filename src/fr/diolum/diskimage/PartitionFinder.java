package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Search for partitions missing from the partition table: a deleted partition, an erased or damaged table, a
 * destroyed boot sector. The disk is scanned for the start of known file systems (boot sector, superblock), then
 * each candidate is opened for real: it is kept only if its root directory can be read.
 *
 * Two modes. The quick mode looks only where a partition usually starts (multiples of 1 MB, cylinder boundaries,
 * end of the previous partition). The deep mode looks at every sector.
 *
 * Nothing is written to the disk: the partitions found are only added to the displayed list.
 */
final class PartitionFinder {

    interface Monitor {
        boolean cancelled();

        /** done bytes examined out of total, found partitions found so far. */
        void progress(long done, long total, int found);
    }

    /** A partition found. */
    static final class Hit {
        final long start, bytes;
        /** Volumes it holds (usually just one). */
        final List<Volume> volumes;
        /** A detail worth noting (backup copy used, partition overlapped...), or null. */
        final String remark;
        /** False when the format does not announce its size: the partition is then assumed to run to the next one. */
        final boolean sized;

        Hit(long start, long bytes, List<Volume> volumes, String remark, boolean sized) {
            this.start = start;
            this.bytes = bytes;
            this.volumes = volumes;
            this.remark = remark;
            this.sized = sized;
        }

        String kind() { return volumes.get(0).kind; }

        String label() {
            for (Volume v : volumes) if (v.label != null && !v.label.isEmpty()) return v.label;
            return "";
        }

        boolean readable() {
            for (Volume v : volumes) if (v.fs != null) return true;
            return false;
        }
    }

    private static final int SECTOR = 512, CHUNK = 4 << 20, LOOK = 128 << 10;
    /** The window read around a quick-mode candidate: 2 KB before, then enough to reach the Btrfs and UFS2 superblocks. */
    private static final int BEFORE = 2048, WINDOW = BEFORE + 0x11000;

    private static final int BOOT = 1, EXT = 2, EXT_BACKUP = 4, HFS = 8, XFS = 16, APFS = 32, BTRFS = 64, LVM = 128, LUKS = 256,
            SWAP = 512, SCO = 1024, UFS1 = 2048, UFS2 = 4096, VMFS = 8192, SQUASH = 16384, F2FS = 1 << 15, JFS = 1 << 16, REISER = 1 << 17;

    private final Disk disk;
    private final DiskImage img;
    private final long size;
    private final Monitor monitor;
    private final List<Hit> hits = new ArrayList<Hit>();
    /** Areas already assigned to a readable partition, known or found: start to end. */
    private final TreeMap<Long, Long> taken = new TreeMap<Long, Long>();
    private int counter;
    private int unreadable;

    private PartitionFinder(Disk disk, Monitor monitor) {
        this.disk = disk;
        this.img = disk.image;
        this.size = img.size();
        this.monitor = monitor;
        for (Volume v : disk.volumes) {
            if (v.fs instanceof CarvedFs || v.sizeBytes <= 0) continue;
            // A known but unreadable partition is still to be examined, unless its contents were identified (swap, encryption...).
            if (v.fs == null && (v.kind.endsWith(Lang.t("(non reconnu)")) || v.kind.equals(Lang.t("données non reconnues"))
                    || v.kind.equals(Lang.t("sans système de fichiers")))) continue;
            Long end = taken.get(v.startByte);
            taken.put(v.startByte, Math.max(end == null ? 0 : end, v.startByte + v.sizeBytes));
            if (v.name.startsWith(Lang.t("perdue"))) {
                try {
                    counter = Math.max(counter, Integer.parseInt(v.name.substring(6).replaceAll("_.*", "")));
                } catch (NumberFormatException e) {
                    // a name given by another mechanism
                }
            }
        }
    }

    /** Searches the disk for lost partitions. deep: looks at every sector. */
    static List<Hit> search(Disk disk, boolean deep, Monitor monitor) throws IOException {
        PartitionFinder f = new PartitionFinder(disk, monitor);
        if (deep) f.deepScan();
        else f.quickScan();
        return f.finish();
    }

    /** Number of unreadable areas (bad sectors) met by the last search. */
    static int lastUnreadable;

    /** Sorts the partitions found and stops those of unknown size at the start of the next one. */
    private List<Hit> finish() {
        java.util.Collections.sort(hits, new java.util.Comparator<Hit>() {
            @Override public int compare(Hit a, Hit b) { return Long.compare(a.start, b.start); }
        });
        List<Hit> out = new ArrayList<Hit>();
        String guess = Lang.t("taille non indiquée par ce format : supposée aller jusqu'à la partition suivante");
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            if (!h.sized) h = new Hit(h.start, h.bytes, h.volumes, h.remark == null ? guess : h.remark + Lang.t(" ; ") + guess, false);
            long end = h.start + h.bytes;
            for (int k = i + 1; k < hits.size() && !h.sized; k++)
                if (hits.get(k).start > h.start) {
                    end = Math.min(end, hits.get(k).start);
                    break;
                }
            if (end == h.start + h.bytes || h.volumes.size() != 1) {
                out.add(h);
                continue;
            }
            Volume v = h.volumes.get(0), c = new Volume(v.index, v.startByte, end - h.start, v.fs, v.kind, v.name);
            c.label = v.label;
            c.own = v.own;
            List<Volume> one = new ArrayList<Volume>();
            one.add(c);
            out.add(new Hit(h.start, end - h.start, one, h.remark, false));
        }
        return out;
    }

    // ---------------------------------------------------------------- scan

    private boolean stop() { return monitor != null && monitor.cancelled(); }

    private void report(long pos) {
        if (monitor != null) monitor.progress(Math.min(pos, size), size, hits.size());
    }

    /** End of the assigned area that holds pos, or -1. */
    private long inside(long pos) {
        Map.Entry<Long, Long> e = taken.floorEntry(pos);
        return e != null && e.getValue() > pos ? e.getValue() : -1;
    }

    /** Start of the next assigned area, or the end of the disk. */
    private long limit(long pos) {
        Long k = taken.higherKey(pos);
        return k == null ? size : k;
    }

    /** Reads len bytes at pos; anything past the disk or that cannot be read (a bad sector) is zeroed. */
    private void fill(long pos, byte[] buf, int len) throws IOException {
        Arrays.fill(buf, 0, len, (byte) 0);
        long from = Math.max(pos, 0), to = Math.min(pos + len, size);
        if (to > from) unreadable += img.readTolerant(from, buf, (int) (from - pos), (int) (to - from));
    }

    private void deepScan() throws IOException {
        ReadAhead ahead = new ReadAhead();
        try {
            deepScan(ahead);
        } finally {
            ahead.close();
        }
    }

    private void deepScan(ReadAhead ahead) throws IOException {
        byte[] buf = new byte[CHUNK + LOOK];
        long pos = 0;
        while (pos < size && !stop()) {
            long end = inside(pos);
            if (end >= 0) {
                pos = (end + SECTOR - 1) / SECTOR * SECTOR;
                continue;
            }
            int n = (int) Math.min(CHUNK, Math.min(limit(pos), size) - pos);
            n = Math.max(SECTOR, n / SECTOR * SECTOR);
            int len = (int) Math.min(n + LOOK, size - pos);
            unreadable += ahead.read(img, pos, buf, len, n, size);
            Arrays.fill(buf, len, buf.length, (byte) 0);
            long next = pos + n;
            for (int o = 0; o < n; o += SECTOR) {
                int kinds = kinds(buf, o);
                if (kinds == 0) continue;
                Hit h = examine(pos + o, kinds, buf, o);
                if (h == null) continue;
                add(h);
                if (h.sized && h.start + h.bytes > pos + o) {
                    next = (h.start + h.bytes + SECTOR - 1) / SECTOR * SECTOR;
                    break;
                }
            }
            pos = next;
            report(pos);
        }
        lastUnreadable = unreadable;
    }

    private void quickScan() throws IOException {
        // Sectors where a partition usually starts, besides the multiples of 1 MB and the cylinder boundaries.
        TreeSet<Long> extra = new TreeSet<Long>(Arrays.asList(1L, 32L, 34L, 40L, 63L, 64L, 128L, 256L));
        for (Volume v : disk.volumes) {
            if (v.fs instanceof CarvedFs) continue;
            extra.add(v.startByte / SECTOR);
            extra.add((v.startByte + v.sizeBytes + SECTOR - 1) / SECTOR);
        }
        long sectors = size / SECTOR, last = -1;
        // Old disks: 16-head cylinders in addition to the 255-head ones.
        long[] cylinders = sectors <= (64L << 21) ? new long[] { 16065, 1008 } : new long[] { 16065 };
        byte[] w = new byte[WINDOW];
        int n = 0;
        while (!stop()) {
            long next = last < 0 ? 0 : (last / 2048 + 1) * 2048;
            if (last >= 0) {
                for (long c : cylinders) {
                    long base = last / c * c;
                    next = Math.min(next, base + 63 > last ? base + 63 : base + c);
                }
            }
            Long e = extra.higher(last);
            if (e != null) next = Math.min(next, e);
            if (next >= sectors) break;
            long x = next * SECTOR, end = inside(x);
            if (end >= 0) {
                long s = (end + SECTOR - 1) / SECTOR;
                extra.add(s);
                last = Math.max(next, s - 1);
                continue;
            }
            last = next;
            fill(x - BEFORE, w, WINDOW);
            // SCO Unix partition: its division table (sector 42) says where to look for each file system,
            // counted from the end of the reserved area, usually the rest of the first cylinder.
            int divvy = BEFORE + 42 * SECTOR;
            if (Bin.u16(w, divvy) == 0x1234) {
                for (long c : new long[] { 16065, 1008, 2048 }) {
                    long reserved = c - next % c;
                    for (int d = 0; d < Disk.DIVISIONS; d++) {
                        long off = Bin.u32(w, divvy + 2 + 8 * d), len = Bin.u32(w, divvy + 6 + 8 * d);
                        if (len > 0 && next + reserved + off * 2 < sectors) extra.add(next + reserved + off * 2);
                    }
                }
            }
            // Backup copies kept at the end of the previous partition, so just before this usual start: an NTFS boot
            // sector in the last sector, an HFS+ header 1 KB before the end. They are examined even if a healthy
            // partition starts here: it is the previous one they help recover.
            Hit previous = null;
            if (x >= SECTOR && inside(x - SECTOR) < 0 && isBoot(w, BEFORE - SECTOR)) previous = examine(x - SECTOR, BOOT, w, BEFORE - SECTOR);
            if (previous == null && x >= BEFORE && inside(x - BEFORE) < 0 && isHfs(w, 0)) previous = examine(x - BEFORE, HFS, w, 0);
            if (previous != null && previous.start + previous.bytes <= x) add(previous);
            else previous = null;
            Hit h = null;
            int kinds = kinds(w, BEFORE);
            if (kinds != 0) h = examine(x, kinds, w, BEFORE);
            // Backup copies placed after the start: a FAT32 boot sector six sectors further on, exFAT twelve sectors further on.
            for (int k : new int[] { 6, 12 })
                if (h == null && isBoot(w, BEFORE + k * SECTOR)) h = examine(x + (long) k * SECTOR, BOOT, w, BEFORE + k * SECTOR);
            if (h != null) {
                add(h);
                if (h.sized) extra.add((h.start + h.bytes + SECTOR - 1) / SECTOR);
            }
            if ((++n & 63) == 0) report(x);
        }
        report(size);
        lastUnreadable = unreadable;
    }

    /** Keeps a partition; those it encloses (disk images stored in its files) are removed. */
    private void add(Hit h) {
        for (Iterator<Hit> it = hits.iterator(); it.hasNext();) {
            Hit o = it.next();
            if (o.start >= h.start && o.start + o.bytes <= h.start + h.bytes) {
                it.remove();
                taken.remove(o.start);
            }
        }
        hits.add(h);
        if (h.readable() && h.sized) taken.put(h.start, h.start + h.bytes);
    }

    // ---------------------------------------------------------------- signatures

    private static boolean eq(byte[] b, int o, String s) {
        for (int i = 0; i < s.length(); i++) if (b[o + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    private static boolean sectorSize(int v) { return v == 512 || v == 1024 || v == 2048 || v == 4096; }

    /** An NTFS, exFAT, BitLocker, ReFS or FAT boot sector at sector o of the buffer. */
    private static boolean isBoot(byte[] b, int o) {
        if (b[o + 510] != 0x55 || b[o + 511] != (byte) 0xAA) return false;
        if (eq(b, o + 3, "NTFS    ") || eq(b, o + 3, "EXFAT   ") || eq(b, o + 3, "-FVE-FS-") || eq(b, o + 3, "ReFS")) return true;
        if (!sectorSize(Bin.u16(b, o + 11)) || !(eq(b, o + 54, "FAT") || eq(b, o + 82, "FAT32"))) return false;
        int spc = Bin.u8(b, o + 13);
        return spc != 0 && (spc & (spc - 1)) == 0;
    }

    /** An HFS+ or HFS volume header, 1 KB after sector o of the buffer. */
    private static boolean isHfs(byte[] b, int o) {
        if (b[o + 1024] == 'H' && (b[o + 1025] == '+' || b[o + 1025] == 'X') && b[o + 1026] == 0 && (b[o + 1027] == 4 || b[o + 1027] == 5))
            return true;
        if (b[o + 1024] != 'B' || b[o + 1025] != 'D' || Bin.u16be(b, o + 1024 + 18) == 0) return false;
        long al = Bin.be32(b, o + 1024 + 20);
        return al >= 512 && al % 512 == 0 && al <= (1 << 20);
    }

    /** Possible partition-start types at sector o of the buffer (which must have 68 KB readable after o). */
    private static int kinds(byte[] b, int o) {
        int k = 0;
        if (isBoot(b, o)) k |= BOOT;
        if (isHfs(b, o)) k |= HFS;
        if (b[o + 1080] == 0x53 && b[o + 1081] == (byte) 0xEF && Bin.u16(b, o + 1024 + 90) == 0 && extPlausible(b, o + 1024)) k |= EXT;
        if (b[o + 56] == 0x53 && b[o + 57] == (byte) 0xEF && Bin.u16(b, o + 90) != 0 && extPlausible(b, o)) k |= EXT_BACKUP;
        if (b[o] == 'X' && eq(b, o, "XFSB")) k |= XFS;
        if (b[o + 32] == 'N' && eq(b, o + 32, "NXSB")) k |= APFS;
        if (b[o + 0x10040] == '_' && eq(b, o + 0x10040, "_BHRfS_M")) k |= BTRFS;
        if (b[o + 512] == 'L' && eq(b, o + 512, "LABELONE") && eq(b, o + 512 + 24, "LVM2 001")) k |= LVM;
        if (b[o] == 'L' && eq(b, o, "LUKS") && b[o + 4] == (byte) 0xBA && b[o + 5] == (byte) 0xBE && b[o + 6] == 0
                && (b[o + 7] == 1 || b[o + 7] == 2)) k |= LUKS;
        if (b[o + 4086] == 'S' && eq(b, o + 4086, "SWAPSPACE2") && Bin.u32(b, o + 1024) == 1) k |= SWAP;
        int sco = (int) Bin.u32(b, o + 512 + 0x1F8);
        if (sco == ScoFs.MAGIC_S5 || sco == ScoFs.MAGIC_EAFS || sco == ScoFs.MAGIC_HTFS) {
            long t = Bin.u32(b, o + 512 + 0x1FC);
            if (t >= 1 && t <= 3) k |= SCO;
        }
        long u1 = Bin.u32(b, o + 8192 + 1372), u2 = Bin.u32(b, o + 65536 + 1372);
        if (u1 == 0x011954 || u1 == 0x54190100L) k |= UFS1;
        if (u2 == 0x19540119 || u2 == 0x19015419L) k |= UFS2;
        if (Bin.u32(b, o) == 0xC001D00DL) k |= VMFS;
        if (b[o] == 'h' && eq(b, o, "hsqs")) k |= SQUASH;
        if (Bin.u32(b, o + 1024) == 0xF2F52010L && Bin.u32(b, o + 1024 + 16) == 12) k |= F2FS;
        if (b[o + 32768] == 'J' && eq(b, o + 32768, "JFS1")) k |= JFS;
        if (b[o + 65536 + 52] == 'R' && eq(b, o + 65536 + 52, "ReIsEr")) k |= REISER;
        return k;
    }

    /** An ext2/3/4 superblock at sb: plausible sizes and counters. */
    private static boolean extPlausible(byte[] b, int sb) {
        long log = Bin.u32(b, sb + 24), perGroup = Bin.u32(b, sb + 32), inodesPerGroup = Bin.u32(b, sb + 40);
        return log <= 6 && perGroup > 0 && perGroup <= (8L << (10 + log)) && inodesPerGroup > 0 && Bin.u32(b, sb + 4) > 0
                && Bin.u32(b, sb + 20) <= 1;
    }

    // ---------------------------------------------------------------- examining a candidate

    private Hit examine(long x, int kinds, byte[] b, int o) {
        try {
            Hit h = null;
            if ((kinds & BOOT) != 0) h = boot(x, b, o);
            if (h == null && (kinds & EXT) != 0) h = open(x, extBytes(b, o + 1024), "ext", null, null);
            if (h == null && (kinds & EXT_BACKUP) != 0) h = extBackup(x, b, o);
            if (h == null && (kinds & HFS) != 0) h = hfs(x, b, o);
            if (h == null && (kinds & XFS) != 0) h = open(x, Bin.be64(b, o + 8) * Bin.be32(b, o + 4), "XFS", null, null);
            if (h == null && (kinds & APFS) != 0) h = open(x, Bin.u64(b, o + 40) * Bin.u32(b, o + 36), "APFS", null, null);
            if (h == null && (kinds & BTRFS) != 0) h = btrfs(x, b, o);
            if (h == null && (kinds & LVM) != 0) h = lvm(x, b, o);
            if (h == null && (kinds & LUKS) != 0) h = open(x, 0, "LUKS", null, null);   // its size is not written in it
            if (h == null && (kinds & SWAP) != 0) h = open(x, (Bin.u32(b, o + 1028) + 1) * 4096L, "swap Linux", null, null);
            if (h == null && (kinds & SCO) != 0) {
                long type = Bin.u32(b, o + 512 + 0x1FC);
                h = open(x, Bin.u32(b, o + 512 + 4) * (type == 1 ? 512L : type == 3 ? 2048L : 1024L), Lang.t("Unix SCO"), null, null);
            }
            if (h == null && (kinds & UFS1) != 0) h = open(x, ufsBytes(b, o + 8192, false), "UFS", null, null);
            if (h == null && (kinds & UFS2) != 0) h = open(x, ufsBytes(b, o + 65536, true), "UFS2", null, null);
            if (h == null && (kinds & VMFS) != 0 && x >= 0x100000) h = open(x - 0x100000, 0, "VMFS", null, null);
            if (h == null && (kinds & F2FS) != 0) h = open(x, Bin.u64(b, o + 1024 + 36) * 4096, "F2FS", null, null);
            if (h == null && (kinds & JFS) != 0) h = open(x, Bin.u64(b, o + 32768 + 8) * Bin.u32(b, o + 32768 + 24), "JFS", null, null);
            if (h == null && (kinds & REISER) != 0) h = open(x, Bin.u32(b, o + 65536) * Bin.u16(b, o + 65536 + 44), "ReiserFS", null, null);
            if (h == null && (kinds & SQUASH) != 0) h = open(x, (Bin.u64(b, o + 40) + 4095) / 4096 * 4096, "SquashFS", null, null);
            return h;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static long extBytes(byte[] b, int sb) {
        long blocks = Bin.u32(b, sb + 4);
        if ((Bin.u32(b, sb + 0x60) & 0x80) != 0) blocks |= Bin.u32(b, sb + 0x150) << 32;
        return blocks * (1024L << Bin.u32(b, sb + 24));
    }

    private static long ufsBytes(byte[] b, int sb, boolean ufs2) {
        boolean be = Bin.u32(b, sb + 1372) != (ufs2 ? 0x19540119L : 0x011954L);
        long frag = be ? Bin.be32(b, sb + 52) : Bin.u32(b, sb + 52);
        long count = ufs2 ? (be ? Bin.be64(b, sb + 1080) : Bin.u64(b, sb + 1080)) : (be ? Bin.be32(b, sb + 36) : Bin.u32(b, sb + 36));
        return frag > 0 && frag <= 65536 && count > 0 && count < (1L << 44) ? count * frag : 0;
    }

    private static List<long[]> runs(long[]... r) { return new ArrayList<long[]>(Arrays.asList(r)); }

    /** An NTFS, exFAT, FAT, BitLocker or ReFS boot sector at sector x. */
    private Hit boot(long x, byte[] b, int o) throws IOException {
        int bps = Bin.u16(b, o + 11);
        if (eq(b, o + 3, "NTFS    ")) {
            long total = Bin.u64(b, o + 0x28);
            if (!sectorSize(bps) || total <= 0 || total > size / bps) return null;
            long bytes = (total + 1) * bps;
            Hit h = open(x, bytes, "NTFS", null, null);
            // NTFS keeps a copy of its boot sector in the partition's last sector.
            long s = x - total * bps;
            if (h == null && s >= 0 && s % SECTOR == 0 && inside(s) < 0)
                h = open(s, bytes, "NTFS", new Schemes.Mapped(img, runs(new long[] { 0, x, bps }, new long[] { 0, s, bytes }),
                        Lang.t("NTFS (amorce de secours)")), Lang.t("secteur d'amorce détruit : copie de secours utilisée"));
            return h;
        }
        if (eq(b, o + 3, "EXFAT   ")) {
            int shift = Bin.u8(b, o + 108);
            long len = Bin.u64(b, o + 72);
            if (shift < 9 || shift > 12 || len <= 0 || len > size >> shift) return null;
            long bytes = len << shift, region = 12L << shift, s = x - region, fat = Bin.u32(b, o + 80) << shift;
            Hit h = exFatStartsAt(x, fat) ? open(x, bytes, "exFAT", null, null) : null;
            // exFAT: the twelve boot sectors are copied again just after.
            if (h == null && s >= 0 && inside(s) < 0 && exFatStartsAt(s, fat))
                h = open(s, bytes, "exFAT", new Schemes.Mapped(img, runs(new long[] { 0, x, region }, new long[] { 0, s, bytes }),
                        Lang.t("exFAT (amorce de secours)")), Lang.t("secteurs d'amorce détruits : copie de secours utilisée"));
            return h;
        }
        if (eq(b, o + 3, "-FVE-FS-")) {
            // A BitLocker volume's size is not in its boot sector, but in its information blocks.
            LockedFs l = Bitlocker.probe(img, x, limit(x) - x);
            return open(x, l instanceof Bitlocker.Locked ? ((Bitlocker.Locked) l).volumeBytes() : 0, "BitLocker", null, null);
        }
        if (eq(b, o + 3, "ReFS")) {
            long total = Bin.u64(b, o + 0x18), ss = Bin.u32(b, o + 0x20);
            return open(x, ss >= 512 && ss <= 4096 && total > 0 && total <= size / ss ? total * ss : 0, "ReFS", null, null);
        }
        // FAT12, FAT16, FAT32
        int reserved = Bin.u16(b, o + 14), fats = Bin.u8(b, o + 16), media = Bin.u8(b, o + 21);
        if (!sectorSize(bps) || reserved == 0 || fats < 1 || fats > 2 || media < 0xF0) return null;
        long total = Bin.u16(b, o + 19) != 0 ? Bin.u16(b, o + 19) : Bin.u32(b, o + 32);
        if (total <= 0 || total > size / bps + 1) return null;
        long bytes = total * bps;
        Hit h = fatStartsAt(x, reserved, bps, media) ? open(x, bytes, "FAT", null, null) : null;
        if (h == null && eq(b, o + 82, "FAT32")) {
            // FAT32: the first three sectors are copied again at the sector the boot sector points to (the sixth in general).
            int copy = Bin.u16(b, o + 50);
            if (copy == 0 || copy > 32) copy = 6;
            long s = x - (long) copy * bps;
            if (s >= 0 && inside(s) < 0 && fatStartsAt(s, reserved, bps, media))
                h = open(s, bytes, "FAT32", new Schemes.Mapped(img, runs(new long[] { 0, x, 3L * bps }, new long[] { 0, s, bytes }),
                        Lang.t("FAT32 (amorce de secours)")), Lang.t("secteur d'amorce détruit : copie de secours utilisée"));
        }
        return h;
    }

    /** True if the exFAT allocation table is indeed at fat bytes into a partition that would start at start. */
    private boolean exFatStartsAt(long start, long fat) throws IOException {
        if (fat <= 0 || start + fat + 8 > size) return false;
        byte[] f = img.read(start + fat, 8);
        return Bin.u32(f, 0) == 0xFFFFFFF8L && Bin.u32(f, 4) == 0xFFFFFFFFL;
    }

    /** True if a FAT allocation table does start right after the reserved area of a partition that would start at start. */
    private boolean fatStartsAt(long start, int reserved, int bps, int media) throws IOException {
        long p = start + (long) reserved * bps;
        if (p + 4 > size) return false;
        byte[] f = img.read(p, 4);
        return Bin.u8(f, 0) == media && Bin.u8(f, 1) == 0xFF;
    }

    /** Backup copy of an ext superblock (the start of a block group): used when the main superblock is destroyed. */
    private Hit extBackup(long x, byte[] b, int o) throws IOException {
        long bs = 1024L << Bin.u32(b, o + 24), group = Bin.u16(b, o + 90), perGroup = Bin.u32(b, o + 32), first = Bin.u32(b, o + 20);
        long s = x - (first + group * perGroup) * bs, bytes = extBytes(b, o);
        if (s < 0 || s % SECTOR != 0 || inside(s) >= 0 || bytes <= 0) return null;
        Hit h = open(s, bytes, "ext", null, null);
        if (h != null) return h;
        long blocks = bytes / bs, groups = (blocks - first + perGroup - 1) / perGroup;
        long desc = (Bin.u32(b, o + 0x60) & 0x80) != 0 ? Math.max(32, Bin.u16(b, o + 0xFE)) : 32;
        long gdt = (groups * desc + bs - 1) / bs * bs;
        return open(s, bytes, "ext", new Schemes.Mapped(img, runs(new long[] { 1024, x, 1024 },
                new long[] { (first + 1) * bs, x + bs, gdt }, new long[] { 0, s, bytes }), Lang.t("ext (superbloc de secours)")),
                Lang.t("superbloc détruit : copie de secours du groupe ") + group + Lang.t(" utilisée"));
    }

    /** HFS+ volume header: the main one is 1 KB from the start, its copy 1 KB from the end. */
    private Hit hfs(long x, byte[] b, int o) throws IOException {
        if (b[o + 1024] != 'H') {
            // Old-Mac HFS: allocation blocks, the area before them, and the last two sectors.
            long blocks = Bin.u16be(b, o + 1024 + 18), blockSize = Bin.be32(b, o + 1024 + 20), first = Bin.u16be(b, o + 1024 + 28);
            return open(x, first * 512 + blocks * blockSize + 1024, "HFS", null, null);
        }
        long bytes = Bin.be32(b, o + 1024 + 44) * Bin.be32(b, o + 1024 + 40);
        Hit h = open(x, bytes, "HFS+", null, null);
        long s = x + 2048 - bytes;
        if (h == null && bytes > 4096 && s >= 0 && s % SECTOR == 0 && inside(s) < 0)
            h = open(s, bytes, "HFS+", new Schemes.Mapped(img, runs(new long[] { 1024, x + 1024, 512 }, new long[] { 0, s, bytes }),
                    Lang.t("HFS+ (en-tête de secours)")), Lang.t("en-tête de volume détruit : copie de secours utilisée"));
        return h;
    }

    /** Btrfs superblock: it carries its own position, which tells the main one (64 KB) from its copies (64 MB, 256 GB). */
    private Hit btrfs(long x, byte[] b, int o) throws IOException {
        long self = Bin.u64(b, o + 0x10000 + 0x30), bytes = Bin.u64(b, o + 0x10000 + 0x70);
        if (self == 0x10000) return open(x, bytes, "Btrfs", null, null);
        long s = x + 0x10000 - self;
        if (self != 0x4000000L && self != 0x4000000000L || s < 0 || s % SECTOR != 0 || inside(s) >= 0) return null;
        Hit h = open(s, bytes, "Btrfs", null, null);
        if (h == null)
            h = open(s, bytes, "Btrfs", new Schemes.Mapped(img, runs(new long[] { 0x10000, x + 0x10000, 4096 }, new long[] { 0, s, bytes }),
                    Lang.t("Btrfs (superbloc de secours)")), Lang.t("superbloc détruit : copie de secours utilisée"));
        return h;
    }

    /** LVM2 physical volume: its size is in the header that follows the label. */
    private Hit lvm(long x, byte[] b, int o) throws IOException {
        long off = Bin.u32(b, o + 512 + 20), bytes = 0;
        if (off >= 32 && off < 512 - 48) bytes = Bin.u64(b, o + 512 + (int) off + 32);
        return open(x, bytes > 0 && bytes <= size ? bytes : 0, "LVM", null, null);
    }

    /**
     * Opens for real the partition that would start at start. overlay: an image of the partition alone when a backup
     * copy replaces destroyed sectors. Returns null if nothing readable comes out of it.
     */
    private Hit open(long start, long bytes, String type, DiskImage overlay, String remark) throws IOException {
        if (start < 0 || start + 4096 > size || inside(start) >= 0) return null;
        for (Hit h : hits) if (h.start == start) return null;
        long room = limit(start) - start, len = bytes > 0 ? Math.min(bytes, room) : room;
        if (len < 4096) return null;
        String name = Lang.t("perdue") + (counter + 1);
        List<Volume> vols = overlay == null ? disk.tryPartition(name, start, len, type, img) : disk.tryPartition(name, 0, len, type, overlay);
        List<Volume> keep = new ArrayList<Volume>();
        boolean readable = false;
        for (Volume v : vols) {
            if (Disk.locked(v)) {
                // Encrypted volume: its container was read up to the volume's superblock, which is proof enough.
                readable = true;
                keep.add(v);
                continue;
            }
            if (v.fs != null) {
                try {
                    v.fs.list(v.fs.root());
                } catch (IOException | RuntimeException e) {
                    continue;
                }
                readable = true;
            }
            Volume k = overlay == null ? v : new Volume(v.index, start + v.startByte, v.sizeBytes, v.fs, v.kind, v.name);
            k.label = v.label;
            if (overlay != null && v.own == null && vols.size() == 1) k.own = overlay;
            else k.own = v.own;
            keep.add(k);
        }
        // Types the tool does not read: the signature and the announced size are enough, there is nothing else to check.
        boolean signatureOnly = type.equals("LUKS") || type.equals("BitLocker") || type.equals("ReFS") || type.equals("swap Linux")
                || type.equals("LVM");
        if (!readable && !(signatureOnly && !keep.isEmpty())) return null;
        if (!readable) {
            Iterator<Volume> it = keep.iterator();
            Volume v = it.next();
            while (it.hasNext()) {
                it.next();
                it.remove();
            }
            v.kind = v.kind.replace(Lang.t(" (non reconnu)"), "");
        } else {
            for (Iterator<Volume> it = keep.iterator(); it.hasNext();) if (it.next().fs == null && keep.size() > 1) it.remove();
        }
        counter++;
        if (bytes > room + SECTOR) remark = (remark == null ? "" : remark + Lang.t(" ; ")) + Lang.t("recouverte en partie par la partition suivante");
        return new Hit(start, len, keep, remark, bytes > 0);
    }
}

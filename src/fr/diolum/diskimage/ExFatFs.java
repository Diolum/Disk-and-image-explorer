package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

/**
 * Read-only access to an exFAT volume (USB sticks, memory cards, disks shared between Windows and macOS).
 *
 * As on FAT, data is stored in clusters chained through a table. A file can also be marked "contiguous": its
 * clusters follow one another and the table is not used. A file is described by a group of 32-byte entries:
 * a File entry, a Stream entry (size, first cluster), then one or more Name entries.
 */
public final class ExFatFs extends FileSystem {
    private final DiskImage img;
    private final long base, fatPos, heapPos, clusterCount, rootCluster, totalBytes;
    private final int clusterBytes, volumeFlags;
    private String volumeLabel;

    /** What it takes to read a file: first cluster, size, valid data, whether it is contiguous. */
    private static final class Chain {
        final long first, size, valid;
        final boolean contiguous;

        Chain(long first, long size, long valid, boolean contiguous) {
            this.first = first;
            this.size = size;
            this.valid = valid;
            this.contiguous = contiguous;
        }
    }

    private long bitmapCluster, bitmapLength;
    private final long serial;

    @Override String uuid() { return String.format("%04X-%04X", serial >>> 16, serial & 0xFFFF); }

    @Override long length() { return totalBytes; }

    @Override public DiskImage freeImage() { return img; }

    @Override public java.util.List<long[]> freeExtents() throws IOException {
        if (bitmapCluster < 2 || bitmapLength <= 0 || bitmapLength > (64L << 20)) return null;
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        copyChain(new Chain(bitmapCluster, bitmapLength, bitmapLength, false), bitmapLength, b);
        byte[] bm = b.toByteArray();
        java.util.List<long[]> out = new java.util.ArrayList<long[]>();
        for (long c = 0; c < clusterCount && (c >> 3) < bm.length; c++)
            if ((bm[(int) (c >> 3)] & (1 << (c & 7))) == 0) addRun(out, heapPos + c * clusterBytes, clusterBytes);
        return out;
    }

    private ExFatFs(DiskImage img, long base, byte[] b) throws IOException {
        this.img = img;
        this.base = base;
        int sectorShift = Bin.u8(b, 108), clusterShift = Bin.u8(b, 109);
        if (sectorShift < 9 || sectorShift > 12 || sectorShift + clusterShift > 25)
            throw new IOException(Lang.t("secteur d'amorce exFAT invalide"));
        long sector = 1L << sectorShift;
        clusterBytes = 1 << (sectorShift + clusterShift);
        totalBytes = Bin.u64(b, 72) * sector;
        fatPos = base + Bin.u32(b, 80) * sector;
        heapPos = base + Bin.u32(b, 88) * sector;
        clusterCount = Bin.u32(b, 92);
        rootCluster = Bin.u32(b, 96);
        volumeFlags = Bin.u16(b, 106);
        serial = Bin.u32(b, 100);
        if (rootCluster < 2 || rootCluster >= clusterCount + 2) throw new IOException(Lang.t("dossier racine exFAT invalide"));
        for (byte[] e : entries(new Chain(rootCluster, 0, 0, false))) {
            if (Bin.u8(e, 0) == 0x81 && bitmapCluster == 0) {
                bitmapCluster = Bin.u32(e, 20);
                bitmapLength = Bin.u64(e, 24);
            }
            if (Bin.u8(e, 0) == 0x83) {
                int n = Math.min(11, Bin.u8(e, 1));
                volumeLabel = new String(e, 2, 2 * n, StandardCharsets.UTF_16LE);
            }
        }
    }

    public static ExFatFs probe(DiskImage img, long base, long maxBytes) {
        try {
            if (base < 0 || base + 512 > img.size()) return null;
            byte[] b = img.read(base, 512);
            if (!Bin.latin1(b, 3, 8).equals("EXFAT   ") || Bin.u16(b, 510) != 0xAA55) return null;
            return new ExFatFs(img, base, b);
        } catch (IOException e) {
            return null;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "exFAT"; }

    @Override public String label() { return volumeLabel == null || volumeLabel.isEmpty() ? null : volumeLabel; }

    @Override public String state() { return (volumeFlags & 2) != 0 ? Lang.t("à vérifier (non démonté proprement)") : Lang.t("propre"); }

    @Override public long usedBytes() { return 0; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "exFAT" });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBytes) + Lang.t(" (clusters de ") + clusterBytes + Lang.t(" octets)") });
        if (label() != null) l.add(new String[] { Lang.t("Étiquette"), label() });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }

    private long next(long cluster) throws IOException {
        long v = Bin.u32(img.read(fatPos + cluster * 4, 4), 0);
        return v >= 0xFFFFFFF7L ? -1 : v;
    }

    /** Copies at most len bytes of a cluster chain. */
    private void copyChain(Chain c, long len, OutputStream out) throws IOException {
        byte[] buf = new byte[(int) Math.min(Math.max(clusterBytes, 1 << 20), Math.max(clusterBytes, len))];
        long cluster = c.first, done = 0, guard = clusterCount + 2;
        while (done < len) {
            if (cluster < 2 || cluster >= clusterCount + 2 || guard-- <= 0) throw new IOException(Lang.t("chaîne de clusters interrompue"));
            // Consecutive clusters are read in one go.
            long run = 1, end = cluster;
            long want = (len - done + clusterBytes - 1) / clusterBytes;
            while (run < want && run * clusterBytes < buf.length) {
                long nx = c.contiguous ? end + 1 : next(end);
                if (nx != end + 1) break;
                end = nx;
                run++;
            }
            int n = (int) Math.min(run * clusterBytes, len - done);
            if (!before(out, n)) {
                img.read(heapPos + (cluster - 2) * clusterBytes, buf, 0, n);
                out.write(buf, 0, n);
            }
            done += n;
            cluster = c.contiguous ? end + 1 : next(end);
        }
    }

    private List<byte[]> entries(Chain dir) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        long len = dir.size > 0 ? dir.size : 0;
        if (len == 0) {
            // The root folder has no recorded size: follow the chain to its end.
            long c = dir.first, guard = clusterCount + 2;
            while (c >= 2 && c < clusterCount + 2 && guard-- > 0 && len < (256L << 20)) {
                len += clusterBytes;
                c = next(c);
            }
        }
        copyChain(dir, Math.min(len, 256L << 20), b);
        byte[] d = b.toByteArray();
        List<byte[]> l = new ArrayList<byte[]>();
        for (int p = 0; p + 32 <= d.length; p += 32) {
            if (d[p] == 0) break;
            byte[] e = new byte[32];
            System.arraycopy(d, p, e, 0, 32);
            l.add(e);
        }
        return l;
    }

    /** exFAT date: local time in MS-DOS format, with an optional UTC offset in quarter-hours. */
    private static long time(long t, int utc) {
        if (t == 0) return 0;
        boolean known = (utc & 0x80) != 0;
        Calendar c = Calendar.getInstance(known ? TimeZone.getTimeZone("UTC") : TimeZone.getDefault());
        c.clear();
        c.set((int) (1980 + (t >> 25)), (int) ((t >> 21) & 15) - 1, (int) ((t >> 16) & 31), (int) ((t >> 11) & 31),
                (int) ((t >> 5) & 63), (int) ((t & 31) * 2));
        long s = c.getTimeInMillis() / 1000;
        if (known) s -= (long) (((byte) (utc << 1)) >> 1) * 15 * 60;
        return s;
    }

    @Override public Entry root() {
        return new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, rootCluster, null, -1, new Chain(rootCluster, 0, 0, false));
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (!(dir.handle instanceof Chain)) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        List<byte[]> es = entries((Chain) dir.handle);
        List<Entry> l = new ArrayList<Entry>();
        for (int i = 0; i < es.size(); i++) {
            byte[] f = es.get(i);
            if (Bin.u8(f, 0) != 0x85) continue;
            int secondary = Bin.u8(f, 1);
            if (secondary < 2 || i + secondary >= es.size()) continue;
            byte[] s = es.get(i + 1);
            if (Bin.u8(s, 0) != 0xC0) continue;
            int nameLen = Bin.u8(s, 3);
            StringBuilder name = new StringBuilder();
            for (int k = 2; k <= secondary && name.length() < nameLen; k++) {
                byte[] n = es.get(i + k);
                if (Bin.u8(n, 0) != 0xC1) break;
                name.append(new String(n, 2, 30, StandardCharsets.UTF_16LE));
            }
            if (name.length() > nameLen) name.setLength(nameLen);
            i += secondary;
            String nm = name.toString();
            if (nm.isEmpty()) continue;
            boolean isDir = (Bin.u16(f, 4) & 0x10) != 0;
            long size = Bin.u64(s, 24), valid = Bin.u64(s, 8), first = Bin.u32(s, 20);
            boolean contiguous = (Bin.u8(s, 1) & 2) != 0;
            long mtime = time(Bin.u32(f, 12), Bin.u8(f, 23));
            l.add(new Entry(this, nm, dir.childPath(nm), isDir ? 'd' : '-', isDir ? 0 : size, mtime, -1, 0, 0, 1, first,
                    null, -1, new Chain(first, size, valid, contiguous)));
        }
        return l;
    }

    // ---------------------------------------------------------------- deleted files

    /** Goes through the folders, deleted ones included: deleting a file only changes one bit in each of its entries. */
    @Override List<Deleted.Item> deleted(Extractor.Monitor m) throws IOException {
        List<Deleted.Item> out = new ArrayList<Deleted.Item>();
        deleted("", new Chain(rootCluster, 0, 0, false), false, out, new java.util.HashSet<Long>(), m, 0);
        return out;
    }

    private void deleted(String path, Chain dir, boolean gone, List<Deleted.Item> out, java.util.Set<Long> seen, Extractor.Monitor m, int depth) throws IOException {
        if (depth > 40 || !seen.add(dir.first)) return;
        if (m != null) {
            if (m.cancelled()) return;
            m.progress(out.size(), 0, path.isEmpty() ? "/" : path);
        }
        List<byte[]> es;
        try {
            es = entries(dir);
        } catch (IOException e) {
            if (gone) return;
            throw e;
        }
        for (int i = 0; i < es.size(); i++) {
            byte[] f = es.get(i);
            int type = Bin.u8(f, 0), secondary = Bin.u8(f, 1);
            if ((type != 0x85 && type != 0x05) || secondary < 2 || secondary > 18 || i + secondary >= es.size()) continue;
            byte[] s = es.get(i + 1);
            if ((Bin.u8(s, 0) & 0x7F) != 0x40) continue;
            int nameLen = Bin.u8(s, 3);
            StringBuilder name = new StringBuilder();
            for (int k = 2; k <= secondary && name.length() < nameLen; k++) {
                byte[] n = es.get(i + k);
                if ((Bin.u8(n, 0) & 0x7F) != 0x41) break;
                name.append(new String(n, 2, 30, StandardCharsets.UTF_16LE));
            }
            if (name.length() < nameLen || nameLen == 0) continue;
            name.setLength(nameLen);
            i += secondary;
            boolean dead = gone || type == 0x05, isDir = (Bin.u16(f, 4) & 0x10) != 0;
            Chain c = new Chain(Bin.u32(s, 20), Bin.u64(s, 24), Bin.u64(s, 8), (Bin.u8(s, 1) & 2) != 0);
            if (c.first < 2 || c.first >= clusterCount + 2 || c.size <= 0 || c.size > totalBytes) continue;
            if (isDir) {
                deleted(path + "/" + name, c, dead, out, seen, m, depth + 1);
                continue;
            }
            if (!dead) continue;
            Deleted.Item d = item(c);
            if (d == null) continue;
            d.name = name.toString();
            d.folder = path.isEmpty() ? "/" : path;
            d.size = c.size;
            d.mtime = time(Bin.u32(f, 12), Bin.u8(f, 23));
            out.add(d);
        }
    }

    /** A chain that is still written in the allocation table is followed; otherwise the clusters are supposed to follow one another. */
    private Deleted.Item item(final Chain c) throws IOException {
        List<long[]> where = new ArrayList<long[]>();
        long need = (c.size + clusterBytes - 1) / clusterBytes;
        boolean follow = !c.contiguous;
        if (follow) {
            long at = c.first, left = need;
            while (left > 0 && at >= 2 && at < clusterCount + 2) {
                addRun(where, heapPos + (at - 2) * clusterBytes, clusterBytes);
                left--;
                at = next(at);
            }
            follow = left == 0;
        }
        final Chain use = follow ? c : new Chain(c.first, c.size, c.valid, true);
        if (!follow) {
            if (c.first + need > clusterCount + 2) return null;
            where.clear();
            where.add(new long[] { heapPos + (c.first - 2) * clusterBytes, need * clusterBytes });
        }
        Deleted.Item d = new Deleted.Item() {
            @Override void copy(OutputStream out, long max) throws IOException { ExFatFs.this.copy(use, out, max); }
        };
        d.guessed = !follow && !c.contiguous;
        d.where.addAll(where);
        return d;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        copy((Chain) file.handle, out, max);
    }

    private void copy(Chain c, OutputStream out, long max) throws IOException {
        long total = Math.min(c.size, max), valid = Math.min(c.valid, total);
        if (total == 0) return;
        if (valid > 0) copyChain(c, valid, out);
        // Past the valid length, the file reads as zeros.
        if (valid == total) return;
        byte[] zero = new byte[1 << 16];
        for (long p = valid; p < total; p += zero.length) out.write(zero, 0, (int) Math.min(zero.length, total - p));
    }
}

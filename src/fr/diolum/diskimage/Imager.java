package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * Copies a whole disk or a single partition to an image file, and converts an open image to another format.
 * Three formats store only the areas that hold data (dynamic VMDK, VHD and VDI); the fourth is the raw image, an
 * exact sector-by-sector copy. All of them return the original contents byte for byte: a VMDK, VHD or VDI image
 * is converted back to a raw image to be written to a disk.
 *
 * The source is never modified. An unreadable sector is replaced by zeros and counted.
 */
final class Imager {
    private Imager() { }

    /** Offered formats: extension, then description. The first is the default format. */
    static final String[][] FORMATS = {
            { "vmdk", Lang.t("VMDK (VMware, VirtualBox, QEMU) : les zones vides ne sont pas stockées") },
            { "vhd", Lang.t("VHD dynamique (Windows, Hyper-V, VirtualBox) : les zones vides ne sont pas stockées") },
            { "vdi", Lang.t("VDI dynamique (VirtualBox) : les zones vides ne sont pas stockées") },
            { "qcow2", Lang.t("QCOW2 (QEMU, Proxmox, virt-manager) : les zones vides ne sont pas stockées") },
            { "vhdx", Lang.t("VHDX dynamique (Hyper-V, Windows 8 et suivants) : disques jusqu'à 64 To") },
            { "img", Lang.t("Image brute IMG : copie exacte, à réécrire telle quelle sur un disque") },
            { "img.gz", Lang.t("Image brute compressée IMG.GZ : la plus petite, à décompresser avant usage") },
            { "e01", Lang.t("EnCase E01 : compressée, avec sommes de contrôle, lue par les outils d'analyse") },
            { "001", Lang.t("Image brute en morceaux de 4 Go (.001, .002...) : pour une clé en FAT32") } };

    /** Maximum size of a VMDK disk of this type and of a VHD disk. */
    private static final long MAX_VMDK = 2040L << 30, MAX_VHD = 2040L << 30, MAX_VHDX = 64L << 40;

    private static final int CHUNK = 2 << 20;

    /** Summary of a copy. */
    static final class Result {
        /** Size of the content copied and size of the file written. */
        long bytes, fileBytes;
        /** Bytes of the source actually stored (excluding empty areas). */
        long stored;
        /** Bytes of free space not copied on request. */
        long skipped;
        /** Unreadable areas replaced by zeros, and their total size. */
        int badZones;
        long badBytes;
        /** MD5 hash of the content copied. */
        String md5;
        /** True if the image was read back in full and returns the same content. */
        boolean verified;
        long millis;

        String summary() {
            StringBuilder s = new StringBuilder();
            s.append(Bin.size(bytes)).append(Lang.t(" copiés dans un fichier de ")).append(Bin.size(fileBytes));
            if (skipped > 0) s.append(Lang.t(", espace libre non copié : ")).append(Bin.size(skipped));
            if (badZones > 0) s.append(", ").append(badZones).append(badZones > 1 ? Lang.t(" zones illisibles") : Lang.t(" zone illisible")).append(" (")
                    .append(Bin.size(badBytes)).append(Lang.t(") remplacées par des zéros"));
            s.append(verified ? Lang.t(", image relue et vérifiée") : Lang.t(", image non vérifiée"));
            return s.toString();
        }
    }

    /** Format from the file's extension, or null. */
    static String formatOf(File f) {
        String n = f.getName().toLowerCase(Locale.ROOT);
        for (String[] k : FORMATS) if (n.endsWith("." + k[0])) return k[0];
        if (n.endsWith(".raw") || n.endsWith(".bin") || n.endsWith(".dd") || n.endsWith(".iso")) return "img";
        return null;
    }

    /** The reason this format does not suit a content of bytes bytes, or null. */
    static String refusal(String format, long bytes) {
        if (format.equals("vmdk") && bytes > MAX_VMDK) return Lang.t("un disque VMDK de ce type est limité à 2040 Go : choisir VDI ou IMG");
        if (format.equals("vhdx") && bytes > MAX_VHDX) return Lang.t("un disque VHDX est limité à 64 To : choisir QCOW2 ou IMG");
        if (format.equals("vhd") && bytes > MAX_VHD) return Lang.t("un disque VHD est limité à 2040 Go : choisir VDI ou IMG");
        return null;
    }

    /** Recommended format for a content of bytes bytes: the first one that accepts it. */
    static String defaultFormat(long bytes) { return refusal("vmdk", bytes) == null ? "vmdk" : "vdi"; }

    /**
     * Free-space areas that are safe not to copy, relative to the start of the copied area: those of FAT, exFAT,
     * NTFS and ext partitions unmounted cleanly. only: the single partition copied, or null for the disk.
     */
    static List<long[]> freeZones(Disk d, Volume only, List<String> notes) {
        List<long[]> out = new ArrayList<long[]>();
        // A volume copied through its own image (unlocked BitLocker, logical volume): everything is counted from its start.
        boolean alone = only != null && only.own != null;
        long base = only == null || alone ? 0 : only.startByte;
        long end = alone ? only.own.size() : only == null ? d.image.size() : only.startByte + only.sizeBytes;
        for (Volume v : d.volumes) {
            if (only != null && v != only) continue;
            if (v.fs == null || v.fs instanceof CarvedFs || (v.own != null && !alone)) continue;
            long vStart = alone ? 0 : v.startByte, vBytes = alone ? v.own.size() : v.sizeBytes;
            try {
                if (v.fs.freeImage() != (alone ? v.own : d.image)) continue;
                List<long[]> free = v.fs.freeExtents();
                if (free == null) continue;
                String state = v.fs.state();
                if (!state.isEmpty() && !state.startsWith(Lang.t("propre"))) {
                    notes.add("Partition " + v.name + " " + state + Lang.t(" : son espace libre est copié par prudence"));
                    continue;
                }
                for (long[] f : free) {
                    long a = Math.max(f[0], Math.max(base, vStart)), b = Math.min(f[0] + f[1], Math.min(end, vStart + vBytes));
                    // Only whole sectors are removed.
                    a = (a - base + 511) / 512 * 512;
                    b = (b - base) / 512 * 512;
                    if (b > a) out.add(new long[] { a, b - a });
                }
            } catch (IOException | RuntimeException e) {
                notes.add("Partition " + v.name + Lang.t(" : espace libre inconnu, tout est copié"));
            }
        }
        Collections.sort(out, new Comparator<long[]>() {
            @Override public int compare(long[] x, long[] y) { return Long.compare(x[0], y[0]); }
        });
        return out;
    }

    /** True if this volume can be copied on its own into an image. */
    static boolean canImage(Disk d, Volume v) {
        if (v == null || v.fs instanceof CarvedFs || v.sizeBytes <= 0 || d.isOptical()) return false;
        return v.own != null || (v.startByte >= 0 && v.startByte + v.sizeBytes <= d.image.size());
    }

    /**
     * An image of the whole disk (only null) or of a single partition. skipFree: does not copy the free space of
     * the partitions whose free areas are known. notes receives the remarks to show.
     */
    static Result create(Disk d, Volume only, boolean skipFree, String format, boolean verify, File out, Extractor.Monitor m,
            List<String> notes) throws IOException {
        if (only != null && !canImage(d, only)) throw new IOException(Lang.t("cette partition ne peut pas être copiée seule"));
        List<long[]> skip = skipFree ? freeZones(d, only, notes) : null;
        if (only == null) return create(d.image, 0, d.image.size(), skip, format, verify, out, m);
        if (only.own != null) return create(only.own, 0, only.own.size(), skip, format, verify, out, m);
        return create(d.image, only.startByte, only.sizeBytes, skip, format, verify, out, m);
    }

    // ---------------------------------------------------------------- copy

    interface Sink {
        /** Receives n bytes of the content at position pos (a multiple of CHUNK); returns the number of bytes stored. */
        long write(long pos, byte[] b, int n) throws IOException;

        /** md5: hash of the whole content, for the formats that keep it. */
        void finish(byte[] md5) throws IOException;

        /** Size of what was written when it is not a single file, otherwise -1. */
        default long fileBytes() { return -1; }

        /** The files written, when there are several. */
        default List<File> files() { return null; }

        /** Lets go of everything after a failure. */
        default void abort() { }
    }

    /**
     * Copies length bytes of src starting at start into the file out. skip: areas to replace with zeros without
     * reading them (start and length relative to start, sorted), or null. verify: reads the written image back.
     */
    static Result create(DiskImage src, long start, long length, List<long[]> skip, String format, boolean verify, File out,
            Extractor.Monitor m) throws IOException {
        if (length <= 0 || start < 0 || start + length > src.size()) throw new IOException(Lang.t("zone à copier hors du disque"));
        String no = refusal(format, length);
        if (no != null) throw new IOException(no);
        long t0 = System.currentTimeMillis();
        // Virtual disks count in whole sectors: a content of odd size is padded with zeros.
        long padded = format.equals("img") || format.equals("img.gz") ? length : (length + 511) / 512 * 512;
        Result r = new Result();
        r.bytes = length;
        MessageDigest md = md5();
        // A checksum per piece, to compare the image read back with what was written.
        int[] sums = verify && padded / CHUNK < Integer.MAX_VALUE - 16 ? new int[(int) ((padded + CHUNK - 1) / CHUNK)] : null;
        RandomAccessFile w = new RandomAccessFile(out, "rw");
        boolean ok = false;
        byte[] digest;
        Sink sink = null;
        try {
            w.setLength(0);
            sink = format.equals("qcow2") ? new MoreSinks.Qcow2(w, padded) : format.equals("vhdx") ? new MoreSinks.Vhdx(w, padded) : format.equals("e01") ? new MoreSinks.E01(w, out, padded)
                    : format.equals("img.gz") ? new MoreSinks.Gz(w) : format.equals("001") ? new MoreSinks.Pieces(w, out, padded) : format.equals("vmdk") ? new VmdkSink(w, padded, out.getName()) : format.equals("vhd") ? new VhdSink(w, padded)
                    : format.equals("vdi") ? new VdiSink(w, padded) : new RawSink(w, padded);
            final Reader in = new Reader(src, start, length, skip, r);
            Pump pump = new Pump(padded, md) {
                @Override void read(long pos, byte[] b, int n) throws IOException { in.read(pos, b, n); }
            };
            try {
                for (Piece x = pump.next(); x != null; x = pump.next()) {
                    if (sums != null) sums[(int) (x.pos / CHUNK)] = x.sum();
                    r.stored += sink.write(x.pos, x.buf, x.n);
                    step(m, x.pos + x.n, Lang.t("Copie vers ") + out.getName());
                }
            } finally {
                pump.close();
            }
            digest = md.digest();
            sink.finish(digest);
            r.fileBytes = sink.fileBytes() >= 0 ? sink.fileBytes() : w.length();
            ok = true;
        } catch (IOException e) {
            if (e instanceof Extractor.Cancelled) throw e;
            long free = out.getAbsoluteFile().getParentFile() == null ? -1 : out.getAbsoluteFile().getParentFile().getUsableSpace();
            throw new IOException(e.getMessage() + (free >= 0 && free < (64L << 20) ? Lang.t(" (il ne reste que ") + Bin.size(free)
                    + Lang.t(" sur le disque de destination)") : ""), e);
        } finally {
            w.close();
            if (!ok) {
                if (sink != null) sink.abort();
                if (sink != null && sink.files() != null) for (File f : sink.files()) f.delete();
                out.delete();
            }
        }
        r.md5 = hex(digest);
        if (sums != null) {
            final DiskImage v = format.equals("img.gz") ? new MoreSinks.GzCheck(out, padded) : DiskImage.open(out);
            try {
                if (v.size() < padded) throw new IOException(Lang.t("vérification : l'image relue fait ") + v.size() + Lang.t(" octets au lieu de ") + padded);
                Pump pump = new Pump(padded, null) {
                    @Override void read(long pos, byte[] b, int n) throws IOException { v.read(pos, b, 0, n); }
                };
                try {
                    for (Piece x = pump.next(); x != null; x = pump.next()) {
                        if (x.sum() != sums[(int) (x.pos / CHUNK)])
                            throw new IOException(Lang.t("vérification : l'image relue ne redonne pas le contenu copié"));
                        step(m, padded + x.pos + x.n, Lang.t("Vérification de ") + out.getName());
                    }
                } finally {
                    pump.close();
                }
                r.verified = true;
            } finally {
                v.close();
            }
        }
        r.millis = System.currentTimeMillis() - t0;
        return r;
    }

    /** A piece of the content, between its reading and its writing. */
    private static final class Piece {
        final byte[] buf = new byte[CHUNK];
        long pos;
        int n;
        Future<?> ready, hashed;

        int sum() {
            CRC32 c = new CRC32();
            c.update(buf, 0, n);
            return (int) c.getValue();
        }
    }

    /**
     * Reads a content from start to end a few pieces ahead, on a thread of its own, and computes its MD5 hash on another
     * one, while the caller writes the piece it was given. A piece is reused once next() has been called again.
     */
    private abstract static class Pump {
        private static final int PIECES = 4;
        private final ExecutorService reader = Executors.newSingleThreadExecutor(Ordered.daemons("diskimage-lecture")),
                hasher = Executors.newSingleThreadExecutor(Ordered.daemons("diskimage-md5"));
        private final long total;
        private final MessageDigest md;
        private final ArrayDeque<Piece> free = new ArrayDeque<Piece>(), coming = new ArrayDeque<Piece>();
        private long asked;
        private Piece given;

        Pump(long total, MessageDigest md) {
            this.total = total;
            this.md = md;
            for (int i = 0; i < PIECES; i++) free.add(new Piece());
        }

        abstract void read(long pos, byte[] b, int n) throws IOException;

        /** The next piece, filled; null at the end, once the hash is complete. */
        Piece next() throws IOException {
            if (given != null) {
                if (given.hashed != null) Ordered.get(given.hashed);
                free.add(given);
                given = null;
            }
            while (asked < total && !free.isEmpty()) {
                final Piece x = free.poll();
                x.pos = asked;
                x.n = (int) Math.min(CHUNK, total - asked);
                x.ready = reader.submit(new Callable<Void>() {
                    @Override public Void call() throws IOException {
                        read(x.pos, x.buf, x.n);
                        return null;
                    }
                });
                asked += x.n;
                coming.add(x);
            }
            final Piece x = coming.poll();
            if (x == null) return null;
            Ordered.get(x.ready);
            if (md != null) x.hashed = hasher.submit(new Runnable() {
                @Override public void run() { md.update(x.buf, 0, x.n); }
            });
            given = x;
            return x;
        }

        /** Stops the two threads; the source is not used any more once this returns. */
        void close() {
            reader.shutdownNow();
            hasher.shutdown();
            try {
                reader.awaitTermination(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void step(Extractor.Monitor m, long done, String what) throws IOException {
        if (m == null) return;
        if (m.cancelled()) throw new Extractor.Cancelled();
        m.progress(0, done, what);
    }

    private static MessageDigest md5() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] d) {
        StringBuilder s = new StringBuilder();
        for (byte x : d) s.append(String.format("%02x", x & 0xFF));
        return s.toString();
    }

    static boolean zero(byte[] b, int off, int n) {
        int i = off, end = off + n;
        for (; i + 64 <= end; i += 64) {
            int x = 0;
            for (int k = i; k < i + 64; k++) x |= b[k];
            if (x != 0) return false;
        }
        for (; i < end; i++) if (b[i] != 0) return false;
        return true;
    }

    private static void le(byte[] b, int o, long v, int n) {
        for (int i = 0; i < n; i++) b[o + i] = (byte) (v >> (8 * i));
    }

    private static void be(byte[] b, int o, long v, int n) {
        for (int i = 0; i < n; i++) b[o + i] = (byte) (v >> (8 * (n - 1 - i)));
    }

    /** Reading the source: areas to skip zeroed, unreadable sectors replaced by zeros and counted. */
    private static final class Reader {
        private final DiskImage src;
        private final long start, length;
        private final List<long[]> skip;
        private final Result r;
        private int next;
        private int streak;
        private boolean inBad;

        Reader(DiskImage src, long start, long length, List<long[]> skip, Result r) {
            this.src = src;
            this.start = start;
            this.length = length;
            this.skip = skip == null ? new ArrayList<long[]>() : skip;
            this.r = r;
        }

        void read(long pos, byte[] buf, int n) throws IOException {
            Arrays.fill(buf, 0, n, (byte) 0);
            long p = pos, end = Math.min(pos + n, length);
            while (p < end) {
                while (next < skip.size() && skip.get(next)[0] + skip.get(next)[1] <= p) next++;
                long[] z = next < skip.size() ? skip.get(next) : null;
                if (z != null && z[0] <= p) {
                    long to = Math.min(end, z[0] + z[1]);
                    r.skipped += to - p;
                    p = to;
                    continue;
                }
                long to = z == null ? end : Math.min(end, z[0]);
                tolerant(p, buf, (int) (p - pos), (int) (to - p));
                p = to;
            }
        }

        private void tolerant(long pos, byte[] buf, int off, int len) throws IOException {
            try {
                src.read(start + pos, buf, off, len);
                streak = 0;
                inBad = false;
                return;
            } catch (IOException e) {
                if (e instanceof Extractor.Cancelled) throw e;
            }
            // Read refused: retry in 64 KB then 4 KB pieces, to lose only the damaged sectors.
            for (int q = 0; q < len; q += 65536) {
                int k = Math.min(65536, len - q);
                try {
                    src.read(start + pos + q, buf, off + q, k);
                    streak = 0;
                    inBad = false;
                    continue;
                } catch (IOException e) {
                    // step down one level
                }
                for (int s = 0; s < k; s += 4096) {
                    int j = Math.min(4096, k - s);
                    try {
                        src.read(start + pos + q + s, buf, off + q + s, j);
                        streak = 0;
                        inBad = false;
                    } catch (IOException e) {
                        Arrays.fill(buf, off + q + s, off + q + s + j, (byte) 0);
                        r.badBytes += j;
                        if (!inBad) r.badZones++;
                        inBad = true;
                        if (++streak > 4096)
                            throw new IOException(Lang.t("Lecture impossible à partir de l'octet ") + (start + pos + q + s)
                                    + Lang.t(" : la source ne répond plus (disque débranché ou trop endommagé). ") + e.getMessage());
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- raw image

    /** Raw image: all-zero 64 KB blocks are skipped, the file stays sparse where the destination disk allows it. */
    private static final class RawSink implements Sink {
        private final RandomAccessFile w;
        private final long size;

        RawSink(RandomAccessFile w, long size) {
            this.w = w;
            this.size = size;
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            long stored = 0;
            for (int o = 0; o < n; o += 65536) {
                int k = Math.min(65536, n - o);
                if (zero(b, o, k)) continue;
                w.seek(pos + o);
                w.write(b, o, k);
                stored += k;
            }
            return stored;
        }

        @Override public void finish(byte[] md5) throws IOException { w.setLength(size); }
    }

    // ---------------------------------------------------------------- VMDK

    /** "monolithicSparse" VMDK: header, descriptor, grain tables in duplicate, then the non-empty 64 KB grains. */
    private static final class VmdkSink implements Sink {
        private static final int GRAIN = 64 * 1024, GTES = 512;
        private final RandomAccessFile w;
        private final int[] gte;
        private final int tables;
        private final long rgd, rgt, gd, gt, gdSectors;
        private long next;

        VmdkSink(RandomAccessFile w, long size, String name) throws IOException {
            this.w = w;
            long sectors = size / 512, grains = (size + GRAIN - 1) / GRAIN;
            tables = (int) ((grains + GTES - 1) / GTES);
            long cyl = Math.min(65535, Math.max(1, sectors / (16 * 63)));
            String cid = String.format("%08x", (int) (System.currentTimeMillis() / 1000));
            String desc = "# Disk DescriptorFile\nversion=1\nCID=" + cid + "\nparentCID=ffffffff\ncreateType=\"monolithicSparse\"\n\n"
                    + "# Extent description\nRW " + sectors + " SPARSE \"" + name + "\"\n\n"
                    + "# The Disk Data Base\n#DDB\n\nddb.virtualHWVersion = \"4\"\nddb.geometry.cylinders = \"" + cyl + "\"\n"
                    + "ddb.geometry.heads = \"16\"\nddb.geometry.sectors = \"63\"\nddb.adapterType = \"ide\"\n";
            byte[] d = desc.getBytes(StandardCharsets.UTF_8);
            long descSectors = Math.max(20, (d.length + 511) / 512), gtSectors = (4L * GTES + 511) / 512 * tables;
            gdSectors = (4L * tables + 511) / 512;
            rgd = 1 + descSectors;
            rgt = rgd + gdSectors;
            gd = rgt + gtSectors;
            gt = gd + gdSectors;
            long overhead = (gt + gtSectors + 127) / 128 * 128;
            byte[] h = new byte[512];
            h[0] = 'K';
            h[1] = 'D';
            h[2] = 'M';
            h[3] = 'V';
            le(h, 4, 1, 4);
            le(h, 8, 3, 4);
            le(h, 12, sectors, 8);
            le(h, 20, GRAIN / 512, 8);
            le(h, 28, 1, 8);
            le(h, 36, descSectors, 8);
            le(h, 44, GTES, 4);
            le(h, 48, rgd, 8);
            le(h, 56, gd, 8);
            le(h, 64, overhead, 8);
            h[73] = '\n';
            h[74] = ' ';
            h[75] = '\r';
            h[76] = '\n';
            gte = new int[tables * GTES];
            w.write(h);
            w.write(d);
            w.setLength(overhead * 512);
            next = overhead;
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            long stored = 0;
            byte[] pad = null;
            for (int o = 0; o < n; o += GRAIN) {
                int k = Math.min(GRAIN, n - o);
                if (zero(b, o, k)) continue;
                w.seek(next * 512);
                if (k == GRAIN) {
                    w.write(b, o, GRAIN);
                } else {
                    pad = new byte[GRAIN];
                    System.arraycopy(b, o, pad, 0, k);
                    w.write(pad);
                }
                gte[(int) ((pos + o) / GRAIN)] = (int) next;
                next += GRAIN / 512;
                stored += k;
            }
            return stored;
        }

        @Override public void finish(byte[] md5) throws IOException {
            if (next > 0xFFFFFFFFL) throw new IOException(Lang.t("trop de données pour un disque VMDK de ce type (2 To au plus) : choisir VDI ou IMG"));
            for (long[] pair : new long[][] { { rgd, rgt }, { gd, gt } }) {
                byte[] dir = new byte[(int) (gdSectors * 512)];
                for (int t = 0; t < tables; t++) le(dir, 4 * t, pair[1] + (long) t * (GTES * 4 / 512), 4);
                w.seek(pair[0] * 512);
                w.write(dir);
                w.seek(pair[1] * 512);
                byte[] tb = new byte[4 * GTES * 64];
                for (int t = 0; t < tables; t += 64) {
                    int count = Math.min(64, tables - t) * GTES;
                    for (int i = 0; i < count; i++) le(tb, 4 * i, gte[t * GTES + i] & 0xFFFFFFFFL, 4);
                    w.write(tb, 0, 4 * count);
                }
            }
        }
    }

    // ---------------------------------------------------------------- VHD

    /**
     * A dynamic VHD: a copy of the footer, the dynamic header, the block table, then the non-empty 2 MB blocks
     * (each preceded by its sector bitmap), and the footer.
     */
    private static final class VhdSink implements Sink {
        private static final int BLOCK = 2 << 20;
        private final RandomAccessFile w;
        private final long size;
        private final int[] bat;
        private final long batBytes;
        private long next;
        private final byte[] bitmap = new byte[512];

        VhdSink(RandomAccessFile w, long size) throws IOException {
            this.w = w;
            this.size = size;
            bat = new int[(int) ((size + BLOCK - 1) / BLOCK)];
            Arrays.fill(bat, -1);
            batBytes = (4L * bat.length + 511) / 512 * 512;
            next = 512 + 1024 + batBytes;
            Arrays.fill(bitmap, (byte) 0xFF);
            w.setLength(next);
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            if (zero(b, 0, n)) return 0;
            w.seek(next);
            w.write(bitmap);
            w.write(b, 0, n);
            if (n < BLOCK) w.write(new byte[BLOCK - n]);
            bat[(int) (pos / BLOCK)] = (int) (next / 512);
            next += 512 + BLOCK;
            return n;
        }

        private static void checksum(byte[] b, int at) {
            long sum = 0;
            for (byte x : b) sum += x & 0xFF;
            be(b, at, ~sum & 0xFFFFFFFFL, 4);
        }

        @Override public void finish(byte[] md5) throws IOException {
            byte[] f = new byte[512];
            System.arraycopy("conectix".getBytes(StandardCharsets.ISO_8859_1), 0, f, 0, 8);
            be(f, 8, 2, 4);
            be(f, 12, 0x00010000, 4);
            be(f, 16, 512, 8);
            be(f, 24, System.currentTimeMillis() / 1000 - 946684800L, 4);
            System.arraycopy("win ".getBytes(StandardCharsets.ISO_8859_1), 0, f, 28, 4);
            be(f, 32, 0x000A0000, 4);
            System.arraycopy("Wi2k".getBytes(StandardCharsets.ISO_8859_1), 0, f, 36, 4);
            be(f, 40, size, 8);
            be(f, 48, size, 8);
            // Geometry computed as the format specification requires.
            long total = Math.min(size / 512, 65535L * 16 * 255), spt, heads, cth;
            if (total >= 65535L * 16 * 63) {
                spt = 255;
                heads = 16;
                cth = total / spt;
            } else {
                spt = 17;
                cth = total / spt;
                heads = Math.max(4, (cth + 1023) / 1024);
                if (cth >= heads * 1024 || heads > 16) {
                    spt = 31;
                    heads = 16;
                    cth = total / spt;
                }
                if (cth >= heads * 1024) {
                    spt = 63;
                    heads = 16;
                    cth = total / spt;
                }
            }
            be(f, 56, cth / heads, 2);
            f[58] = (byte) heads;
            f[59] = (byte) spt;
            be(f, 60, 3, 4);
            byte[] id = new byte[16];
            new java.security.SecureRandom().nextBytes(id);
            System.arraycopy(id, 0, f, 68, 16);
            checksum(f, 64);
            byte[] d = new byte[1024];
            System.arraycopy("cxsparse".getBytes(StandardCharsets.ISO_8859_1), 0, d, 0, 8);
            be(d, 8, -1L, 8);
            be(d, 16, 1536, 8);
            be(d, 24, 0x00010000, 4);
            be(d, 28, bat.length, 4);
            be(d, 32, BLOCK, 4);
            checksum(d, 36);
            w.seek(next);
            w.write(f);
            w.seek(0);
            w.write(f);
            w.write(d);
            byte[] t = new byte[1 << 16];
            int i = 0;
            for (long done = 0; done < batBytes; done += t.length) {
                int len = (int) Math.min(t.length, batBytes - done);
                Arrays.fill(t, 0, len, (byte) 0xFF);
                for (int k = 0; k + 4 <= len && i < bat.length; k += 4, i++) be(t, k, bat[i] & 0xFFFFFFFFL, 4);
                w.write(t, 0, len);
            }
        }
    }

    // ---------------------------------------------------------------- VDI

    /** A dynamic VDI: header, block table 1 MB from the start, then the non-empty 1 MB blocks in write order. */
    private static final class VdiSink implements Sink {
        private static final int BLOCK = 1 << 20;
        private final RandomAccessFile w;
        private final long size, offBlocks = 1 << 20, offData;
        private final int[] map;
        private int allocated;

        VdiSink(RandomAccessFile w, long size) throws IOException {
            this.w = w;
            this.size = size;
            map = new int[(int) ((size + BLOCK - 1) / BLOCK)];
            Arrays.fill(map, -1);
            offData = offBlocks + (4L * map.length + BLOCK - 1) / BLOCK * BLOCK;
            w.setLength(offData);
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            long stored = 0;
            for (int o = 0; o < n; o += BLOCK) {
                int k = Math.min(BLOCK, n - o);
                if (zero(b, o, k)) continue;
                w.seek(offData + (long) allocated * BLOCK);
                w.write(b, o, k);
                if (k < BLOCK) w.write(new byte[BLOCK - k]);
                map[(int) ((pos + o) / BLOCK)] = allocated++;
                stored += k;
            }
            return stored;
        }

        @Override public void finish(byte[] md5) throws IOException {
            byte[] h = new byte[512];
            byte[] text = "<<< Oracle VM VirtualBox Disk Image >>>\n".getBytes(StandardCharsets.ISO_8859_1);
            System.arraycopy(text, 0, h, 0, text.length);
            le(h, 0x40, 0xBEDA107FL, 4);
            le(h, 0x44, 0x00010001, 4);
            le(h, 0x48, 0x190, 4);
            le(h, 0x4C, 1, 4);
            le(h, 0x154, offBlocks, 4);
            le(h, 0x158, offData, 4);
            le(h, 0x168, 512, 4);
            le(h, 0x170, size, 8);
            le(h, 0x178, BLOCK, 4);
            le(h, 0x180, map.length, 4);
            le(h, 0x184, allocated, 4);
            byte[] id = new byte[32];
            new java.security.SecureRandom().nextBytes(id);
            System.arraycopy(id, 0, h, 0x188, 32);
            le(h, 0x1D4, 512, 4);
            w.seek(0);
            w.write(h);
            w.seek(offBlocks);
            byte[] t = new byte[1 << 16];
            for (int i = 0; i < map.length;) {
                int k = 0;
                for (; k < t.length / 4 && i < map.length; k++, i++) le(t, 4 * k, map[i] & 0xFFFFFFFFL, 4);
                w.write(t, 0, 4 * k);
            }
        }
    }
}

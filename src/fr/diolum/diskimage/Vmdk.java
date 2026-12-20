package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reading VMware virtual disks: a sparse file (KDMV) and a multi-extent text descriptor. */
final class Vmdk {
    private Vmdk() { }

    private static final Pattern EXTENT =
            Pattern.compile("^\\s*(RW|RDONLY|NOACCESS)\\s+(\\d+)\\s+(\\w+)(?:\\s+\"([^\"]*)\")?(?:\\s+(\\d+))?\\s*$");

    /**
     * An OVA archive (tar format): look inside for the first .vmdk file and read it in place. Returns null
     * when the file is not a tar archive.
     */
    static DiskImage openOva(File f) throws IOException {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long pos = 0, len = r.length();
            byte[] h = new byte[512];
            while (pos + 512 <= len) {
                r.seek(pos);
                r.readFully(h);
                if (h[0] == 0) break;
                if (!Bin.latin1(h, 257, 5).equals("ustar")) return null;
                int n = 0;
                while (n < 100 && h[n] != 0) n++;
                String name = new String(h, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                String oct = Bin.latin1(h, 124, 12).trim().replace("\0", "");
                long size = oct.isEmpty() ? 0 : Long.parseLong(oct.replaceAll("[^0-7]", ""), 8);
                if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".vmdk")) {
                    byte[] m = new byte[4];
                    r.seek(pos + 512);
                    r.readFully(m);
                    if (Bin.latin1(m, 0, 4).equals("KDMV")) return new Sparse(f, pos + 512, f.getName() + Lang.t(" : ") + name);
                    return new DiskImage.Raw(f, pos + 512, size);
                }
                pos += 512 + (size + 511) / 512 * 512;
            }
            return null;
        } finally {
            r.close();
        }
    }

    static boolean isDescriptor(File f) {
        try {
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1);
            if (!s.contains("createType")) return false;
            for (String line : s.split("\\r?\\n")) if (EXTENT.matcher(line).matches()) return true;
        } catch (IOException e) {
            return false;
        }
        return false;
    }

    static DiskImage openDescriptor(File f) throws IOException {
        String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1);
        List<DiskImage> parts = new ArrayList<DiskImage>();
        try {
            for (String line : s.split("\\r?\\n")) {
                Matcher m = EXTENT.matcher(line);
                if (!m.matches()) continue;
                long sectors = Long.parseLong(m.group(2));
                String type = m.group(3).toUpperCase();
                File ext = m.group(4) == null ? null : new File(f.getParentFile(), m.group(4));
                long offset = m.group(5) == null ? 0 : Long.parseLong(m.group(5));
                if (type.equals("ZERO")) parts.add(new DiskImage.Zero(sectors * 512));
                else if (ext == null) throw new IOException(Lang.t("Descripteur VMDK : morceau sans nom de fichier."));
                else if (type.equals("SPARSE")) parts.add(new Sparse(ext));
                else if (type.equals("FLAT") || type.equals("VMFS")) parts.add(new DiskImage.Raw(ext, offset * 512, sectors * 512));
                else throw new IOException(Lang.t("Descripteur VMDK : type de morceau non pris en charge (") + type + ").");
            }
            if (parts.isEmpty()) throw new IOException(Lang.t("Descripteur VMDK sans morceau lisible."));
        } catch (IOException e) {
            for (DiskImage p : parts) p.close();
            throw e;
        }
        return parts.size() == 1 ? parts.get(0) : new Multi(f.getName(), parts);
    }

    /** A disk spread over several files placed end to end. */
    static final class Multi extends DiskImage {
        private final String name;
        private final List<DiskImage> parts;
        private final long[] start;
        private final long size;
        String kind = "VMDK";

        Multi(String name, List<DiskImage> parts) {
            this.name = name;
            this.parts = parts;
            start = new long[parts.size()];
            long p = 0;
            for (int i = 0; i < parts.size(); i++) {
                start[i] = p;
                p += parts.get(i).size();
            }
            size = p;
        }

        @Override public long size() { return size; }

        @Override public String description() {
            return name + " (" + kind + Lang.t(" en ") + parts.size() + Lang.t(" morceaux, ") + Bin.size(size) + ")";
        }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int i = parts.size() - 1;
                while (i > 0 && start[i] > pos) i--;
                DiskImage p = parts.get(i);
                long rel = pos - start[i];
                int n = rel >= p.size() ? len : (int) Math.min(len, p.size() - rel);
                if (rel >= p.size()) Arrays.fill(buf, off, off + n, (byte) 0);
                else p.read(rel, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public String writeRefusal() {
            for (DiskImage p : parts) {
                String w = p.writeRefusal();
                if (w != null) return w;
            }
            return null;
        }

        @Override public void write(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int i = parts.size() - 1;
                while (i > 0 && start[i] > pos) i--;
                DiskImage p = parts.get(i);
                long rel = pos - start[i];
                if (rel >= p.size()) throw new IOException(Lang.t("écriture hors du disque"));
                int n = (int) Math.min(len, p.size() - rel);
                p.write(rel, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void flush() throws IOException {
            for (DiskImage p : parts) p.flush();
        }

        @Override public void close() throws IOException {
            for (DiskImage p : parts) p.close();
        }
    }

    /**
     * A "sparse" VMDK file: the disk is split into grains. A grain directory points to grain tables, and each
     * table gives the sector of the file where the grain sits (0 = never written).
     */
    static final class Sparse extends DiskImage {
        private final RandomAccessFile raf;
        private final String name;
        /** Position of the VMDK in the file (non-zero when it is stored inside an OVA archive). */
        private final long base;
        private final long capacity, grainBytes;
        private final int gtes;
        private final boolean zeroGrains, compressed;
        private final long[] directory;
        private long[] redundant;
        private final int[][] tables;
        private final File file;
        private RandomAccessFile rw;
        private long cachedGrain = -1;
        private byte[] cached;

        Sparse(File f) throws IOException { this(f, 0, f.getName()); }

        /**
         * A VMDK starting at position base in the file. "streamOptimized" VMDKs (OVF/OVA exports) have their
         * grains deflate-compressed, and their grain directory is only known at the end of the file, in a copy of
         * the header placed just before the end marker.
         */
        Sparse(File f, long base, String name) throws IOException {
            raf = new RandomAccessFile(f, "r");
            file = f;
            this.name = name;
            this.base = base;
            boolean ok = false;
            try {
                byte[] h = new byte[512];
                raf.seek(base);
                raf.readFully(h);
                if (!Bin.latin1(h, 0, 4).equals("KDMV")) throw new IOException(name + Lang.t(" : ce n'est pas un VMDK sparse."));
                long gd = Bin.u64(h, 56);
                if (gd == -1L) {
                    // Directory at the end: footer header, 1024 bytes before the end of the stream.
                    long end = f.length();
                    for (long p = end - 1024; p >= base && p > end - 1024 - 65536; p -= 512) {
                        byte[] x = new byte[512];
                        raf.seek(p);
                        raf.readFully(x);
                        if (Bin.latin1(x, 0, 4).equals("KDMV") && Bin.u64(x, 56) != -1L) {
                            h = x;
                            gd = Bin.u64(x, 56);
                            break;
                        }
                    }
                    if (gd == -1L) throw new IOException(name + Lang.t(" : répertoire des grains introuvable (VMDK compressé incomplet)."));
                }
                long flags = Bin.u32(h, 8);
                capacity = Bin.u64(h, 12) * 512;
                long grain = Bin.u64(h, 20);
                gtes = (int) Bin.u32(h, 44);
                int compress = Bin.u16(h, 77);
                compressed = (flags & 0x10000) != 0 && compress == 1;
                if (compress > 1) throw new IOException(name + Lang.t(" : méthode de compression VMDK inconnue."));
                if (grain <= 0 || gtes <= 0 || capacity <= 0) throw new IOException(name + Lang.t(" : en-tête VMDK invalide."));
                zeroGrains = (flags & 4) != 0;
                grainBytes = grain * 512;
                long covered = grainBytes * gtes;
                int n = (int) ((capacity + covered - 1) / covered);
                byte[] d = new byte[4 * n];
                raf.seek(base + gd * 512);
                raf.readFully(d);
                directory = new long[n];
                for (int i = 0; i < n; i++) directory[i] = Bin.u32(d, 4 * i);
                tables = new int[n][];
                long rgd = Bin.u64(h, 48);
                if ((flags & 2) != 0 && rgd > 0 && rgd != -1L && !compressed) {
                    raf.seek(base + rgd * 512);
                    raf.readFully(d);
                    redundant = new long[n];
                    for (int i = 0; i < n; i++) redundant[i] = Bin.u32(d, 4 * i);
                }
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        @Override public long size() { return capacity; }

        @Override public String description() {
            return name + " (VMDK" + (compressed ? Lang.t(" compressé") : "") + Lang.t(", disque de ") + Bin.size(capacity) + ")";
        }

        private int[] table(int i) throws IOException {
            int[] t = tables[i];
            if (t == null) {
                t = new int[gtes];
                if (directory[i] != 0) {
                    byte[] b = new byte[4 * gtes];
                    raf.seek(base + directory[i] * 512);
                    raf.readFully(b);
                    for (int k = 0; k < gtes; k++) t[k] = Bin.i32(b, 4 * k);
                }
                tables[i] = t;
            }
            return t;
        }

        /** A compressed grain: sector number (8 bytes), size (4), then the deflate data. */
        private byte[] inflate(long sector) throws IOException {
            if (sector == cachedGrain) return cached;
            byte[] h = new byte[12];
            raf.seek(base + sector * 512);
            raf.readFully(h);
            int size = Bin.i32(h, 8);
            if (size <= 0 || size > grainBytes * 2 + 1024) throw new IOException(name + Lang.t(" : grain compressé invalide."));
            byte[] c = new byte[size];
            raf.readFully(c);
            byte[] out = new byte[(int) grainBytes];
            java.util.zip.Inflater inf = new java.util.zip.Inflater();
            try {
                inf.setInput(c);
                int got = 0;
                while (got < out.length && !inf.finished()) {
                    int k = inf.inflate(out, got, out.length - got);
                    if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    got += k;
                }
            } catch (java.util.zip.DataFormatException e) {
                throw new IOException(name + Lang.t(" : grain compressé endommagé."));
            } finally {
                inf.end();
            }
            cachedGrain = sector;
            cached = out;
            return out;
        }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                if (pos >= capacity || pos < 0) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                long g = pos / grainBytes;
                int o = (int) (pos % grainBytes), n = (int) Math.min(len, grainBytes - o);
                long sector = table((int) (g / gtes))[(int) (g % gtes)] & 0xFFFFFFFFL;
                if (sector == 0 || (sector == 1 && zeroGrains)) {
                    Arrays.fill(buf, off, off + n, (byte) 0);
                } else if (compressed) {
                    System.arraycopy(inflate(sector), o, buf, off, n);
                } else {
                    raf.seek(base + sector * 512 + o);
                    raf.readFully(buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public String writeRefusal() {
            if (compressed) return Lang.t("VMDK compressé (streamOptimized ou OVA) : modification sur place impossible");
            if (base != 0) return Lang.t("VMDK rangé dans une archive OVA : modification sur place impossible");
            return file.canWrite() ? null : Lang.t("fichier en lecture seule : ") + file;
        }

        private void putGte(long table, int k, long sector) throws IOException {
            byte[] b = { (byte) sector, (byte) (sector >> 8), (byte) (sector >> 16), (byte) (sector >> 24) };
            rw.seek(table * 512 + 4L * k);
            rw.write(b);
        }

        /**
         * A grain never written is appended to the end of the file; its position is recorded in the grain table
         * and in its backup copy.
         */
        @Override public synchronized void write(long pos, byte[] buf, int off, int len) throws IOException {
            String why = writeRefusal();
            if (why != null) throw new IOException(why);
            if (rw == null) rw = new RandomAccessFile(file, "rw");
            while (len > 0) {
                if (pos < 0 || pos >= capacity) throw new IOException(Lang.t("écriture hors du disque"));
                long g = pos / grainBytes;
                int o = (int) (pos % grainBytes), n = (int) Math.min(len, grainBytes - o);
                int ti = (int) (g / gtes), k = (int) (g % gtes);
                int[] t = table(ti);
                long sector = t[k] & 0xFFFFFFFFL;
                if (sector == 0 || (sector == 1 && zeroGrains)) {
                    if (directory[ti] == 0) throw new IOException(name + Lang.t(" : table de grains absente, écriture impossible"));
                    byte[] full = new byte[(int) grainBytes];
                    System.arraycopy(buf, off, full, o, n);
                    long ns = (rw.length() + 511) / 512;
                    rw.seek(ns * 512);
                    rw.write(full);
                    t[k] = (int) ns;
                    putGte(directory[ti], k, ns);
                    if (redundant != null && redundant[ti] != 0) putGte(redundant[ti], k, ns);
                } else {
                    rw.seek(sector * 512 + o);
                    rw.write(buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void flush() throws IOException { if (rw != null) rw.getFD().sync(); }

        @Override public void close() throws IOException {
            raf.close();
            if (rw != null) rw.close();
        }
    }
}

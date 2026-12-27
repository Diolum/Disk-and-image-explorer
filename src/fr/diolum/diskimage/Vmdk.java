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

    private static final Pattern PARENT_CID = Pattern.compile("(?m)^\\s*parentCID\\s*=\\s*([0-9A-Fa-f]+)"),
            PARENT_NAME = Pattern.compile("(?m)^\\s*parentFileNameHint\\s*=\\s*\"([^\"]*)\"");

    /**
     * The disk a VMware snapshot was made from, named in its descriptor: only what changed since is in the snapshot's
     * own file. null for an ordinary disk.
     */
    static File parentFile(File child, String descriptor) throws IOException {
        Matcher c = PARENT_CID.matcher(descriptor), n = PARENT_NAME.matcher(descriptor);
        if (!c.find() || Long.parseLong(c.group(1), 16) == 0xFFFFFFFFL || !n.find()) return null;
        File dir = child.getAbsoluteFile().getParentFile();
        String name = n.group(1);
        File p = new File(name);
        if (!p.isAbsolute() || !p.isFile()) p = new File(dir, name.replace('\\', '/'));
        if (!p.isFile()) p = new File(dir, new File(name.replace('\\', '/')).getName());
        if (!p.isFile()) throw new IOException(Lang.t("disque parent de l'instantané VMDK « ") + child.getName() + Lang.t(" » introuvable : ") + name);
        return p;
    }

    /** A disk seen from a given position on (the parent of one extent of a snapshot in several files). */
    private static final class Shifted extends DiskImage {
        private final DiskImage src;
        private final long from;

        Shifted(DiskImage src, long from) {
            this.src = src;
            this.from = from;
        }

        @Override public long size() { return Math.max(0, src.size() - from); }

        @Override public String description() { return src.description(); }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException { src.read(from + pos, buf, off, len); }

        @Override public void close() throws IOException { src.close(); }
    }

    /** The parent of a snapshot, itself possibly a snapshot: depth guards against a chain that loops. */
    static DiskImage probe(File f, int depth) throws IOException {
        if (f.length() < (1 << 20) && isDescriptor(f)) return openDescriptor(f, depth);
        byte[] h = new byte[4];
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            if (r.length() >= 4) r.readFully(h);
        } finally {
            r.close();
        }
        return Bin.latin1(h, 0, 4).equals("KDMV") ? Sparse.open(f, depth) : null;
    }

    static DiskImage openDescriptor(File f) throws IOException { return openDescriptor(f, 0); }

    static DiskImage openDescriptor(File f, int depth) throws IOException {
        String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1);
        List<DiskImage> parts = new ArrayList<DiskImage>();
        long at = 0;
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
                else if (type.equals("VMFSSPARSE")) parts.add(new Cowd(ext));
                else if (type.equals("SESPARSE")) parts.add(new SeSparse(ext));
                else if (type.equals("FLAT") || type.equals("VMFS")) parts.add(new DiskImage.Raw(ext, offset * 512, sectors * 512));
                else throw new IOException(Lang.t("Descripteur VMDK : type de morceau non pris en charge (") + type + ").");
            }
            if (parts.isEmpty()) throw new IOException(Lang.t("Descripteur VMDK sans morceau lisible."));
            File above = parentFile(f, s);
            if (above != null) {
                DiskImage parent = VirtualDisks.openParent(above, depth);
                for (DiskImage p : parts) {
                    if (p instanceof Sparse) ((Sparse) p).under(parent, at);
                    else if (p instanceof VirtualDisks.Blocked) ((VirtualDisks.Blocked) p).parent = at == 0 ? parent : new Shifted(parent, at);
                    at += p.size();
                }
            }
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
        private final Handles in;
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
        /** The last decompressed grains. */
        private final java.util.Map<Long, byte[]> inflated = new java.util.LinkedHashMap<Long, byte[]>(32, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, byte[]> e) { return size() > 32; }
        };
        /** The disk this one is a snapshot of, and where this file starts in it; null for an ordinary disk. */
        private DiskImage parent;
        private long parentAt;

        Sparse(File f) throws IOException { this(f, 0, f.getName()); }

        void under(DiskImage parent, long at) {
            this.parent = parent;
            parentAt = at;
        }

        /** Opens a VMDK in a single file, with the disk it is a snapshot of when its built-in descriptor names one. */
        static Sparse open(File f, int depth) throws IOException {
            Sparse s = new Sparse(f);
            boolean ok = false;
            try {
                if (s.descriptor != null) {
                    File above = parentFile(f, s.descriptor);
                    if (above != null) s.under(VirtualDisks.openParent(above, depth), 0);
                }
                ok = true;
            } finally {
                if (!ok) s.close();
            }
            return s;
        }

        private String descriptor;

        /**
         * A VMDK starting at position base in the file. "streamOptimized" VMDKs (OVF/OVA exports) have their
         * grains deflate-compressed, and their grain directory is only known at the end of the file, in a copy of
         * the header placed just before the end marker.
         */
        Sparse(File f, long base, String name) throws IOException {
            in = new Handles(f);
            file = f;
            this.name = name;
            this.base = base;
            boolean ok = false;
            try {
                byte[] h = new byte[512];
                in.read(base, h, 0, 512);
                if (!Bin.latin1(h, 0, 4).equals("KDMV")) throw new IOException(name + Lang.t(" : ce n'est pas un VMDK sparse."));
                long gd = Bin.u64(h, 56);
                if (gd == -1L) {
                    // Directory at the end: footer header, 1024 bytes before the end of the stream.
                    long end = f.length();
                    for (long p = end - 1024; p >= base && p > end - 1024 - 65536; p -= 512) {
                        byte[] x = new byte[512];
                        in.read(p, x, 0, 512);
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
                in.read(base + gd * 512, d, 0, d.length);
                directory = new long[n];
                for (int i = 0; i < n; i++) directory[i] = Bin.u32(d, 4 * i);
                tables = new int[n][];
                long rgd = Bin.u64(h, 48);
                if ((flags & 2) != 0 && rgd > 0 && rgd != -1L && !compressed) {
                    in.read(base + rgd * 512, d, 0, d.length);
                    redundant = new long[n];
                    for (int i = 0; i < n; i++) redundant[i] = Bin.u32(d, 4 * i);
                }
                long textAt = Bin.u64(h, 28), textLen = Bin.u64(h, 36);
                if (textAt > 0 && textLen > 0 && textLen <= 2048) {
                    byte[] t = new byte[(int) Math.min(textLen * 512, Math.max(0, f.length() - base - textAt * 512))];
                    in.read(base + textAt * 512, t, 0, t.length);
                    int z = 0;
                    while (z < t.length && t[z] != 0) z++;
                    descriptor = new String(t, 0, z, StandardCharsets.ISO_8859_1);
                }
                ok = true;
            } finally {
                if (!ok) in.close();
            }
        }

        @Override public long size() { return capacity; }

        @Override public String description() {
            return name + " (VMDK" + (compressed ? Lang.t(" compressé") : "") + Lang.t(", disque de ") + Bin.size(capacity)
                    + (parent == null ? "" : Lang.t(", instantané de ") + parent.description()) + ")";
        }

        private synchronized int[] table(int i) throws IOException {
            int[] t = tables[i];
            if (t == null) {
                t = new int[gtes];
                if (directory[i] != 0) {
                    byte[] b = new byte[4 * gtes];
                    in.read(base + directory[i] * 512, b, 0, b.length);
                    for (int k = 0; k < gtes; k++) t[k] = Bin.i32(b, 4 * k);
                }
                tables[i] = t;
            }
            return t;
        }

        /** A compressed grain: sector number (8 bytes), size (4), then the deflate data. */
        private byte[] inflate(long sector) throws IOException {
            synchronized (inflated) {
                byte[] c = inflated.get(sector);
                if (c != null) return c;
            }
            byte[] h = new byte[12];
            in.read(base + sector * 512, h, 0, 12);
            int size = Bin.i32(h, 8);
            if (size <= 0 || size > grainBytes * 2 + 1024) throw new IOException(name + Lang.t(" : grain compressé invalide."));
            byte[] c = new byte[size];
            in.read(base + sector * 512 + 12, c, 0, size);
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
            synchronized (inflated) {
                inflated.put(sector, out);
            }
            return out;
        }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                if (pos >= capacity || pos < 0) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                long g = pos / grainBytes;
                int o = (int) (pos % grainBytes), n = (int) Math.min(len, grainBytes - o);
                long sector = table((int) (g / gtes))[(int) (g % gtes)] & 0xFFFFFFFFL;
                if (sector == 0 && parent != null) {
                    parent.read(parentAt + pos, buf, off, n);
                } else if (sector == 0 || (sector == 1 && zeroGrains)) {
                    Arrays.fill(buf, off, off + n, (byte) 0);
                } else if (compressed) {
                    System.arraycopy(inflate(sector), o, buf, off, n);
                } else {
                    in.read(base + sector * 512 + o, buf, off, n);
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
                    if (sector == 0 && parent != null) parent.read(parentAt + pos - o, full, 0, full.length);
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
            in.close();
            if (rw != null) rw.close();
            if (parent != null && parentAt == 0) parent.close();
        }
    }

    // ---------------------------------------------------------------- VMware ESX

    /**
     * The "COWD" sparse file of VMware ESX (snapshots and thin disks of the old servers, VMFSSPARSE extents): a grain
     * directory, then grain tables of 4096 entries giving the sector of each grain. A missing grain is read from the
     * disk the snapshot was made from.
     */
    static final class Cowd extends VirtualDisks.Blocked {
        private static final int ENTRIES = 4096;
        private final long[] directory;
        private final int[][] tables;

        Cowd(File f) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 512);
                if (!Bin.latin1(h, 0, 4).equals("COWD")) throw new IOException(f.getName() + Lang.t(" : ce n'est pas un VMDK sparse."));
                size = Bin.u32(h, 12) * 512;
                long grain = Bin.u32(h, 16);
                if (grain <= 0 || grain > 65536 || size <= 0) throw new IOException(f.getName() + Lang.t(" : en-tête VMDK invalide."));
                blockSize = (int) (grain * 512);
                int n = (int) ((size + (long) blockSize * ENTRIES - 1) / ((long) blockSize * ENTRIES));
                byte[] d = readAt(Bin.u32(h, 20) * 512, 4 * n);
                directory = new long[n];
                for (int i = 0; i < n; i++) directory[i] = Bin.u32(d, 4 * i);
                tables = new int[n][];
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        private synchronized int[] table(int i) throws IOException {
            int[] t = tables[i];
            if (t == null) {
                t = new int[ENTRIES];
                byte[] b = readAt(directory[i] * 512, 4 * ENTRIES);
                for (int k = 0; k < ENTRIES; k++) t[k] = Bin.i32(b, 4 * k);
                tables[i] = t;
            }
            return t;
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i = (int) (b / ENTRIES);
            if (i >= directory.length || directory[i] == 0) return false;
            long sector = table(i)[(int) (b % ENTRIES)] & 0xFFFFFFFFL;
            if (sector == 0) return false;
            if (sector == 1) Arrays.fill(buf, bo, bo + n, (byte) 0);
            else readAt(sector * 512 + off, buf, bo, n);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (VMDK ESX, disque de ") + Bin.size(size) + parentNote() + ")"; }
    }

    /** The "seSparse" file of recent VMware ESXi servers (snapshots on VMFS 6): 4 KB grains, 64-bit tables. */
    static final class SeSparse extends VirtualDisks.Blocked {
        private static final int ENTRIES = 4096;
        private final long[] directory;
        private final long[][] tables;
        private final long tablesAt, grainsAt;

        static boolean is(byte[] head) { return Bin.u64(head, 0) == 0xCAFEBABEL; }

        SeSparse(File f) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 512);
                if (!is(h) || Bin.u64(h, 24) != 8 || Bin.u64(h, 32) != 64) throw new IOException(f.getName() + Lang.t(" : en-tête VMDK invalide."));
                size = Bin.u64(h, 16) * 512;
                blockSize = 4096;
                long dirAt = Bin.u64(h, 128), dirSectors = Bin.u64(h, 136);
                tablesAt = Bin.u64(h, 144);
                grainsAt = Bin.u64(h, 192);
                if (size <= 0 || dirSectors <= 0 || dirSectors > (1 << 20)) throw new IOException(f.getName() + Lang.t(" : en-tête VMDK invalide."));
                byte[] d = readAt(dirAt * 512, (int) dirSectors * 512);
                directory = new long[d.length / 8];
                for (int i = 0; i < directory.length; i++) directory[i] = Bin.u64(d, 8 * i);
                tables = new long[directory.length][];
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        private synchronized long[] table(int i) throws IOException {
            long[] t = tables[i];
            if (t == null) {
                t = new long[ENTRIES];
                byte[] b = readAt((tablesAt + (directory[i] & 0xFFFFFFFFL) * 64) * 512, 8 * ENTRIES);
                for (int k = 0; k < ENTRIES; k++) t[k] = Bin.u64(b, 8 * k);
                tables[i] = t;
            }
            return t;
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i = (int) (b / ENTRIES);
            if (i >= directory.length || directory[i] >>> 60 != 1) return false;
            long e = table(i)[(int) (b % ENTRIES)];
            switch ((int) (e >>> 60)) {
                case 1: case 2:
                    Arrays.fill(buf, bo, bo + n, (byte) 0);
                    return true;
                case 3:
                    long grain = (e >>> 48 & 0xFFF) | (e & 0xFFFFFFFFFFFFL) << 12;
                    readAt((grainsAt + grain * 8) * 512 + off, buf, bo, n);
                    return true;
                default:
                    return false;
            }
        }

        @Override public String description() { return file.getName() + Lang.t(" (VMDK ESXi seSparse, disque de ") + Bin.size(size) + parentNote() + ")"; }
    }
}

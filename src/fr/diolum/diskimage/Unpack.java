package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Disk images kept compressed (.img.gz, .xz, .bz2, .zst, .lz4 or in a .zip), as distributed for Raspberry Pi cards and
 * many others. None of these formats can be read from the middle: the image is first unpacked to a temporary file, where
 * empty areas take no room, and that file is deleted when the image is closed.
 */
final class Unpack {
    private Unpack() { }

    /** Told how far the unpacking has gone (in thousandths, and bytes written), and asked whether to stop. */
    interface Progress {
        void unpacking(String name, int thousandths, long bytes);

        boolean cancelled();
    }

    /** Set by the window or the command line; null: nobody is told. */
    static volatile Progress progress;

    private static final String[] DISKS = { ".img", ".raw", ".dd", ".bin", ".iso", ".vmdk", ".vdi", ".vhd", ".vhdx", ".qcow2", ".qcow", ".dmg", ".adf", ".hdf",
            ".hds", ".ima", ".dsk", ".wic", ".ext4", ".simg", ".image", ".asif" };

    /** Opens a compressed image, or returns null if the file is not one. */
    /** How a file is compressed, from its first bytes; null when it is not. */
    static String kind(File f) throws IOException {
        byte[] h = new byte[8];
        Input r = Input.open(f);
        try {
            if (r.length() < 18) return null;
            r.readFully(h);
        } finally {
            r.close();
        }
        if (h[0] == 0x1F && h[1] == (byte) 0x8B && h[2] == 8) return "gzip";
        if (h[0] == 'B' && h[1] == 'Z' && h[2] == 'h' && h[3] >= '1' && h[3] <= '9' && h[4] == 0x31 && h[5] == 0x41) return "bzip2";
        if (h[0] == (byte) 0xFD && h[1] == '7' && h[2] == 'z' && h[3] == 'X' && h[4] == 'Z' && h[5] == 0) return "XZ";
        if (Bin.i32(h, 0) == 0xFD2FB528) return "Zstandard";
        return h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4 ? "ZIP" : null;
    }

    static DiskImage probe(File f) throws IOException {
        String kind = kind(f);
        if (kind == null) return null;
        if (!kind.equals("ZIP")) return unpack(f, null, kind);
        ZipFile z;
        try {
            z = new ZipFile(f instanceof Inner ? ((Inner) f).copy() : f);
        } catch (IOException e) {
            return null;
        }
        try {
            ZipEntry best = null;
            int files = 0;
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements();) {
                ZipEntry x = e.nextElement();
                if (x.isDirectory()) continue;
                files++;
                String n = x.getName().toLowerCase(Locale.ROOT);
                for (String d : DISKS) if (n.endsWith(d) && (best == null || x.getSize() > best.getSize())) best = x;
            }
            // A Java program or an office document is a ZIP too: without an image inside, there is nothing to unpack.
            return best == null || files > 200 ? null : unpack(f, best.getName(), kind);
        } finally {
            z.close();
        }
    }

    private static DiskImage unpack(final File f, String entry, String kind) throws IOException {
        final long total = f.length();
        // The temporary folder may be on a small disk: the image's own folder is the other choice.
        File dir = new File(System.getProperty("java.io.tmpdir")), beside = f.getAbsoluteFile().getParentFile();
        if (dir.getUsableSpace() < 4 * total && beside != null && beside.canWrite() && beside.getUsableSpace() > dir.getUsableSpace()) dir = beside;
        File tmp = File.createTempFile("diskimage-", ".img", dir);
        tmp.deleteOnExit();
        boolean ok = false;
        ZipFile z = null;
        Sparse out = null;
        try {
            final long[] read = { 0 };
            InputStream raw = new FilterInputStream(entry == null ? Input.stream(f) : null) {
                @Override public int read() throws IOException {
                    int c = super.read();
                    if (c >= 0) read[0]++;
                    return c;
                }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    int n = super.read(b, off, len);
                    if (n > 0) read[0] += n;
                    return n;
                }
            };
            InputStream in = null;
            long size = total;
            if (entry != null) {
                z = new ZipFile(f instanceof Inner ? ((Inner) f).copy() : f);
                ZipEntry x = z.getEntry(entry);
                size = x.getSize();
                in = z.getInputStream(x);
            } else {
                in = new BufferedInputStream(raw, 1 << 20);
            }
            try {
                out = new Sparse(tmp, f.getName(), entry == null ? read : null, Math.max(1, size));
                if (kind.equals("gzip")) copy(new GZIPInputStream(in, 1 << 16), out);
                else if (kind.equals("ZIP")) copy(in, out);
                else if (kind.equals("bzip2")) Codecs.bzip2(in, out);
                else if (kind.equals("XZ")) Codecs.xz(in, out);
                else Zstd.stream(in, out);
                out.close();
            } finally {
                in.close();
            }
            DiskImage inner = DiskImage.open(tmp);
            ok = true;
            return new Unpacked(inner, tmp, entry == null ? f.getName() : f.getName() + Lang.t(" : ") + entry, kind);
        } catch (IOException e) {
            if (e instanceof Extractor.Cancelled) throw e;
            long free = dir.getUsableSpace();
            throw new IOException(Lang.t("décompression de l'image impossible : ")
                    + (e instanceof java.io.EOFException ? Lang.t("fichier compressé incomplet") : e.getMessage())
                    + (free < (64L << 20) ? Lang.t(" (il ne reste que ") + Bin.size(free) + Lang.t(" sur le disque du dossier ") + dir + ")" : ""), e);
        } finally {
            if (z != null) z.close();
            if (!ok) {
                if (out != null) out.abandon();
                tmp.delete();
            }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] b = new byte[1 << 16];
        for (int n; (n = in.read(b)) > 0;) out.write(b, 0, n);
    }

    /** The temporary file: blocks of zeros are skipped rather than written. */
    private static final class Sparse extends OutputStream {
        private final RandomAccessFile w;
        private final String name;
        private final long[] read;
        private final long total;
        private final byte[] block = new byte[1 << 16];
        private int n;
        private long pos, last;

        Sparse(File f, String name, long[] read, long total) throws IOException {
            w = new RandomAccessFile(f, "rw");
            this.name = name;
            this.read = read;
            this.total = total;
        }

        @Override public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int k = Math.min(len, block.length - n);
                System.arraycopy(b, off, block, n, k);
                n += k;
                off += k;
                len -= k;
                if (n == block.length) flush();
            }
        }

        @Override public void flush() throws IOException {
            boolean zero = true;
            for (int i = 0; i < n && zero; i++) zero = block[i] == 0;
            if (!zero) {
                w.seek(pos);
                w.write(block, 0, n);
            }
            pos += n;
            n = 0;
            Progress p = progress;
            if (p == null) return;
            if (p.cancelled()) throw new Extractor.Cancelled();
            long now = System.currentTimeMillis();
            if (now - last < 200) return;
            last = now;
            p.unpacking(name, (int) Math.min(1000, (read != null ? read[0] : pos) * 1000 / total), pos);
        }

        @Override public void close() throws IOException {
            if (n > 0) flush();
            w.setLength(pos);
            w.close();
        }

        void abandon() {
            try {
                w.close();
            } catch (IOException e) {
                // the file is about to be deleted
            }
        }
    }

    /** The image found in the temporary file, which disappears with it. */
    private static final class Unpacked extends DiskImage {
        private final DiskImage src;
        private final File tmp;
        private final String name, kind;

        Unpacked(DiskImage src, File tmp, String name, String kind) {
            this.src = src;
            this.tmp = tmp;
            this.name = name;
            this.kind = kind;
        }

        @Override public long size() { return src.size(); }

        @Override public String description() { return name + Lang.t(" (image compressée ") + kind + ", " + Bin.size(src.size()) + ")"; }

        @Override public String writeRefusal() { return Lang.t("une image compressée ne peut pas être modifiée sur place"); }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException { src.read(pos, buf, off, len); }

        @Override public void close() throws IOException {
            src.close();
            tmp.delete();
        }
    }
}

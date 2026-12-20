package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Saves the whole disk, changes included, to a new image: a raw image (.img) or a VMware disk
 * (.vmdk "monolithicSparse", also readable by VirtualBox and QEMU). Empty areas are not written, so the
 * file only grows by what is actually used.
 */
final class Export {
    private Export() { }

    private static final int GRAIN = 64 * 1024, GTES = 512;

    static boolean isVmdk(File f) { return f.getName().toLowerCase(Locale.ROOT).endsWith(".vmdk"); }

    static void save(DiskImage src, File out, Extractor.Monitor m) throws IOException {
        if (isVmdk(out)) vmdk(src, out, m);
        else raw(src, out, m);
    }

    private static boolean zero(byte[] b, int n) {
        for (int i = 0; i < n; i++) if (b[i] != 0) return false;
        return true;
    }

    private static void step(Extractor.Monitor m, long done) throws IOException {
        if (m == null) return;
        if (m.cancelled()) throw new Extractor.Cancelled();
        m.progress(0, done, "");
    }

    static void raw(DiskImage src, File out, Extractor.Monitor m) throws IOException {
        RandomAccessFile w = new RandomAccessFile(out, "rw");
        try {
            w.setLength(0);
            byte[] b = new byte[1 << 20];
            long size = src.size();
            for (long p = 0; p < size; p += b.length) {
                int n = (int) Math.min(b.length, size - p);
                src.read(p, b, 0, n);
                if (!zero(b, n)) {
                    w.seek(p);
                    w.write(b, 0, n);
                }
                step(m, p + n);
            }
            w.setLength(size);
        } finally {
            w.close();
        }
    }

    private static void le(byte[] b, int o, long v, int n) {
        for (int i = 0; i < n; i++) b[o + i] = (byte) (v >> (8 * i));
    }

    static void vmdk(DiskImage src, File out, Extractor.Monitor m) throws IOException {
        long size = src.size(), sectors = (size + 511) / 512;
        long grains = (size + GRAIN - 1) / GRAIN;
        int tables = (int) ((grains + GTES - 1) / GTES);
        long cyl = Math.min(65535, Math.max(1, sectors / (16 * 63)));
        String cid = String.format("%08x", (int) (System.currentTimeMillis() / 1000));
        String desc = "# Disk DescriptorFile\nversion=1\nCID=" + cid + "\nparentCID=ffffffff\ncreateType=\"monolithicSparse\"\n\n"
                + "# Extent description\nRW " + sectors + " SPARSE \"" + out.getName() + "\"\n\n"
                + "# The Disk Data Base\n#DDB\n\nddb.virtualHWVersion = \"4\"\nddb.geometry.cylinders = \"" + cyl + "\"\n"
                + "ddb.geometry.heads = \"16\"\nddb.geometry.sectors = \"63\"\nddb.adapterType = \"ide\"\n";
        byte[] d = desc.getBytes(StandardCharsets.UTF_8);
        long descSectors = Math.max(20, (d.length + 511) / 512);
        long gdSectors = (4L * tables + 511) / 512, gtSectors = (4L * GTES + 511) / 512 * tables;
        long rgd = 1 + descSectors, rgt = rgd + gdSectors, gd = rgt + gtSectors, gt = gd + gdSectors;
        long overhead = (gt + gtSectors + 127) / 128 * 128;
        byte[] h = new byte[512];
        h[0] = 'K'; h[1] = 'D'; h[2] = 'M'; h[3] = 'V';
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
        h[73] = '\n'; h[74] = ' '; h[75] = '\r'; h[76] = '\n';
        int[] gte = new int[tables * GTES];
        RandomAccessFile w = new RandomAccessFile(out, "rw");
        try {
            w.setLength(0);
            w.write(h);
            w.write(d);
            w.setLength(overhead * 512);
            long next = overhead;
            byte[] b = new byte[GRAIN];
            for (long g = 0; g < grains; g++) {
                long p = g * GRAIN;
                int n = (int) Math.min(GRAIN, size - p);
                src.read(p, b, 0, n);
                if (n < GRAIN) java.util.Arrays.fill(b, n, GRAIN, (byte) 0);
                if (!zero(b, GRAIN)) {
                    w.seek(next * 512);
                    w.write(b);
                    gte[(int) g] = (int) next;
                    next += GRAIN / 512;
                }
                if ((g & 15) == 15 || g == grains - 1) step(m, p + n);
            }
            for (long[] pair : new long[][] { { rgd, rgt }, { gd, gt } }) {
                byte[] dir = new byte[(int) (gdSectors * 512)];
                for (int t = 0; t < tables; t++) le(dir, 4 * t, pair[1] + (long) t * (GTES * 4 / 512), 4);
                w.seek(pair[0] * 512);
                w.write(dir);
                byte[] tb = new byte[4 * GTES * tables];
                for (int i = 0; i < gte.length; i++) le(tb, 4 * i, gte[i] & 0xFFFFFFFFL, 4);
                w.seek(pair[1] * 512);
                w.write(tb);
            }
        } finally {
            w.close();
        }
    }
}

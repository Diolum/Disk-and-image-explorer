package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * macOS transparent file compression (decmpfs), shared by HFS+ and APFS: the com.apple.decmpfs attribute
 * gives the type and size, and the data sits either in that attribute or in the resource fork.
 */
final class Decmpfs {
    private static final int PIECE = 65536;

    private Decmpfs() { }

    interface Rsrc {
        byte[] read(long pos, int len) throws IOException;
    }

    static boolean valid(byte[] x) { return x != null && x.length >= 16 && Bin.i32(x, 0) == 0x636D7066; }

    static long size(byte[] x) { return Bin.u64(x, 8); }

    /** Writes the contents to out; the pieces that a reader further down the file does not want are not decompressed. */
    static void copy(byte[] x, Rsrc rsrc, OutputStream out, long max) throws IOException {
        int type = valid(x) ? Bin.i32(x, 4) : 0;
        if (type != 4 && type != 8 && type != 12) out.write(decode(x, rsrc, Math.min(max, Integer.MAX_VALUE - 16)));
        else if (rsrc == null) throw new IOException(Lang.t("resource fork absente"));
        else resource(rsrc, type, Bin.u64(x, 8), out, Math.min(Bin.u64(x, 8), Math.max(max, 0)));
    }

    static byte[] decode(byte[] x, Rsrc rsrc, long max) throws IOException {
        if (!valid(x)) throw new IOException(Lang.t("fichier compressé sans en-tête decmpfs"));
        int type = Bin.i32(x, 4);
        long size = Bin.u64(x, 8);
        int want = (int) Math.min(size, Math.max(max, 0));
        switch (type) {
            case 1:
                return Arrays.copyOfRange(x, 16, 16 + want);
            case 3:
                if ((x[16] & 0x0F) == 0x0F) return Arrays.copyOfRange(x, 17, 17 + want);
                return cut(Codecs.inflate(x, 16, x.length - 16, (int) size, false), want);
            case 7: {
                if ((x[16] & 0xFF) == 0x06) return Arrays.copyOfRange(x, 17, 17 + want);
                byte[] out = new byte[(int) size];
                Codecs.lzvn(x, 16, x.length - 16, out, 0, out.length);
                return cut(out, want);
            }
            case 11:
                if ((x[16] & 0xFF) == 0xFF) return Arrays.copyOfRange(x, 17, 17 + want);
                return cut(Codecs.lzfse(x, 16, x.length - 16, (int) size), want);
            case 4:
            case 8:
            case 12:
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                copy(x, rsrc, all, want);
                return all.toByteArray();
            default:
                throw new IOException(Lang.t("compression macOS de type ") + type + Lang.t(" non prise en charge"));
        }
    }

    private static byte[] cut(byte[] b, int n) { return b.length <= n ? b : Arrays.copyOf(b, n); }

    /** Contents kept in the resource fork: pieces of 64 KB, each compressed on its own, after a table of their positions. */
    private static void resource(Rsrc r, int type, long size, OutputStream out, long want) throws IOException {
        long dataOff = type == 4 ? Bin.be32(r.read(0, 16), 0) : 0;
        int count = type == 4 ? (int) Bin.u32(r.read(dataOff + 4, 4), 0) : (int) Bin.u32(r.read(0, 4), 0) / 4 - 1;
        byte[] tab = type == 4 ? r.read(dataOff + 8, 8 * count) : r.read(0, 4 * (count + 1));
        long done = 0;
        for (int i = 0; i < count && done < want; i++) {
            int chunk = (int) Math.min(PIECE, size - (long) i * PIECE), keep = (int) Math.min(chunk, want - done);
            if (FileSystem.before(out, keep)) {
                done += keep;
                continue;
            }
            long at = type == 4 ? dataOff + 4 + Bin.u32(tab, 8 * i) : Bin.u32(tab, 4 * i);
            int len = (int) (type == 4 ? Bin.u32(tab, 8 * i + 4) : Bin.u32(tab, 4 * i + 4) - at);
            byte[] c = r.read(at, len), d;
            int from = 0, n;
            boolean plain = type == 4 ? (c[0] & 0x0F) == 0x0F : (c[0] & 0xFF) == (type == 8 ? 0x06 : 0xFF);
            if (plain) {
                d = c;
                from = 1;
                n = c.length - 1;
            } else if (type == 4) {
                d = Codecs.inflate(c, 0, c.length, PIECE, false);
                n = d.length;
            } else if (type == 8) {
                d = new byte[chunk];
                n = Codecs.lzvn(c, 0, c.length, d, 0, chunk);
            } else {
                d = Codecs.lzfse(c, 0, c.length, chunk);
                n = d.length;
            }
            n = Math.min(n, keep);
            out.write(d, from, n);
            done += n;
        }
    }
}

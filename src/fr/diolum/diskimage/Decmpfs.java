package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

/**
 * macOS transparent file compression (decmpfs), shared by HFS+ and APFS: the com.apple.decmpfs attribute
 * gives the type and size, and the data sits either in that attribute or in the resource fork.
 */
final class Decmpfs {
    private Decmpfs() { }

    interface Rsrc {
        byte[] read(long pos, int len) throws IOException;
    }

    static boolean valid(byte[] x) { return x != null && x.length >= 16 && Bin.i32(x, 0) == 0x636D7066; }

    static long size(byte[] x) { return Bin.u64(x, 8); }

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
                if (rsrc == null) throw new IOException(Lang.t("resource fork absente"));
                return resource(rsrc, type, size, want);
            default:
                throw new IOException(Lang.t("compression macOS de type ") + type + Lang.t(" non prise en charge"));
        }
    }

    private static byte[] cut(byte[] b, int n) { return b.length <= n ? b : Arrays.copyOf(b, n); }

    private static byte[] resource(Rsrc r, int type, long size, int want) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (type == 4) {
            long dataOff = Bin.be32(r.read(0, 16), 0);
            int blocks = (int) Bin.u32(r.read(dataOff + 4, 4), 0);
            byte[] tab = r.read(dataOff + 8, 8 * blocks);
            for (int i = 0; i < blocks && out.size() < want; i++) {
                long o = Bin.u32(tab, 8 * i), l = Bin.u32(tab, 8 * i + 4);
                byte[] c = r.read(dataOff + 4 + o, (int) l);
                if ((c[0] & 0x0F) == 0x0F) out.write(c, 1, c.length - 1);
                else {
                    byte[] d = Codecs.inflate(c, 0, c.length, 65536, false);
                    out.write(d, 0, d.length);
                }
            }
        } else {
            int tableSize = (int) Bin.u32(r.read(0, 4), 0);
            byte[] tab = r.read(0, tableSize);
            int count = tableSize / 4 - 1;
            for (int i = 0; i < count && out.size() < want; i++) {
                long o = Bin.u32(tab, 4 * i), e = Bin.u32(tab, 4 * i + 4);
                byte[] c = r.read(o, (int) (e - o));
                int chunk = (int) Math.min(65536, size - (long) i * 65536);
                if (type == 8) {
                    if ((c[0] & 0xFF) == 0x06) out.write(c, 1, c.length - 1);
                    else {
                        byte[] d = new byte[chunk];
                        out.write(d, 0, Codecs.lzvn(c, 0, c.length, d, 0, chunk));
                    }
                } else {
                    if ((c[0] & 0xFF) == 0xFF) out.write(c, 1, c.length - 1);
                    else {
                        byte[] d = Codecs.lzfse(c, 0, c.length, chunk);
                        out.write(d, 0, d.length);
                    }
                }
            }
        }
        return cut(out.toByteArray(), want);
    }
}

package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/** Zstandard decompression (RFC 8878), without a dictionary. */
final class Zstd {
    private Zstd() { }

    private static IOException bad() { return new IOException(Lang.t("données compressées Zstandard endommagées")); }

    // ---------------------------------------------------------------- bit reading

    /** Forward bit reading, least significant bit first (table descriptions). */
    private static final class Fwd {
        final byte[] b;
        final int start, end;
        long pos;

        Fwd(byte[] b, int start, int end) {
            this.b = b;
            this.start = start;
            this.end = end;
            pos = (long) start * 8;
        }

        int peek(int n) {
            long v = 0;
            int byteIdx = (int) (pos >> 3), sh = (int) (pos & 7);
            for (int i = 0; i < 5; i++) {
                int k = byteIdx + i;
                v |= (long) (k < end ? b[k] & 0xFF : 0) << (8 * i);
            }
            return (int) ((v >>> sh) & ((1L << n) - 1));
        }

        int bytesUsed() { return (int) ((pos + 7) / 8) - start; }
    }

    /** Backward bit reading (Huffman and sequence streams). */
    private static final class Back {
        final byte[] b;
        final int start;
        long left;

        Back(byte[] b, int start, int len) throws IOException {
            this.b = b;
            this.start = start;
            if (len <= 0) throw bad();
            int last = b[start + len - 1] & 0xFF;
            if (last == 0) throw bad();
            left = (long) (len - 1) * 8 + (31 - Integer.numberOfLeadingZeros(last));
        }

        int peek(int n) {
            long p = left - n;
            long v = 0;
            for (int i = 0; i < n; i++) {
                long bit = p + i;
                if (bit >= 0 && ((b[start + (int) (bit >> 3)] >> (bit & 7)) & 1) != 0) v |= 1L << i;
            }
            return (int) v;
        }

        int read(int n) {
            if (n == 0) return 0;
            int v = peekFast(n);
            left -= n;
            return v;
        }

        int peekFast(int n) {
            long p = left - n;
            if (p < 0) return peek(n);
            int byteIdx = (int) (p >> 3), sh = (int) (p & 7);
            long v = 0;
            for (int i = 0; i < 5; i++) {
                int k = start + byteIdx + i;
                if (k < b.length) v |= (long) (b[k] & 0xFF) << (8 * i);
            }
            return (int) ((v >>> sh) & ((1L << n) - 1));
        }
    }

    // ---------------------------------------------------------------- FSE

    private static final class Fse {
        int log;
        int[] sym, bits, base;
        boolean rle;
        int rleSym;
    }

    private static Fse build(short[] prob, int nsym, int log) throws IOException {
        int size = 1 << log;
        Fse t = new Fse();
        t.log = log;
        t.sym = new int[size];
        t.bits = new int[size];
        t.base = new int[size];
        int high = size - 1;
        int[] next = new int[nsym];
        for (int s = 0; s < nsym; s++) {
            if (prob[s] == -1) {
                t.sym[high--] = s;
                next[s] = 1;
            } else {
                next[s] = prob[s];
            }
        }
        int pos = 0, step = (size >> 1) + (size >> 3) + 3, mask = size - 1;
        for (int s = 0; s < nsym; s++) {
            for (int i = 0; i < prob[s]; i++) {
                t.sym[pos] = s;
                do {
                    pos = (pos + step) & mask;
                } while (pos > high);
            }
        }
        if (pos != 0) throw bad();
        for (int u = 0; u < size; u++) {
            int s = t.sym[u];
            int n = next[s]++;
            int nb = log - (31 - Integer.numberOfLeadingZeros(n));
            t.bits[u] = nb;
            t.base[u] = (n << nb) - size;
        }
        return t;
    }

    /** Reads an FSE table description; returns the number of bytes read in out[0]. */
    private static Fse readTable(byte[] b, int p, int end, int maxSym, int maxLog, int[] used) throws IOException {
        Fwd f = new Fwd(b, p, end);
        int log = f.peek(4) + 5;
        f.pos += 4;
        if (log > maxLog) throw bad();
        short[] prob = new short[maxSym + 1];
        int remaining = (1 << log) + 1, threshold = 1 << log, nb = log + 1, s = 0;
        boolean prev0 = false;
        while (remaining > 1 && s <= maxSym) {
            if (prev0) {
                int n0 = s;
                while (f.peek(16) == 0xFFFF) {
                    n0 += 24;
                    f.pos += 16;
                }
                while (f.peek(2) == 3) {
                    n0 += 3;
                    f.pos += 2;
                }
                n0 += f.peek(2);
                f.pos += 2;
                if (n0 > maxSym + 1) throw bad();
                while (s < n0) prob[s++] = 0;
                if (s > maxSym) break;
            }
            int max = (2 * threshold - 1) - remaining, count;
            int v = f.peek(nb);
            if ((v & (threshold - 1)) < max) {
                count = v & (threshold - 1);
                f.pos += nb - 1;
            } else {
                count = v & (2 * threshold - 1);
                if (count >= threshold) count -= max;
                f.pos += nb;
            }
            count--;
            remaining -= Math.abs(count);
            prob[s++] = (short) count;
            prev0 = count == 0;
            while (remaining < threshold) {
                nb--;
                threshold >>= 1;
            }
        }
        if (remaining != 1) throw bad();
        used[0] = f.bytesUsed();
        return build(prob, maxSym + 1, log);
    }

    private static Fse predefined(short[] p, int log) {
        try {
            return build(p, p.length, log);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final short[] LL_DEF = { 4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1,
            -1, -1, -1, -1 };
    private static final short[] ML_DEF = { 1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1 };
    private static final short[] OF_DEF = { 1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1 };
    private static final Fse LL_T = predefined(LL_DEF, 6), ML_T = predefined(ML_DEF, 6), OF_T = predefined(OF_DEF, 5);

    private static final int[] LL_BASE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128,
            256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536 };
    private static final int[] LL_BITS = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12,
            13, 14, 15, 16 };
    private static final int[] ML_BASE = new int[53], ML_BITS = new int[53];

    static {
        for (int i = 0; i < 32; i++) ML_BASE[i] = i + 3;
        int[] b = { 35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539 };
        int[] n = { 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
        for (int i = 0; i < b.length; i++) {
            ML_BASE[32 + i] = b[i];
            ML_BITS[32 + i] = n[i];
        }
    }

    // ---------------------------------------------------------------- frame state

    private static final class Frame {
        byte[] out;
        int o;
        int[] rep = { 1, 4, 8 };
        int huffLog;
        int[] huffSym, huffBits;
        Fse ll, of, ml;
        byte[] lit = new byte[1 << 17];

        void ensure(int n) {
            if (o + n > out.length) out = Arrays.copyOf(out, Math.max(out.length * 2, o + n));
        }
    }

    /** Decompresses one or more Zstandard frames. */
    /** Decodes only the first frame (QCOW2: the end of the sector may hold leftovers). */
    static byte[] decompressFirst(byte[] in, int off, int len, int outMax) throws IOException {
        if (len < 5 || Bin.i32(in, off) != 0xFD2FB528) throw bad();
        Frame f = new Frame();
        f.out = new byte[Math.max(outMax, 1024)];
        frame(in, off + 4, off + len, f);
        return Arrays.copyOf(f.out, f.o);
    }

    static byte[] decompress(byte[] in, int off, int len, int outMax) throws IOException {
        ByteArrayOutputStream all = null;
        int i = off, end = off + len;
        byte[] single = null;
        while (i + 4 <= end) {
            int magic = Bin.i32(in, i);
            if ((magic & 0xFFFFFFF0) == 0x184D2A50) {
                i += 8 + (int) Bin.u32(in, i + 4);
                continue;
            }
            if (magic != 0xFD2FB528) {
                if (single != null || all != null) break;
                throw bad();
            }
            Frame f = new Frame();
            f.out = new byte[Math.max(outMax, 1024)];
            i = frame(in, i + 4, end, f);
            byte[] r = Arrays.copyOf(f.out, f.o);
            if (single == null && all == null) {
                single = r;
            } else {
                if (all == null) {
                    all = new ByteArrayOutputStream();
                    all.write(single, 0, single.length);
                }
                all.write(r, 0, r.length);
            }
        }
        if (all != null) return all.toByteArray();
        return single == null ? new byte[0] : single;
    }

    /** Decompresses a .zst file from a stream to another: only the window is kept in memory. */
    static void stream(InputStream in, OutputStream out) throws IOException {
        while (true) {
            int c = in.read();
            if (c < 0) return;
            byte[] m = Codecs.take(in, 3);
            int magic = c | (m[0] & 0xFF) << 8 | (m[1] & 0xFF) << 16 | m[2] << 24;
            if ((magic & 0xFFFFFFF0) == 0x184D2A50) {
                for (long n = Bin.u32(Codecs.take(in, 4), 0); n > 0; n -= Math.min(n, 65536)) Codecs.take(in, (int) Math.min(n, 65536));
                continue;
            }
            if (magic != 0xFD2FB528) throw bad();
            int d = Codecs.take(in, 1)[0] & 0xFF, sizeBytes = d >> 6 == 0 ? (d & 0x20) != 0 ? 1 : 0 : 1 << (d >> 6);
            long window = 0;
            if ((d & 0x20) == 0) {
                int w = Codecs.take(in, 1)[0] & 0xFF;
                window = 1L << 10 + (w >> 3);
                window += window / 8 * (w & 7);
            }
            int[] idBytes = { 0, 1, 2, 4 };
            byte[] id = Codecs.take(in, idBytes[d & 3]);
            if (dictId(id, 0, id.length) != 0) throw new IOException(Lang.t("Zstandard avec dictionnaire non pris en charge"));
            byte[] sz = Codecs.take(in, sizeBytes);
            if ((d & 0x20) != 0) window = dictId(sz, 0, sizeBytes) + (sizeBytes == 2 ? 256 : 0);
            if (window < 0 || window > (1L << 30)) throw new IOException(Lang.t("fenêtre Zstandard trop grande : ") + Bin.size(window));
            Frame f = new Frame();
            f.out = new byte[(int) Math.min(window + (1 << 17), 1 << 20) + (4 << 20)];
            int written = 0;
            while (true) {
                byte[] h = Codecs.take(in, 3);
                int v = (h[0] & 0xFF) | (h[1] & 0xFF) << 8 | (h[2] & 0xFF) << 16, type = v >> 1 & 3, size = v >>> 3;
                if (f.o + (1 << 18) > f.out.length && f.o > window + (1 << 20)) {
                    out.write(f.out, written, f.o - written);
                    int keep = (int) window;
                    System.arraycopy(f.out, f.o - keep, f.out, 0, keep);
                    f.o = written = keep;
                }
                if (type == 3) throw bad();
                byte[] b = Codecs.take(in, type == 1 ? 1 : size);
                if (type != 2) {
                    f.ensure(size);
                    if (type == 0) System.arraycopy(b, 0, f.out, f.o, size);
                    else Arrays.fill(f.out, f.o, f.o + size, b[0]);
                    f.o += size;
                } else {
                    try {
                        block(b, 0, size, f);
                    } catch (ArrayIndexOutOfBoundsException e) {
                        throw bad();
                    }
                }
                if ((v & 1) != 0) break;
            }
            out.write(f.out, written, f.o - written);
            if ((d & 4) != 0) Codecs.take(in, 4);
        }
    }

    private static int frame(byte[] in, int i, int end, Frame f) throws IOException {
        int fhd = in[i++] & 0xFF;
        int fcsFlag = fhd >> 6, dictFlag = fhd & 3;
        boolean single = (fhd & 0x20) != 0, checksum = (fhd & 4) != 0;
        if (!single) i++;
        int[] dictBytes = { 0, 1, 2, 4 };
        if (dictFlag != 0 && dictId(in, i, dictBytes[dictFlag]) != 0) throw new IOException(Lang.t("Zstandard avec dictionnaire non pris en charge"));
        i += dictBytes[dictFlag];
        int fcsBytes = fcsFlag == 0 ? (single ? 1 : 0) : 1 << fcsFlag;
        if (fcsBytes > 0) {
            long fcs = 0;
            for (int k = fcsBytes - 1; k >= 0; k--) fcs = (fcs << 8) | (in[i + k] & 0xFF);
            if (fcsBytes == 2) fcs += 256;
            if (fcs > 0 && fcs < (1 << 30) && fcs > f.out.length) f.out = new byte[(int) fcs];
            i += fcsBytes;
        }
        while (true) {
            if (i + 3 > end) throw bad();
            int h = (in[i] & 0xFF) | (in[i + 1] & 0xFF) << 8 | (in[i + 2] & 0xFF) << 16;
            i += 3;
            boolean last = (h & 1) != 0;
            int type = (h >> 1) & 3, size = h >>> 3;
            if (type == 0) {
                f.ensure(size);
                System.arraycopy(in, i, f.out, f.o, size);
                f.o += size;
                i += size;
            } else if (type == 1) {
                f.ensure(size);
                Arrays.fill(f.out, f.o, f.o + size, in[i]);
                f.o += size;
                i++;
            } else if (type == 2) {
                block(in, i, i + size, f);
                i += size;
            } else {
                throw bad();
            }
            if (last) break;
        }
        if (checksum) i += 4;
        return i;
    }

    private static long dictId(byte[] b, int p, int n) {
        long v = 0;
        for (int k = n - 1; k >= 0; k--) v = (v << 8) | (b[p + k] & 0xFF);
        return v;
    }

    // ---------------------------------------------------------------- compressed block

    private static void block(byte[] in, int p, int end, Frame f) throws IOException {
        int b0 = in[p] & 0xFF, type = b0 & 3, sf = (b0 >> 2) & 3;
        int regen, comp = 0, hdr;
        if (type <= 1) {
            if ((sf & 1) == 0) {
                regen = b0 >> 3;
                hdr = 1;
            } else if (sf == 1) {
                regen = (b0 >> 4) | (in[p + 1] & 0xFF) << 4;
                hdr = 2;
            } else {
                regen = (b0 >> 4) | (in[p + 1] & 0xFF) << 4 | (in[p + 2] & 0xFF) << 12;
                hdr = 3;
            }
        } else {
            int b1 = in[p + 1] & 0xFF, b2 = in[p + 2] & 0xFF;
            if (sf <= 1) {
                regen = (b0 >> 4) | (b1 & 0x3F) << 4;
                comp = (b1 >> 6) | b2 << 2;
                hdr = 3;
            } else if (sf == 2) {
                int b3 = in[p + 3] & 0xFF;
                regen = (b0 >> 4) | b1 << 4 | (b2 & 3) << 12;
                comp = (b2 >> 2) | b3 << 6;
                hdr = 4;
            } else {
                int b3 = in[p + 3] & 0xFF, b4 = in[p + 4] & 0xFF;
                regen = (b0 >> 4) | b1 << 4 | (b2 & 0x3F) << 12;
                comp = (b2 >> 6) | b3 << 2 | b4 << 10;
                hdr = 5;
            }
        }
        if (regen > f.lit.length) f.lit = new byte[regen];
        byte[] lit = f.lit;
        int q = p + hdr;
        if (type == 0) {
            System.arraycopy(in, q, lit, 0, regen);
            q += regen;
        } else if (type == 1) {
            Arrays.fill(lit, 0, regen, in[q]);
            q += 1;
        } else {
            int s = q;
            if (type == 2) s += huffTable(in, q, f);
            else if (f.huffSym == null) throw bad();
            int streamsEnd = q + comp;
            if (sf == 0) {
                huffStream(in, s, streamsEnd - s, lit, 0, regen, f);
            } else {
                int l1 = Bin.u16(in, s), l2 = Bin.u16(in, s + 2), l3 = Bin.u16(in, s + 4);
                int d = s + 6, seg = (regen + 3) / 4;
                huffStream(in, d, l1, lit, 0, seg, f);
                huffStream(in, d + l1, l2, lit, seg, seg, f);
                huffStream(in, d + l1 + l2, l3, lit, 2 * seg, seg, f);
                huffStream(in, d + l1 + l2 + l3, streamsEnd - (d + l1 + l2 + l3), lit, 3 * seg, regen - 3 * seg, f);
            }
            q = streamsEnd;
        }
        sequences(in, q, end, lit, regen, f);
    }

    private static int huffTable(byte[] in, int p, Frame f) throws IOException {
        int h = in[p] & 0xFF;
        int[] w = new int[256];
        int n, used;
        if (h < 128) {
            int[] u = new int[1];
            Fse t = readTable(in, p + 1, p + 1 + h, 255, 6, u);
            Back b = new Back(in, p + 1 + u[0], h - u[0]);
            int s1 = b.read(t.log), s2 = b.read(t.log);
            n = 0;
            while (n < 255) {
                w[n++] = t.sym[s1];
                s1 = t.base[s1] + b.read(t.bits[s1]);
                if (b.left < 0) {
                    w[n++] = t.sym[s2];
                    break;
                }
                w[n++] = t.sym[s2];
                s2 = t.base[s2] + b.read(t.bits[s2]);
                if (b.left < 0) {
                    w[n++] = t.sym[s1];
                    break;
                }
            }
            used = 1 + h;
        } else {
            n = h - 127;
            for (int k = 0; k < n; k++) {
                int v = in[p + 1 + k / 2] & 0xFF;
                w[k] = (k & 1) == 0 ? v >> 4 : v & 15;
            }
            used = 1 + (n + 1) / 2;
        }
        long sum = 0;
        for (int k = 0; k < n; k++) if (w[k] > 0) sum += 1L << (w[k] - 1);
        if (sum == 0) throw bad();
        int maxBits = 64 - Long.numberOfLeadingZeros(sum);
        long left = (1L << maxBits) - sum;
        if (Long.bitCount(left) != 1) throw bad();
        w[n++] = 63 - Long.numberOfLeadingZeros(left) + 1;
        int size = 1 << maxBits;
        int[] sym = new int[size], bits = new int[size];
        int pos = 0;
        for (int wt = 1; wt <= maxBits; wt++) {
            for (int s = 0; s < n; s++) {
                if (w[s] != wt) continue;
                int cnt = 1 << (wt - 1);
                for (int k = 0; k < cnt; k++) {
                    sym[pos] = s;
                    bits[pos] = maxBits + 1 - wt;
                    pos++;
                }
            }
        }
        if (pos != size) throw bad();
        f.huffLog = maxBits;
        f.huffSym = sym;
        f.huffBits = bits;
        return used;
    }

    private static void huffStream(byte[] in, int p, int len, byte[] out, int o, int n, Frame f) throws IOException {
        if (n == 0) return;
        Back b = new Back(in, p, len);
        int log = f.huffLog;
        for (int k = 0; k < n; k++) {
            int v = b.peekFast(log);
            out[o + k] = (byte) f.huffSym[v];
            b.left -= f.huffBits[v];
        }
    }

    private static Fse mode(int m, byte[] in, int[] p, int end, Fse def, Fse prev, int maxSym, int maxLog) throws IOException {
        switch (m) {
            case 0:
                return def;
            case 1: {
                Fse t = new Fse();
                t.rle = true;
                t.rleSym = in[p[0]++] & 0xFF;
                t.log = 0;
                return t;
            }
            case 2: {
                int[] u = new int[1];
                Fse t = readTable(in, p[0], end, maxSym, maxLog, u);
                p[0] += u[0];
                return t;
            }
            default:
                if (prev == null) throw bad();
                return prev;
        }
    }

    private static void sequences(byte[] in, int p, int end, byte[] lit, int litLen, Frame f) throws IOException {
        int n = in[p] & 0xFF;
        if (n == 0) {
            f.ensure(litLen);
            System.arraycopy(lit, 0, f.out, f.o, litLen);
            f.o += litLen;
            return;
        }
        if (n < 128) {
            p += 1;
        } else if (n < 255) {
            n = ((n - 128) << 8) + (in[p + 1] & 0xFF);
            p += 2;
        } else {
            n = (in[p + 1] & 0xFF) + ((in[p + 2] & 0xFF) << 8) + 0x7F00;
            p += 3;
        }
        int modes = in[p++] & 0xFF;
        int[] pp = { p };
        f.ll = mode(modes >> 6, in, pp, end, LL_T, f.ll, 35, 9);
        f.of = mode((modes >> 4) & 3, in, pp, end, OF_T, f.of, 31, 8);
        f.ml = mode((modes >> 2) & 3, in, pp, end, ML_T, f.ml, 52, 9);
        Back b = new Back(in, pp[0], end - pp[0]);
        Fse ll = f.ll, of = f.of, ml = f.ml;
        int sl = ll.rle ? 0 : b.read(ll.log), so = of.rle ? 0 : b.read(of.log), sm = ml.rle ? 0 : b.read(ml.log);
        int lp = 0;
        int[] rep = f.rep;
        for (int k = 0; k < n; k++) {
            int ofCode = of.rle ? of.rleSym : of.sym[so];
            int mlCode = ml.rle ? ml.rleSym : ml.sym[sm];
            int llCode = ll.rle ? ll.rleSym : ll.sym[sl];
            if (ofCode > 31 || mlCode > 52 || llCode > 35) throw bad();
            long ofVal = (1L << ofCode) + (ofCode > 0 ? readLong(b, ofCode) : 0);
            int mlen = ML_BASE[mlCode] + b.read(ML_BITS[mlCode]);
            int llen = LL_BASE[llCode] + b.read(LL_BITS[llCode]);
            int offset;
            if (ofVal > 3) {
                offset = (int) (ofVal - 3);
                rep[2] = rep[1];
                rep[1] = rep[0];
                rep[0] = offset;
            } else {
                int idx = (int) ofVal - 1 + (llen == 0 ? 1 : 0);
                if (idx == 0) {
                    offset = rep[0];
                } else {
                    offset = idx == 3 ? rep[0] - 1 : rep[idx];
                    if (idx != 1) rep[2] = rep[1];
                    rep[1] = rep[0];
                    rep[0] = offset;
                }
            }
            if (k < n - 1) {
                if (!ll.rle) sl = ll.base[sl] + b.read(ll.bits[sl]);
                if (!ml.rle) sm = ml.base[sm] + b.read(ml.bits[sm]);
                if (!of.rle) so = of.base[so] + b.read(of.bits[so]);
            }
            if (lp + llen > litLen) throw bad();
            f.ensure(llen + mlen);
            System.arraycopy(lit, lp, f.out, f.o, llen);
            lp += llen;
            f.o += llen;
            if (offset <= 0 || offset > f.o) throw bad();
            byte[] out = f.out;
            int src = f.o - offset;
            for (int m = 0; m < mlen; m++) out[f.o++] = out[src + m];
        }
        int rest = litLen - lp;
        f.ensure(rest);
        System.arraycopy(lit, lp, f.out, f.o, rest);
        f.o += rest;
    }

    private static long readLong(Back b, int n) {
        if (n <= 24) return b.read(n);
        long hi = b.read(n - 24);
        return (hi << 24) | b.read(24);
    }
}

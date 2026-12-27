package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decompressors used by the disk images and file systems: zlib, bzip2, ADC (Apple), LZVN and LZFSE (Apple),
 * LZMA, LZMA2 and XZ, LZ4, LZO1X. Zstandard is in Zstd.java.
 * Each method is given the compressed data and the expected size (or a bound) of the result.
 */
final class Codecs {
    private Codecs() { }

    static IOException bad(String what) { return new IOException(Lang.t("données compressées ") + what + Lang.t(" endommagées")); }

    // ================================================================ zlib / deflate

    /** zlib (raw = false) or raw deflate (raw = true). */
    static byte[] inflate(byte[] in, int off, int len, int outMax, boolean raw) throws IOException {
        Inflater inf = new Inflater(raw);
        try {
            inf.setInput(in, off, len);
            byte[] out = new byte[Math.max(outMax, 16)];
            int n = 0;
            while (n < out.length && !inf.finished()) {
                int k = inf.inflate(out, n, out.length - n);
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                n += k;
            }
            return n == out.length ? out : Arrays.copyOf(out, n);
        } catch (DataFormatException e) {
            throw bad("zlib");
        } finally {
            inf.end();
        }
    }

    // ================================================================ ADC (Apple Data Compression)

    static byte[] adc(byte[] in, int off, int len, int outSize) throws IOException {
        byte[] out = new byte[outSize];
        int i = off, end = off + len, o = 0;
        while (i < end && o < outSize) {
            int b = in[i] & 0xFF;
            if ((b & 0x80) != 0) {
                int n = (b & 0x7F) + 1;
                if (i + 1 + n > end || o + n > outSize) throw bad("ADC");
                System.arraycopy(in, i + 1, out, o, n);
                i += 1 + n;
                o += n;
                continue;
            }
            int n, dist;
            if ((b & 0x40) != 0) {
                if (i + 2 >= end) throw bad("ADC");
                n = (b & 0x3F) + 4;
                dist = ((in[i + 1] & 0xFF) << 8 | (in[i + 2] & 0xFF)) + 1;
                i += 3;
            } else {
                if (i + 1 >= end) throw bad("ADC");
                n = ((b & 0x3F) >> 2) + 3;
                dist = ((b & 3) << 8 | (in[i + 1] & 0xFF)) + 1;
                i += 2;
            }
            if (dist > o) throw bad("ADC");
            for (int k = 0; k < n && o < outSize; k++, o++) out[o] = out[o - dist];
        }
        return o == outSize ? out : Arrays.copyOf(out, o);
    }

    // ================================================================ bzip2

    private static final class BitIn {
        final byte[] b;
        int pos, end;
        long acc;
        int n;

        BitIn(byte[] b, int off, int len) {
            this.b = b;
            pos = off;
            end = off + len;
        }

        int bits(int k) throws IOException {
            while (n < k) {
                if (pos >= end && !more()) throw bad("bzip2");
                acc = (acc << 8) | (b[pos++] & 0xFF);
                n += 8;
            }
            n -= k;
            return (int) ((acc >>> n) & ((1L << k) - 1));
        }

        int bit() throws IOException { return bits(1); }

        /** Where the rest comes from when the array holds only a part of the data, or null. */
        InputStream src;

        boolean more() throws IOException {
            if (pos < end) return true;
            if (src == null) return false;
            int got = src.read(b, 0, b.length);
            pos = 0;
            end = Math.max(got, 0);
            return got > 0;
        }
    }

    /** The same decompression from a stream to another, block by block, whatever the size. */
    static void bzip2(InputStream in, OutputStream out) throws IOException {
        BitIn s = new BitIn(new byte[1 << 16], 0, 0);
        s.src = in;
        boolean first = true;
        ByteArrayOutputStream block = new ByteArrayOutputStream(1 << 20);
        while (s.more()) {
            int a = s.bits(8);
            // Padding is accepted after the first stream.
            if (!first && a == 0) continue;
            if (a != 'B' || s.bits(8) != 'Z' || s.bits(8) != 'h') throw bad("bzip2");
            first = false;
            int level = s.bits(8) - '0';
            if (level < 1 || level > 9) throw bad("bzip2");
            int[] tt = new int[level * 100000];
            while (true) {
                long magic = (long) s.bits(24) << 24 | s.bits(24);
                int crc = s.bits(16) << 16 | s.bits(16);
                if (magic == 0x177245385090L) break;
                if (magic != 0x314159265359L) throw bad("bzip2");
                bzBlock(s, tt, block);
                byte[] b = block.toByteArray();
                if (bzCrc(b) != crc) throw bad("bzip2");
                out.write(b);
                block.reset();
            }
            s.n -= s.n % 8;
        }
    }

    private static final int[] BZ_CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c = i << 24;
            for (int k = 0; k < 8; k++) c = c < 0 ? c << 1 ^ 0x04C11DB7 : c << 1;
            BZ_CRC[i] = c;
        }
    }

    private static int bzCrc(byte[] b) {
        int c = -1;
        for (byte x : b) c = c << 8 ^ BZ_CRC[(c >>> 24 ^ x) & 0xFF];
        return ~c;
    }

    /** One or more bzip2 streams placed end to end. */
    static byte[] bzip2(byte[] in, int off, int len, int outMax) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(outMax, 1024));
        BitIn s = new BitIn(in, off, len);
        while (s.pos < s.end && out.size() < outMax) {
            if (s.end - s.pos < 4) break;
            if (s.bits(8) != 'B' || s.bits(8) != 'Z' || s.bits(8) != 'h') throw bad("bzip2");
            int level = s.bits(8) - '0';
            if (level < 1 || level > 9) throw bad("bzip2");
            int[] tt = new int[level * 100000];
            while (true) {
                long magic = (long) s.bits(24) << 24 | s.bits(24);
                s.bits(32);
                if (magic == 0x177245385090L) break;
                if (magic != 0x314159265359L) throw bad("bzip2");
                bzBlock(s, tt, out);
            }
            s.n -= s.n % 8; // end of the stream aligned on a byte
        }
        return out.toByteArray();
    }

    private static void bzBlock(BitIn s, int[] tt, ByteArrayOutputStream out) throws IOException {
        if (s.bit() != 0) throw new IOException(Lang.t("bzip2 « randomisé » non pris en charge"));
        int origPtr = s.bits(24);
        int used = s.bits(16);
        int[] seq = new int[256];
        int nInUse = 0;
        for (int i = 0; i < 16; i++) {
            if ((used & (0x8000 >> i)) == 0) continue;
            int w = s.bits(16);
            for (int j = 0; j < 16; j++) if ((w & (0x8000 >> j)) != 0) seq[nInUse++] = i * 16 + j;
        }
        if (nInUse == 0) throw bad("bzip2");
        int alpha = nInUse + 2;
        int nGroups = s.bits(3), nSel = s.bits(15);
        if (nGroups < 2 || nGroups > 6 || nSel < 1) throw bad("bzip2");
        byte[] mtfSel = new byte[nSel];
        for (int i = 0; i < nSel; i++) {
            int j = 0;
            while (s.bit() == 1) if (++j >= nGroups) throw bad("bzip2");
            mtfSel[i] = (byte) j;
        }
        byte[] pos = new byte[nGroups];
        for (int i = 0; i < nGroups; i++) pos[i] = (byte) i;
        byte[] sel = new byte[nSel];
        for (int i = 0; i < nSel; i++) {
            int v = mtfSel[i];
            byte t = pos[v];
            System.arraycopy(pos, 0, pos, 1, v);
            pos[0] = t;
            sel[i] = t;
        }
        int[][] limit = new int[nGroups][25], base = new int[nGroups][25], perm = new int[nGroups][alpha];
        int[] minLen = new int[nGroups];
        for (int g = 0; g < nGroups; g++) {
            int[] len = new int[alpha];
            int c = s.bits(5);
            for (int i = 0; i < alpha; i++) {
                while (true) {
                    if (c < 1 || c > 20) throw bad("bzip2");
                    if (s.bit() == 0) break;
                    c += s.bit() == 0 ? 1 : -1;
                }
                len[i] = c;
            }
            int mn = 32, mx = 0;
            for (int l : len) {
                mn = Math.min(mn, l);
                mx = Math.max(mx, l);
            }
            minLen[g] = mn;
            int pp = 0;
            for (int l = mn; l <= mx; l++) for (int i = 0; i < alpha; i++) if (len[i] == l) perm[g][pp++] = i;
            int[] count = new int[25];
            for (int l : len) count[l]++;
            int code = 0, idx = 0;
            for (int l = mn; l <= 20; l++) {
                base[g][l] = idx - code;
                code += count[l];
                idx += count[l];
                limit[g][l] = code - 1;
                code <<= 1;
            }
            for (int l = mx + 1; l < 25; l++) limit[g][l] = Integer.MAX_VALUE;
        }
        int[] mtf = new int[256];
        for (int i = 0; i < 256; i++) mtf[i] = i;
        int[] unzftab = new int[256];
        int n = 0, groupPos = 0, groupNo = -1, eob = nInUse + 1;
        int runLen = 0, runBit = 1;
        while (true) {
            if (groupPos == 0) {
                if (++groupNo >= nSel) throw bad("bzip2");
                groupPos = 50;
            }
            groupPos--;
            int g = sel[groupNo];
            int l = minLen[g], v = s.bits(l);
            while (l <= 20 && v > limit[g][l]) {
                l++;
                v = (v << 1) | s.bit();
            }
            if (l > 20) throw bad("bzip2");
            int sym = perm[g][v + base[g][l]];
            if (sym <= 1) {
                runLen += (sym + 1) * runBit;
                runBit <<= 1;
                if (runLen > tt.length) throw bad("bzip2");
                continue;
            }
            if (runLen > 0) {
                int b = seq[mtf[0]];
                if (n + runLen > tt.length) throw bad("bzip2");
                unzftab[b] += runLen;
                while (runLen-- > 0) tt[n++] = b;
                runLen = 0;
                runBit = 1;
            }
            if (sym == eob) break;
            int k = sym - 1, t = mtf[k];
            System.arraycopy(mtf, 0, mtf, 1, k);
            mtf[0] = t;
            int b = seq[t];
            if (n >= tt.length) throw bad("bzip2");
            unzftab[b]++;
            tt[n++] = b;
        }
        if (origPtr >= n) throw bad("bzip2");
        int[] cftab = new int[257];
        for (int i = 0; i < 256; i++) cftab[i + 1] = cftab[i] + unzftab[i];
        for (int i = 0; i < n; i++) {
            int b = tt[i] & 0xFF;
            tt[cftab[b]++] |= i << 8;
        }
        int tPos = tt[origPtr] >> 8;
        int last = -1, rep = 0;
        byte[] buf = new byte[4096];
        int bp = 0;
        for (int i = 0; i < n; i++) {
            tPos = tt[tPos];
            int b = tPos & 0xFF;
            tPos >>= 8;
            if (rep == 4) {
                for (int k = 0; k < b; k++) {
                    if (bp == buf.length) { out.write(buf, 0, bp); bp = 0; }
                    buf[bp++] = (byte) last;
                }
                rep = 0;
                last = -1;
                continue;
            }
            if (b == last) rep++;
            else { rep = 1; last = b; }
            if (bp == buf.length) { out.write(buf, 0, bp); bp = 0; }
            buf[bp++] = (byte) b;
        }
        out.write(buf, 0, bp);
    }

    // ================================================================ LZVN (Apple)

    /** Decodes an LZVN stream into out[0..outSize). Returns the number of bytes produced. */
    static int lzvn(byte[] in, int off, int len, byte[] out, int outOff, int outSize) throws IOException {
        int i = off, end = off + len, o = outOff, oEnd = outOff + outSize;
        int d = 0;
        while (i < end) {
            int op = in[i] & 0xFF, L = 0, M = 0;
            boolean match = true;
            if (op >= 0xF0) { // match only, previous distance
                if (op == 0xF0) { M = (in[i + 1] & 0xFF) + 16; i += 2; } else { M = op & 0xF; i++; }
                L = 0;
            } else if (op >= 0xE0) { // literals only
                if (op == 0xE0) { L = (in[i + 1] & 0xFF) + 16; i += 2; } else { L = op & 0xF; i++; }
                match = false;
            } else if (op >= 0xD0 || (op >= 0x70 && op < 0x80)) {
                throw bad("LZVN");
            } else if (op >= 0xA0 && op < 0xC0) { // medium distance
                int b1 = in[i + 1] & 0xFF, b2 = in[i + 2] & 0xFF;
                L = (op >> 3) & 3;
                M = ((op & 7) << 2 | (b1 & 3)) + 3;
                d = (b1 >> 2) | (b2 << 6);
                i += 3;
            } else {
                int low = op & 7;
                if (op < 0x20 && low == 6) {
                    if (op == 0x06) break; // end of the stream
                    if (op == 0x0E || op == 0x16) { i++; continue; } // nothing
                    throw bad("LZVN");
                }
                L = op >> 6;
                M = ((op >> 3) & 7) + 3;
                if (low == 6) {
                    i++;
                } else if (low == 7) {
                    d = (in[i + 1] & 0xFF) | (in[i + 2] & 0xFF) << 8;
                    i += 3;
                } else {
                    d = low << 8 | (in[i + 1] & 0xFF);
                    i += 2;
                }
            }
            if (L > 0) {
                if (i + L > end) throw bad("LZVN");
                int n = Math.min(L, oEnd - o);
                System.arraycopy(in, i, out, o, n);
                i += L;
                o += n;
            }
            if (match && M > 0) {
                if (d <= 0 || d > o - outOff) throw bad("LZVN");
                for (int k = 0; k < M && o < oEnd; k++, o++) out[o] = out[o - d];
            }
            if (o >= oEnd) break;
        }
        return o - outOff;
    }

    // ================================================================ LZFSE (Apple)

    private static final int[] L_EXTRA = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 3, 5, 8 };
    private static final int[] L_BASE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 20, 28, 60 };
    private static final int[] M_EXTRA = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, 5, 8, 11 };
    private static final int[] M_BASE = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 24, 56, 312 };
    private static final int[] D_EXTRA = new int[64], D_BASE = new int[64];

    static {
        int v = 0;
        for (int i = 0; i < 64; i++) {
            D_EXTRA[i] = i < 4 ? 0 : (i - 4) / 4 + 1;
            if (i < 4) D_EXTRA[i] = 0;
            D_BASE[i] = v;
            v += 1 << D_EXTRA[i];
        }
    }

    private static final byte[] FREQ_NBITS = { 2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14, 2, 3, 2, 5, 2, 3, 2, 8, 2, 3, 2, 5, 2, 3, 2, 14 };
    private static final byte[] FREQ_VALUE = { 0, 2, 1, 4, 0, 3, 1, -1, 0, 2, 1, 5, 0, 3, 1, -1, 0, 2, 1, 6, 0, 3, 1, -1, 0, 2, 1, 7, 0, 3, 1, -1 };

    /** A bit stream read backwards, like fse_in_stream64. */
    private static final class FseIn {
        final byte[] b;
        final int start;
        int p;
        long acc;
        int n;

        FseIn(byte[] b, int start, int end, int bits) throws IOException {
            this.b = b;
            this.start = start;
            p = end;
            if (bits != 0) {
                if (p - 8 < start) throw bad("LZFSE");
                p -= 8;
                acc = le64(b, p);
                n = bits + 64;
            } else {
                if (p - 7 < start) throw bad("LZFSE");
                p -= 7;
                acc = le64n(b, p, 7);
                n = 56;
            }
            if (n < 56 || n >= 64 || (acc >>> n) != 0) throw bad("LZFSE");
        }

        void flush() throws IOException {
            int k = (63 - n) & -8;
            if (k == 0) return;
            int q = p - (k >> 3);
            if (q < start) throw bad("LZFSE");
            p = q;
            long in = le64n(b, q, 8);
            acc = (acc << k) | (in & ((1L << k) - 1));
            n += k;
        }

        long pull(int k) {
            n -= k;
            long r = acc >>> n;
            acc &= n == 0 ? 0 : (n >= 64 ? -1L : (1L << n) - 1);
            return r;
        }
    }

    private static long le64(byte[] b, int o) { return le64n(b, o, 8); }

    private static long le64n(byte[] b, int o, int n) {
        long v = 0;
        for (int i = n - 1; i >= 0; i--) v = (v << 8) | (o + i < b.length ? b[o + i] & 0xFF : 0);
        return v;
    }

    /** FSE decode table for the literals: symbol, number of bits, delta. */
    private static int[][] fseTable(int nstates, int[] freq, int from, int nsym) throws IOException {
        int[] k = new int[nstates], sym = new int[nstates], delta = new int[nstates];
        int nclz = Integer.numberOfLeadingZeros(nstates), sum = 0, t = 0;
        for (int i = 0; i < nsym; i++) {
            int f = freq[from + i];
            if (f == 0) continue;
            sum += f;
            if (sum > nstates) throw bad("LZFSE");
            int kk = Integer.numberOfLeadingZeros(f) - nclz;
            int j0 = ((2 * nstates) >> kk) - f;
            for (int j = 0; j < f; j++) {
                sym[t] = i;
                if (j < j0) {
                    k[t] = kk;
                    delta[t] = ((f + j) << kk) - nstates;
                } else {
                    k[t] = kk - 1;
                    delta[t] = (j - j0) << (kk - 1);
                }
                t++;
            }
        }
        return new int[][] { k, sym, delta };
    }

    /** FSE decode table for the L, M, D values: total bits, value bits, delta, base. */
    private static int[][] valueTable(int nstates, int[] freq, int from, int nsym, int[] vbits, int[] vbase) throws IOException {
        int[][] t = fseTable(nstates, freq, from, nsym);
        int[] total = new int[nstates], vb = new int[nstates], base = new int[nstates];
        for (int s = 0; s < nstates; s++) {
            int sy = t[1][s];
            vb[s] = vbits[sy];
            base[s] = vbase[sy];
            total[s] = t[0][s] + vb[s];
        }
        return new int[][] { total, vb, t[2], base };
    }

    /** Decodes LZFSE blocks (bvx-, bvxn, bvx2) up to the end marker. */
    static byte[] lzfse(byte[] in, int off, int len, int outMax) throws IOException {
        byte[] out = new byte[outMax];
        int i = off, end = off + len, o = 0;
        while (i + 4 <= end) {
            int magic = Bin.i32(in, i);
            if (magic == 0x24787662) break; // bvx$
            int raw = (int) Bin.u32(in, i + 4);
            if (o + raw > out.length) out = Arrays.copyOf(out, o + raw);
            if (magic == 0x2D787662) { // bvx-: uncompressed
                System.arraycopy(in, i + 8, out, o, raw);
                i += 8 + raw;
                o += raw;
            } else if (magic == 0x6E787662) { // bvxn: LZVN
                int payload = (int) Bin.u32(in, i + 8);
                lzvn(in, i + 12, payload, out, o, raw);
                i += 12 + payload;
                o += raw;
            } else if (magic == 0x32787662) { // bvx2
                i = lzfseBlock(in, i, end, out, o, raw);
                o += raw;
            } else {
                throw new IOException(Lang.t("bloc LZFSE de type inconnu"));
            }
        }
        return o == out.length ? out : Arrays.copyOf(out, o);
    }

    private static int lzfseBlock(byte[] in, int h, int end, byte[] out, int o, int raw) throws IOException {
        long f0 = le64(in, h + 8), f1 = le64(in, h + 16), f2 = le64(in, h + 24);
        int nLiterals = (int) (f0 & 0xFFFFF), nLitPayload = (int) ((f0 >>> 20) & 0xFFFFF);
        int nMatches = (int) ((f0 >>> 40) & 0xFFFFF), litBits = (int) ((f0 >>> 60) & 7) - 7;
        int[] litState = { (int) (f1 & 0x3FF), (int) ((f1 >>> 10) & 0x3FF), (int) ((f1 >>> 20) & 0x3FF), (int) ((f1 >>> 30) & 0x3FF) };
        int nLmdPayload = (int) ((f1 >>> 40) & 0xFFFFF), lmdBits = (int) ((f1 >>> 60) & 7) - 7;
        int headerSize = (int) (f2 & 0xFFFFFFFFL);
        int lState = (int) ((f2 >>> 32) & 0x3FF), mState = (int) ((f2 >>> 42) & 0x3FF), dState = (int) ((f2 >>> 52) & 0x3FF);
        int[] freq = new int[360];
        int p = h + 32, pe = h + headerSize;
        long acc = 0;
        int nb = 0;
        for (int k = 0; k < 360; k++) {
            while (p < pe && nb + 8 <= 32) {
                acc |= (long) (in[p++] & 0xFF) << nb;
                nb += 8;
            }
            int b = (int) (acc & 31), bits = FREQ_NBITS[b], v;
            if (bits == 8) v = 8 + (int) ((acc >>> 4) & 0xF);
            else if (bits == 14) v = 24 + (int) ((acc >>> 4) & 0x3FF);
            else v = FREQ_VALUE[b];
            if (bits > nb) throw bad("LZFSE");
            freq[k] = v;
            acc >>>= bits;
            nb -= bits;
        }
        int[][] lt = valueTable(64, freq, 0, 20, L_EXTRA, L_BASE);
        int[][] mt = valueTable(64, freq, 20, 20, M_EXTRA, M_BASE);
        int[][] dt = valueTable(256, freq, 40, 64, D_EXTRA, D_BASE);
        int[][] lit = fseTable(1024, freq, 104, 256);
        int payload = h + headerSize;
        byte[] literals = new byte[nLiterals + 64];
        // The last reloads may read, before the start of the stream, bytes of which no bit is used:
        // the bound is therefore the start of the block.
        FseIn s = new FseIn(in, h, payload + nLitPayload, litBits);
        for (int k = 0; k < nLiterals; k += 4) {
            s.flush();
            for (int q = 0; q < 4; q++) {
                int st = litState[q];
                literals[k + q] = (byte) lit[1][st];
                litState[q] = lit[2][st] + (int) s.pull(lit[0][st]);
            }
        }
        int lmd = payload + nLitPayload;
        FseIn m = new FseIn(in, h, lmd + nLmdPayload, lmdBits);
        int lp = 0, d = -1, oEnd = o + raw;
        for (int k = 0; k < nMatches; k++) {
            m.flush();
            long bits = m.pull(lt[0][lState]);
            int L = lt[3][lState] + (int) (bits & ((1L << lt[1][lState]) - 1));
            lState = lt[2][lState] + (int) (bits >>> lt[1][lState]);
            bits = m.pull(mt[0][mState]);
            int M = mt[3][mState] + (int) (bits & ((1L << mt[1][mState]) - 1));
            mState = mt[2][mState] + (int) (bits >>> mt[1][mState]);
            bits = m.pull(dt[0][dState]);
            int D = dt[3][dState] + (int) (bits & ((1L << dt[1][dState]) - 1));
            dState = dt[2][dState] + (int) (bits >>> dt[1][dState]);
            if (D != 0) d = D;
            if (o + L + M > oEnd || lp + L > nLiterals) throw bad("LZFSE");
            System.arraycopy(literals, lp, out, o, L);
            lp += L;
            o += L;
            if (M > 0) {
                if (d <= 0 || o - d < 0) throw bad("LZFSE");
                for (int q = 0; q < M; q++, o++) out[o] = out[o - d];
            }
        }
        return lmd + nLmdPayload;
    }

    // ================================================================ LZ4

    /** A raw LZ4 block (no frame header). */
    static int lz4(byte[] in, int off, int len, byte[] out, int outOff, int outSize) throws IOException {
        int i = off, end = off + len, o = outOff, oEnd = outOff + outSize;
        while (i < end) {
            int tok = in[i++] & 0xFF;
            int L = tok >>> 4;
            if (L == 15) {
                int b;
                do {
                    b = in[i++] & 0xFF;
                    L += b;
                } while (b == 255);
            }
            if (i + L > end || o + L > oEnd) throw bad("LZ4");
            System.arraycopy(in, i, out, o, L);
            i += L;
            o += L;
            if (i >= end) break;
            int d = (in[i] & 0xFF) | (in[i + 1] & 0xFF) << 8;
            i += 2;
            int M = tok & 15;
            if (M == 15) {
                int b;
                do {
                    b = in[i++] & 0xFF;
                    M += b;
                } while (b == 255);
            }
            M += 4;
            if (d == 0 || o - d < outOff || o + M > oEnd) throw bad("LZ4");
            for (int k = 0; k < M; k++, o++) out[o] = out[o - d];
        }
        return o - outOff;
    }

    /** An LZ4 frame (signature 0x184D2204), blocks compressed or not. */
    static byte[] lz4Frame(byte[] in, int off, int len, int outMax) throws IOException {
        if (Bin.i32(in, off) != 0x184D2204) return Arrays.copyOf(in, 0);
        int flg = in[off + 4] & 0xFF, bd = in[off + 5] & 0xFF;
        int i = off + 6 + ((flg & 8) != 0 ? 8 : 0) + ((flg & 1) != 0 ? 4 : 0) + 1;
        int maxBlock = 1 << (8 + 2 * ((bd >> 4) & 7));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[maxBlock];
        while (i + 4 <= off + len) {
            long size = Bin.u32(in, i);
            i += 4;
            if (size == 0) break;
            boolean plain = (size & 0x80000000L) != 0;
            int n = (int) (size & 0x7FFFFFFF);
            if (plain) out.write(in, i, n);
            else out.write(buf, 0, lz4(in, i, n, buf, 0, buf.length));
            i += n + ((flg & 0x10) != 0 ? 4 : 0);
        }
        return out.toByteArray();
    }

    // ================================================================ LZO1X

    static int lzo1x(byte[] in, int off, int len, byte[] out, int outOff, int outSize) throws IOException {
        int ip = off, end = off + len, op = outOff, oEnd = outOff + outSize;
        int state = 0;
        // The kernel's "LZO-RLE" variant starts with 17 and a version number, and has a code for runs of zeros.
        boolean runs = len >= 5 && in[ip] == 17 && in[ip + 1] != 0;
        if (len >= 5 && in[ip] == 17) ip += 2;
        int t = in[ip] & 0xFF;
        if (t > 17) {
            ip++;
            t -= 17;
            if (op + t > oEnd || ip + t > end) throw bad("LZO");
            System.arraycopy(in, ip, out, op, t);
            ip += t;
            op += t;
            state = t < 4 ? t : 4;
        }
        while (true) {
            if (ip >= end) throw bad("LZO");
            t = in[ip++] & 0xFF;
            int mPos, mLen;
            if (t < 16) {
                if (state == 0) {
                    if (t == 0) {
                        while (in[ip] == 0) {
                            t += 255;
                            ip++;
                        }
                        t += 15 + (in[ip++] & 0xFF);
                    }
                    t += 3;
                    if (op + t > oEnd || ip + t > end) throw bad("LZO");
                    System.arraycopy(in, ip, out, op, t);
                    ip += t;
                    op += t;
                    state = 4;
                    continue;
                } else if (state < 4) {
                    mLen = 2;
                    mPos = op - 1 - (t >> 2) - ((in[ip++] & 0xFF) << 2);
                } else {
                    mLen = 3;
                    mPos = op - 1 - 0x800 - (t >> 2) - ((in[ip++] & 0xFF) << 2);
                }
            } else if (t >= 64) {
                mLen = (t >> 5) + 1;
                mPos = op - 1 - ((t >> 2) & 7) - ((in[ip++] & 0xFF) << 3);
            } else if (t >= 32) {
                mLen = t & 31;
                if (mLen == 0) {
                    while (in[ip] == 0) {
                        mLen += 255;
                        ip++;
                    }
                    mLen += 31 + (in[ip++] & 0xFF);
                }
                mLen += 2;
                int w = (in[ip] & 0xFF) | (in[ip + 1] & 0xFF) << 8;
                ip += 2;
                mPos = op - 1 - (w >> 2);
                t = w;
            } else if (runs && (t & 0xF8) == 0x18 && (in[ip] & 0xFC) == 0xFC && in[ip + 1] == -1) {
                int zeros = (t & 7 | (in[ip + 2] & 0xFF) << 3) + 4;
                t = in[ip];
                ip += 3;
                if (op + zeros > oEnd) throw bad("LZO");
                Arrays.fill(out, op, op + zeros, (byte) 0);
                op += zeros;
                mLen = 0;
                mPos = op;
            } else {
                mLen = t & 7;
                if (mLen == 0) {
                    while (in[ip] == 0) {
                        mLen += 255;
                        ip++;
                    }
                    mLen += 7 + (in[ip++] & 0xFF);
                }
                mLen += 2;
                int w = (in[ip] & 0xFF) | (in[ip + 1] & 0xFF) << 8;
                ip += 2;
                mPos = op - ((t & 8) << 11) - (w >> 2);
                if (mPos == op) break; // end
                mPos -= 0x4000;
                t = w;
            }
            if (mPos < outOff || op + mLen > oEnd) throw bad("LZO");
            for (int k = 0; k < mLen; k++) out[op++] = out[mPos++];
            // number of literals that follow: the low 2 bits of the first distance byte
            int lit = t & 3;
            state = lit;
            if (lit > 0) {
                if (op + lit > oEnd || ip + lit > end) throw bad("LZO");
                System.arraycopy(in, ip, out, op, lit);
                ip += lit;
                op += lit;
            }
        }
        return op - outOff;
    }

    // ================================================================ LZMA, LZMA2, XZ

    private static final class Range {
        final byte[] b;
        int p;
        final int end;
        int range = -1, code;

        Range(byte[] b, int p, int end) throws IOException {
            this.b = b;
            this.end = end;
            if (b[p] != 0) throw bad("LZMA");
            this.p = p + 1;
            for (int i = 0; i < 4; i++) code = (code << 8) | next();
        }

        int next() throws IOException {
            if (p >= end) throw bad("LZMA");
            return b[p++] & 0xFF;
        }

        void norm() throws IOException {
            if ((range & 0xFF000000) == 0) {
                range <<= 8;
                code = (code << 8) | next();
            }
        }

        int bit(short[] probs, int i) throws IOException {
            norm();
            int pr = probs[i], bound = (range >>> 11) * pr;
            if (Integer.compareUnsigned(code, bound) < 0) {
                range = bound;
                probs[i] = (short) (pr + ((2048 - pr) >>> 5));
                return 0;
            }
            range -= bound;
            code -= bound;
            probs[i] = (short) (pr - (pr >>> 5));
            return 1;
        }

        int tree(short[] probs, int off, int bits) throws IOException {
            int m = 1;
            for (int i = 0; i < bits; i++) m = (m << 1) | bit(probs, off + m);
            return m - (1 << bits);
        }

        int reverse(short[] probs, int off, int bits) throws IOException {
            int m = 1, r = 0;
            for (int i = 0; i < bits; i++) {
                int b = bit(probs, off + m);
                m = (m << 1) | b;
                r |= b << i;
            }
            return r;
        }

        int direct(int bits) throws IOException {
            int r = 0;
            for (int i = 0; i < bits; i++) {
                norm();
                range >>>= 1;
                int t = (code - range) >>> 31;
                code -= range & (t - 1);
                r = (r << 1) | (1 - t);
            }
            return r;
        }
    }

    /** LZMA decoder, reusable from one LZMA2 chunk to the next. */
    private static final class Lzma {
        int lc, lp, pb;
        short[] literal, isMatch, isRep, isRep0, isRep1, isRep2, isRep0Long, posSlot, posSpecial, align;
        short[] lenChoice = new short[2], repLenChoice = new short[2];
        short[] lenLow, lenMid, lenHigh, repLow, repMid, repHigh;
        int state, rep0, rep1, rep2, rep3;
        final byte[] out;
        int pos, start;

        Lzma(byte[] out, int start) {
            this.out = out;
            this.start = start;
            pos = start;
        }

        void props(int p) throws IOException {
            if (p > 224) throw bad("LZMA");
            lc = p % 9;
            p /= 9;
            lp = p % 5;
            pb = p / 5;
        }

        void reset() {
            literal = fill(0x300 << (lc + lp));
            isMatch = fill(192);
            isRep = fill(12);
            isRep0 = fill(12);
            isRep1 = fill(12);
            isRep2 = fill(12);
            isRep0Long = fill(192);
            posSlot = fill(256);
            posSpecial = fill(115);
            align = fill(16);
            lenChoice = fill(2);
            repLenChoice = fill(2);
            lenLow = fill(256);
            lenMid = fill(256);
            lenHigh = fill(256);
            repLow = fill(256);
            repMid = fill(256);
            repHigh = fill(256);
            state = 0;
            rep0 = rep1 = rep2 = rep3 = 0;
        }

        static short[] fill(int n) {
            short[] s = new short[n];
            Arrays.fill(s, (short) 1024);
            return s;
        }

        int len(Range r, short[] choice, short[] low, short[] mid, short[] high, int ps) throws IOException {
            if (r.bit(choice, 0) == 0) return r.tree(low, ps << 3, 3);
            if (r.bit(choice, 1) == 0) return 8 + r.tree(mid, ps << 3, 3);
            return 16 + r.tree(high, 0, 8);
        }

        /** Decodes until it has produced outLimit bytes (or the end marker). */
        void decode(Range r, int outLimit) throws IOException {
            int pbMask = (1 << pb) - 1, lpMask = (1 << lp) - 1;
            while (pos < outLimit) {
                int ps = (pos - start) & pbMask;
                if (r.bit(isMatch, (state << 4) + ps) == 0) {
                    int prev = pos > start ? out[pos - 1] & 0xFF : 0;
                    int base = 0x300 * ((((pos - start) & lpMask) << lc) + (prev >> (8 - lc)));
                    int sym = 1;
                    if (state >= 7) {
                        int mb = out[pos - rep0 - 1] & 0xFF;
                        while (sym < 0x100) {
                            int bitM = (mb >> 7) & 1;
                            mb <<= 1;
                            int b = r.bit(literal, base + ((1 + bitM) << 8) + sym);
                            sym = (sym << 1) | b;
                            if (b != bitM) break;
                        }
                    }
                    while (sym < 0x100) sym = (sym << 1) | r.bit(literal, base + sym);
                    out[pos++] = (byte) sym;
                    state = state < 4 ? 0 : state < 10 ? state - 3 : state - 6;
                    continue;
                }
                int len;
                if (r.bit(isRep, state) == 1) {
                    if (pos == start) throw bad("LZMA");
                    if (r.bit(isRep0, state) == 0) {
                        if (r.bit(isRep0Long, (state << 4) + ps) == 0) {
                            state = state < 7 ? 9 : 11;
                            out[pos] = out[pos - rep0 - 1];
                            pos++;
                            continue;
                        }
                    } else {
                        int d;
                        if (r.bit(isRep1, state) == 0) {
                            d = rep1;
                        } else {
                            if (r.bit(isRep2, state) == 0) {
                                d = rep2;
                            } else {
                                d = rep3;
                                rep3 = rep2;
                            }
                            rep2 = rep1;
                        }
                        rep1 = rep0;
                        rep0 = d;
                    }
                    len = len(r, repLenChoice, repLow, repMid, repHigh, ps);
                    state = state < 7 ? 8 : 11;
                } else {
                    rep3 = rep2;
                    rep2 = rep1;
                    rep1 = rep0;
                    len = len(r, lenChoice, lenLow, lenMid, lenHigh, ps);
                    state = state < 7 ? 7 : 10;
                    int lenState = Math.min(len, 3);
                    int slot = r.tree(posSlot, lenState << 6, 6);
                    if (slot < 4) {
                        rep0 = slot;
                    } else {
                        int bits = (slot >> 1) - 1;
                        int dist = (2 | (slot & 1)) << bits;
                        if (slot < 14) {
                            dist += r.reverse(posSpecial, dist - slot, bits);
                        } else {
                            dist += r.direct(bits - 4) << 4;
                            dist += r.reverse(align, 0, 4);
                        }
                        rep0 = dist;
                        if (rep0 == -1) return; // end marker
                    }
                }
                len += 2;
                if (rep0 >= pos - start || rep0 < 0) throw bad("LZMA");
                for (int k = 0; k < len && pos < outLimit; k++, pos++) out[pos] = out[pos - rep0 - 1];
            }
        }
    }

    /** .lzma format ("lzma alone"): properties, dictionary, size, then the stream. */
    static byte[] lzmaAlone(byte[] in, int off, int len, int outMax) throws IOException {
        long size = Bin.u64(in, off + 5);
        int n = size == -1L || size > outMax ? outMax : (int) size;
        byte[] out = new byte[n];
        Lzma l = new Lzma(out, 0);
        l.props(in[off] & 0xFF);
        l.reset();
        l.decode(new Range(in, off + 13, off + len), n);
        return l.pos == n ? out : Arrays.copyOf(out, l.pos);
    }

    /** A raw LZMA stream with its properties given separately (squashfs, 7-Zip LZMA). */
    static int lzmaRaw(byte[] in, int off, int len, int props, byte[] out, int outOff, int outSize) throws IOException {
        Lzma l = new Lzma(out, outOff);
        l.props(props);
        l.reset();
        l.decode(new Range(in, off, off + len), outOff + outSize);
        return l.pos - outOff;
    }

    /** LZMA2 chunks. Returns the number of bytes produced. */
    static int lzma2(byte[] in, int off, int len, byte[] out, int outOff, int outSize) throws IOException {
        int i = off, end = off + len, o = outOff;
        Lzma l = new Lzma(out, outOff);
        boolean init = false;
        while (i < end) {
            int c = in[i++] & 0xFF;
            if (c == 0) break;
            if (c == 1 || c == 2) {
                int n = ((in[i] & 0xFF) << 8 | (in[i + 1] & 0xFF)) + 1;
                i += 2;
                if (o + n > outOff + outSize) throw bad("LZMA2");
                System.arraycopy(in, i, out, o, n);
                i += n;
                o += n;
                l.pos = o;
                continue;
            }
            if (c < 0x80) throw bad("LZMA2");
            int usize = ((c & 0x1F) << 16 | (in[i] & 0xFF) << 8 | (in[i + 1] & 0xFF)) + 1;
            int csize = ((in[i + 2] & 0xFF) << 8 | (in[i + 3] & 0xFF)) + 1;
            i += 4;
            int reset = (c >> 5) & 3;
            if (reset >= 2) {
                l.props(in[i++] & 0xFF);
                init = true;
            }
            if (!init) throw bad("LZMA2");
            if (reset >= 1) l.reset();
            else l.state = l.state; // state kept
            if (o + usize > outOff + outSize) throw bad("LZMA2");
            l.pos = o;
            l.decode(new Range(in, i, i + csize), o + usize);
            o += usize;
            i += csize;
        }
        return o - outOff;
    }

    /** The next n bytes of a stream, all of them. */
    static byte[] take(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int k = in.read(b, got, n - got);
            if (k < 0) throw new IOException(Lang.t("fichier compressé incomplet"));
            got += k;
        }
        return b;
    }

    /** An .xz file read from a stream: only the window (the "dictionary") is kept in memory. */
    static void xz(InputStream in, OutputStream out) throws IOException {
        byte[] head = take(in, 12);
        while (true) {
            if ((head[0] & 0xFF) != 0xFD || head[1] != '7' || head[2] != 'z' || head[3] != 'X' || head[4] != 'Z') throw bad("XZ");
            int check = head[7] & 0x0F, checkSize = check == 0 ? 0 : 4 << (check - 1) / 3;
            long blocks = 0;
            int first;
            while ((first = take(in, 1)[0] & 0xFF) != 0) {
                byte[] h = take(in, (first + 1) * 4 - 1);
                int flags = h[0] & 0xFF, p = 1, dict = 0;
                if ((flags & 0x40) != 0) p += (int) xzVar(h, p)[1];
                if ((flags & 0x80) != 0) p += (int) xzVar(h, p)[1];
                for (int f = 0; f <= (flags & 3); f++) {
                    long[] id = xzVar(h, p);
                    p += (int) id[1];
                    long[] ps = xzVar(h, p);
                    p += (int) ps[1];
                    if (id[0] != 0x21) throw new IOException(Lang.t("filtre XZ non pris en charge (") + id[0] + ")");
                    int d = h[p] & 0x3F;
                    dict = d >= 40 ? Integer.MAX_VALUE : (2 | d & 1) << d / 2 + 11;
                    p += (int) ps[0];
                }
                Checked c = new Checked(out, check);
                long read = lzma2(in, c, dict);
                take(in, (int) (4 - read % 4) % 4);
                byte[] sum = take(in, checkSize);
                if (!c.right(sum)) throw bad("XZ");
                blocks++;
            }
            // The index at the end of the stream, then its footer: only their size matters here.
            long[] size = { 1 };
            if (xzVar(in, size) != blocks) throw bad("XZ");
            for (long i = 0; i < 2 * blocks; i++) xzVar(in, size);
            take(in, (int) (4 - size[0] % 4) % 4 + 4 + 12);
            // Another stream may follow, after padding by groups of four zeros.
            int c;
            do {
                byte[] four = new byte[4];
                c = in.read();
                if (c < 0) return;
                four[0] = (byte) c;
                System.arraycopy(take(in, 3), 0, four, 1, 3);
                if (c != 0) {
                    System.arraycopy(four, 0, head, 0, 4);
                    System.arraycopy(take(in, 8), 0, head, 4, 8);
                }
            } while (c == 0);
        }
    }

    private static long xzVar(InputStream in, long[] size) throws IOException {
        long v = 0;
        for (int i = 0; i < 9; i++) {
            int c = take(in, 1)[0];
            size[0]++;
            v |= (long) (c & 0x7F) << 7 * i;
            if (c >= 0) break;
        }
        return v;
    }

    /** Passes data on while computing the checksum of an XZ block (CRC32, CRC64 or SHA-256; the others are not checked). */
    private static final class Checked extends OutputStream {
        private static final long[] TABLE = new long[256];

        static {
            for (int i = 0; i < 256; i++) {
                long c = i;
                for (int k = 0; k < 8; k++) c = c >>> 1 ^ ((c & 1) != 0 ? 0xC96C5795D7870F42L : 0);
                TABLE[i] = c;
            }
        }

        private final OutputStream out;
        private final int kind;
        private final java.util.zip.CRC32 crc32 = new java.util.zip.CRC32();
        private long crc64 = -1;

        Checked(OutputStream out, int kind) {
            this.out = out;
            this.kind = kind;
        }

        @Override public void write(int b) throws IOException { write(new byte[] { (byte) b }, 0, 1); }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            if (kind == 1) crc32.update(b, off, len);
            else if (kind == 4) for (int i = off; i < off + len; i++) crc64 = crc64 >>> 8 ^ TABLE[(int) (crc64 ^ b[i]) & 0xFF];
        }

        boolean right(byte[] sum) { return kind == 1 ? Bin.u32(sum, 0) == crc32.getValue() : kind != 4 || Bin.u64(sum, 0) == ~crc64; }
    }

    /** LZMA2 from a stream; returns the number of bytes read. */
    private static long lzma2(InputStream in, OutputStream out, int dict) throws IOException {
        int room = (int) Math.min(1L << 30, Math.max(dict, 1 << 16) + (8L << 20));
        byte[] win = new byte[room];
        Lzma l = new Lzma(win, 0);
        long read = 0;
        int written = 0;
        boolean init = false;
        while (true) {
            int c = take(in, 1)[0] & 0xFF;
            read++;
            if (c == 0) break;
            boolean plain = c == 1 || c == 2;
            if (!plain && c < 0x80) throw bad("LZMA2");
            byte[] h = take(in, plain ? 2 : 4);
            read += h.length;
            int size = ((plain ? 0 : c & 0x1F) << 16 | (h[0] & 0xFF) << 8 | (h[1] & 0xFF)) + 1;
            if (l.pos + size > win.length) {
                // Slide: keep what later data may still refer to. The shift is a multiple of 16, as positions count modulo 16.
                out.write(win, written, l.pos - written);
                int shift = (l.pos - Math.min(dict, l.pos)) & ~15;
                if (l.pos - shift + size > win.length) throw bad("LZMA2");
                System.arraycopy(win, shift, win, 0, l.pos - shift);
                l.pos -= shift;
                l.start -= shift;
                written = l.pos;
            }
            if (plain) {
                byte[] d = take(in, size);
                read += size;
                System.arraycopy(d, 0, win, l.pos, size);
                l.pos += size;
                continue;
            }
            int packed = ((h[2] & 0xFF) << 8 | (h[3] & 0xFF)) + 1, reset = c >> 5 & 3;
            if (reset >= 2) {
                l.props(take(in, 1)[0] & 0xFF);
                read++;
                init = true;
            }
            if (!init) throw bad("LZMA2");
            if (reset >= 1) l.reset();
            byte[] d = take(in, packed);
            read += packed;
            try {
                l.decode(new Range(d, 0, packed), l.pos + size);
            } catch (ArrayIndexOutOfBoundsException e) {
                throw bad("LZMA2");
            }
        }
        out.write(win, written, l.pos - written);
        return read;
    }

    /** Reads a variable-length XZ integer; returns {value, bytes read}. */
    private static long[] xzVar(byte[] b, int p) {
        long v = 0;
        int i = 0;
        while (true) {
            int c = b[p + i] & 0xFF;
            v |= (long) (c & 0x7F) << (7 * i);
            i++;
            if ((c & 0x80) == 0 || i >= 9) break;
        }
        return new long[] { v, i };
    }

    /** .xz container: one or more blocks, LZMA2 filter (with a delta or BCJ filter refused). */
    static byte[] xz(byte[] in, int off, int len, int outMax) throws IOException {
        if ((in[off] & 0xFF) != 0xFD || in[off + 1] != '7' || in[off + 2] != 'z') throw bad("XZ");
        int check = in[off + 7] & 0x0F;
        int checkSize = check == 0 ? 0 : check == 1 ? 4 : check == 4 ? 8 : check == 10 ? 32 : 4 << ((check - 1) / 3);
        byte[] out = new byte[outMax];
        int o = 0, i = off + 12, end = off + len;
        while (i < end) {
            int hsize = in[i] & 0xFF;
            if (hsize == 0) break; // index
            hsize = (hsize + 1) * 4;
            int flags = in[i + 1] & 0xFF, p = i + 2;
            int nFilters = (flags & 3) + 1;
            if ((flags & 0x40) != 0) p += (int) xzVar(in, p)[1];
            if ((flags & 0x80) != 0) p += (int) xzVar(in, p)[1];
            boolean lz2 = false;
            for (int f = 0; f < nFilters; f++) {
                long[] id = xzVar(in, p);
                p += (int) id[1];
                long[] ps = xzVar(in, p);
                p += (int) ps[1] + (int) ps[0];
                if (id[0] == 0x21) lz2 = true;
                else throw new IOException(Lang.t("filtre XZ non pris en charge (") + id[0] + ")");
            }
            if (!lz2) throw bad("XZ");
            int data = i + hsize;
            int got = lzma2Scan(in, data, end, out, o, outMax - o);
            o += got;
            int consumed = lzma2Len(in, data, end);
            i = data + consumed;
            i = (i + 3) & ~3;
            i += checkSize;
        }
        return o == out.length ? out : Arrays.copyOf(out, o);
    }

    private static int lzma2Scan(byte[] in, int data, int end, byte[] out, int o, int room) throws IOException {
        return lzma2(in, data, lzma2Len(in, data, end), out, o, room);
    }

    /** Length of a run of LZMA2 chunks, end marker included. */
    private static int lzma2Len(byte[] in, int p, int end) throws IOException {
        int s = p;
        while (p < end) {
            int c = in[p++] & 0xFF;
            if (c == 0) return p - s;
            if (c == 1 || c == 2) {
                p += 2 + ((in[p] & 0xFF) << 8 | (in[p + 1] & 0xFF)) + 1;
            } else if (c >= 0x80) {
                int csize = ((in[p + 2] & 0xFF) << 8 | (in[p + 3] & 0xFF)) + 1;
                p += 4 + (((c >> 5) & 3) >= 2 ? 1 : 0) + csize;
            } else {
                throw bad("LZMA2");
            }
        }
        return p - s;
    }
}

package fr.diolum.diskimage;

import java.io.IOException;
import java.util.Arrays;

/**
 * Files compressed by Windows 10 and 11 themselves ("Compact OS", compact /exe): the file looks empty, a reparse point
 * says how it was compressed, and the data is in a second stream named WofCompressedData. The file is cut into chunks
 * of 4, 8 or 16 KB (XPRESS) or 32 KB (LZX), each compressed on its own. The same two methods are used by WIM files.
 */
final class Wof {
    private Wof() { }

    static final long TAG = 0x80000017L;
    static final String STREAM = "WofCompressedData";

    /** The compression named in the reparse point (0 to 3), or -1 when the contents are kept in a WIM file elsewhere. */
    static int algorithm(byte[] reparse) {
        if (reparse.length < 24 || Bin.u32(reparse, 8) != 1 || Bin.u32(reparse, 12) != 2 || Bin.u32(reparse, 16) != 1) return -1;
        long a = Bin.u32(reparse, 20);
        return a > 3 ? -1 : (int) a;
    }

    static int chunkSize(int algorithm) {
        switch (algorithm) {
            case 0: return 4096;
            case 1: return 32768;
            case 2: return 8192;
            default: return 16384;
        }
    }

    static byte[] decode(int algorithm, byte[] in, int inLen, int outLen) throws IOException {
        byte[] out = new byte[outLen];
        try {
            if (algorithm == 1) new Lzx(in, inLen, out).run();
            else xpress(in, inLen, out);
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new IOException(Lang.t("données compressées par Windows endommagées"));
        }
        return out;
    }

    private static IOException broken() { return new IOException(Lang.t("données compressées par Windows endommagées")); }

    // ---------------------------------------------------------------- Huffman codes

    /**
     * Decoding table of a canonical Huffman code, indexed by the next max bits: symbol * 32 + length of its code.
     * An empty code is accepted (all zero), as LZX allows for a tree that is not used.
     */
    private static void table(int[] lens, int off, int n, int max, int[] table) throws IOException {
        int pos = 0;
        for (int l = 1; l <= max; l++) {
            int span = 1 << (max - l);
            for (int s = 0; s < n; s++) {
                if (lens[off + s] != l) continue;
                if (pos + span > 1 << max) throw broken();
                Arrays.fill(table, pos, pos + span, s << 5 | l);
                pos += span;
            }
        }
        if (pos != 0 && pos != 1 << max) throw broken();
        if (pos == 0) Arrays.fill(table, 0, 1 << max, 0);
    }

    /** Copies a match, byte by byte when it overlaps itself. */
    private static int copy(byte[] out, int at, int distance, int length) throws IOException {
        if (distance <= 0 || distance > at || at + length > out.length) throw broken();
        if (distance >= length) System.arraycopy(out, at - distance, out, at, length);
        else for (int i = 0; i < length; i++) out[at + i] = out[at + i - distance];
        return at + length;
    }

    // ---------------------------------------------------------------- XPRESS

    /** XPRESS with Huffman codes (MS-XCA): a 256-byte table of 512 code lengths, then the codes in 16-bit words. */
    private static void xpress(byte[] in, int inLen, byte[] out) throws IOException {
        int[] lens = new int[512], table = new int[1 << 15];
        for (int i = 0; i < 256; i++) {
            lens[2 * i] = in[i] & 15;
            lens[2 * i + 1] = in[i] >> 4 & 15;
        }
        table(lens, 0, 512, 15, table);
        int p = 256, have = 0, o = 0;
        long bits = 0;   // the next bits, left-aligned on 48
        while (o < out.length) {
            if (have < 16) {
                if (p + 2 <= inLen) bits |= (long) Bin.u16(in, p) << (32 - have);
                p += 2;
                have += 16;
            }
            int e = table[(int) (bits >>> 33) & 0x7FFF], l = e & 31, s = e >> 5;
            if (l == 0) throw broken();
            bits = bits << l & 0xFFFFFFFFFFFFL;
            have -= l;
            if (s < 256) {
                out[o++] = (byte) s;
                continue;
            }
            int log = s >> 4 & 15, len = s & 15;
            if (have < 16) {
                if (p + 2 <= inLen) bits |= (long) Bin.u16(in, p) << (32 - have);
                p += 2;
                have += 16;
            }
            int distance = 1 << log | (log == 0 ? 0 : (int) (bits >>> (48 - log)));
            bits = bits << log & 0xFFFFFFFFFFFFL;
            have -= log;
            if (len == 15) {
                int x = in[p++] & 0xFF;
                if (x == 255) {
                    len = Bin.u16(in, p);
                    p += 2;
                    if (len < 15) throw broken();
                } else {
                    len += x;
                }
            }
            o = copy(out, o, distance, len + 3);
        }
    }

    // ---------------------------------------------------------------- LZX

    /** LZX with a 32 KB window, in the variant of WIM files. */
    private static final class Lzx {
        private static final int SLOTS = 30, MAIN = 256 + 8 * SLOTS, LENGTHS = 249;
        private static final int[] BASE = new int[SLOTS + 1], EXTRA = new int[SLOTS];

        static {
            for (int i = 0, b = 0; i <= SLOTS; i++) {
                BASE[i] = b;
                if (i == SLOTS) break;
                EXTRA[i] = i < 4 ? 0 : Math.min(17, i / 2 - 1);
                b += 1 << EXTRA[i];
            }
        }

        private final byte[] in, out;
        private final int end;
        private int p, have;
        private long bits;

        Lzx(byte[] in, int inLen, byte[] out) {
            this.in = in;
            end = inLen;
            this.out = out;
        }

        private void need(int n) {
            while (have < n) {
                if (p + 2 <= end) bits |= (long) Bin.u16(in, p) << (32 - have);
                p += 2;
                have += 16;
            }
        }

        private int bits(int n) {
            if (n == 0) return 0;
            need(n);
            int v = (int) (bits >>> (48 - n));
            bits = bits << n & 0xFFFFFFFFFFFFL;
            have -= n;
            return v;
        }

        private int symbol(int[] table, int max) throws IOException {
            need(max);
            int e = table[(int) (bits >>> (48 - max))], l = e & 31;
            if (l == 0) throw broken();
            bits = bits << l & 0xFFFFFFFFFFFFL;
            have -= l;
            return e >> 5;
        }

        /** Code lengths are given as differences from those of the previous block, themselves Huffman-coded. */
        private void lengths(int[] lens, int from, int to) throws IOException {
            int[] pre = new int[20], t = new int[1 << 15];
            for (int i = 0; i < 20; i++) pre[i] = bits(4);
            table(pre, 0, 20, 15, t);
            for (int i = from; i < to;) {
                int s = symbol(t, 15);
                if (s < 17) {
                    lens[i] = (lens[i] - s + 17) % 17;
                    i++;
                    continue;
                }
                int run, v = 0;
                if (s == 17) {
                    run = 4 + bits(4);
                } else if (s == 18) {
                    run = 20 + bits(5);
                } else {
                    run = 4 + bits(1);
                    s = symbol(t, 15);
                    if (s > 16) throw broken();
                    v = (lens[i] - s + 17) % 17;
                }
                // A run may go past the end of the table: the excess is ignored.
                while (run-- > 0 && i < to) lens[i++] = v;
            }
        }

        void run() throws IOException {
            int[] main = new int[MAIN], len = new int[LENGTHS], aligned = new int[8];
            int[] mainT = new int[1 << 16], lenT = new int[1 << 16], alignedT = new int[1 << 7];
            int r0 = 1, r1 = 1, r2 = 1, o = 0;
            while (o < out.length) {
                int type = bits(3), size = bits(1) != 0 ? 32768 : bits(16);
                int stop = o + size;
                if (size == 0 || stop > out.length) {
                    if (size != 32768 || o != 0) throw broken();
                    stop = out.length;
                }
                if (type == 3) {
                    // Stored as is: 1 to 16 bits of padding up to a 16-bit boundary, then the three last distances.
                    need(1);
                    if (have > 16) p -= 2;
                    have = 0;
                    bits = 0;
                    r0 = Bin.i32(in, p);
                    r1 = Bin.i32(in, p + 4);
                    r2 = Bin.i32(in, p + 8);
                    p += 12;
                    System.arraycopy(in, p, out, o, stop - o);
                    p += stop - o;
                    if ((stop - o & 1) != 0) p++;
                    o = stop;
                    continue;
                }
                if (type != 1 && type != 2) throw broken();
                if (type == 2) {
                    for (int i = 0; i < 8; i++) aligned[i] = bits(3);
                    table(aligned, 0, 8, 7, alignedT);
                }
                lengths(main, 0, 256);
                lengths(main, 256, MAIN);
                table(main, 0, MAIN, 16, mainT);
                lengths(len, 0, LENGTHS);
                table(len, 0, LENGTHS, 16, lenT);
                while (o < stop) {
                    int s = symbol(mainT, 16);
                    if (s < 256) {
                        out[o++] = (byte) s;
                        continue;
                    }
                    int n = s & 7, slot = (s - 256) >> 3, d;
                    if (n == 7) n += symbol(lenT, 16);
                    n += 2;
                    if (slot == 0) {
                        d = r0;
                    } else if (slot == 1) {
                        d = r1;
                        r1 = r0;
                        r0 = d;
                    } else if (slot == 2) {
                        d = r2;
                        r2 = r0;
                        r0 = d;
                    } else {
                        int x = EXTRA[slot];
                        d = BASE[slot] - 2;
                        if (type == 2 && x >= 3) d += (bits(x - 3) << 3) + symbol(alignedT, 7);
                        else d += bits(x);
                        r2 = r1;
                        r1 = r0;
                        r0 = d;
                    }
                    o = copy(out, o, d, n);
                }
            }
            calls();
        }

        /** Undoes the preparation of x86 programs: the target of a CALL was made absolute before compressing. */
        private void calls() {
            final int file = 12000000;
            for (int i = 0; i < out.length - 10; i++) {
                if (out[i] != (byte) 0xE8) continue;
                int abs = Bin.i32(out, i + 1);
                if (abs >= -i && abs < file) {
                    int rel = abs >= 0 ? abs - i : abs + file;
                    for (int k = 0; k < 4; k++) out[i + 1 + k] = (byte) (rel >> 8 * k);
                }
                i += 4;
            }
        }
    }
}

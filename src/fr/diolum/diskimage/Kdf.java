package fr.diolum.diskimage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Derivation of a key from a password, as done by LUKS: PBKDF2 (RFC 8018) with any hash Java knows, and Argon2 version
 * 1.3 (RFC 9106), which Java does not have. Both are slow by design: the work is shared between the processor's cores.
 */
final class Kdf {
    private Kdf() { }

    /** A hash by the name Linux gives it (sha256...). */
    static MessageDigest hash(String name) throws IOException {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        String java = n.equals("sha1") ? "SHA-1" : n.equals("sha224") ? "SHA-224" : n.equals("sha256") ? "SHA-256" : n.equals("sha384") ? "SHA-384"
                : n.equals("sha512") ? "SHA-512" : null;
        try {
            if (java != null) return MessageDigest.getInstance(java);
        } catch (NoSuchAlgorithmException e) {
            // reported below
        }
        throw new IOException(Lang.t("fonction de hachage non prise en charge : ") + name);
    }

    // ---------------------------------------------------------------- PBKDF2

    static byte[] pbkdf2(final String hash, byte[] password, final byte[] salt, final long iterations, final int length) throws IOException {
        MessageDigest h = hash(hash);
        final int n = h.getDigestLength(), block = n > 32 ? 128 : 64;
        byte[] key = password.length > block ? h.digest(password) : password;
        byte[] ipad = new byte[block], opad = new byte[block];
        for (int i = 0; i < block; i++) {
            int k = i < key.length ? key[i] : 0;
            ipad[i] = (byte) (k ^ 0x36);
            opad[i] = (byte) (k ^ 0x5C);
        }
        // The two halves of the HMAC start with a block that never changes: their state after it is kept.
        final MessageDigest inner = hash(hash), outer = hash(hash);
        inner.update(ipad);
        outer.update(opad);
        List<Callable<byte[]>> parts = new ArrayList<Callable<byte[]>>();
        for (int i = 1; (i - 1) * n < length; i++) {
            final int index = i;
            parts.add(new Callable<byte[]>() {
                @Override public byte[] call() throws Exception {
                    MessageDigest a;
                    synchronized (inner) {
                        a = (MessageDigest) inner.clone();
                    }
                    a.update(salt);
                    byte[] u = hmac(a, new byte[] { (byte) (index >> 24), (byte) (index >> 16), (byte) (index >> 8), (byte) index });
                    byte[] t = u.clone();
                    MessageDigest in, out;
                    synchronized (inner) {
                        in = (MessageDigest) inner.clone();
                        out = (MessageDigest) outer.clone();
                    }
                    for (long k = 1; k < iterations; k++) {
                        MessageDigest x = (MessageDigest) in.clone();
                        x.update(u);
                        x.digest(u, 0, n);
                        x = (MessageDigest) out.clone();
                        x.update(u);
                        x.digest(u, 0, n);
                        for (int j = 0; j < n; j++) t[j] ^= u[j];
                    }
                    return t;
                }

                private byte[] hmac(MessageDigest started, byte[] last) throws Exception {
                    started.update(last);
                    byte[] d = started.digest();
                    MessageDigest o;
                    synchronized (inner) {
                        o = (MessageDigest) outer.clone();
                    }
                    o.update(d);
                    return o.digest();
                }
            });
        }
        byte[] out = new byte[length];
        List<byte[]> r = all(parts);
        for (int i = 0; i < r.size(); i++) System.arraycopy(r.get(i), 0, out, i * n, Math.min(n, length - i * n));
        return out;
    }

    /** Runs the pieces of work on several threads and returns their results in order. */
    private static <T> List<T> all(List<Callable<T>> work) throws IOException {
        List<T> out = new ArrayList<T>();
        if (work.size() == 1) {
            try {
                out.add(work.get(0).call());
                return out;
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(work.size(), Ordered.threads()), Ordered.daemons("diskimage-cle"));
        try {
            List<Future<T>> f = new ArrayList<Future<T>>();
            for (Callable<T> c : work) f.add(pool.submit(c));
            for (Future<T> x : f) out.add(Ordered.get(x));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------------------------------------------------------------- BLAKE2b

    private static final long[] IV = { 0x6a09e667f3bcc908L, 0xbb67ae8584caa73bL, 0x3c6ef372fe94f82bL, 0xa54ff53a5f1d36f1L, 0x510e527fade682d1L,
            0x9b05688c2b3e6c1fL, 0x1f83d9abfb41bd6bL, 0x5be0cd19137e2179L };
    private static final byte[][] SIGMA = { { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 },
            { 14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3 }, { 11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4 },
            { 7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8 }, { 9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13 },
            { 2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9 }, { 12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11 },
            { 13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10 }, { 6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5 },
            { 10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0 } };

    static byte[] blake2b(int length, byte[]... parts) {
        int total = 0;
        for (byte[] p : parts) total += p.length;
        byte[] in = new byte[total];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, in, o, p.length);
            o += p.length;
        }
        long[] h = IV.clone(), m = new long[16], v = new long[16];
        h[0] ^= 0x01010000L ^ length;
        for (int at = 0; at == 0 || at < total; at += 128) {
            int n = Math.min(128, total - at);
            byte[] b = new byte[128];
            System.arraycopy(in, at, b, 0, n);
            for (int i = 0; i < 16; i++) m[i] = Bin.u64(b, 8 * i);
            System.arraycopy(h, 0, v, 0, 8);
            System.arraycopy(IV, 0, v, 8, 8);
            v[12] ^= at + n;
            if (at + n == total) v[14] = ~v[14];
            for (int r = 0; r < 12; r++) {
                byte[] s = SIGMA[r % 10];
                for (int i = 0; i < 8; i++) {
                    int a = i & 3, k = i < 4 ? 0 : 1;
                    int b1 = 4 + (a + k & 3), c = 8 + (a + 2 * k & 3), d = 12 + (a + 3 * k & 3);
                    v[a] += v[b1] + m[s[2 * i]];
                    v[d] = Long.rotateRight(v[d] ^ v[a], 32);
                    v[c] += v[d];
                    v[b1] = Long.rotateRight(v[b1] ^ v[c], 24);
                    v[a] += v[b1] + m[s[2 * i + 1]];
                    v[d] = Long.rotateRight(v[d] ^ v[a], 16);
                    v[c] += v[d];
                    v[b1] = Long.rotateRight(v[b1] ^ v[c], 63);
                }
            }
            for (int i = 0; i < 8; i++) h[i] ^= v[i] ^ v[i + 8];
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 64; i++) out[i] = (byte) (h[i / 8] >>> 8 * (i % 8));
        return Arrays.copyOf(out, length);
    }

    // ---------------------------------------------------------------- Argon2

    private static byte[] le32(int v) { return new byte[] { (byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24) }; }

    /** The variable-length hash of Argon2, made of chained BLAKE2b. */
    private static byte[] longHash(int length, byte[]... parts) {
        byte[][] p = new byte[parts.length + 1][];
        p[0] = le32(length);
        System.arraycopy(parts, 0, p, 1, parts.length);
        if (length <= 64) return blake2b(length, p);
        byte[] out = new byte[length], v = blake2b(64, p);
        int at = 0;
        while (length - at > 64) {
            System.arraycopy(v, 0, out, at, 32);
            at += 32;
            v = blake2b(length - at > 64 ? 64 : length - at, v);
        }
        System.arraycopy(v, 0, out, at, length - at);
        return out;
    }

    /** type: 1 for Argon2i, 2 for Argon2id. memory in KB. */
    static byte[] argon2(int type, byte[] password, byte[] salt, int passes, int memory, int lanes, int length) throws IOException {
        if (passes < 1 || lanes < 1 || lanes > 255 || memory < 8 * lanes || memory > (4 << 20) || length < 4)
            throw new IOException(Lang.t("réglages Argon2 invalides"));
        long need = memory * 1024L;
        Runtime r = Runtime.getRuntime();
        if (need + (48 << 20) < r.maxMemory() - (r.totalMemory() - r.freeMemory())) {
            try {
                return new Argon2(type, passes, memory, lanes).run(password, salt, length);
            } catch (OutOfMemoryError e) {
                // the memory was there on paper only: try the other way
            }
        }
        // Java was started with too little memory for this password (1 GB is usual): a second Java does this calculation.
        byte[] k = elsewhere(type, password, salt, passes, memory, lanes, length);
        if (k != null) return k;
        throw new IOException(Lang.t("ce mot de passe est protégé par Argon2, qui demande ") + Bin.size(need)
                + Lang.t(" de mémoire libre : fermer d'autres programmes, puis recommencer"));
    }

    private static byte[] elsewhere(int type, byte[] password, byte[] salt, int passes, int memory, int lanes, int length) {
        try {
            File java = new File(System.getProperty("java.home"), "bin" + File.separator + "java"), here;
            here = new File(Kdf.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (System.getProperty("os.name", "").startsWith("Windows")) java = new File(java.getPath() + "w.exe");
            if (!java.isFile()) return null;
            Process p = new ProcessBuilder(java.getPath(), "-Xmx" + (memory / 1024 + 128) + "m", "-cp", here.getPath(), Kdf.class.getName()).start();
            try {
                // The password goes through the pipe between the two programs, never through the command line.
                DataOutputStream o = new DataOutputStream(p.getOutputStream());
                for (int v : new int[] { type, passes, memory, lanes, length, password.length, salt.length }) o.writeInt(v);
                o.write(password);
                o.write(salt);
                o.close();
                byte[] k = new byte[length];
                DataInputStream in = new DataInputStream(p.getInputStream());
                if (in.readInt() != length) return null;
                in.readFully(k);
                return k;
            } finally {
                p.destroy();
            }
        } catch (IOException | RuntimeException | java.net.URISyntaxException e) {
            return null;
        }
    }

    /** The second Java: reads the settings, answers with the key, or with nothing when the memory is not there either. */
    public static void main(String[] args) throws IOException {
        DataInputStream in = new DataInputStream(System.in);
        int[] v = new int[7];
        for (int i = 0; i < v.length; i++) v[i] = in.readInt();
        byte[] password = new byte[v[5]], salt = new byte[v[6]];
        in.readFully(password);
        in.readFully(salt);
        DataOutputStream out = new DataOutputStream(System.out);
        try {
            byte[] k = new Argon2(v[0], v[1], v[2], v[3]).run(password, salt, v[4]);
            out.writeInt(k.length);
            out.write(k);
        } catch (OutOfMemoryError e) {
            out.writeInt(0);
        }
        out.flush();
    }

    private static final class Argon2 {
        /** The memory is cut into pieces of 256 KB: a single block of 1 GB is often impossible to get. */
        private static final int PIECE = 256;
        private final int type, passes, asked, lanes, laneLength, segment;
        private final long[][] mem;

        Argon2(int type, int passes, int memory, int lanes) {
            this.type = type;
            this.passes = passes;
            asked = memory;
            this.lanes = lanes;
            segment = Math.max(2, memory / (4 * lanes));
            laneLength = 4 * segment;
            int blocks = laneLength * lanes;
            mem = new long[(blocks + PIECE - 1) / PIECE][];
            for (int i = 0; i < mem.length; i++) mem[i] = new long[Math.min(PIECE, blocks - i * PIECE) * 128];
        }

        byte[] run(byte[] password, byte[] salt, int length) throws IOException {
            byte[] h0 = blake2b(64, le32(lanes), le32(length), le32(asked), le32(passes), le32(0x13), le32(type), le32(password.length), password,
                    le32(salt.length), salt, le32(0), le32(0));
            for (int l = 0; l < lanes; l++) {
                for (int i = 0; i < 2; i++) {
                    byte[] b = longHash(1024, h0, le32(i), le32(l));
                    int at = l * laneLength + i;
                    for (int k = 0; k < 128; k++) mem[at / PIECE][at % PIECE * 128 + k] = Bin.u64(b, 8 * k);
                }
            }
            for (int pass = 0; pass < passes; pass++) {
                for (int slice = 0; slice < 4; slice++) {
                    List<Callable<Void>> work = new ArrayList<Callable<Void>>();
                    for (int l = 0; l < lanes; l++) {
                        final int p = pass, s = slice, lane = l;
                        work.add(new Callable<Void>() {
                            @Override public Void call() {
                                fill(p, s, lane);
                                return null;
                            }
                        });
                    }
                    all(work);
                }
            }
            long[] x = new long[128];
            for (int l = 0; l < lanes; l++) {
                int at = (l + 1) * laneLength - 1;
                for (int k = 0; k < 128; k++) x[k] ^= mem[at / PIECE][at % PIECE * 128 + k];
            }
            byte[] last = new byte[1024];
            for (int i = 0; i < 1024; i++) last[i] = (byte) (x[i / 8] >>> 8 * (i % 8));
            return longHash(length, last);
        }

        private void fill(int pass, int slice, int lane) {
            boolean fixed = type == 1 || (type == 2 && pass == 0 && slice < 2);
            long[] input = new long[128], addresses = new long[128], zero = new long[128], r = new long[128], z = new long[128];
            if (fixed) {
                input[0] = pass;
                input[1] = lane;
                input[2] = slice;
                input[3] = (long) laneLength * lanes;
                input[4] = passes;
                input[5] = type;
            }
            int first = pass == 0 && slice == 0 ? 2 : 0;
            if (fixed && first == 2) addresses(input, addresses, zero, r, z);
            for (int i = first; i < segment; i++) {
                int column = slice * segment + i, at = lane * laneLength + column;
                int before = column == 0 ? at + laneLength - 1 : at - 1;
                long pseudo;
                if (fixed) {
                    if (i % 128 == 0) addresses(input, addresses, zero, r, z);
                    pseudo = addresses[i % 128];
                } else {
                    pseudo = mem[before / PIECE][before % PIECE * 128];
                }
                int refLane = pass == 0 && slice == 0 ? lane : (int) ((pseudo >>> 32) % lanes);
                boolean same = refLane == lane;
                int area;
                if (pass == 0) area = slice == 0 ? i - 1 : same ? column - 1 : slice * segment - (i == 0 ? 1 : 0);
                else area = laneLength - segment + (same ? i - 1 : i == 0 ? -1 : 0);
                long x = pseudo & 0xFFFFFFFFL;
                x = x * x >>> 32;
                long rel = area - 1 - (area * x >>> 32);
                int start = pass == 0 || slice == 3 ? 0 : (slice + 1) * segment;
                int ref = refLane * laneLength + (int) ((start + rel) % laneLength);
                compress(mem[before / PIECE], before % PIECE * 128, mem[ref / PIECE], ref % PIECE * 128, mem[at / PIECE], at % PIECE * 128, pass > 0, r, z);
            }
        }

        private static void addresses(long[] input, long[] out, long[] zero, long[] r, long[] z) {
            input[6]++;
            compress(zero, 0, input, 0, out, 0, false, r, z);
            compress(zero, 0, out, 0, out, 0, false, r, z);
        }

        private static void compress(long[] x, int xo, long[] y, int yo, long[] out, int oo, boolean xor, long[] r, long[] z) {
            for (int i = 0; i < 128; i++) z[i] = r[i] = x[xo + i] ^ y[yo + i];
            for (int i = 0; i < 128; i += 16)
                round(z, i, i + 1, i + 2, i + 3, i + 4, i + 5, i + 6, i + 7, i + 8, i + 9, i + 10, i + 11, i + 12, i + 13, i + 14, i + 15);
            for (int i = 0; i < 16; i += 2)
                round(z, i, i + 1, i + 16, i + 17, i + 32, i + 33, i + 48, i + 49, i + 64, i + 65, i + 80, i + 81, i + 96, i + 97, i + 112, i + 113);
            if (xor) for (int i = 0; i < 128; i++) out[oo + i] ^= r[i] ^ z[i];
            else for (int i = 0; i < 128; i++) out[oo + i] = r[i] ^ z[i];
        }

        private static void round(long[] v, int i0, int i1, int i2, int i3, int i4, int i5, int i6, int i7, int i8, int i9, int i10, int i11,
                int i12, int i13, int i14, int i15) {
            mix(v, i0, i4, i8, i12);
            mix(v, i1, i5, i9, i13);
            mix(v, i2, i6, i10, i14);
            mix(v, i3, i7, i11, i15);
            mix(v, i0, i5, i10, i15);
            mix(v, i1, i6, i11, i12);
            mix(v, i2, i7, i8, i13);
            mix(v, i3, i4, i9, i14);
        }

        private static void mix(long[] v, int ia, int ib, int ic, int id) {
            long a = v[ia], b = v[ib], c = v[ic], d = v[id];
            a += b + 2 * (a & 0xFFFFFFFFL) * (b & 0xFFFFFFFFL);
            d = Long.rotateRight(d ^ a, 32);
            c += d + 2 * (c & 0xFFFFFFFFL) * (d & 0xFFFFFFFFL);
            b = Long.rotateRight(b ^ c, 24);
            a += b + 2 * (a & 0xFFFFFFFFL) * (b & 0xFFFFFFFFL);
            d = Long.rotateRight(d ^ a, 16);
            c += d + 2 * (c & 0xFFFFFFFFL) * (d & 0xFFFFFFFFL);
            b = Long.rotateRight(b ^ c, 63);
            v[ia] = a;
            v[ib] = b;
            v[ic] = c;
            v[id] = d;
        }
    }
}

package fr.diolum.diskimage;

import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES in 16-byte blocks, no chaining, for encrypted volumes (APFS, BitLocker, LUKS). Java's own cipher is used when
 * it accepts the key; some old Java 8 builds reject 256-bit keys, and then the AES written here takes over,
 * slower but without that limit.
 */
final class Aes {
    private static final int[] SBOX = new int[256], INV = new int[256];
    private static final int[] M2 = new int[256], M3 = new int[256], M9 = new int[256], M11 = new int[256], M13 = new int[256],
            M14 = new int[256];
    static {
        int p = 1, q = 1;
        do {
            p = (p ^ (p << 1) ^ ((p & 0x80) != 0 ? 0x1B : 0)) & 0xFF;
            q = (q ^ (q << 1)) & 0xFF;
            q = (q ^ (q << 2)) & 0xFF;
            q = (q ^ (q << 4)) & 0xFF;
            if ((q & 0x80) != 0) q ^= 0x09;
            int x = q ^ rot(q, 1) ^ rot(q, 2) ^ rot(q, 3) ^ rot(q, 4);
            SBOX[p] = (x ^ 0x63) & 0xFF;
        } while (p != 1);
        SBOX[0] = 0x63;
        for (int i = 0; i < 256; i++) {
            INV[SBOX[i]] = i;
            M2[i] = mul(i, 2);
            M3[i] = mul(i, 3);
            M9[i] = mul(i, 9);
            M11[i] = mul(i, 11);
            M13[i] = mul(i, 13);
            M14[i] = mul(i, 14);
        }
    }

    /** Java's cipher, one per thread (it cannot be shared), or null to use the AES written here. */
    private final ThreadLocal<Cipher> enc, dec;
    private final int[] w;
    private final int rounds;

    private static int rot(int v, int n) { return ((v << n) | (v >>> (8 - n))) & 0xFF; }

    private static int mul(int a, int b) {
        int r = 0;
        for (; b != 0; b >>= 1) {
            if ((b & 1) != 0) r ^= a;
            a = (a << 1 ^ ((a & 0x80) != 0 ? 0x11B : 0)) & 0xFF;
        }
        return r;
    }

    private static Cipher java(byte[] key, int mode) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"));
        return c;
    }

    private static ThreadLocal<Cipher> perThread(final byte[] key, final int mode) {
        return new ThreadLocal<Cipher>() {
            @Override protected Cipher initialValue() {
                try {
                    return java(key, mode);
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    /** key: 16 or 32 bytes. own: do not use Java's cipher (for testing). */
    Aes(byte[] key, boolean own) {
        if (key.length != 16 && key.length != 32) throw new IllegalArgumentException(Lang.t("clé AES de ") + key.length + Lang.t(" octets"));
        ThreadLocal<Cipher> e = null, d = null;
        if (!own) {
            try {
                java(key, Cipher.ENCRYPT_MODE);
                e = perThread(key.clone(), Cipher.ENCRYPT_MODE);
                d = perThread(key.clone(), Cipher.DECRYPT_MODE);
            } catch (GeneralSecurityException | RuntimeException ex) {
                e = null;
                d = null;
            }
        }
        enc = e;
        dec = d;
        int nk = key.length / 4;
        rounds = nk + 6;
        w = new int[4 * (rounds + 1)];
        for (int i = 0; i < nk; i++)
            w[i] = (key[4 * i] & 0xFF) << 24 | (key[4 * i + 1] & 0xFF) << 16 | (key[4 * i + 2] & 0xFF) << 8 | (key[4 * i + 3] & 0xFF);
        int rcon = 1;
        for (int i = nk; i < w.length; i++) {
            int t = w[i - 1];
            if (i % nk == 0) {
                t = sub(t << 8 | t >>> 24) ^ rcon << 24;
                rcon = (rcon << 1 ^ ((rcon & 0x80) != 0 ? 0x11B : 0)) & 0xFF;
            } else if (nk > 6 && i % nk == 4) {
                t = sub(t);
            }
            w[i] = w[i - nk] ^ t;
        }
    }

    /** -Ddiskimage.aes=interne forces the AES written here, to try it or to work around a broken Java. */
    private static final boolean OWN = "interne".equals(System.getProperty("diskimage.aes"));

    Aes(byte[] key) { this(key, OWN); }

    /** Key taken from part of an array. */
    static Aes of(byte[] key, int off, int len) { return new Aes(java.util.Arrays.copyOfRange(key, off, off + len)); }

    private static int sub(int t) {
        return SBOX[t >>> 24] << 24 | SBOX[t >>> 16 & 0xFF] << 16 | SBOX[t >>> 8 & 0xFF] << 8 | SBOX[t & 0xFF];
    }

    /** Encrypts len bytes in place (a multiple of 16), block by block. */
    void encrypt(byte[] buf, int off, int len) {
        if (enc != null) {
            try {
                enc.get().doFinal(buf, off, len, buf, off);
                return;
            } catch (GeneralSecurityException e) {
                // fall back to the AES written here
            }
        }
        int[] s = new int[16], t = new int[16];
        for (int p = off; p < off + len; p += 16) {
            for (int i = 0; i < 16; i++) s[i] = buf[p + i] & 0xFF;
            addKey(s, 0);
            for (int round = 1; round <= rounds; round++) {
                for (int c = 0; c < 4; c++) for (int r = 0; r < 4; r++) t[4 * c + r] = SBOX[s[4 * ((c + r) & 3) + r]];
                if (round < rounds) {
                    for (int c = 0; c < 4; c++) {
                        int a = t[4 * c], b = t[4 * c + 1], d = t[4 * c + 2], e = t[4 * c + 3];
                        s[4 * c] = M2[a] ^ M3[b] ^ d ^ e;
                        s[4 * c + 1] = a ^ M2[b] ^ M3[d] ^ e;
                        s[4 * c + 2] = a ^ b ^ M2[d] ^ M3[e];
                        s[4 * c + 3] = M3[a] ^ b ^ d ^ M2[e];
                    }
                } else {
                    System.arraycopy(t, 0, s, 0, 16);
                }
                addKey(s, round);
            }
            for (int i = 0; i < 16; i++) buf[p + i] = (byte) s[i];
        }
    }

    /** Decrypts len bytes in place (a multiple of 16), block by block. */
    void decrypt(byte[] buf, int off, int len) {
        if (dec != null) {
            try {
                dec.get().doFinal(buf, off, len, buf, off);
                return;
            } catch (GeneralSecurityException e) {
                // fall back to the AES written here
            }
        }
        int[] s = new int[16], t = new int[16];
        for (int p = off; p < off + len; p += 16) {
            for (int i = 0; i < 16; i++) s[i] = buf[p + i] & 0xFF;
            addKey(s, rounds);
            for (int round = rounds - 1; round >= 0; round--) {
                // inverse row shift, then inverse substitution
                for (int c = 0; c < 4; c++) for (int r = 0; r < 4; r++) t[4 * c + r] = INV[s[4 * ((c - r) & 3) + r]];
                System.arraycopy(t, 0, s, 0, 16);
                addKey(s, round);
                if (round == 0) break;
                for (int c = 0; c < 4; c++) {
                    int a = s[4 * c], b = s[4 * c + 1], d = s[4 * c + 2], e = s[4 * c + 3];
                    s[4 * c] = M14[a] ^ M11[b] ^ M13[d] ^ M9[e];
                    s[4 * c + 1] = M9[a] ^ M14[b] ^ M11[d] ^ M13[e];
                    s[4 * c + 2] = M13[a] ^ M9[b] ^ M14[d] ^ M11[e];
                    s[4 * c + 3] = M11[a] ^ M13[b] ^ M9[d] ^ M14[e];
                }
            }
            for (int i = 0; i < 16; i++) buf[p + i] = (byte) s[i];
        }
    }

    private void addKey(int[] s, int round) {
        for (int c = 0; c < 4; c++) {
            int k = w[4 * round + c];
            s[4 * c] ^= k >>> 24;
            s[4 * c + 1] ^= k >>> 16 & 0xFF;
            s[4 * c + 2] ^= k >>> 8 & 0xFF;
            s[4 * c + 3] ^= k & 0xFF;
        }
    }
}

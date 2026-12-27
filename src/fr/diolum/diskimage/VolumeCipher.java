package fr.diolum.diskimage;

import java.io.IOException;

/**
 * Decryption of the sectors of an encrypted volume. There are three ways to encrypt a sector here:
 * AES-XTS (APFS, BitLocker since Windows 10, LUKS), AES-CBC (BitLocker, older LUKS), AES-CBC with the "Elephant"
 * diffuser (BitLocker on Vista and Windows 7). In all three, a sector is decrypted on its own, from its number.
 */
abstract class VolumeCipher {
    final int sectorSize;

    VolumeCipher(int sectorSize) { this.sectorSize = sectorSize; }

    /** Decrypts len bytes in place (a multiple of the sector size); sector is the number of the first sector. */
    abstract void decrypt(byte[] buf, int off, int len, long sector) throws IOException;

    void check(int len) throws IOException {
        if (len % sectorSize != 0) throw new IOException(Lang.t("déchiffrement : longueur non multiple de ") + sectorSize);
    }

    private static void le64(byte[] b, int o, long v) {
        for (int i = 0; i < 8; i++) b[o + i] = (byte) (v >>> (8 * i));
    }

    private static long le64(byte[] b, int o) {
        return (b[o] & 0xFFL) | (b[o + 1] & 0xFFL) << 8 | (b[o + 2] & 0xFFL) << 16 | (b[o + 3] & 0xFFL) << 24 | (b[o + 4] & 0xFFL) << 32
                | (b[o + 5] & 0xFFL) << 40 | (b[o + 6] & 0xFFL) << 48 | (long) b[o + 7] << 56;
    }

    /** AES-XTS. key: the data key then the sector-number key (2 * 16 bytes, or 2 * 32). */
    static VolumeCipher xts(byte[] key, int sectorSize) { return xts(key, sectorSize, 1); }

    /** AES-XTS where the sector number grows by step from one sector to the next (LUKS counts in 512 bytes, always). */
    static VolumeCipher xts(byte[] key, int sectorSize, final int step) {
        final Aes data = Aes.of(key, 0, key.length / 2), tweak = Aes.of(key, key.length / 2, key.length / 2);
        return new VolumeCipher(sectorSize) {
            @Override void decrypt(byte[] buf, int off, int len, long sector) throws IOException {
                check(len);
                int sectors = len / sectorSize;
                // Starting value of each sector: its number encrypted with the second key.
                byte[] t = new byte[16 * sectors];
                for (int s = 0; s < sectors; s++) le64(t, 16 * s, sector + (long) s * step);
                tweak.encrypt(t, 0, t.length);
                // It is multiplied by x in GF(2^128) from one 16-byte block to the next.
                byte[] mask = new byte[len];
                for (int s = 0; s < sectors; s++) {
                    long lo = le64(t, 16 * s), hi = le64(t, 16 * s + 8);
                    for (int m = sectorSize * s, end = m + sectorSize; m < end; m += 16) {
                        le64(mask, m, lo);
                        le64(mask, m + 8, hi);
                        long carry = hi >> 63 & 0x87;
                        hi = hi << 1 | lo >>> 63;
                        lo = lo << 1 ^ carry;
                    }
                }
                for (int i = 0; i < len; i++) buf[off + i] ^= mask[i];
                data.decrypt(buf, off, len);
                for (int i = 0; i < len; i++) buf[off + i] ^= mask[i];
            }
        };
    }

    /**
     * AES-CBC as Linux does it (LUKS). The starting vector of a sector is its number in 512-byte sectors, on 4 bytes
     * ("plain") or 8 ("plain64"), or that number encrypted with a hash of the key ("essiv").
     */
    static VolumeCipher linuxCbc(byte[] key, int sectorSize, final int step, final boolean wide, byte[] essiv) {
        final Aes data = new Aes(key), hidden = essiv == null ? null : new Aes(essiv);
        return new VolumeCipher(sectorSize) {
            @Override void decrypt(byte[] buf, int off, int len, long sector) throws IOException {
                check(len);
                int sectors = len / sectorSize;
                byte[] iv = new byte[16 * sectors];
                for (int s = 0; s < sectors; s++) {
                    long n = sector + (long) s * step;
                    le64(iv, 16 * s, wide ? n : n & 0xFFFFFFFFL);
                }
                if (hidden != null) hidden.encrypt(iv, 0, iv.length);
                byte[] crypted = java.util.Arrays.copyOfRange(buf, off, off + len);
                data.decrypt(buf, off, len);
                for (int s = 0; s < sectors; s++) {
                    int p = s * sectorSize;
                    for (int i = 0; i < 16; i++) buf[off + p + i] ^= iv[16 * s + i];
                    for (int i = 16; i < sectorSize; i++) buf[off + p + i] ^= crypted[p + i - 16];
                }
            }
        };
    }

    /**
     * BitLocker AES-CBC: a sector's starting vector is its byte offset, encrypted with the key.
     * key: the data key (keyBytes bytes); tweakKey: the diffuser's second key, or null without a diffuser.
     */
    static VolumeCipher cbc(byte[] key, int keyBytes, final byte[] tweakKey, int sectorSize) {
        final Aes data = Aes.of(key, 0, keyBytes), tweak = tweakKey == null ? null : new Aes(tweakKey);
        return new VolumeCipher(sectorSize) {
            @Override void decrypt(byte[] buf, int off, int len, long sector) throws IOException {
                check(len);
                int sectors = len / sectorSize;
                byte[] iv = new byte[16 * sectors];
                for (int s = 0; s < sectors; s++) le64(iv, 16 * s, (sector + s) * sectorSize);
                data.encrypt(iv, 0, iv.length);
                byte[] crypted = java.util.Arrays.copyOfRange(buf, off, off + len);
                data.decrypt(buf, off, len);
                for (int s = 0; s < sectors; s++) {
                    int p = s * sectorSize;
                    for (int i = 0; i < 16; i++) buf[off + p + i] ^= iv[16 * s + i];
                    for (int i = 16; i < sectorSize; i++) buf[off + p + i] ^= crypted[p + i - 16];
                }
                if (tweak == null) return;
                // Diffuser: the sector key comes from the offset encrypted with the second key, twice (byte 15 at 0x80).
                byte[] sk = new byte[32];
                int[] d = new int[sectorSize / 4];
                for (int s = 0; s < sectors; s++) {
                    java.util.Arrays.fill(sk, (byte) 0);
                    le64(sk, 0, (sector + s) * sectorSize);
                    le64(sk, 16, (sector + s) * sectorSize);
                    sk[31] = (byte) 0x80;
                    tweak.encrypt(sk, 0, 32);
                    int p = off + s * sectorSize, n = d.length;
                    for (int i = 0; i < n; i++)
                        d[i] = (buf[p + 4 * i] & 0xFF) | (buf[p + 4 * i + 1] & 0xFF) << 8 | (buf[p + 4 * i + 2] & 0xFF) << 16 | buf[p + 4 * i + 3] << 24;
                    // diffuser B, then diffuser A
                    for (int cycle = 0; cycle < 3; cycle++)
                        for (int i = 0; i < n; i++) d[i] += d[(i + 2) % n] ^ Integer.rotateLeft(d[(i + 5) % n], RB[i & 3]);
                    for (int cycle = 0; cycle < 5; cycle++)
                        for (int i = 0; i < n; i++) d[i] += d[(i - 2 + n) % n] ^ Integer.rotateLeft(d[(i - 5 + n) % n], RA[i & 3]);
                    for (int i = 0; i < n; i++) {
                        int v = d[i];
                        buf[p + 4 * i] = (byte) (v ^ sk[(4 * i) & 31]);
                        buf[p + 4 * i + 1] = (byte) (v >>> 8 ^ sk[(4 * i + 1) & 31]);
                        buf[p + 4 * i + 2] = (byte) (v >>> 16 ^ sk[(4 * i + 2) & 31]);
                        buf[p + 4 * i + 3] = (byte) (v >>> 24 ^ sk[(4 * i + 3) & 31]);
                    }
                }
            }
        };
    }

    private static final int[] RA = { 9, 0, 13, 0 }, RB = { 0, 10, 0, 25 };
}

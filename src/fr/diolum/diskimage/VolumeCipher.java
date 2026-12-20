package fr.diolum.diskimage;

import java.io.IOException;

/**
 * Decryption of the sectors of an encrypted volume. There are three ways to encrypt a sector here:
 * AES-XTS (APFS, BitLocker since Windows 10), AES-CBC (BitLocker), AES-CBC with the "Elephant" diffuser
 * (BitLocker on Vista and Windows 7). In all three, a sector is decrypted on its own, from its number.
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

    /** AES-XTS. key: the data key then the sector-number key (2 * 16 bytes, or 2 * 32). */
    static VolumeCipher xts(byte[] key, int sectorSize) {
        final Aes data = Aes.of(key, 0, key.length / 2), tweak = Aes.of(key, key.length / 2, key.length / 2);
        return new VolumeCipher(sectorSize) {
            @Override void decrypt(byte[] buf, int off, int len, long sector) throws IOException {
                check(len);
                int sectors = len / sectorSize, blocks = sectorSize / 16;
                // Starting value of each sector: its number encrypted with the second key.
                byte[] t = new byte[16 * sectors];
                for (int s = 0; s < sectors; s++) le64(t, 16 * s, sector + s);
                tweak.encrypt(t, 0, t.length);
                // It is multiplied by x in GF(2^128) from one 16-byte block to the next.
                byte[] mask = new byte[len];
                for (int s = 0; s < sectors; s++) {
                    int m = sectorSize * s;
                    System.arraycopy(t, 16 * s, mask, m, 16);
                    for (int b = 1; b < blocks; b++) {
                        int p = m + 16 * b, carry = 0;
                        for (int i = 0; i < 16; i++) {
                            int v = mask[p - 16 + i] & 0xFF;
                            mask[p + i] = (byte) ((v << 1) | carry);
                            carry = v >>> 7;
                        }
                        if (carry != 0) mask[p] ^= (byte) 0x87;
                    }
                }
                for (int i = 0; i < len; i++) buf[off + i] ^= mask[i];
                data.decrypt(buf, off, len);
                for (int i = 0; i < len; i++) buf[off + i] ^= mask[i];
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

package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Unlocking an encrypted APFS volume with its password (software encryption, one key per volume).
 *
 * The container keeps a keybag, encrypted with its own identifier, that holds the volume's key (VEK) wrapped
 * and the address of the volume's keybag. That one, encrypted with the volume's identifier, holds an
 * intermediate key (KEK) per user or recovery key, wrapped by a key derived from the password (PBKDF2,
 * HMAC-SHA256). Password, then KEK, then VEK: the VEK decrypts the volume's blocks in AES-XTS, in 512-byte
 * sectors.
 */
final class ApfsCrypto {
    private ApfsCrypto() { }

    private static final int KEYS = 0x6B657973, RECS = 0x72656373;
    private static final int TAG_VOLUME_KEY = 2, TAG_UNLOCK_RECORDS = 3, TAG_HINT = 4;

    /** Opens a wrapped key (RFC 3394) with key kek; null if kek is not the right one. */
    static byte[] unwrap(byte[] kek, byte[] wrapped) {
        int n = wrapped.length / 8 - 1;
        if (n < 1) return null;
        // With own: these few blocks skip Java's cipher, which may reject a 256-bit key.
        Aes aes = new Aes(kek, true);
        byte[] a = Arrays.copyOfRange(wrapped, 0, 8), r = Arrays.copyOfRange(wrapped, 8, 8 * (n + 1)), block = new byte[16];
        for (int j = 5; j >= 0; j--) {
            for (int i = n; i >= 1; i--) {
                long t = (long) n * j + i;
                for (int k = 0; k < 8; k++) block[k] = (byte) (a[k] ^ (byte) (t >>> (8 * (7 - k))));
                System.arraycopy(r, 8 * (i - 1), block, 8, 8);
                aes.decrypt(block, 0, 16);
                System.arraycopy(block, 0, a, 0, 8);
                System.arraycopy(block, 8, r, 8 * (i - 1), 8);
            }
        }
        for (byte x : a) if (x != (byte) 0xA6) return null;
        return r;
    }

    /** Derives a key from the password: PBKDF2 with HMAC-SHA256. */
    static byte[] pbkdf2(byte[] password, byte[] salt, int iterations, int len) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            // Java rejects an empty HMAC key: an empty password is replaced by a null byte, which comes to the same thing.
            mac.init(new SecretKeySpec(password.length == 0 ? new byte[1] : password, "HmacSHA256"));
            byte[] out = new byte[len];
            for (int block = 1, done = 0; done < len; block++) {
                mac.update(salt);
                mac.update(new byte[] { (byte) (block >>> 24), (byte) (block >>> 16), (byte) (block >>> 8), (byte) block });
                byte[] u = mac.doFinal(), t = u.clone();
                for (int i = 1; i < iterations; i++) {
                    u = mac.doFinal(u);
                    for (int k = 0; k < t.length; k++) t[k] ^= u[k];
                }
                int n = Math.min(t.length, len - done);
                System.arraycopy(t, 0, out, done, n);
                done += n;
            }
            return out;
        } catch (GeneralSecurityException e) {
            throw new IOException(Lang.t("HMAC-SHA256 indisponible dans ce Java : ") + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- keybags

    /** A keybag entry: identifier, kind, contents. */
    private static final class Key {
        byte[] uuid, data;
        int tag;
    }

    /** Reads and decrypts a keybag. Its key is the container's or the volume's identifier, repeated. */
    private static List<Key> keybag(DiskImage img, long base, int bs, long paddr, long count, byte[] uuid, int type) throws IOException {
        if (paddr <= 0 || count <= 0 || count > 64) throw new IOException(Lang.t("trousseau de clés absent"));
        byte[] b = img.read(base + paddr * bs, (int) (count * bs));
        if (Bin.u32(b, 24) != type) {
            byte[] key = new byte[32];
            System.arraycopy(uuid, 0, key, 0, 16);
            System.arraycopy(uuid, 0, key, 16, 16);
            VolumeCipher.xts(key, 512).decrypt(b, 0, b.length, paddr * (bs / 512));
            if (Bin.u32(b, 24) != type) throw new IOException(Lang.t("trousseau de clés illisible"));
        }
        if (Bin.u16(b, 32) != 2) throw new IOException(Lang.t("trousseau de clés d'une version inconnue (") + Bin.u16(b, 32) + ")");
        List<Key> out = new ArrayList<Key>();
        int n = Bin.u16(b, 34), o = 48;
        for (int i = 0; i < n && o + 24 <= b.length; i++) {
            Key k = new Key();
            k.uuid = Arrays.copyOfRange(b, o, o + 16);
            k.tag = Bin.u16(b, o + 16);
            int len = Bin.u16(b, o + 18);
            if (o + 24 + len > b.length) break;
            k.data = Arrays.copyOfRange(b, o + 24, o + 24 + len);
            out.add(k);
            o += (24 + len + 15) & ~15;
        }
        return out;
    }

    /** The volume's key and the address of its keybag, read from the container's keybag. */
    private static Key[] volumeEntries(DiskImage img, long base, int bs, byte[] containerUuid, long paddr, long count, byte[] volUuid)
            throws IOException {
        Key vek = null, records = null;
        for (Key k : keybag(img, base, bs, paddr, count, containerUuid, KEYS)) {
            if (!Arrays.equals(k.uuid, volUuid)) continue;
            if (k.tag == TAG_VOLUME_KEY) vek = k;
            if (k.tag == TAG_UNLOCK_RECORDS) records = k;
        }
        if (vek == null || records == null || records.data.length < 16) throw new IOException(Lang.t("clés du volume absentes du conteneur"));
        return new Key[] { vek, records };
    }

    private static List<Key> unlockRecords(DiskImage img, long base, int bs, Key records, byte[] volUuid) throws IOException {
        return keybag(img, base, bs, Bin.u64(records.data, 0), Bin.u64(records.data, 8), volUuid, RECS);
    }

    /** Password hint stored with the volume, or null. */
    static String hint(DiskImage img, long base, int bs, byte[] containerUuid, long paddr, long count, byte[] volUuid) {
        try {
            Key[] e = volumeEntries(img, base, bs, containerUuid, paddr, count, volUuid);
            for (Key k : unlockRecords(img, base, bs, e[1], volUuid)) {
                if (k.tag != TAG_HINT) continue;
                String s = new String(k.data, StandardCharsets.UTF_8).replace("\0", "").trim();
                if (!s.isEmpty()) return s;
            }
        } catch (IOException | RuntimeException e) {
            // no readable hint
        }
        return null;
    }

    /**
     * The volume's key (32 bytes, for AES-XTS) opened with the password; null if the password opens none of
     * the volume's records. A user's password and the recovery key both work.
     */
    static byte[] volumeKey(DiskImage img, long base, int bs, byte[] containerUuid, long paddr, long count, byte[] volUuid, char[] password)
            throws IOException {
        Key[] e = volumeEntries(img, base, bs, containerUuid, paddr, count, volUuid);
        List<byte[]> forms = new ArrayList<byte[]>();
        String typed = new String(password);
        // An accented character may be stored composed or decomposed: both forms are tried.
        for (java.text.Normalizer.Form f : new java.text.Normalizer.Form[] { null, java.text.Normalizer.Form.NFC, java.text.Normalizer.Form.NFD }) {
            byte[] b = (f == null ? typed : java.text.Normalizer.normalize(typed, f)).getBytes(StandardCharsets.UTF_8);
            boolean seen = false;
            for (byte[] x : forms) if (Arrays.equals(x, b)) seen = true;
            if (!seen) forms.add(b);
        }
        try {
            for (Key k : unlockRecords(img, base, bs, e[1], volUuid)) {
                if (k.tag != TAG_UNLOCK_RECORDS) continue;
                for (byte[] pw : forms) {
                    try {
                        byte[] kek = openKek(k.data, pw);
                        byte[] vek = kek == null ? null : openVek(e[0].data, kek);
                        if (vek != null) return vek;
                    } catch (RuntimeException ex) {
                        // a record of an unknown form: move on to the next
                    }
                }
            }
            return null;
        } finally {
            for (byte[] pw : forms) Arrays.fill(pw, (byte) 0);
        }
    }

    // ---------------------------------------------------------------- wrapped keys (DER)

    /** Value of the field with tag tag in the DER sequence b[off, end), or null. */
    private static byte[] field(byte[] b, int off, int end, int tag) {
        while (off + 2 <= end) {
            int t = b[off] & 0xFF, len = b[off + 1] & 0xFF;
            off += 2;
            if ((len & 0x80) != 0) {
                int n = len & 0x7F;
                len = 0;
                for (int i = 0; i < n; i++) len = len << 8 | (b[off++] & 0xFF);
            }
            if (len < 0 || off + len > end) return null;
            if (t == tag) return Arrays.copyOfRange(b, off, off + len);
            off += len;
        }
        return null;
    }

    /** The useful part of a wrapped key: the [3] sequence stored in the leading sequence. */
    private static byte[] inner(byte[] blob) {
        byte[] seq = field(blob, 0, blob.length, 0x30);
        return seq == null ? null : field(seq, 0, seq.length, 0xA3);
    }

    private static long number(byte[] v) {
        long n = 0;
        for (byte x : v) n = n << 8 | (x & 0xFF);
        return n;
    }

    /** True for the 128-bit keys of volumes converted from CoreStorage (old FileVault). */
    private static boolean short128(byte[] info) { return info != null && info.length >= 4 && (Bin.u32(info, 0) & 2) != 0; }

    /** Opens a record's intermediate key with the password; null if it is not the right one. */
    private static byte[] openKek(byte[] blob, byte[] password) throws IOException {
        byte[] in = inner(blob);
        if (in == null) return null;
        byte[] wrapped = field(in, 0, in.length, 0x83), iterations = field(in, 0, in.length, 0x84), salt = field(in, 0, in.length, 0x85);
        if (wrapped == null || iterations == null || salt == null || wrapped.length < 24) return null;
        long rounds = number(iterations);
        if (rounds < 1 || rounds > 50000000L) return null;
        byte[] key = pbkdf2(password, salt, (int) rounds, 32);
        try {
            if (short128(field(in, 0, in.length, 0x82))) return unwrap(Arrays.copyOf(key, 16), Arrays.copyOf(wrapped, 24));
            return wrapped.length < 40 ? null : unwrap(key, Arrays.copyOf(wrapped, 40));
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** Opens the volume's key with the intermediate key; returns the 32 bytes of the AES-XTS key. */
    private static byte[] openVek(byte[] blob, byte[] kek) throws IOException {
        byte[] in = inner(blob);
        if (in == null) return null;
        byte[] wrapped = field(in, 0, in.length, 0x83), uuid = field(in, 0, in.length, 0x81);
        if (wrapped == null || wrapped.length < 24) return null;
        if (!short128(field(in, 0, in.length, 0x82))) return wrapped.length < 40 ? null : unwrap(kek, Arrays.copyOf(wrapped, 40));
        byte[] half = unwrap(Arrays.copyOf(kek, 16), Arrays.copyOf(wrapped, 24));
        if (half == null || uuid == null) return null;
        // The second half of the key is derived from the first and the volume's identifier.
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(half);
            sha.update(uuid);
            byte[] vek = Arrays.copyOf(half, 32);
            System.arraycopy(sha.digest(), 0, vek, 16, 16);
            return vek;
        } catch (GeneralSecurityException e) {
            throw new IOException(Lang.t("SHA-256 indisponible dans ce Java"));
        }
    }
}

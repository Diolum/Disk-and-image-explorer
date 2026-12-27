package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Volumes encrypted by Linux (LUKS versions 1 and 2, made by cryptsetup). A header holds up to 32 "key slots": each one
 * contains the volume's master key, spread over a large area and encrypted with a key derived from one of the passwords.
 * Opening it needs neither Linux nor administrator rights. Nothing is written.
 */
final class Luks {
    private Luks() { }

    /** A key slot, whatever the version. */
    private static final class Slot {
        String kdf, kdfHash, afHash, cipher;
        byte[] salt;
        long iterations;
        int memory, lanes, keyBytes, areaKeyBytes, stripes;
        long area;
    }

    /** What recognizes the master key: its hash, salted. */
    private static final class Digest {
        String hash;
        byte[] salt, value;
        long iterations;
    }

    static LockedFs probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 65536) return null;
            byte[] h = img.read(start, 512);
            boolean here = magic(h, 'L', 'U', 'K', 'S');
            if (here && Bin.u16be(h, 6) == 1) return version1(img, start, bytes, h);
            if (here && Bin.u16be(h, 6) != 2) return null;
            Locked l = here ? version2(img, start, bytes, 0) : null;
            // LUKS2 keeps a second copy of its header, at one of these distances depending on its size.
            for (long at = 0x4000; l == null && at <= 0x400000 && at + 4096 < bytes; at *= 2)
                if (magic(img.read(start + at, 512), 'S', 'K', 'U', 'L')) l = version2(img, start, bytes, at);
            return l;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Cipher of the data that a LUKS header describes, once opened with this password; null when it is refused. */
    static VolumeCipher open(DiskImage img, long start, byte[] secret) throws IOException {
        // The data is elsewhere, wherever the image puts it: the length does not matter here.
        LockedFs f = probe(img, start, 1L << 60);
        if (!(f instanceof Locked)) throw new IOException(Lang.t("en-tête LUKS illisible"));
        Locked l = (Locked) f;
        if (l.refusal() != null) throw new IOException(l.refusal());
        for (Slot s : l.slots) {
            byte[] key = l.master(s, secret);
            if (key != null) return cipher(l.cipher, key, l.sectorSize);
        }
        return null;
    }

    private static boolean magic(byte[] h, char a, char b, char c, char d) {
        return h[0] == a && h[1] == b && h[2] == c && h[3] == d && h[4] == (byte) 0xBA && h[5] == (byte) 0xBE;
    }

    private static String text(byte[] b, int o, int max) {
        int n = 0;
        while (n < max && b[o + n] != 0) n++;
        return new String(b, o, n, StandardCharsets.UTF_8);
    }

    private static Locked version1(DiskImage img, long start, long bytes, byte[] first) throws IOException {
        byte[] h = Arrays.copyOf(first, 592);
        img.read(start, h, 0, 592);
        Locked l = new Locked(img, start, bytes, 1);
        l.cipher = text(h, 8, 32) + "-" + text(h, 40, 32);
        l.dataAt = Bin.be32(h, 104) * 512;
        l.keyBytes = (int) Bin.be32(h, 108);
        l.uuid = text(h, 168, 40);
        Digest d = new Digest();
        d.hash = text(h, 72, 32);
        d.value = Arrays.copyOfRange(h, 112, 132);
        d.salt = Arrays.copyOfRange(h, 132, 164);
        d.iterations = Bin.be32(h, 164);
        if (l.keyBytes <= 0 || l.keyBytes > 512 || l.dataAt < 0 || l.dataAt >= bytes) return null;
        l.digests.add(d);
        for (int i = 0; i < 8; i++) {
            int o = 208 + 48 * i;
            if (Bin.be32(h, o) != 0x00AC71F3L) continue;
            Slot s = new Slot();
            s.kdf = "pbkdf2";
            s.kdfHash = s.afHash = d.hash;
            s.iterations = Bin.be32(h, o + 4);
            s.salt = Arrays.copyOfRange(h, o + 8, o + 40);
            s.area = Bin.be32(h, o + 40) * 512;
            s.stripes = (int) Bin.be32(h, o + 44);
            s.keyBytes = s.areaKeyBytes = l.keyBytes;
            s.cipher = l.cipher;
            l.slots.add(s);
        }
        return l;
    }

    // ---------------------------------------------------------------- version 2

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new java.util.LinkedHashMap<String, Object>();
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : "";
    }

    private static long num(Map<String, Object> m, String k) throws IOException {
        try {
            return Long.parseLong(str(m, k));
        } catch (NumberFormatException e) {
            throw new IOException(Lang.t("en-tête LUKS2 incomplet : ") + k);
        }
    }

    private static byte[] base64(Map<String, Object> m, String k) { return java.util.Base64.getDecoder().decode(str(m, k)); }

    /** Reads the header copy placed at distance at from the start of the volume; null if its checksum is wrong. */
    private static Locked version2(DiskImage img, long start, long bytes, long at) throws IOException {
        byte[] h = img.read(start + at, 4096);
        long size = Bin.be64(h, 8);
        if (Bin.u16be(h, 6) != 2 || size < 16384 || size > (4 << 20) || Bin.be64(h, 256) != at || at + size > bytes) return null;
        byte[] all = img.read(start + at, (int) size);
        MessageDigest md = Kdf.hash(text(h, 72, 32));
        byte[] sum = Arrays.copyOfRange(all, 448, 448 + md.getDigestLength());
        Arrays.fill(all, 448, 512, (byte) 0);
        if (!Arrays.equals(md.digest(all), sum)) return null;
        Map<String, Object> json = Json.object(text(all, 4096, all.length - 4096));
        Locked l = new Locked(img, start, bytes, 2);
        l.label = text(h, 24, 48);
        l.uuid = text(h, 168, 40);
        Map<String, Object> segments = map(json.get("segments"));
        List<Object> wanted = map(json.get("config")).get("requirements") == null ? null
                : new ArrayList<Object>(map(map(json.get("config")).get("requirements")).values());
        if (wanted != null && !wanted.isEmpty() && wanted.toString().contains("reencrypt")) l.refusal = Lang.t("son chiffrement était en cours de changement (cryptsetup reencrypt) : terminer l'opération sous Linux");
        for (Object o : segments.values()) {
            Map<String, Object> seg = map(o);
            if (!str(seg, "type").equals("crypt")) {
                l.refusal = Lang.t("il est chiffré par le disque lui-même (OPAL)");
                break;
            }
            if (seg.get("integrity") != null) l.refusal = Lang.t("il contient des données de contrôle d'intégrité (dm-integrity), non prises en charge");
            l.cipher = str(seg, "encryption");
            l.dataAt = num(seg, "offset");
            l.dataBytes = str(seg, "size").equals("dynamic") ? 0 : num(seg, "size");
            l.sectorSize = (int) num(seg, "sector_size");
            l.firstNumber = num(seg, "iv_tweak");
            break;
        }
        for (Object o : map(json.get("digests")).values()) {
            Map<String, Object> m = map(o);
            if (!str(m, "type").equals("pbkdf2")) continue;
            Digest d = new Digest();
            d.hash = str(m, "hash");
            d.salt = base64(m, "salt");
            d.value = base64(m, "digest");
            d.iterations = num(m, "iterations");
            l.digests.add(d);
        }
        for (Object o : map(json.get("keyslots")).values()) {
            Map<String, Object> m = map(o), area = map(m.get("area")), kdf = map(m.get("kdf")), af = map(m.get("af"));
            if (!str(m, "type").equals("luks2") || !str(area, "type").equals("raw")) continue;
            Slot s = new Slot();
            s.keyBytes = (int) num(m, "key_size");
            s.areaKeyBytes = (int) num(area, "key_size");
            s.area = num(area, "offset");
            s.cipher = str(area, "encryption");
            s.stripes = (int) num(af, "stripes");
            s.afHash = str(af, "hash");
            s.kdf = str(kdf, "type");
            s.salt = base64(kdf, "salt");
            if (s.kdf.equals("pbkdf2")) {
                s.kdfHash = str(kdf, "hash");
                s.iterations = num(kdf, "iterations");
            } else {
                s.iterations = num(kdf, "time");
                s.memory = (int) num(kdf, "memory");
                s.lanes = (int) num(kdf, "cpus");
            }
            l.keyBytes = s.keyBytes;
            l.slots.add(s);
        }
        return l;
    }

    // ---------------------------------------------------------------- ciphers

    /** A cipher from its Linux name, such as aes-xts-plain64 or aes-cbc-essiv:sha256. */
    private static VolumeCipher cipher(String name, byte[] key, int sectorSize) throws IOException {
        String no = refusal(name, key.length);
        if (no != null) throw new IOException(no);
        int step = sectorSize / 512;
        if (name.startsWith("aes-xts-")) return VolumeCipher.xts(key, sectorSize, step);
        byte[] essiv = null;
        int p = name.indexOf("essiv:");
        if (p >= 0) essiv = Kdf.hash(name.substring(p + 6)).digest(key);
        return VolumeCipher.linuxCbc(key, sectorSize, step, !name.endsWith("-plain"), essiv);
    }

    private static String refusal(String name, int keyBytes) {
        boolean xts = name.equals("aes-xts-plain64") || name.equals("aes-xts-plain");
        boolean cbc = name.equals("aes-cbc-plain") || name.equals("aes-cbc-plain64") || name.equals("aes-cbc-essiv:sha256");
        if (xts && (keyBytes == 32 || keyBytes == 64)) return null;
        if (cbc && (keyBytes == 16 || keyBytes == 32)) return null;
        return Lang.t("chiffrement ") + name + Lang.t(" avec une clé de ") + keyBytes * 8 + Lang.t(" bits, non pris en charge");
    }

    // ---------------------------------------------------------------- volume

    private static final class Locked extends LockedFs {
        private final DiskImage img;
        private final long start, bytes;
        private final int version;
        private final List<Slot> slots = new ArrayList<Slot>();
        private final List<Digest> digests = new ArrayList<Digest>();
        private String cipher = "", uuid = "", label = "", refusal;
        private long dataAt, dataBytes, firstNumber;
        private int keyBytes, sectorSize = 512;

        Locked(DiskImage img, long start, long bytes, int version) {
            this.img = img;
            this.start = start;
            this.bytes = bytes;
            this.version = version;
        }

        @Override public String typeName() { return "LUKS" + version; }

        @Override public String label() { return label.isEmpty() ? null : label; }

        @Override String prompt() { return Lang.t("Entrez l'un de ses mots de passe."); }

        @Override String hint() {
            StringBuilder s = new StringBuilder();
            s.append(slots.size()).append(slots.size() > 1 ? Lang.t(" mots de passe ou clés enregistrés. ") : Lang.t(" mot de passe ou clé enregistré. "));
            int mb = 0;
            for (Slot k : slots) mb = Math.max(mb, k.memory >> 10);
            if (mb > 0) s.append(Lang.t("Le calcul de la clé demande ")).append(mb).append(Lang.t(" Mo de mémoire. "));
            return s.append(Lang.t("Identifiant : ")).append(uuid).append('.').toString();
        }

        @Override String refusal() {
            if (refusal != null) return refusal;
            if (slots.isEmpty()) return Lang.t("tous ses mots de passe ont été effacés de l'en-tête : sa clé n'existe plus");
            if (digests.isEmpty()) return Lang.t("en-tête LUKS2 incomplet : ") + "digests";
            return Luks.refusal(cipher, keyBytes);
        }

        @Override boolean offersKeyFile() { return true; }

        @Override Opened unlock(java.io.File keyFile) throws IOException {
            if (keyFile.length() > (8 << 20)) throw new IOException(Lang.t("fichier de clé trop grand : 8 Mo au plus"));
            return open(Files.readAllBytes(keyFile.toPath()), Lang.t("fichier de clé refusé par ce volume LUKS"));
        }

        @Override Opened unlock(char[] secret) throws IOException {
            java.nio.ByteBuffer b = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(secret));
            byte[] p = new byte[b.remaining()];
            b.get(p);
            Arrays.fill(b.array(), (byte) 0);
            try {
                return open(p, Lang.t("mot de passe refusé par ce volume LUKS"));
            } finally {
                Arrays.fill(p, (byte) 0);
            }
        }

        private Opened open(byte[] secret, String rejected) throws IOException {
            String no = refusal();
            if (no != null) throw new IOException(no);
            IOException trouble = null;
            for (Slot s : slots) {
                byte[] key;
                try {
                    key = master(s, secret);
                } catch (IOException e) {
                    trouble = e;
                    continue;
                }
                if (key == null) continue;
                long size = bytes - dataAt;
                if (dataBytes > 0) size = Math.min(size, dataBytes);
                View v = new View(img, start + dataAt, size / sectorSize * sectorSize, Luks.cipher(cipher, key, sectorSize), firstNumber);
                Arrays.fill(key, (byte) 0);
                FileSystem fs = Disk.probe(v, 0, v.size());
                String how = cipher.toUpperCase(java.util.Locale.ROOT).replace("-PLAIN64", "").replace("-PLAIN", "").replace("-ESSIV:SHA256", "") + " "
                        + (cipher.contains("xts") ? keyBytes * 4 : keyBytes * 8) + " bits";
                return new Opened(fs, v, (fs != null ? fs.typeName() : Lang.t("contenu non reconnu")) + " (" + typeName() + ")", typeName() + ", " + how);
            }
            throw trouble != null ? trouble : new IOException(rejected);
        }

        /** The master key opened from a key slot with this password, or null when it is not the right one. */
        private byte[] master(Slot s, byte[] secret) throws IOException {
            if (s.stripes <= 0 || s.stripes > 100000 || s.keyBytes <= 0 || s.keyBytes > 512) throw new IOException(Lang.t("emplacement de clé LUKS invalide"));
            byte[] k;
            if (s.kdf.equals("pbkdf2")) k = Kdf.pbkdf2(s.kdfHash, secret, s.salt, s.iterations, s.areaKeyBytes);
            else if (s.kdf.equals("argon2id") || s.kdf.equals("argon2i"))
                k = Kdf.argon2(s.kdf.equals("argon2id") ? 2 : 1, secret, s.salt, (int) s.iterations, s.memory, s.lanes, s.areaKeyBytes);
            else throw new IOException(Lang.t("méthode de calcul de clé inconnue : ") + s.kdf);
            int n = s.keyBytes * s.stripes;
            byte[] area = img.read(start + s.area, (n + 511) / 512 * 512);
            Luks.cipher(s.cipher, k, 512).decrypt(area, 0, area.length, 0);
            byte[] key = merge(area, s.keyBytes, s.stripes, s.afHash);
            for (Digest d : digests) if (Arrays.equals(Kdf.pbkdf2(d.hash, key, d.salt, d.iterations, d.value.length), d.value)) return key;
            return null;
        }

        /** Puts back together a key spread over many stripes, all of which are needed (the "anti-forensic" splitter). */
        private static byte[] merge(byte[] area, int len, int stripes, String hash) throws IOException {
            MessageDigest md = Kdf.hash(hash);
            int n = md.getDigestLength();
            byte[] d = new byte[len];
            for (int s = 0; s < stripes; s++) {
                for (int i = 0; i < len; i++) d[i] ^= area[s * len + i];
                if (s == stripes - 1) break;
                for (int i = 0; i * n < len; i++) {
                    md.update(new byte[] { (byte) (i >> 24), (byte) (i >> 16), (byte) (i >> 8), (byte) i });
                    md.update(d, i * n, Math.min(n, len - i * n));
                    System.arraycopy(md.digest(), 0, d, i * n, Math.min(n, len - i * n));
                }
            }
            return d;
        }

        @Override public List<String[]> info() {
            List<String[]> l = new ArrayList<String[]>();
            l.add(new String[] { Lang.t("Chiffrement"), typeName() + ", " + cipher + ", " + keyBytes * 8 + " bits" });
            if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
            l.add(new String[] { Lang.t("Identifiant"), uuid });
            for (int i = 0; i < slots.size(); i++) {
                Slot s = slots.get(i);
                l.add(new String[] { Lang.t("Emplacement de clé ") + (i + 1), s.kdf.equals("pbkdf2") ? "PBKDF2 " + s.kdfHash + ", " + s.iterations + Lang.t(" tours")
                        : s.kdf + ", " + (s.memory >> 10) + Lang.t(" Mo de mémoire, ") + s.iterations + Lang.t(" passes") });
            }
            return l;
        }
    }

    /** The decrypted contents of the volume, read on demand. */
    private static final class View extends DiskImage {
        private final DiskImage img;
        private final long start, size, number;
        private final VolumeCipher cipher;

        View(DiskImage img, long start, long size, VolumeCipher cipher, long number) {
            this.img = img;
            this.start = start;
            this.size = size;
            this.cipher = cipher;
            this.number = number;
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume LUKS déverrouillé"); }

        @Override public String writeRefusal() { return Lang.t("un volume LUKS déverrouillé est en lecture seule"); }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            int ss = cipher.sectorSize;
            while (len > 0) {
                if (pos < 0 || pos >= size) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                long first = pos / ss;
                int skip = (int) (pos - first * ss), whole = (int) Math.min(size - first * ss, Math.min(1 << 20, ((long) skip + len + ss - 1) / ss * ss));
                int n = Math.min(len, whole - skip);
                if (skip == 0 && n == whole) {
                    img.read(start + pos, buf, off, n);
                    cipher.decrypt(buf, off, n, number + first * (ss / 512));
                } else {
                    byte[] t = img.read(start + first * ss, whole);
                    cipher.decrypt(t, 0, whole, number + first * (ss / 512));
                    System.arraycopy(t, skip, buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }
    }
}

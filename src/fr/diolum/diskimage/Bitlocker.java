package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Volumes encrypted by BitLocker (Windows Vista to 11, "BitLocker To Go" sticks included).
 *
 * The boot sector points to three copies of an information block. Each one holds the volume's key (FVEK)
 * encrypted by a master key (VMK), which is itself stored once per unlock method: password, 48-digit recovery
 * key, .BEK key file, TPM chip, or a clear key when protection is suspended. Password and recovery key are
 * turned into a key by a million SHA-256 rounds.
 *
 * Once the FVEK is obtained, each sector decrypts on its own (AES-CBC, with or without a diffuser, or AES-XTS).
 * The volume's first sectors are stored elsewhere, the information blocks read as zeros, and a volume still being
 * encrypted is only partly encrypted: View takes care of all this.
 */
final class Bitlocker {
    private Bitlocker() { }

    private static final byte[] INFO_GUID = guid("4967d63b-2e29-4ad8-8399-f6a339e3d001");
    private static final byte[] EOW_GUID = guid("92a84d3b-dd80-4d0e-9e4e-b1e3284eaed8");

    private static final int ROLE_VMK = 2, ROLE_FVEK = 3, ROLE_STARTUP = 6, ROLE_DESCRIPTION = 7;
    private static final int T_KEY = 1, T_UNICODE = 2, T_STRETCH = 3, T_AES_CCM = 5, T_VMK = 8, T_EXTERNAL = 9;
    private static final int STATE_DECRYPTED = 1, STATE_SWITCHING_DIRTY = 2;
    private static final int P_EXTERNAL = 0x0200, P_RECOVERY = 0x0800, P_PASSPHRASE = 0x2000;

    /** An identifier written as in Windows, to its 16 bytes on the disk. */
    private static byte[] guid(String s) {
        String h = s.replace("-", "");
        byte[] b = new byte[16];
        int[] order = { 3, 2, 1, 0, 5, 4, 7, 6, 8, 9, 10, 11, 12, 13, 14, 15 };
        for (int i = 0; i < 16; i++) b[order[i]] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static String guidText(byte[] b, int o) {
        return String.format("%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X", Bin.u32(b, o), Bin.u16(b, o + 4), Bin.u16(b, o + 6),
                b[o + 8] & 0xFF, b[o + 9] & 0xFF, b[o + 10] & 0xFF, b[o + 11] & 0xFF, b[o + 12] & 0xFF, b[o + 13] & 0xFF, b[o + 14] & 0xFF,
                b[o + 15] & 0xFF);
    }

    private static int find(byte[] b, byte[] pattern) {
        for (int i = 0; i + pattern.length <= b.length; i++) {
            int k = 0;
            while (k < pattern.length && b[i + k] == pattern[k]) k++;
            if (k == pattern.length) return i;
        }
        return -1;
    }

    private static long crc32(byte[] b, int off, int len) {
        CRC32 c = new CRC32();
        c.update(b, off, len);
        return c.getValue();
    }

    // ---------------------------------------------------------------- information-block data

    /** An element ("datum") of an information block: role, type, contents. Some contain others. */
    private static final class Datum {
        int role, type;
        byte[] data;

        /** Elements stored inside this one, after a skip-byte header. */
        List<Datum> nested(int skip) { return skip > data.length ? new ArrayList<Datum>() : parse(data, skip, data.length); }

        Datum child(int skip, int wanted) {
            for (Datum d : nested(skip)) if (d.type == wanted) return d;
            return null;
        }
    }

    private static List<Datum> parse(byte[] b, int off, int end) {
        List<Datum> out = new ArrayList<Datum>();
        while (off + 8 <= end) {
            int size = Bin.u16(b, off);
            if (size < 8 || off + size > end) break;
            Datum d = new Datum();
            d.role = Bin.u16(b, off + 2);
            d.type = Bin.u16(b, off + 4);
            d.data = Arrays.copyOfRange(b, off + 8, off + size);
            out.add(d);
            off += size;
        }
        return out;
    }

    /** Elements of a dataset (48-byte header: size, version, start and end of the elements...). */
    private static List<Datum> dataset(byte[] b, int off) {
        long size = Bin.u32(b, off), from = Bin.u32(b, off + 8), to = Bin.u32(b, off + 12);
        if (from < 48 || to < from || to > size || off + to > b.length) return new ArrayList<Datum>();
        return parse(b, off + (int) from, off + (int) to);
    }

    // ---------------------------------------------------------------- keys

    private static byte[] sha256(byte[]... parts) throws IOException {
        try {
            MessageDigest m = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) m.update(p);
            return m.digest();
        } catch (GeneralSecurityException e) {
            throw new IOException(Lang.t("SHA-256 indisponible dans ce Java"));
        }
    }

    /** Turns a password hash into a key: 1,048,576 chained SHA-256 rounds with the volume's salt. */
    static byte[] stretch(byte[] hash, byte[] salt) throws IOException {
        try {
            MessageDigest m = MessageDigest.getInstance("SHA-256");
            byte[] d = new byte[88];
            System.arraycopy(hash, 0, d, 32, 32);
            System.arraycopy(salt, 0, d, 64, 16);
            for (long i = 0; i < 0x100000; i++) {
                for (int k = 0; k < 8; k++) d[80 + k] = (byte) (i >>> (8 * k));
                m.update(d);
                m.digest(d, 0, 32);
            }
            return Arrays.copyOf(d, 32);
        } catch (GeneralSecurityException e) {
            throw new IOException(Lang.t("SHA-256 indisponible dans ce Java"));
        }
    }

    /**
     * Recovery key: eight groups of six digits, each a multiple of 11. Returns the hash derived from it,
     * or null if the text is not in that form.
     */
    static byte[] recoveryHash(String text) throws IOException {
        String digits = text.replaceAll("[\\s\\-_.]", "");
        if (!digits.matches("\\d{48}")) return null;
        byte[] key = new byte[16];
        for (int g = 0; g < 8; g++) {
            int v = Integer.parseInt(digits.substring(6 * g, 6 * g + 6));
            if (v % 11 != 0 || v >= 720896) return null;
            key[2 * g] = (byte) (v / 11);
            key[2 * g + 1] = (byte) (v / 11 >>> 8);
        }
        return sha256(key);
    }

    /**
     * What is wrong with a mistyped recovery key: the number of digits, or the faulty group (each group
     * carries its own check). The group is named only by its rank: the key is never shown again.
     */
    static String recoveryProblem(String text) {
        String digits = text.replaceAll("[\\s\\-_.]", "");
        if (digits.length() != 48)
            return Lang.t("elle compte 48 chiffres, en huit groupes de six (") + digits.length() + Lang.t(" chiffres saisis).");
        for (int g = 0; g < 8; g++) {
            int v = Integer.parseInt(digits.substring(6 * g, 6 * g + 6));
            if (v % 11 != 0 || v >= 720896) return Lang.t("le groupe ") + (g + 1) + Lang.t(" sur 8 contient une faute de frappe.");
        }
        return Lang.t("elle compte 48 chiffres, en huit groupes de six.");
    }

    /**
     * Opens an element encrypted with AES-CCM (a 12-byte nonce and counter, a 16-byte seal, then the data).
     * Returns null when the key is wrong: the seal does not match.
     */
    static byte[] unbox(byte[] box, byte[] key) {
        if (box.length < 28 || (key.length != 16 && key.length != 32)) return null;
        Aes aes = new Aes(key, true);
        int n = box.length - 28;
        byte[] ctr = new byte[16], plain = new byte[n], mac = Arrays.copyOfRange(box, 12, 28);
        ctr[0] = 2;
        System.arraycopy(box, 0, ctr, 1, 12);
        byte[] s0 = ctr.clone();
        aes.encrypt(s0, 0, 16);
        for (int i = 0; i < 16; i++) mac[i] ^= s0[i];
        for (int p = 0, c = 1; p < n; p += 16, c++) {
            byte[] s = ctr.clone();
            s[13] = (byte) (c >>> 16);
            s[14] = (byte) (c >>> 8);
            s[15] = (byte) c;
            aes.encrypt(s, 0, 16);
            for (int i = 0; i < 16 && p + i < n; i++) plain[p + i] = (byte) (box[28 + p + i] ^ s[i]);
        }
        // Seal: a CBC-MAC of the decrypted data, preceded by its length.
        byte[] x = new byte[16];
        x[0] = 0x3A;
        System.arraycopy(box, 0, x, 1, 12);
        x[13] = (byte) (n >>> 16);
        x[14] = (byte) (n >>> 8);
        x[15] = (byte) n;
        aes.encrypt(x, 0, 16);
        for (int p = 0; p < n; p += 16) {
            for (int i = 0; i < 16 && p + i < n; i++) x[i] ^= plain[p + i];
            aes.encrypt(x, 0, 16);
        }
        return Arrays.equals(x, mac) ? plain : null;
    }

    /** The key carried by a decrypted "key" element (8-byte element header, type and flags, then the key). */
    private static byte[] keyOf(byte[] datum) {
        if (datum == null || datum.length < 12 || Bin.u16(datum, 4) != T_KEY) return null;
        return Arrays.copyOfRange(datum, 12, Math.min(datum.length, Bin.u16(datum, 0)));
    }

    // ---------------------------------------------------------------- locked volume

    static LockedFs probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 65536 || start + 512 > img.size()) return null;
            byte[] boot = img.read(start, 512);
            int ss = Bin.u16(boot, 11), spc = Bin.u8(boot, 13);
            if (ss != 512 && ss != 1024 && ss != 2048 && ss != 4096) return null;
            long[] info = new long[3], eow = new long[0];
            int g = find(boot, EOW_GUID);
            if (g >= 0 && g + 56 <= 512) {
                for (int i = 0; i < 3; i++) info[i] = Bin.u64(boot, g + 16 + 8 * i);
                eow = new long[] { Bin.u64(boot, g + 40), Bin.u64(boot, g + 48) };
            } else if ((g = find(boot, INFO_GUID)) >= 0 && g + 40 <= 512) {
                for (int i = 0; i < 3; i++) info[i] = Bin.u64(boot, g + 16 + 8 * i);
            } else if (Bin.latin1(boot, 3, 8).equals("-FVE-FS-")) {
                info = new long[] { Bin.u64(boot, 0x38) * ss * spc };
            } else {
                return null;
            }
            Locked l = new Locked(img, start, bytes, ss, ss * Math.max(spc, 1));
            for (long off : info) if (l.information == null && off > 0 && off + 512 <= bytes) l.readInformation(off);
            if (l.information == null) return null;
            // The two copies of the encryption plans: the first valid one is used, but each takes up a reserved area.
            for (long off : eow) {
                if (off <= 0 || off + 4096 > bytes) continue;
                Eow e = Eow.read(img, start, off);
                if (e == null) continue;
                if (l.eow == null) l.eow = e;
                else l.eowOthers.add(e);
            }
            return l;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A BitLocker volume whose key has not been given yet. */
    static final class Locked extends LockedFs {
        private final DiskImage img;
        private final long start, bytes;
        private final int ss, cluster;
        /** The valid information block kept (64-byte header, then the dataset). */
        private byte[] information;
        private List<Datum> data;
        private int version, state;
        private long stateOffset, stateSize, virtSectors, virtOffset;
        private final long[] infoOffsets = new long[3];
        private Eow eow;
        private final List<Eow> eowOthers = new ArrayList<Eow>();

        Locked(DiskImage img, long start, long bytes, int ss, int cluster) {
            this.img = img;
            this.start = start;
            this.bytes = bytes;
            this.ss = ss;
            this.cluster = cluster;
        }

        /** Reads the information block placed at off in the volume; it is kept only if its checksum is correct. */
        void readInformation(long off) throws IOException {
            byte[] h = img.read(start + off, 64);
            if (!Bin.latin1(h, 0, 8).equals("-FVE-FS-")) return;
            int v = Bin.u16(h, 10), size = Bin.u16(h, 8);
            if (v >= 2) size <<= 4;
            if (size < 112 || size > (1 << 20) || off + size + 8 > Math.min(bytes, img.size() - start)) return;
            byte[] b = img.read(start + off, size + 8);
            if (crc32(b, 0, size) != Bin.u32(b, size + 4)) return;
            information = Arrays.copyOf(b, size);
            version = v;
            state = Bin.u16(b, 12);
            stateOffset = Bin.u64(b, 16);
            stateSize = Bin.u32(b, 24);
            virtSectors = Bin.u32(b, 28);
            for (int i = 0; i < 3; i++) infoOffsets[i] = Bin.u64(b, 32 + 8 * i);
            virtOffset = Bin.u64(b, 56);
            data = dataset(information, 64);
        }

        @Override public String typeName() { return "BitLocker"; }

        /** Size of the volume from its information, 0 when it does not give it (encryption not finished). */
        long volumeBytes() {
            long last = 0;
            for (long o : infoOffsets) last = Math.max(last, o + 0x10000);
            return state == 4 && stateOffset >= last ? stateOffset : 0;
        }

        /** Master keys stored for an unlock method (0x0800: recovery, 0x2000: password...). */
        private List<Datum> vmks(int protector) {
            List<Datum> out = new ArrayList<Datum>();
            for (Datum d : data)
                if (d.role == ROLE_VMK && d.type == T_VMK && d.data.length >= 28 && (Bin.u16(d.data, 26) & 0xFF00) == protector) out.add(d);
            return out;
        }

        /** A master key kept with its clear key: protection suspended. */
        private Datum clearVmk() {
            for (Datum d : data)
                if (d.role == ROLE_VMK && d.type == T_VMK && d.data.length >= 28 && Bin.u16(d.data, 26) <= 0xFF && d.child(28, T_KEY) != null)
                    return d;
            return null;
        }

        private String description() {
            for (Datum d : data)
                if (d.role == ROLE_DESCRIPTION && d.type == T_UNICODE)
                    return new String(d.data, StandardCharsets.UTF_16LE).replace("\0", "").trim();
            return null;
        }

        private boolean decrypted() { return state == STATE_DECRYPTED; }

        @Override String refusal() {
            if (decrypted() || clearVmk() != null) return null;
            if (vmks(P_PASSPHRASE).isEmpty() && vmks(P_RECOVERY).isEmpty() && vmks(P_EXTERNAL).isEmpty())
                return Lang.t("il n'a ni mot de passe, ni clé de récupération, ni fichier de clé : sa clé n'existe que dans la puce TPM du PC");
            return null;
        }

        @Override String prompt() {
            boolean pass = !vmks(P_PASSPHRASE).isEmpty(), rec = !vmks(P_RECOVERY).isEmpty(), bek = !vmks(P_EXTERNAL).isEmpty();
            String s = pass && rec ? Lang.t("Entrez son mot de passe, ou sa clé de récupération de 48 chiffres.")
                    : pass ? Lang.t("Entrez son mot de passe.")
                            : rec ? Lang.t("Entrez sa clé de récupération de 48 chiffres. Le mot de passe de la session Windows ne convient pas.")
                                    : Lang.t("Ce volume n'a ni mot de passe ni clé de récupération.");
            return bek ? s + Lang.t(" Un fichier de clé .BEK convient aussi.") : s;
        }

        @Override String hint() {
            StringBuilder s = new StringBuilder();
            String d = description();
            if (d != null && !d.isEmpty()) s.append(Lang.t("Volume : ")).append(d).append(". ");
            List<Datum> rec = vmks(P_RECOVERY);
            if (!rec.isEmpty()) {
                s.append(rec.size() > 1 ? Lang.t("Identifiants des clés de récupération : ") : Lang.t("Identifiant de la clé de récupération : "));
                for (int i = 0; i < rec.size(); i++) s.append(i > 0 ? ", " : "").append(guidText(rec.get(i).data, 0));
                s.append('.');
            }
            return s.length() == 0 ? null : s.toString().trim();
        }

        @Override boolean acceptsKeyFile() { return !vmks(P_EXTERNAL).isEmpty(); }

        // Any BitLocker volume can be offered a key file: it is tried, and if it does not fit, that is explained.
        @Override boolean offersKeyFile() { return true; }

        @Override public List<String[]> info() {
            List<String[]> l = new ArrayList<String[]>();
            l.add(new String[] { Lang.t("Chiffrement"), Lang.t("BitLocker (verrouillé)") });
            String d = description();
            if (d != null && !d.isEmpty()) l.add(new String[] { "Description", d });
            StringBuilder p = new StringBuilder();
            if (!vmks(P_PASSPHRASE).isEmpty()) p.append(Lang.t("mot de passe, "));
            if (!vmks(P_RECOVERY).isEmpty()) p.append(Lang.t("clé de récupération, "));
            if (!vmks(P_EXTERNAL).isEmpty()) p.append(Lang.t("fichier de clé, "));
            if (!vmks(0x0100).isEmpty() || !vmks(0x0400).isEmpty() || !vmks(0x0500).isEmpty()) p.append(Lang.t("puce TPM, "));
            if (clearVmk() != null) p.append(Lang.t("clé en clair (protection suspendue), "));
            if (p.length() > 2) l.add(new String[] { Lang.t("Déverrouillage par"), p.substring(0, p.length() - 2) });
            for (Datum r : vmks(P_RECOVERY)) l.add(new String[] { Lang.t("Clé de récupération"), Lang.t("identifiant ") + guidText(r.data, 0) });
            String no = refusal();
            if (no != null) l.add(new String[] { Lang.t("Déverrouillage"), Lang.t("impossible : ") + no });
            return l;
        }

        /** Tries a derived key against the master keys of an unlock method; returns the master key or null. */
        private byte[] tryUserKey(int protector, byte[] hash) throws IOException {
            for (Datum vmk : vmks(protector)) {
                Datum stretch = vmk.child(28, T_STRETCH), box = vmk.child(28, T_AES_CCM);
                if (stretch == null || box == null || stretch.data.length < 20) continue;
                byte[] key = stretch(hash, Arrays.copyOfRange(stretch.data, 4, 20));
                byte[] master = keyOf(unbox(box.data, key));
                Arrays.fill(key, (byte) 0);
                if (master != null) return master;
            }
            return null;
        }

        @Override Opened unlock(char[] secret) throws IOException {
            String no = refusal();
            if (no != null) throw new IOException(Lang.t("Déverrouillage impossible : ") + no + ".");
            String typed = new String(secret);
            byte[] master = null;
            byte[] recovery = recoveryHash(typed.trim());
            if (recovery != null) master = tryUserKey(P_RECOVERY, recovery);
            if (master == null && !vmks(P_PASSPHRASE).isEmpty())
                master = tryUserKey(P_PASSPHRASE, sha256(sha256(typed.getBytes(StandardCharsets.UTF_16LE))));
            if (master == null) {
                boolean looksLikeKey = typed.replaceAll("[\\s\\-_.]", "").matches("\\d{40,56}");
                if (looksLikeKey && recovery == null)
                    throw new IOException(Lang.t("Clé de récupération mal saisie : ") + recoveryProblem(typed));
                if (recovery != null)
                    throw new IOException(Lang.t("Clé de récupération refusée : ce n'est pas celle de ce volume. ") + (hint() == null ? "" : hint()));
                if (vmks(P_PASSPHRASE).isEmpty())
                    throw new IOException(Lang.t("Ce volume n'a pas de mot de passe : il faut sa clé de récupération de 48 chiffres")
                            + (acceptsKeyFile() ? Lang.t(" ou son fichier de clé .BEK.") : "."));
                throw new IOException(Lang.t("Mot de passe incorrect."));
            }
            return open(master);
        }

        @Override Opened unlock(File keyFile) throws IOException {
            if (keyFile.length() > (1 << 20)) throw new IOException(Lang.t("Ce fichier n'est pas un fichier de clé BitLocker (.BEK)."));
            byte[] f = java.nio.file.Files.readAllBytes(keyFile.toPath());
            if (f.length < 48) throw new IOException(Lang.t("Ce fichier n'est pas un fichier de clé BitLocker (.BEK)."));
            for (Datum d : dataset(f, 0)) {
                if (d.role != ROLE_STARTUP || d.type != T_EXTERNAL || d.data.length < 24) continue;
                Datum key = d.child(24, T_KEY);
                if (key == null || key.data.length < 4) continue;
                byte[] external = Arrays.copyOfRange(key.data, 4, key.data.length);
                if (vmks(P_EXTERNAL).isEmpty())
                    throw new IOException(Lang.t("Ce volume n'a pas de protecteur par fichier de clé : il faut son mot de passe ou sa clé de récupération de 48 chiffres."));
                for (Datum vmk : vmks(P_EXTERNAL)) {
                    if (!Arrays.equals(Arrays.copyOf(vmk.data, 16), Arrays.copyOf(d.data, 16))) continue;
                    Datum box = vmk.child(28, T_AES_CCM);
                    byte[] master = box == null ? null : keyOf(unbox(box.data, external));
                    if (master != null) return open(master);
                }
                throw new IOException(Lang.t("Ce fichier de clé (") + guidText(d.data, 0) + Lang.t(") n'est pas celui de ce volume."));
            }
            throw new IOException(Lang.t("Ce fichier n'est pas un fichier de clé BitLocker (.BEK)."));
        }

        @Override Opened unlockFree() {
            try {
                if (decrypted()) return view(null, 0);
                Datum vmk = clearVmk();
                if (vmk == null) return null;
                Datum clear = vmk.child(28, T_KEY), box = vmk.child(28, T_AES_CCM);
                if (clear == null || box == null || clear.data.length < 4) return null;
                byte[] master = keyOf(unbox(box.data, Arrays.copyOfRange(clear.data, 4, clear.data.length)));
                if (master == null) return null;
                Opened o = open(master);
                return new Opened(o.fs, o.own, o.kind, o.note + Lang.t(", protection suspendue : la clé est en clair sur le disque, rien à saisir"));
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        /** With the master key: opens the volume's key, then the volume. */
        private Opened open(byte[] master) throws IOException {
            for (Datum d : data) {
                if (d.role != ROLE_FVEK || d.type != T_AES_CCM) continue;
                byte[] plain = unbox(d.data, master);
                byte[] fvek = keyOf(plain);
                if (fvek == null) continue;
                return view(fvek, Bin.u16(plain, 8));
            }
            throw new IOException(Lang.t("La clé du volume n'a pas pu être ouverte (informations BitLocker incomplètes)."));
        }

        private Opened view(byte[] fvek, int method) throws IOException {
            VolumeCipher cipher = null;
            String name = Lang.t("sans chiffrement");
            if (fvek != null) {
                switch (method) {
                    case 0x8000: cipher = VolumeCipher.cbc(fvek, 16, slice(fvek, 32, 16), ss); name = Lang.t("AES-CBC 128 bits avec diffuseur"); break;
                    case 0x8001: cipher = VolumeCipher.cbc(fvek, 32, slice(fvek, 32, 32), ss); name = Lang.t("AES-CBC 256 bits avec diffuseur"); break;
                    case 0x8002: cipher = VolumeCipher.cbc(fvek, 16, null, ss); name = Lang.t("AES-CBC 128 bits"); break;
                    case 0x8003: cipher = VolumeCipher.cbc(fvek, 32, null, ss); name = Lang.t("AES-CBC 256 bits"); break;
                    case 0x8004: cipher = VolumeCipher.xts(slice(fvek, 0, 32), ss); name = Lang.t("AES-XTS 128 bits"); break;
                    case 0x8005: cipher = VolumeCipher.xts(slice(fvek, 0, 64), ss); name = Lang.t("AES-XTS 256 bits"); break;
                    default: throw new IOException(Lang.t("Méthode de chiffrement BitLocker inconnue (0x") + Integer.toHexString(method) + ").");
                }
            }
            View v = new View(this, cipher, name);
            FileSystem fs = Disk.probe(v, 0, v.size());
            if (fs instanceof LockedFs) fs = null;
            String kind = (fs != null ? fs.typeName() : Lang.t("contenu non reconnu")) + (fvek == null ? Lang.t(" (BitLocker désactivé)") : " (BitLocker)");
            return new Opened(fs, v, kind, fvek == null ? Lang.t("BitLocker présent mais désactivé, aucun mot de passe nécessaire") : name);
        }

        private static byte[] slice(byte[] b, int off, int len) throws IOException {
            if (b.length < off + len) throw new IOException(Lang.t("Clé du volume trop courte pour sa méthode de chiffrement."));
            return Arrays.copyOfRange(b, off, off + len);
        }
    }

    // ---------------------------------------------------------------- encryption on write (Windows 10 and 11)

    /**
     * Plans of "encrypt on write": the volume is split into chunks, and one bit per chunk says whether it is
     * already encrypted. This is the case of volumes where only the used space has been encrypted.
     */
    private static final class Eow {
        long offset, size, chunk, convLogSize;
        /** Per plan: start and size of the covered area, position and size of the plan, position of its log. */
        final List<long[]> regions = new ArrayList<long[]>();
        final List<byte[]> bitmaps = new ArrayList<byte[]>();
        final List<Long> bits = new ArrayList<Long>();

        static Eow read(DiskImage img, long start, long off) throws IOException {
            byte[] h = img.read(start + off, 4096);
            if (!Bin.latin1(h, 0, 8).equals("FVE-EOW\0")) return null;
            int header = Bin.u16(h, 8), size = Bin.u16(h, 10);
            if (header < 56 || size < header || size > 4096) return null;
            byte[] c = Arrays.copyOf(h, size);
            Arrays.fill(c, 36, 40, (byte) 0);
            if (crc32(c, 0, size) != Bin.u32(h, 36)) return null;
            Eow e = new Eow();
            e.offset = off;
            e.size = size;
            e.chunk = Bin.u32(h, 20);
            e.convLogSize = Bin.u32(h, 24);
            if (e.chunk <= 0) return null;
            for (int i = header; i + 8 <= size; i += 8) {
                long at = Bin.u64(h, i);
                byte[] b = img.read(start + at, 60);
                if (!Bin.latin1(b, 0, 10).equals("FVE-EOWBM\0")) continue;
                long total = Bin.u32(b, 12);
                if (total < 60 || total > (64L << 20)) continue;
                byte[] all = img.read(start + at, (int) total);
                byte[] best = null;
                long bestSeq = -1, bestBits = 0;
                for (int r = 0; r < 2; r++) {
                    int ro = (int) Bin.u32(b, 44 + 4 * r);
                    if (ro < 60 || ro + 36 > all.length || !Bin.latin1(all, ro, 10).equals("FVE-EOWBR\0")) continue;
                    int rh = Bin.u16(all, ro + 10);
                    long rs = Bin.u32(all, ro + 12), seq = Bin.u64(all, ro + 20);
                    if (rh < 36 || rs < rh || ro + rs > all.length) continue;
                    if (best == null || Long.compareUnsigned(seq, bestSeq) > 0) {
                        best = Arrays.copyOfRange(all, ro + rh, (int) (ro + rs));
                        bestSeq = seq;
                        bestBits = Bin.u32(all, ro + 16);
                    }
                }
                if (best == null) continue;
                e.regions.add(new long[] { Bin.u64(b, 20), Bin.u64(b, 28), at, total, Bin.u64(b, 36) });
                e.bitmaps.add(best);
                e.bits.add(bestBits);
            }
            return e.regions.isEmpty() ? null : e;
        }

        /** True if byte pos of the volume is in an encrypted chunk; until[0] receives the end of that chunk. */
        boolean encrypted(long pos, long[] until) {
            for (int i = 0; i < regions.size(); i++) {
                long[] r = regions.get(i);
                if (pos < r[0] || pos >= r[0] + r[1]) continue;
                long n = (pos - r[0]) / chunk;
                until[0] = Math.min(r[0] + r[1], r[0] + (n + 1) * chunk);
                byte[] bm = bitmaps.get(i);
                return n < bits.get(i) && n / 8 < bm.length && (bm[(int) (n / 8)] >> (n % 8) & 1) != 0;
            }
            // Outside any described area: nothing there is encrypted.
            long next = Long.MAX_VALUE;
            for (long[] r : regions) if (r[0] > pos) next = Math.min(next, r[0]);
            until[0] = next;
            return false;
        }
    }

    // ---------------------------------------------------------------- decrypted volume

    /** The volume as Windows sees it once unlocked. */
    private static final class View extends DiskImage {
        private final DiskImage img;
        private final long start, size;
        private final int ss;
        private final VolumeCipher cipher;
        private final String method;
        private final int version;
        private final long virtSectors, virtSector, stateSector, mft2;
        private final Eow eow;
        /** Areas that read as zeros (information blocks, moved sectors, plans): first sector, count. */
        private final List<long[]> reserved = new ArrayList<long[]>();

        View(Locked l, VolumeCipher cipher, String method) {
            img = l.img;
            start = l.start;
            size = l.bytes;
            ss = l.ss;
            this.cipher = cipher;
            this.method = method;
            version = l.version;
            eow = l.eow;
            virtSectors = l.version >= 2 ? l.virtSectors : 0;
            virtSector = l.virtOffset / ss;
            mft2 = l.virtOffset;
            stateSector = l.stateOffset / ss;
            long infoSize = l.version == 1 ? (l.cluster + 0x3FFF) & ~(long) (l.cluster - 1) : (ss + 0xFFFF) & ~(long) (ss - 1);
            for (long off : l.infoOffsets) if (off > 0) reserved.add(new long[] { off / ss, infoSize / ss });
            if (l.version >= 2) reserved.add(new long[] { virtSector, Math.max(1, l.virtSectors) });
            List<Eow> plans = new ArrayList<Eow>(l.eowOthers);
            if (eow != null) plans.add(eow);
            for (Eow e : plans) {
                reserved.add(new long[] { e.offset / ss, (e.size + ss - 1) / ss });
                for (long[] r : e.regions) {
                    reserved.add(new long[] { r[2] / ss, r[3] / ss });
                    reserved.add(new long[] { r[4] / ss, e.convLogSize / ss });
                }
            }
            if (l.state == STATE_SWITCHING_DIRTY && l.stateSize > 0) reserved.add(new long[] { stateSector, l.stateSize / ss });
            Collections.sort(reserved, new Comparator<long[]>() {
                @Override public int compare(long[] a, long[] b) { return Long.compare(a[0], b[0]); }
            });
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume BitLocker déverrouillé (") + method + ")"; }

        @Override public String writeRefusal() { return Lang.t("un volume BitLocker déverrouillé est en lecture seule"); }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                long first = pos / ss;
                int count = (int) Math.min(2048, (pos + len + ss - 1) / ss - first);
                byte[] t = new byte[count * ss];
                sectors(first, count, t);
                int skip = (int) (pos - first * ss), n = Math.min(len, t.length - skip);
                System.arraycopy(t, skip, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        /** Fills t with count sectors of the decrypted volume starting at sector first. */
        private void sectors(long first, int count, byte[] t) throws IOException {
            int done = 0;
            while (done < count) {
                long s = first + done;
                int left = count - done, at = done * ss, n;
                if (version == 1 && s < 0x2000 / ss) {
                    // Vista: the first 8 KB are not encrypted, and the boot sector is NTFS's apart from two fields.
                    n = (int) Math.min(0x2000 / ss - s, left);
                    raw(s, n, t, at);
                    if (s == 0) {
                        System.arraycopy("NTFS    ".getBytes(StandardCharsets.ISO_8859_1), 0, t, at + 3, 8);
                        for (int i = 0; i < 8; i++) t[at + 0x38 + i] = (byte) (mft2 >>> (8 * i));
                    }
                } else if (s < virtSectors) {
                    // The volume's first sectors were stored elsewhere, encrypted like the others.
                    n = (int) Math.min(virtSectors - s, left);
                    stored(s + virtSector, n, t, at);
                } else {
                    long[] in = null;
                    long next = Long.MAX_VALUE;
                    for (long[] r : reserved) {
                        if (s >= r[0] && s < r[0] + r[1]) in = r;
                        else if (r[0] > s) next = Math.min(next, r[0]);
                    }
                    if (in != null) {
                        n = (int) Math.min(in[0] + in[1] - s, left);   // zeros
                    } else {
                        n = (int) Math.min(next - s, left);
                        stored(s, n, t, at);
                    }
                }
                done += n;
            }
        }

        private void raw(long sector, int n, byte[] t, int at) throws IOException {
            long p = sector * ss, end = Math.min(size, p + (long) n * ss);
            if (end > p) img.read(start + p, t, at, (int) (end - p));
        }

        /** Reads n sectors as they are stored starting at sector, and decrypts those that are encrypted. */
        private void stored(long sector, int n, byte[] t, int at) throws IOException {
            raw(sector, n, t, at);
            if (cipher == null) return;
            int done = 0;
            long[] until = new long[1];
            while (done < n) {
                long s = sector + done;
                int k = n - done;
                boolean enc;
                if (eow != null) {
                    enc = eow.encrypted(s * ss, until);
                    k = (int) Math.min(k, Math.max(1, (until[0] - s * ss + ss - 1) / ss));
                } else if (stateSector != 0) {
                    // Encryption or decryption interrupted: only the start of the volume, up to this mark, is encrypted.
                    enc = s < stateSector;
                    if (enc) k = (int) Math.min(k, stateSector - s);
                } else {
                    enc = true;
                }
                if (enc) cipher.decrypt(t, at + done * ss, k * ss, s);
                done += k;
            }
        }
    }
}

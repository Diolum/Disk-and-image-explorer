package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Image files encrypted as a whole, by the program that made them: DMG (macOS), QCOW2 (QEMU) and VDI (VirtualBox). Unlike an
 * encrypted volume, nothing can be read of them, not even the partitions, before the password is given.
 */
final class Secret {
    private Secret() { }

    /** The image wants a password, or refused the one it was given. */
    static final class Needed extends IOException {
        private static final long serialVersionUID = 1L;
        final boolean refused;

        Needed(String message, boolean refused) {
            super(message);
            this.refused = refused;
        }
    }

    private static byte[] given;

    /** The password to try on the images opened from now on; null to forget it. */
    static synchronized void give(char[] password) {
        if (given != null) Arrays.fill(given, (byte) 0);
        given = null;
        if (password == null) return;
        java.nio.ByteBuffer b = StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(password));
        given = new byte[b.remaining()];
        b.get(given);
        Arrays.fill(b.array(), (byte) 0);
    }

    /** The password that was given; what says which kind of image asks for it. */
    static synchronized byte[] ask(String what) throws Needed {
        if (given == null) throw new Needed(what + Lang.t(" chiffrée : son mot de passe est nécessaire pour la lire."), false);
        return given.clone();
    }

    static Needed refused(String what) { return new Needed(what + Lang.t(" : mot de passe refusé."), true); }

    // ---------------------------------------------------------------- DMG

    /** A decrypted DMG, which passes for a file: its contents may be of any format, compressed or not. */
    static final class Clear extends File {
        private static final long serialVersionUID = 1L;
        private final transient File file;
        final transient long size;
        private final transient long start;
        private final transient int block;
        private final transient Aes aes;
        private final transient byte[] mac;

        Clear(File file, long start, long size, int block, byte[] key, byte[] mac) {
            super(file.getPath());
            this.file = file;
            this.start = start;
            this.size = size;
            this.block = block;
            this.mac = mac;
            aes = new Aes(key);
        }

        @Override public long length() { return size; }

        @Override public boolean isFile() { return true; }

        @Override public boolean isDirectory() { return false; }

        @Override public boolean canWrite() { return false; }

        @Override public File getAbsoluteFile() { return this; }

        @Override public File getParentFile() { return file.getParentFile(); }

        Input input() throws IOException {
            final Input in = Input.open(file);
            final Mac hmac;
            try {
                hmac = Mac.getInstance("HmacSHA1");
                hmac.init(new SecretKeySpec(mac, "HmacSHA1"));
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            return new Input() {
                private long pos, at = -1;
                private final byte[] raw = new byte[Math.max(block, 1 << 16) / block * block];
                private int have;

                @Override long length() { return size; }

                @Override void seek(long p) { pos = p; }

                @Override long getFilePointer() { return pos; }

                @Override public void close() throws IOException { in.close(); }

                @Override int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (pos >= size) return -1;
                    long piece = pos / raw.length;
                    if (piece != at) load(piece);
                    int o = (int) (pos - piece * raw.length), n = (int) Math.min(Math.min(len, have - o), size - pos);
                    if (n <= 0) return -1;
                    System.arraycopy(raw, o, b, off, n);
                    pos += n;
                    return n;
                }

                /** AES-CBC by blocks, whose starting vector is a keyed hash of the block's number. */
                private void load(long piece) throws IOException {
                    at = -1;
                    long from = start + piece * raw.length;
                    have = (int) (Math.min(raw.length, in.length() - from) / 16 * 16);
                    in.seek(from);
                    in.readFully(raw, 0, have);
                    byte[] crypted = raw.clone();
                    aes.decrypt(raw, 0, have);
                    for (int p = 0; p < have; p += block) {
                        int n = (int) (piece * (raw.length / block) + p / block);
                        byte[] iv = hmac.doFinal(new byte[] { (byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n });
                        for (int i = 0; i < 16; i++) raw[p + i] ^= iv[i];
                        for (int i = 16; i < block && p + i < have; i++) raw[p + i] ^= crypted[p + i - 16];
                    }
                    at = piece;
                }
            };
        }
    }

    /** Opens an encrypted DMG (header "encrcdsa", since Mac OS X 10.4). */
    static File dmg(File f) throws IOException {
        String what = Lang.t("Image DMG");
        Input in = Input.open(f);
        try {
            byte[] h = new byte[(int) Math.min(in.length(), 1 << 16)];
            in.readFully(h);
            if (h.length < 128 || Bin.be32(h, 8) != 2) throw new IOException(Lang.t("version de chiffrement DMG inconnue"));
            int bits = (int) Bin.be32(h, 24), block = (int) Bin.be32(h, 52), keys = (int) Bin.be32(h, 72);
            long size = Bin.be64(h, 56), start = Bin.be64(h, 64);
            if (bits != 128 && bits != 256 || block < 16 || block % 16 != 0 || block > 1 << 20 || size <= 0 || start <= 0) throw new IOException(Lang.t("en-tête DMG chiffré invalide"));
            byte[] password = ask(what);
            boolean any = false;
            for (int i = 0; i < keys && 76 + 20 * i + 20 <= h.length; i++) {
                int o = 76 + 20 * i, p = (int) Bin.be64(h, o + 4);
                if (Bin.be32(h, o) != 1 || p < 0 || p + 100 > h.length) continue;
                any = true;
                byte[] key = unwrap(h, p, password);
                if (key == null || key.length < bits / 8 + 20) continue;
                return new Clear(f, start, size, block, Arrays.copyOf(key, bits / 8), Arrays.copyOfRange(key, bits / 8, bits / 8 + 20));
            }
            if (!any) throw new IOException(Lang.t("cette image DMG s'ouvre avec un certificat, pas avec un mot de passe : non pris en charge"));
            throw refused(what);
        } finally {
            in.close();
        }
    }

    /** The keys of the image, themselves encrypted with a key drawn from the password; null if it is not the right one. */
    private static byte[] unwrap(byte[] h, int p, byte[] password) throws IOException {
        long rounds = Bin.be32(h, p + 8);
        int salt = (int) Bin.be32(h, p + 12), iv = (int) Bin.be32(h, p + 48), bits = (int) Bin.be32(h, p + 84), algorithm = (int) Bin.be32(h, p + 88), n = (int) Bin.be32(h, p + 100);
        if (salt <= 0 || salt > 32 || iv <= 0 || iv > 32 || bits <= 0 || bits > 256 || n <= 0 || p + 104 + n > h.length) throw new IOException(Lang.t("en-tête DMG chiffré invalide"));
        byte[] k = Kdf.pbkdf2("sha1", password, Arrays.copyOfRange(h, p + 16, p + 16 + salt), rounds, bits / 8);
        boolean triple = algorithm == 17;
        try {
            Cipher c = Cipher.getInstance(triple ? "DESede/CBC/PKCS5Padding" : "AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, triple ? "DESede" : "AES"), new IvParameterSpec(h, p + 52, triple ? 8 : 16));
            return c.doFinal(h, p + 104, n);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- VDI

    /**
     * The key of an encrypted VDI. The disk itself says nothing: the key is in the description of the virtual machine
     * (.vbox), next to the disk or one folder up, encrypted with the password.
     */
    static VolumeCipher vdi(File vdi) throws IOException {
        List<String> stores = new ArrayList<String>();
        File dir = vdi.getAbsoluteFile().getParentFile();
        for (int up = 0; up < 3 && dir != null && stores.isEmpty(); up++, dir = dir.getParentFile()) {
            File[] l = dir.listFiles();
            if (l == null) continue;
            for (File f : l) if (f.getName().toLowerCase(Locale.ROOT).endsWith(".vbox") && f.isFile() && f.length() < (16 << 20)) stores(new String(Input.all(f), StandardCharsets.UTF_8), vdi, stores);
        }
        if (stores.isEmpty()) return null;
        String what = Lang.t("Image VDI");
        byte[] password = ask(what);
        for (String s : stores) {
            byte[] key = vbox(java.util.Base64.getMimeDecoder().decode(s), password);
            if (key != null) return VolumeCipher.xts(key, 512);
        }
        throw refused(what);
    }

    /** The key stores of a machine's description: that of this disk, or of the disk it is a snapshot of. */
    private static void stores(String xml, File vdi, List<String> out) {
        // A snapshot is described inside the disk it comes from: the one that names this file, and those around it, are kept.
        java.util.ArrayDeque<String> open = new java.util.ArrayDeque<String>();
        Matcher m = Pattern.compile("<HardDisk\\b[^>]*?(/?)>|</HardDisk>|<Property\\b[^>]*name=\"CRYPT/KeyStore\"[^>]*value=\"([^\"]+)\"").matcher(xml);
        boolean named = false;
        while (m.find()) {
            String t = m.group();
            if (t.startsWith("</")) {
                if (!open.isEmpty()) open.pop();
                if (open.isEmpty()) named = false;
            } else if (t.startsWith("<HardDisk")) {
                String place = t.replaceFirst("(?s).*location=\"([^\"]*)\".*", "$1").replace('\\', '/');
                if (place.substring(place.lastIndexOf('/') + 1).equalsIgnoreCase(vdi.getName())) named = true;
                if (m.group(1).isEmpty()) open.push("");
                // The key is given with the outermost disk, before its snapshots are listed.
                if (named) for (String s : open) if (!s.isEmpty() && !out.contains(s)) out.add(s);
            } else {
                String s = m.group(2);
                if (!open.isEmpty()) {
                    open.pop();
                    open.push(s);
                }
                if (named && !out.contains(s)) out.add(s);
            }
        }
    }

    /** The key of the disk, or null if the password is not the right one. */
    static byte[] vbox(byte[] b, byte[] password) throws IOException {
        if (b.length < 6 + 64 + 4 + 32 + 4 + 32 + 4 + 32 + 4 + 4 + 64 || !Bin.latin1(b, 0, 4).equals("SCNE")) throw new IOException(Lang.t("clé de chiffrement VirtualBox illisible"));
        String algorithm = Bin.latin1(b, 6, 32).replace("\0", ""), kdf = Bin.latin1(b, 38, 32).replace("\0", "");
        int n = Bin.i32(b, 70), check = Bin.i32(b, 106), size = Bin.i32(b, 182);
        if (!algorithm.toUpperCase(Locale.ROOT).matches("AES-XTS(128|256)-PLAIN64") || !kdf.matches("PBKDF2-SHA(1|256)") || n != 32 && n != 64 || size > 64 || check < 1 || check > 32)
            throw new IOException(Lang.t("chiffrement VirtualBox inconnu : ") + algorithm + ", " + kdf);
        String hash = kdf.endsWith("256") ? "sha256" : "sha1";
        byte[] salt2 = Arrays.copyOfRange(b, 110, 142), salt1 = Arrays.copyOfRange(b, 146, 178);
        long rounds2 = Bin.u32(b, 142), rounds1 = Bin.u32(b, 178);
        byte[] key = Arrays.copyOfRange(b, 186, 186 + n);
        VolumeCipher.xts(Kdf.pbkdf2(hash, password, salt1, rounds1, n), n).decrypt(key, 0, n, 0);
        byte[] sum = Kdf.pbkdf2(hash, key, salt2, rounds2, check);
        return Arrays.equals(sum, Arrays.copyOfRange(b, 74, 74 + check)) ? key : null;
    }
}

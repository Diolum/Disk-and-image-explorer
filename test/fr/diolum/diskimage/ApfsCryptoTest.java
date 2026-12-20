package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Essais du déverrouillage APFS : ApfsCryptoTest vecteurs.txt volume_chiffre.bin
 * vecteurs.txt est écrit par test/gen_apfs_vecteurs.py ; le volume d'essai (mot de passe « password ») est
 * encrypted.bin, dans le paquet source de dissect.apfs.
 */
public final class ApfsCryptoTest {
    public static void main(String[] a) throws Exception {
        Random rnd = new Random(7);
        // 1. AES écrit ici contre celui de Java, clés de 128 et 256 bits
        int bad = 0;
        for (int t = 0; t < 2000; t++) {
            byte[] key = new byte[t % 2 == 0 ? 16 : 32], block = new byte[16];
            rnd.nextBytes(key);
            rnd.nextBytes(block);
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] mine = block.clone(), back = block.clone();
            Aes own = new Aes(key, true);
            own.decrypt(mine, 0, 16);
            if (!Arrays.equals(c.doFinal(block), mine)) bad++;
            // et le chiffrement, qui doit redonner le bloc de départ
            own.decrypt(back, 0, 16);
            own.encrypt(back, 0, 16);
            if (!Arrays.equals(back, block)) bad++;
        }
        System.out.println("AES : " + bad + " différences sur 2000 blocs");
        // 2. vecteurs de référence écrits par Python (fichier : lignes « nom hex... »)
        for (String line : Files.readAllLines(new File(a[0]).toPath())) {
            String[] f = line.split(" ");
            if (f[0].equals("unwrap")) {
                byte[] r = ApfsCrypto.unwrap(hex(f[1]), hex(f[2]));
                System.out.println("unwrap " + f[1].length() * 4 + " bits : " + (r != null && Arrays.equals(r, hex(f[3]))));
                byte[] wrong = hex(f[1]);
                wrong[0] ^= 1;
                System.out.println("unwrap, mauvaise clé refusée : " + (ApfsCrypto.unwrap(wrong, hex(f[2])) == null));
            } else if (f[0].equals("pbkdf2")) {
                byte[] r = ApfsCrypto.pbkdf2(hex(f[1]), hex(f[2]), Integer.parseInt(f[3]), 32);
                System.out.println("pbkdf2 " + f[3] + " tours : " + Arrays.equals(r, hex(f[4])));
            } else if (f[0].equals("xts")) {
                byte[] data = hex(f[3]);
                VolumeCipher.xts(hex(f[1]), 512).decrypt(data, 0, data.length, Long.parseLong(f[2]));
                System.out.println("xts secteur " + f[2] + ", " + data.length + " octets : " + Arrays.equals(data, hex(f[4])));
            }
        }
        // 3. lectures partielles d'un fichier d'un volume chiffré, à des positions quelconques
        Disk d = new Disk(new File(a[1]));
        Volume v = d.volumes.get(0);
        d.unlock(v, "password".toCharArray());
        Entry big = null;
        for (Entry e : v.fs.list(v.fs.list(v.fs.root()).stream().filter(x -> x.name.equals("dir")).findFirst().get()))
            if (e.isFile() && !flag(e.handle) && (big == null || e.size > big.size)) big = e;
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        v.fs.copy(big, all, Long.MAX_VALUE);
        byte[] full = all.toByteArray();
        Field h = big.handle.getClass().getDeclaredField("dstream");
        h.setAccessible(true);
        long stream = h.getLong(big.handle);
        Method m = v.fs.getClass().getDeclaredMethod("readStream", long.class, long.class, byte[].class, int.class, int.class);
        m.setAccessible(true);
        int wrong = 0;
        for (int t = 0; t < 3000; t++) {
            int pos = rnd.nextInt(full.length), n = 1 + rnd.nextInt(full.length - pos);
            byte[] out = new byte[n];
            m.invoke(v.fs, stream, (long) pos, out, 0, n);
            if (!Arrays.equals(out, Arrays.copyOfRange(full, pos, pos + n))) wrong++;
        }
        System.out.println("lectures partielles de " + big.path + " (" + full.length + " octets) : " + wrong + " fausses sur 3000");
        // 4. même essai sur la resource fork d'un fichier compressé (plusieurs Ko, positions non alignées)
        for (Entry e : v.fs.list(v.fs.list(v.fs.root()).stream().filter(x -> x.name.equals("dir")).findFirst().get())) {
            if (!e.isFile() || !flag(e.handle)) continue;
            Method rs = v.fs.getClass().getDeclaredMethod("rsrcStream", long.class);
            rs.setAccessible(true);
            Object st = rs.invoke(v.fs, e.id);
            if (st == null) continue;
            Field lf = st.getClass().getDeclaredField("len");
            lf.setAccessible(true);
            long total = 0;
            for (long x : (long[]) lf.get(st)) total += x;
            Method rd = st.getClass().getDeclaredMethod("read", long.class, byte[].class, int.class, int.class);
            rd.setAccessible(true);
            byte[] whole = new byte[(int) total];
            rd.invoke(st, 0L, whole, 0, whole.length);
            int ko = 0;
            for (int t = 0; t < 3000; t++) {
                int pos = rnd.nextInt(whole.length), n = 1 + rnd.nextInt(whole.length - pos);
                byte[] out = new byte[n];
                rd.invoke(st, (long) pos, out, 0, n);
                if (!Arrays.equals(out, Arrays.copyOfRange(whole, pos, pos + n))) ko++;
            }
            System.out.println("resource fork de " + e.path + " (" + total + " octets) : " + ko + " lectures fausses sur 3000");
        }
    }

    static boolean flag(Object ino) throws Exception {
        Field f = ino.getClass().getDeclaredField("compressed");
        f.setAccessible(true);
        return f.getBoolean(ino);
    }

    static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}

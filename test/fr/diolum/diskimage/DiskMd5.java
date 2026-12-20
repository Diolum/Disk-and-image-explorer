package fr.diolum.diskimage;

import java.io.File;
import java.security.MessageDigest;

/** Empreinte MD5 du disque entier vu par l'outil (test). */
public final class DiskMd5 {
    public static void main(String[] a) throws Exception {
        DiskImage d = DiskImage.open(new File(a[0]));
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] b = new byte[1 << 20];
        long total = a.length > 1 ? Long.parseLong(a[1]) : d.size();
        for (long p = 0; p < total; p += b.length) {
            int n = (int) Math.min(b.length, total - p);
            d.read(p, b, 0, n);
            md.update(b, 0, n);
        }
        StringBuilder s = new StringBuilder();
        for (byte x : md.digest()) s.append(String.format("%02x", x & 0xFF));
        System.out.println(s + "  " + d.size() + "  " + d.description());
        d.close();
    }
}

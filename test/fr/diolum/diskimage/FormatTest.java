package fr.diolum.diskimage;

import java.io.*;
import java.util.*;

/**
 * Writes every output format for several disk sizes; Imager reads each image back. The files stay in the folder, to be
 * checked with qemu-img compare, gzip -t and ewfverify.
 * Usage : java -cp classes fr.diolum.diskimage.FormatTest work_folder
 */
public class FormatTest {

    public static void main(String[] a) throws Exception {
        MoreSinks.Pieces.piece = 5 << 20;
        MoreSinks.E01.segment = 3_000_000;
        Random r = new Random(3);
        for (int i = 0; i < 6; i++) {
            int sectors = i == 0 ? 1 : i == 1 ? 63 : 1 + r.nextInt(120000);
            byte[] d = new byte[sectors * 512 + (i == 5 ? 100 : 0)];
            for (int k = 0; k < 6 && i > 0; k++) {
                int p = r.nextInt(d.length),
                    n = Math.min(d.length - p, r.nextInt(3_000_000));
                byte[] x = new byte[n];
                r.nextBytes(x);
                System.arraycopy(x, 0, d, p, n);
            }
            File s = new File(a[0], "s" + i + ".img");
            try (FileOutputStream o = new FileOutputStream(s)) {
                o.write(d);
            }
            for (String[] f : Imager.FORMATS) {
                File o = new File(a[0], "t" + i + "." + (f[0].equals("e01") ? "E01" : f[0]));
                DiskImage in = DiskImage.open(s);
                Imager.Result x = Imager.create(in, 0, in.size(), null, f[0], true, o, null);
                in.close();
                System.out.println(o.getName() + " " + d.length + " " + x.fileBytes + " " + x.verified);
            }
        }
        System.exit(0);
    }
}

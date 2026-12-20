package fr.diolum.diskimage;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

/** Vérifie les décompresseurs : CodecTest dossier (fichiers produits par les outils de référence). */
public final class CodecTest {
    public static void main(String[] a) throws Exception {
        String d = a[0] + "/";
        byte[] plain = Files.readAllBytes(Paths.get(d + "plain")), small = Files.readAllBytes(Paths.get(d + "small")),
                tiny = Files.readAllBytes(Paths.get(d + "tiny"));
        String[][] cases = { { "a.bz2", "bz2" }, { "a.xz", "xz" }, { "a.xz0", "xz" }, { "a.lzma", "alone" }, { "a19.zst", "zst" },
                { "a1.zst", "zst" }, { "a22.zst", "zst" }, { "s.zst", "zsts" }, { "a.lz4", "lz4" }, { "a.lzfse", "lzfse" },
                { "s.lzfse", "lzfses" }, { "t.lzfse", "lzfset" } };
        for (String[] c : cases) {
            byte[] in = Files.readAllBytes(Paths.get(d + c[0]));
            byte[] want = c[1].endsWith("s") && c[1].length() > 3 && !c[1].equals("alone") ? small : c[1].endsWith("t") && c[1].startsWith("lzfse") ? tiny : plain;
            if (c[1].equals("zsts")) want = small;
            long t = System.nanoTime();
            byte[] got;
            try {
                switch (c[1]) {
                    case "bz2": got = Codecs.bzip2(in, 0, in.length, want.length); break;
                    case "xz": got = Codecs.xz(in, 0, in.length, want.length); break;
                    case "alone": got = Codecs.lzmaAlone(in, 0, in.length, want.length); break;
                    case "lz4": got = Codecs.lz4Frame(in, 0, in.length, want.length); break;
                    case "zst": case "zsts": got = Zstd.decompress(in, 0, in.length, want.length); break;
                    default: got = Codecs.lzfse(in, 0, in.length, want.length);
                }
            } catch (Exception e) {
                System.out.println("ERREUR " + c[0] + " : " + e);
                e.printStackTrace();
                continue;
            }
            System.out.println((Arrays.equals(got, want) ? "OK     " : "DIFF   ") + c[0] + " " + got.length + "/" + want.length + " "
                    + (System.nanoTime() - t) / 1000000 + " ms");
        }
    }
}

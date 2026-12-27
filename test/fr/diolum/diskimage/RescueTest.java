package fr.diolum.diskimage;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Copies a simulated failing disk (dead sectors, sectors that answer one time in three, an unplugging), stops and resumes,
 * and checks that only the dead sectors are missing. No disk is used.
 * Usage : java -cp classes fr.diolum.diskimage.RescueTest
 */
public class RescueTest {

    static class Flaky extends DiskImage {

        final byte[] d;
        final BitSet bad = new BitSet(),
            moody = new BitSet();
        final Random r = new Random(9);
        long reads,
            sectorsRead,
            limit = Long.MAX_VALUE;
        int firstBad = -1;
        long okBefore;
        int[] tries;

        Flaky(byte[] d) {
            this.d = d;
            tries = new int[d.length / 512 + 1];
        }

        public long size() {
            return d.length;
        }

        public String description() {
            return "";
        }

        public void close() {}

        public void read(long pos, byte[] b, int off, int len) throws IOException {
            reads++;
            if (reads > limit) throw new IOException("gone");
            for (long s = pos / 512; s * 512 < pos + len; s++) {
                tries[(int) s]++;
                if (bad.get((int) s) || (moody.get((int) s) && r.nextInt(3) != 0)) {
                    if (firstBad < 0) {
                        firstBad = (int) s;
                    }
                    throw new IOException("bad " + s);
                }
            }
            sectorsRead += len / 512;
            System.arraycopy(d, (int) pos, b, off, len);
        }
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok      " : "  ERREUR  ") + what);
        if (!ok) System.exit(1);
    }

    public static void main(String[] a) throws Exception {
        for (int round = 0; round < 12; round++) {
            Random r = new Random(round);
            byte[] d = new byte[(40_000_000 / 512) * 512 + (round % 3 == 0 ? 0 : 512 * r.nextInt(100))];
            r.nextBytes(d);
            Flaky f = new Flaky(d);
            int n = d.length / 512;
            if (round > 0) for (int k = 0; k < 6; k++) {
                int s = r.nextInt(n),
                    c = 1 + r.nextInt(300);
                for (int i = s; i < Math.min(n, s + c); i++) if (r.nextInt(4) > 0) f.bad.set(i);
            }
            if (round > 2) for (int k = 0; k < 40; k++) {
                int s = r.nextInt(n);
                if (!f.bad.get(s)) f.moody.set(s);
            }
            if (round == 5) {
                f.bad.set(0, 40);
                f.bad.set(n - 17, n);
            }
            File img = File.createTempFile("resc", ".img");
            img.delete();
            final long stop = round == 7 ? 60 : Long.MAX_VALUE;
            final Flaky ff = f;
            Extractor.Monitor m = new Extractor.Monitor() {
                public void progress(long x, long y, String z) {}

                public boolean cancelled() {
                    return ff.reads >= stop && ff.limit == Long.MAX_VALUE;
                }

                public void message(String t) {}
            };
            if (round == 8) f.limit = 100;
            Rescue x = new Rescue(f, 512, img, m, null);
            String end = "";
            try {
                x.run(round > 2 ? 12 : 0);
            } catch (Extractor.Cancelled c) {
                end = "arrêt";
            } catch (IOException e) {
                end = e.getMessage();
            }
            x.close();
            if (round == 7 || round == 8) {
                check(
                    "arrêt en cours de route : " + end.substring(0, Math.min(30, end.length())) + "... " + x.summary(),
                    !end.isEmpty() && x.total(Rescue.BAD) < 200000
                );
                f.limit = Long.MAX_VALUE - 1;
                x = new Rescue(f, 512, img, m, null);
                check("reprise", x.resumed);
                x.run(12);
                x.close();
            }
            byte[] o = Files.readAllBytes(img.toPath());
            boolean same = o.length == d.length;
            long lost = 0;
            for (int s = 0; s < n && same; s++) {
                boolean eq = true;
                for (int i = s * 512; i < s * 512 + 512; i++) if (o[i] != d[i]) {
                    eq = false;
                    break;
                }
                if (!eq) {
                    lost++;
                    if (!f.bad.get(s) && !f.moody.get(s)) same = false;
                }
            }
            check(
                "tour " + round + " : " + x.summary() + ", " + f.bad.cardinality() + " secteurs morts, " + lost + " perdus, " + f.reads + " lectures",
                same &&
                    lost >= f.bad.cardinality() &&
                    lost <= f.bad.cardinality() + 2 &&
                    x.total(Rescue.BAD) == lost * 512 &&
                    x.total(Rescue.DONE) == d.length - lost * 512L
            );
            Files.delete(img.toPath());
            Files.delete(Rescue.mapOf(img).toPath());
        }
    }
}

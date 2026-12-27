package fr.diolum.diskimage;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Writes an image "to a disk" that is an ordinary file, directly and through the helper's pipes, then checks the refusals by
 * calling them. No disk is ever opened.
 * Usage : java -cp classes fr.diolum.diskimage.WriteTest image work_folder (an image of 10 to 60 MB)
 */
public class WriteTest {

    static void check(String w, boolean ok) {
        System.out.println((ok ? "  ok      " : "  ERREUR  ") + w);
        if (!ok) System.exit(1);
    }

    static PhysicalDisks.Info disk(String path, long size) {
        PhysicalDisks.Info i = new PhysicalDisks.Info();
        i.path = path;
        i.size = size;
        i.name = "essai";
        return i;
    }

    static class Faulty implements DiskWriter.Target {

        final DiskWriter.Target t;
        final long bad;

        Faulty(DiskWriter.Target t, long bad) {
            this.t = t;
            this.bad = bad;
        }

        public void write(long p, byte[] b, int n) throws IOException {
            t.write(p, b, n);
        }

        public void sync() throws IOException {
            t.sync();
        }

        public void close() throws IOException {
            t.close();
        }

        public void read(long p, byte[] b, int n) throws IOException {
            t.read(p, b, n);
            if (p <= bad && bad < p + n) b[(int) (bad - p)] ^= 1;
        }
    }

    public static void main(String[] a) throws Exception {
        File image = new File(a[0]),
            f = File.createTempFile("cible", ".bin", new File(a[1]));
        long size = 70L << 20;
        byte[] old = new byte[(int) size];
        new Random(1).nextBytes(old);
        for (int way = 0; way < 2; way++) {
            Files.write(f.toPath(), old);
            DiskImage src = DiskImage.open(image);
            PhysicalDisks.Info i = disk(f.getPath(), size);
            DiskWriter w = new DiskWriter(src, image, i);
            DiskWriter.Target t;
            if (way == 0) t = new DiskWriter.Direct(f.getPath());
            else {
                final File d = PhysicalDisks.pipes();
                final String p = f.getPath();
                new Thread() {
                    public void run() {
                        try {
                            DiskWriter.serve(d, p);
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    }
                }.start();
                OutputStream o = new FileOutputStream(new File(d, "req"));
                InputStream n = new FileInputStream(new File(d, "resp"));
                t = new DiskWriter.Remote(new DataOutputStream(new BufferedOutputStream(o)), new DataInputStream(new BufferedInputStream(n)));
            }
            w.copy(t, true, null);
            t.close();
            byte[] got = Files.readAllBytes(f.toPath()),
                want = src.read(0, (int) src.size());
            boolean same = got.length == size;
            for (int k = 0; k < want.length && same; k++) same = got[k] == want[k];
            check((way == 0 ? "directe" : "par les tubes de l'assistant") + " : contenu identique", same);
            boolean end = true;
            for (int k = (int) size - (1 << 20); k < size; k++) end &= got[k] == 0;
            check("ancienne copie de table effacée à la fin", end);
            boolean kept = true;
            for (int k = want.length; k < size - (1 << 20); k++) kept &= got[k] == old[k];
            check("le reste n'est pas touché", kept);
            src.close();
        }
        DiskImage src = DiskImage.open(image);
        DiskWriter w = new DiskWriter(src, image, disk(f.getPath(), size));
        DiskWriter.Target t = new Faulty(new DiskWriter.Direct(f.getPath()), 9_000_000);
        try {
            w.copy(t, true, null);
            check("support défectueux vu", false);
        } catch (IOException e) {
            check("support défectueux : " + e.getMessage(), true);
        }
        byte[] h = Files.readAllBytes(f.toPath());
        boolean z = true;
        for (int k = 0; k < 4 << 20; k++) z &= h[k] == 0;
        check("image incomplète : aucune table au début du disque", z);
        t.close();
        src.close();
        Files.delete(f.toPath());
        // The refusals, without opening anything.
        List<String> root = Arrays.asList("/"),
            stick = Arrays.asList("/media/moi/CLE"),
            none = null;
        PhysicalDisks.Info sys = disk("/dev/sdz", 1L << 40),
            s2 = disk("/dev/sdy", 1L << 40);
        s2.system = true;
        check("disque système (monté sur /) : " + DiskWriter.refusal(sys, root, image, 1000), DiskWriter.refusal(sys, root, image, 1000) != null);
        check("disque marqué système", DiskWriter.refusal(s2, none, image, 1000) != null);
        check(
            "trop petit : " + DiskWriter.refusal(disk("/dev/sdx", 1000), none, image, 2000),
            DiskWriter.refusal(disk("/dev/sdx", 1000), none, image, 2000) != null
        );
        check("image rangée sur la cible", DiskWriter.refusal(sys, stick, new File("/media/moi/CLE/a/b.img"), 1000) != null);
        check("dossier voisin de nom proche accepté", DiskWriter.refusal(sys, stick, new File("/media/moi/CLE2/b.img"), 1000) == null);
        check("disque sur lui-même", DiskWriter.refusal(sys, none, new File("/dev/sdz"), 1000) != null);
        PhysicalDisks.Info m = disk("/dev/rdisk4", 1L << 40),
            n = disk("\\\\.\\PhysicalDrive2", 1L << 40);
        check(
            "noms à taper : " + DiskWriter.token(m) + " " + DiskWriter.token(n) + " " + DiskWriter.token(sys),
            DiskWriter.token(m).equals("disk4") && DiskWriter.token(n).equals("PhysicalDrive2") && DiskWriter.token(sys).equals("sdz")
        );
        try {
            w.run(true, null);
            check("disque absent de la liste refusé", false);
        } catch (IOException e) {
            check("disque absent de la liste : " + e.getMessage(), true);
        }
        // What the systems have mounted, from the text their commands give.
        System.out.println(Mounts.windows("0|C\r\n2|E\r\n2|F\r\n"));
        System.out.println(
            Mounts.linux(
                "NAME=\"sda\" PKNAME=\"\" MOUNTPOINT=\"\"\nNAME=\"sda1\" PKNAME=\"sda\" MOUNTPOINT=\"/boot\"\nNAME=\"vg-x\" PKNAME=\"sda2\" MOUNTPOINT=\"/\"\nNAME=\"sda2\" PKNAME=\"sda\" MOUNTPOINT=\"\"\nNAME=\"sdb1\" PKNAME=\"sdb\" MOUNTPOINT=\"/media/moi/MA CLE\"\n"
            )
        );
        System.out.println(
            Mounts.mac(
                PhysicalDisks.plist(
                    "<?xml version=\"1.0\"?><plist><dict><key>AllDisksAndPartitions</key><array><dict><key>DeviceIdentifier</key><string>disk4</string><key>Partitions</key><array><dict><key>DeviceIdentifier</key><string>disk4s1</string><key>MountPoint</key><string>/Volumes/CLE</string></dict><dict><key>DeviceIdentifier</key><string>disk4s2</string></dict></array></dict><dict><key>APFSPhysicalStores</key><array><dict><key>DeviceIdentifier</key><string>disk4s2</string></dict></array><key>APFSVolumes</key><array><dict><key>MountPoint</key><string>/Volumes/Donnees</string></dict></array><key>DeviceIdentifier</key><string>disk5</string></dict></array></dict></plist>"
                )
            )
        );
    }
}

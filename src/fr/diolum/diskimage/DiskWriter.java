package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Writes a whole image to a disk of the computer, sector after sector: what was on that disk is lost. Every check that can
 * avoid the wrong disk is made here, whatever window or command asks for it: never the disk of the system, nor the one
 * that holds the image or the program, and the disk must still be the one that was chosen when the writing starts.
 *
 * The start of the disk is written last. Until then it has no partition table: the system does not try to use partitions
 * that are only half there, and an interrupted writing does not pass for a good one.
 */
final class DiskWriter {
    private static final int PIECE = 4 << 20;

    final PhysicalDisks.Info target;
    private final DiskImage src;
    private final File image;
    /** Content to write, up to a whole number of sectors. */
    final long bytes;

    DiskWriter(DiskImage src, File image, PhysicalDisks.Info target) {
        this.src = src;
        this.image = image;
        this.target = target;
        int s = Math.max(512, target.sector);
        bytes = (src.size() + s - 1) / s * s;
    }

    /** What has to be typed to confirm: disk4, sdb, PhysicalDrive2. */
    static String token(PhysicalDisks.Info i) { return i.path.replaceFirst("^/dev/r?disk", "disk").replaceFirst("^.*[/\\\\]", ""); }

    /** null when this disk may be written over, otherwise the reason. places: what the computer has mounted from it. */
    static String refusal(PhysicalDisks.Info i, List<String> places, File image, long size) {
        String no = Mounts.refusal(i, places);
        if (no != null) return no;
        if (PhysicalDisks.isDevice(image) && token(i).equals(token(at(image)))) return Lang.t("C'est le disque ouvert : une image ne s'écrit pas sur elle-même.");
        if (places != null)
            for (String p : places) if (image.getAbsolutePath().startsWith(p.endsWith("/") || p.endsWith("\\") ? p : p + File.separator)) return Lang.t("L'image à écrire est rangée sur ce disque : la copier ailleurs d'abord.");
        if (i.size > 0 && i.size < size) return Lang.t("Ce disque est trop petit : ") + Bin.size(i.size) + Lang.t(" pour une image de ") + Bin.size(size) + ".";
        return null;
    }

    private static PhysicalDisks.Info at(File f) {
        PhysicalDisks.Info i = new PhysicalDisks.Info();
        i.path = f.getPath();
        return i;
    }

    // ---------------------------------------------------------------- access to the disk

    /** Writing and reading back, directly or through the helper started with administrator rights. */
    interface Target extends Closeable {
        void write(long pos, byte[] b, int n) throws IOException;

        void read(long pos, byte[] b, int n) throws IOException;

        void sync() throws IOException;
    }

    /** The disk opened by this process, which must have the rights. */
    static final class Direct implements Target {
        private final RandomAccessFile raf;

        Direct(String path) throws IOException { raf = new RandomAccessFile(path, "rw"); }

        @Override public void write(long pos, byte[] b, int n) throws IOException {
            raf.seek(pos);
            raf.write(b, 0, n);
        }

        @Override public void read(long pos, byte[] b, int n) throws IOException {
            raf.seek(pos);
            raf.readFully(b, 0, n);
        }

        @Override public void sync() throws IOException {
            try {
                raf.getFD().sync();
            } catch (IOException e) {
                // the raw disks of macOS have nothing to flush, and say so with an error
                if (!PhysicalDisks.MAC) throw e;
            }
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    /** The helper: one question, one answer, through two named pipes that only this user can open. */
    static final class Remote implements Target {
        private final DataOutputStream out;
        private final DataInputStream in;

        Remote(DataOutputStream out, DataInputStream in) {
            this.out = out;
            this.in = in;
        }

        private void answer() throws IOException {
            out.flush();
            try {
                if (in.readInt() != 0) throw new IOException(in.readUTF());
            } catch (EOFException e) {
                throw new IOException(Lang.t("l'écriture s'est arrêtée"));
            }
        }

        @Override public void write(long pos, byte[] b, int n) throws IOException {
            out.writeByte('W');
            out.writeLong(pos);
            out.writeInt(n);
            out.write(b, 0, n);
            answer();
        }

        @Override public void read(long pos, byte[] b, int n) throws IOException {
            out.writeByte('R');
            out.writeLong(pos);
            out.writeInt(n);
            answer();
            in.readFully(b, 0, n);
        }

        @Override public void sync() throws IOException {
            out.writeByte('S');
            answer();
        }

        @Override public void close() throws IOException {
            try {
                out.writeByte('Q');
                out.flush();
            } finally {
                out.close();
                in.close();
            }
        }
    }

    /** The other end of Remote, run by DiskWriteHelper with administrator rights. */
    static void serve(File dir, String path) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(new File(dir, "req")), 1 << 16));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(new File(dir, "resp")), 1 << 16));
        Target t = null;
        String failed = null;
        try {
            t = new Direct(path);
        } catch (IOException e) {
            failed = String.valueOf(e.getMessage());
        }
        byte[] b = new byte[PIECE];
        try {
            while (true) {
                int op = in.read();
                if (op < 0 || op == 'Q') break;
                long pos = 0;
                int n = 0;
                if (op != 'S') {
                    pos = in.readLong();
                    n = in.readInt();
                    if (n < 0 || n > b.length || pos < 0) break;
                }
                if (op == 'W') in.readFully(b, 0, n);
                try {
                    if (failed != null) throw new IOException(failed);
                    if (op == 'W') t.write(pos, b, n);
                    else if (op == 'R') t.read(pos, b, n);
                    else t.sync();
                    out.writeInt(0);
                    if (op == 'R') out.write(b, 0, n);
                } catch (IOException e) {
                    out.writeInt(1);
                    out.writeUTF(String.valueOf(e.getMessage()));
                }
                out.flush();
            }
        } finally {
            if (t != null) t.close();
        }
    }

    /** The disk open for writing; null if the user gave up at the password prompt. */
    private Target open() throws IOException {
        try {
            return new Direct(target.path);
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (!m.contains("denied") && !m.contains("refus") && !m.contains("not permitted") && !m.contains("privil")) throw e;
            if (PhysicalDisks.WINDOWS) throw new PhysicalDisks.NeedAdmin(Lang.t("L'écriture sur ") + target.label() + Lang.t(" demande les droits d'administrateur."));
        }
        File dir = PhysicalDisks.pipes();
        java.io.OutputStream[] o = new java.io.OutputStream[1];
        java.io.InputStream[] i = new java.io.InputStream[1];
        if (!PhysicalDisks.elevate(DiskWriteHelper.class.getName(), dir, Lang.t("DiskImage Explorer a besoin du mot de passe d'un administrateur pour écrire sur le disque."), o, i, target.path)) return null;
        return new Remote(new DataOutputStream(new BufferedOutputStream(o[0], 1 << 16)), new DataInputStream(new BufferedInputStream(i[0], 1 << 16)));
    }

    // ---------------------------------------------------------------- writing

    /** The disk must be the one that was shown: same place, same size, same name. */
    private void still() throws IOException {
        for (PhysicalDisks.Info i : PhysicalDisks.list()) if (i.path.equals(target.path) && i.size == target.size && i.name.equals(target.name)) return;
        throw new IOException(Lang.t("Le disque choisi n'est plus là, ou un autre a pris sa place : rien n'a été écrit."));
    }

    /**
     * Unmounts the disk, writes the image, and reads everything back if verify. Returns false if the user gave up at the
     * password prompt: nothing was written then.
     */
    boolean run(boolean verify, Extractor.Monitor m) throws IOException {
        List<String> places = Mounts.list().get(target.path);
        String no = refusal(target, places, image, bytes);
        if (no != null) throw new IOException(no);
        still();
        if (places != null && !places.isEmpty() && !PhysicalDisks.WINDOWS) Mounts.unmount(target, places);
        Target t = open();
        if (t == null) return false;
        try {
            if (PhysicalDisks.WINDOWS) {
                // Windows forbids writing where it sees a volume: the disk is emptied of its partitions first.
                t.close();
                PhysicalDisks.run(120, "powershell", "-NoProfile", "-NonInteractive", "-Command",
                        "Clear-Disk -Number " + target.path.replaceAll("\\D", "") + " -RemoveData -RemoveOEM -Confirm:$false -ErrorAction SilentlyContinue");
                t = new Direct(target.path);
            }
            copy(t, verify, m);
        } finally {
            t.close();
        }
        Mounts.refresh(target);
        return true;
    }

    /** The writing itself, then the reading back. */
    void copy(Target t, boolean verify, Extractor.Monitor m) throws IOException {
        byte[] b = new byte[PIECE];
        int head = (int) Math.min(PIECE, bytes);
        // The old partition table goes first.
        t.write(0, b, head);
        erase(t, m);
        List<Integer> sums = new ArrayList<Integer>();
        sums.add(0);
        for (long pos = head; pos < bytes; pos += PIECE) {
            int n = (int) Math.min(PIECE, bytes - pos);
            fill(b, pos, n);
            t.write(pos, b, n);
            sums.add(sum(b, n));
            step(m, pos + n, Lang.t("Écriture sur ") + token(target));
        }
        t.sync();
        if (verify)
            for (long pos = head; pos < bytes; pos += PIECE) {
                int n = (int) Math.min(PIECE, bytes - pos);
                t.read(pos, b, n);
                if (sum(b, n) != sums.get((int) (pos / PIECE))) throw new IOException(Lang.t("le disque ne redonne pas ce qui y a été écrit, à partir de ") + Bin.size(pos) + Lang.t(" : il est sans doute défectueux"));
                step(m, bytes + pos, Lang.t("Vérification de ") + token(target));
            }
        fill(b, 0, head);
        t.write(0, b, head);
        t.sync();
        if (verify) {
            byte[] c = new byte[head];
            t.read(0, c, head);
            if (!Arrays.equals(c, Arrays.copyOf(b, head))) throw new IOException(Lang.t("le disque ne redonne pas ce qui y a été écrit, à partir de ") + Bin.size(0) + Lang.t(" : il est sans doute défectueux"));
        }
    }

    /** A copy of the former table at the very end of the disk (GPT) would survive a smaller image, and could be put back by a tool. */
    private void erase(Target t, Extractor.Monitor m) throws IOException {
        int n = 1 << 20;
        if (target.size < bytes + n) return;
        step(m, 0, Lang.t("Écriture sur ") + token(target));
        int s = Math.max(512, target.sector);
        t.write((target.size - n) / s * s, new byte[n], n);
    }

    private void fill(byte[] b, long pos, int n) throws IOException { src.read(pos, b, 0, n); }

    private static int sum(byte[] b, int n) {
        CRC32 c = new CRC32();
        c.update(b, 0, n);
        return (int) c.getValue();
    }

    private static void step(Extractor.Monitor m, long done, String what) throws IOException {
        if (m == null) return;
        if (m.cancelled()) throw new Extractor.Cancelled();
        m.progress(0, done, what);
    }
}

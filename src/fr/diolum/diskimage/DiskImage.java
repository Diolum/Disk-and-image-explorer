package fr.diolum.diskimage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Contents of a disk, seen as a read-only sequence of bytes. */
public abstract class DiskImage implements Closeable {

    /** The disks opened together with this one, this one first; null when it is alone (see Groups). */
    Joined pool;

    /** Size of the disk in bytes. */
    public abstract long size();

    /** Reads len bytes starting at pos. Anything past the end of the disk is filled with zeros. */
    public abstract void read(long pos, byte[] buf, int off, int len) throws IOException;

    public abstract String description();

    /** null when the format allows writing in place, otherwise the reason for refusing. */
    public String writeRefusal() { return Lang.t("ce format d'image est en lecture seule"); }

    /** Writes len bytes starting at pos (only when writeRefusal() is null). */
    public void write(long pos, byte[] buf, int off, int len) throws IOException { throw new IOException(writeRefusal()); }

    /** Flushes the pending writes. */
    public void flush() throws IOException { }

    public byte[] read(long pos, int len) throws IOException {
        byte[] b = new byte[len];
        read(pos, b, 0, len);
        return b;
    }

    /** Opens an image, recognizing its format: VMDK (sparse or descriptor) or a raw image. */
    public static DiskImage open(File f) throws IOException {
        if (PhysicalDisks.isDevice(f)) return PhysicalDisks.open(f);
        if (f.isDirectory()) {
            DiskImage m = MacImages.probe(f);
            if (m != null) return m;
            // Parallels .hdd folder: the disk is the .hds file it contains.
            File[] hds = f.listFiles(new java.io.FilenameFilter() {
                @Override public boolean accept(File d, String n) { return n.toLowerCase(java.util.Locale.ROOT).endsWith(".hds"); }
            });
            if (hds != null && hds.length > 0) {
                java.util.Arrays.sort(hds);
                return open(hds[0]);
            }
        }
        if (!f.isFile()) throw new IOException(Lang.t("Fichier introuvable : ") + f);
        if (f.getName().equals("Info.plist") || f.getName().equals("token")) {
            DiskImage m = MacImages.probe(f);
            if (m != null) return m;
        }
        byte[] head = new byte[4];
        Input r = Input.open(f);
        try {
            if (r.length() >= 4) r.readFully(head);
        } finally {
            r.close();
        }
        String magic = Bin.latin1(head, 0, 4);
        if (magic.equals("KDMV")) return Vmdk.Sparse.open(f, 0);
        if (magic.equals("COWD")) return new Vmdk.Cowd(f);
        if (Bin.u32(head, 0) == 0xCAFEBABEL && head8(f) == 0xCAFEBABEL) return new Vmdk.SeSparse(f);
        if (f.length() < (1 << 20) && Vmdk.isDescriptor(f)) return Vmdk.openDescriptor(f);
        DiskImage v = VirtualDisks.open(f, 0);
        if (v != null) return v;
        DiskImage mac = MacImages.probe(f);
        if (mac != null) return mac;
        DiskImage ewf = Ewf.probe(f);
        if (ewf != null) return ewf;
        DiskImage split = Split.probe(f);
        if (split != null) return split;
        if (f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".ova")) {
            DiskImage o = Vmdk.openOva(f);
            if (o != null) return o;
            throw new IOException(Lang.t("Aucun disque VMDK trouvé dans l'archive OVA."));
        }
        DiskImage unpacked = Unpack.probe(f);
        if (unpacked != null) return unpacked;
        return new Raw(f, 0, f.length());
    }

    private static long head8(File f) throws IOException {
        Input r = Input.open(f);
        try {
            byte[] b = new byte[8];
            if (r.length() >= 512) r.readFully(b);
            return Bin.u64(b, 0);
        } finally {
            r.close();
        }
    }

    /**
     * Reads what can be read: an area refused in one go is read again in 64 KB pieces, and only the pieces that stay
     * unreadable (damaged sectors) are zeroed. Returns how many there are.
     */
    final int readTolerant(long pos, byte[] buf, int off, int len) throws IOException {
        try {
            read(pos, buf, off, len);
            return 0;
        } catch (IOException e) {
            if (e instanceof Extractor.Cancelled) throw e;
        }
        int bad = 0;
        for (int p = 0; p < len; p += 65536) {
            int n = Math.min(65536, len - p);
            try {
                read(pos + p, buf, off + p, n);
            } catch (IOException e) {
                if (e instanceof Extractor.Cancelled) throw e;
                Arrays.fill(buf, off + p, off + p + n, (byte) 0);
                bad++;
            }
        }
        return bad;
    }

    /** Raw image: the file is the disk, sector after sector. */
    static final class Raw extends DiskImage {
        private final Handles in;
        private final long offset, size;
        private final String name;
        private final File file;
        private RandomAccessFile rw;

        Raw(File f, long offset, long size) throws IOException {
            file = f;
            in = new Handles(f);
            this.offset = offset;
            this.size = Math.max(0, Math.min(size, f.length() - offset));
            name = f.getName();
        }

        @Override public long size() { return size; }

        @Override public String description() { return name + Lang.t(" (image brute, ") + Bin.size(size) + ")"; }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            int n = pos >= size || pos < 0 ? 0 : (int) Math.min(len, size - pos);
            if (n > 0) in.read(offset + pos, buf, off, n);
            if (n < len) Arrays.fill(buf, off + n, off + len, (byte) 0);
        }

        @Override public String writeRefusal() { return file.canWrite() ? null : Lang.t("fichier en lecture seule : ") + file; }

        @Override public synchronized void write(long pos, byte[] buf, int off, int len) throws IOException {
            if (pos < 0 || pos + len > size) throw new IOException(Lang.t("écriture hors du disque"));
            if (rw == null) rw = new RandomAccessFile(file, "rw");
            rw.seek(offset + pos);
            rw.write(buf, off, len);
        }

        @Override public void flush() throws IOException { if (rw != null) rw.getFD().sync(); }

        @Override public void close() throws IOException {
            in.close();
            if (rw != null) rw.close();
        }
    }

    /** An all-zero area (ZERO extent of a VMDK descriptor). */
    static final class Zero extends DiskImage {
        private final long size;

        Zero(long size) { this.size = size; }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("zone vide"); }

        @Override public void read(long pos, byte[] buf, int off, int len) { Arrays.fill(buf, off, off + len, (byte) 0); }

        @Override public String writeRefusal() { return Lang.t("descripteur VMDK avec une zone vide (ZERO) : modification sur place impossible"); }

        @Override public void close() { }
    }

    /**
     * A cache in 64 KB slices, for the many small reads (inodes, directories, small files). When reads follow one
     * another, several slices are read ahead in one go. The lock covers the list of slices only, not the reads: several
     * threads can read the image at the same time.
     */
    static final class Cached extends DiskImage {
        private static final int CHUNK = 1 << 16, AHEAD = 8;
        /** Slices kept: 32 MB, more when Java has plenty of memory. */
        private static final int MAX = (int) Math.max(512, Math.min(2048, Runtime.getRuntime().maxMemory() / 32 / CHUNK));
        private final DiskImage src;
        private final LinkedHashMap<Long, byte[]> cache = new LinkedHashMap<Long, byte[]>(64, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > MAX; }
        };

        Cached(DiskImage src) { this.src = src; }

        @Override public long size() { return src.size(); }

        @Override public String description() { return src.description(); }

        private byte[] slice(long idx) throws IOException {
            int n = 1;
            synchronized (cache) {
                byte[] c = cache.get(idx);
                if (c != null) return c;
                // The slice just before is there: the reading is moving forward, take the following ones with it.
                if (idx > 0 && cache.containsKey(idx - 1))
                    while (n < AHEAD && (idx + n) * CHUNK < src.size() && !cache.containsKey(idx + n)) n++;
            }
            byte[] first = null;
            byte[] all = null;
            if (n > 1) {
                all = new byte[n * CHUNK];
                try {
                    src.read(idx * CHUNK, all, 0, all.length);
                } catch (IOException e) {
                    // An unreadable sector among the slices ahead must not spoil the one that was asked.
                    all = null;
                    n = 1;
                }
            }
            for (int i = 0; i < n; i++) {
                byte[] c = new byte[CHUNK];
                if (all != null) System.arraycopy(all, i * CHUNK, c, 0, CHUNK);
                else src.read(idx * CHUNK, c, 0, CHUNK);
                if (i == 0) first = c;
                synchronized (cache) {
                    cache.put(idx + i, c);
                }
            }
            return first;
        }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            if (len >= 4 * CHUNK) {
                src.read(pos, buf, off, len);
                return;
            }
            while (len > 0) {
                long idx = pos / CHUNK;
                int o = (int) (pos % CHUNK), n = Math.min(len, CHUNK - o);
                System.arraycopy(slice(idx), o, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() throws IOException { src.close(); }
    }

    /**
     * A layer of changes placed over an image: writes are kept in a temporary file, in 64 KB slices,
     * and the original image is not touched until they are saved.
     */
    static final class Overlay extends DiskImage {
        static final int CHUNK = 1 << 16;
        private final DiskImage src;
        private final java.util.TreeMap<Long, Long> dirty = new java.util.TreeMap<Long, Long>();
        private RandomAccessFile tmp;
        private File tmpFile;
        /** False as long as nothing was changed: reads then go straight to the image, without waiting for one another. */
        private volatile boolean changed;

        Overlay(DiskImage src) { this.src = src; }

        DiskImage source() { return src; }

        @Override public long size() { return src.size(); }

        @Override public String description() { return src.description(); }

        public synchronized boolean modified() { return !dirty.isEmpty(); }

        /** Size of the pending changes, in bytes. */
        public synchronized long pendingBytes() { return (long) dirty.size() * CHUNK; }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            if (changed) mixed(pos, buf, off, len);
            else src.read(pos, buf, off, len);
        }

        private synchronized void mixed(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                long idx = pos / CHUNK;
                int o = (int) (pos % CHUNK), n = Math.min(len, CHUNK - o);
                Long t = pos < 0 ? null : dirty.get(idx);
                if (t != null) {
                    tmp.seek(t + o);
                    tmp.readFully(buf, off, n);
                } else {
                    src.read(pos, buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public String writeRefusal() { return null; }

        @Override public synchronized void write(long pos, byte[] buf, int off, int len) throws IOException {
            if (pos < 0 || pos + len > size()) throw new IOException(Lang.t("écriture hors du disque"));
            changed = true;
            if (tmp == null) {
                tmpFile = File.createTempFile("diskimage-", ".tmp");
                tmpFile.deleteOnExit();
                tmp = new RandomAccessFile(tmpFile, "rw");
            }
            while (len > 0) {
                long idx = pos / CHUNK;
                int o = (int) (pos % CHUNK), n = Math.min(len, CHUNK - o);
                Long t = dirty.get(idx);
                if (t == null) {
                    byte[] c = new byte[CHUNK];
                    if (n < CHUNK) src.read(idx * CHUNK, c, 0, CHUNK);
                    t = tmp.length();
                    tmp.seek(t);
                    tmp.write(c);
                    dirty.put(idx, t);
                }
                tmp.seek(t + o);
                tmp.write(buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        /** Discards all the changes. */
        public synchronized void discard() throws IOException {
            dirty.clear();
            changed = false;
            if (tmp != null) tmp.setLength(0);
        }

        /** Writes the changes into the original image (dst is the image under the cache). */
        public synchronized void commit(DiskImage dst, Extractor.Monitor l) throws IOException {
            String why = dst.writeRefusal();
            if (why != null) throw new IOException(why);
            byte[] c = new byte[CHUNK];
            long done = 0;
            for (Map.Entry<Long, Long> e : dirty.entrySet()) {
                long pos = e.getKey() * CHUNK;
                int n = (int) Math.min(CHUNK, size() - pos);
                tmp.seek(e.getValue());
                tmp.readFully(c, 0, n);
                dst.write(pos, c, 0, n);
                done += n;
                if (l != null) l.progress(0, done, "");
            }
            dst.flush();
            discard();
        }

        @Override public void close() throws IOException {
            if (tmp != null) {
                tmp.close();
                tmpFile.delete();
            }
            src.close();
        }
    }
}

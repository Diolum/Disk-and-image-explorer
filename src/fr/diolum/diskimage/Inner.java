package fr.diolum.diskimage;

import java.io.File;
import java.io.FileFilter;
import java.io.FilenameFilter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A file of an open disk that passes for a file of the computer: enough of one for the image readers, which ask its name,
 * its size, its neighbours (the other parts of a split image, the parent of a snapshot) and, through Input, its contents.
 */
final class Inner extends File {
    private static final long serialVersionUID = 1L;
    private static final int PIECE = 1 << 20;

    final transient Disk disk;
    final transient Volume volume;
    /** null when there is no such file. */
    final transient Entry entry;
    /** The last pieces read, shared by everything that reads this file. */
    private final transient LinkedHashMap<Long, byte[]> pieces;
    private transient File copied;

    Inner(Disk disk, Volume volume, Entry entry) { this(disk, volume, entry, path(disk, volume, entry.path)); }

    private Inner(Disk disk, Volume volume, Entry entry, String path) {
        super(path);
        this.disk = disk;
        this.volume = volume;
        this.entry = entry;
        pieces = new LinkedHashMap<Long, byte[]>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 12; }
        };
    }

    /** Separates, in a name typed by hand, an image from the file looked for inside it: disk.img::p1:/images/old.vmdk. */
    private static final String INSIDE = "::";

    /** The file that a name typed by hand stands for: of the computer, or of a disk image, itself possibly in another one. */
    static File locate(String name) throws IOException {
        File f = new File(name);
        int i = name.indexOf(INSIDE);
        if (i <= 0 || f.exists()) return f;
        for (File at = new File(name.substring(0, i)); ; ) {
            int next = name.indexOf(INSIDE, i + 2);
            String part = next < 0 ? name.substring(i + 2) : name.substring(i + 2, next);
            Disk d = new Disk(at);
            int colon = part.indexOf(':');
            Volume v = colon < 0 ? d.rootVolume : d.volume(part.substring(0, colon));
            if (v == null || !v.readable()) throw new IOException(Lang.t("Partition inconnue : ") + (colon < 0 ? part : part.substring(0, colon)));
            Disk.Target t = d.locate(v, colon < 0 ? part : part.substring(colon + 1), true);
            if (t == null) throw new IOException(Lang.t("Chemin introuvable : ") + part);
            at = new Inner(d, t.vol, t.entry);
            if (next < 0) return at;
            i = next;
        }
    }

    private static String path(Disk d, Volume v, String path) { return d.file.getPath() + "/" + v.name + (path.equals("/") ? "" : path); }

    /** A neighbour, given by its name or by a relative path; it may not exist. */
    Inner find(String name) {
        String n = name.replace('\\', '/');
        if (entry != null && entry.isDir()) {
            try {
                Disk.Target t = disk.resolve(volume, entry.path, n, 0);
                if (t == null && n.indexOf('/') < 0)
                    for (Entry e : volume.fs.list(entry)) if (e.name.equalsIgnoreCase(n)) return new Inner(disk, volume, e);
                if (t != null) return new Inner(disk, t.vol, t.entry);
            } catch (IOException e) {
                // the same as not found
            }
        }
        return new Inner(disk, volume, null, getPath() + "/" + n);
    }

    void read(long pos, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            long i = pos / PIECE;
            int from = (int) (pos % PIECE), n = Math.min(len, PIECE - from);
            System.arraycopy(piece(i), from, b, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    private byte[] piece(long i) throws IOException {
        synchronized (pieces) {
            byte[] p = pieces.get(i);
            if (p != null) return p;
        }
        byte[] p = volume.read(entry, i * PIECE, PIECE);
        synchronized (pieces) {
            pieces.put(i, p);
        }
        return p;
    }

    /** A real copy in the temporary folder, for Java's ZIP reader, which only knows ordinary files. */
    synchronized File copy() throws IOException {
        if (copied != null && copied.isFile()) return copied;
        File t = File.createTempFile("diskimage-", ".tmp");
        t.deleteOnExit();
        java.io.OutputStream out = new java.io.FileOutputStream(t);
        try {
            volume.fs.copy(entry, out, entry.size);
        } finally {
            out.close();
        }
        copied = t;
        return t;
    }

    @Override public boolean exists() { return entry != null; }

    @Override public boolean isFile() { return entry != null && entry.isFile(); }

    @Override public boolean isDirectory() { return entry != null && entry.isDir(); }

    @Override public long length() { return entry == null ? 0 : entry.size; }

    @Override public long lastModified() { return entry == null ? 0 : entry.mtime * 1000; }

    @Override public boolean canRead() { return exists(); }

    @Override public boolean canWrite() { return false; }

    @Override public boolean isAbsolute() { return true; }

    @Override public File getAbsoluteFile() { return this; }

    @Override public File getCanonicalFile() { return this; }

    @Override public String getCanonicalPath() { return getPath(); }

    @Override public File getParentFile() {
        if (entry == null) return null;
        try {
            Disk.Target t = disk.locate(volume, entry.parentPath(), true);
            return t == null ? null : new Inner(disk, t.vol, t.entry);
        } catch (IOException e) {
            return null;
        }
    }

    @Override public File[] listFiles() {
        if (!isDirectory()) return null;
        List<File> l = new ArrayList<File>();
        try {
            for (Entry e : volume.fs.list(entry)) l.add(new Inner(disk, volume, e));
        } catch (IOException e) {
            return null;
        }
        return l.toArray(new File[0]);
    }

    @Override public File[] listFiles(FilenameFilter filter) {
        File[] all = listFiles();
        if (all == null) return null;
        List<File> l = new ArrayList<File>();
        for (File f : all) if (filter == null || filter.accept(this, f.getName())) l.add(f);
        return l.toArray(new File[0]);
    }

    @Override public File[] listFiles(FileFilter filter) {
        File[] all = listFiles();
        if (all == null) return null;
        List<File> l = new ArrayList<File>();
        for (File f : all) if (filter == null || filter.accept(f)) l.add(f);
        return l.toArray(new File[0]);
    }
}

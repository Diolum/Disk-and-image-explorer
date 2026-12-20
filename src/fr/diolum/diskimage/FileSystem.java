package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** What the browser and the extraction ask of a file system, whatever its format. */
public abstract class FileSystem {

    public abstract String typeName();

    public abstract Entry root() throws IOException;

    /** Contents of a folder, without the "." and ".." entries. */
    public abstract List<Entry> list(Entry dir) throws IOException;

    /** An item of a folder by its name, or null. */
    public Entry child(Entry dir, String name) throws IOException {
        for (Entry e : list(dir)) if (e.name.equals(name)) return e;
        return null;
    }

    /** Writes the contents of a file (at most max bytes) to out. */
    public abstract void copy(Entry file, OutputStream out, long max) throws IOException;

    /** The beginning of a file, for the preview. */
    public byte[] head(Entry file, int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        copy(file, b, max);
        return b.toByteArray();
    }

    /** Details to display, as label / value pairs. */
    public abstract List<String[]> info();

    /** An estimate of the space used, for the progress bar. */
    public abstract long usedBytes();

    /** Name given to the volume when it was formatted, or null. */
    public String label() { return null; }

    /** State of the file system in a few words (clean, needs checking...), or an empty string. */
    public String state() { return ""; }

    // ---------------------------------------------------------------- editing

    /** null when this file system can be modified, otherwise the reason. */
    public String editRefusal() { return Lang.t("les partitions ") + typeName() + Lang.t(" sont en lecture seule dans cet outil"); }

    /** Creates an empty folder in dir. */
    public Entry mkdir(Entry dir, String name, long mtime) throws IOException { throw new IOException(editRefusal()); }

    /** Adds a file of size bytes, read from in, to folder dir. */
    public Entry addFile(Entry dir, String name, InputStream in, long size, long mtime) throws IOException {
        throw new IOException(editRefusal());
    }

    /** Deletes e, an item of folder dir (with all its contents if it is a folder). */
    public void delete(Entry dir, Entry e) throws IOException { throw new IOException(editRefusal()); }

    /** Renames e, an item of folder dir. */
    public void rename(Entry dir, Entry e, String name) throws IOException { throw new IOException(editRefusal()); }

    /** Free space in bytes, -1 if unknown. */
    public long freeBytes() { return -1; }

    /** Free areas (start, length in bytes) in the freeImage() image, for the deleted-file search; null if unknown. */
    public java.util.List<long[]> freeExtents() throws IOException { return null; }

    /** The image where the positions from freeExtents() are found. */
    public DiskImage freeImage() { return null; }

    /** Adds a free area, merging it with the previous one if they touch. */
    static void addRun(java.util.List<long[]> out, long start, long len) {
        if (len <= 0) return;
        if (!out.isEmpty()) {
            long[] last = out.get(out.size() - 1);
            if (last[0] + last[1] == start) {
                last[1] += len;
                return;
            }
        }
        out.add(new long[] { start, len });
    }

    /** Checks a name before creating an item. */
    static void checkName(String name, int maxBytes, String forbidden) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals(".."))
            throw new IOException(Lang.t("nom invalide : « ") + name + Lang.t(" »"));
        if (name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > maxBytes) throw new IOException(Lang.t("nom trop long : ") + name);
        for (char c : name.toCharArray())
            if (c < 32 || c == '/' || forbidden.indexOf(c) >= 0) throw new IOException(Lang.t("caractère interdit dans le nom : « ") + c + Lang.t(" »"));
    }
}

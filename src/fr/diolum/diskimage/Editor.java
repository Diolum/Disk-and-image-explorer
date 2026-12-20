package fr.diolum.diskimage;

import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Adds files and folders from the computer into a partition, tracking progress. */
final class Editor {
    /** Answer when an item of the same name already exists. */
    enum Choice { REPLACE, SKIP, CANCEL }

    interface Ask {
        Choice exists(String path, boolean dir);
    }

    private final FileSystem fs;
    private final Ask ask;
    private final Extractor.Monitor monitor;
    long files, dirs, bytes, skipped;

    Editor(FileSystem fs, Ask ask, Extractor.Monitor monitor) {
        this.fs = fs;
        this.ask = ask;
        this.monitor = monitor;
    }

    /** Total size of a list of files and folders from the computer. */
    static long totalSize(File[] list) {
        long n = 0;
        for (File f : list) {
            if (f.isDirectory()) {
                File[] c = f.listFiles();
                if (c != null) n += totalSize(c);
            } else {
                n += f.length();
            }
        }
        return n;
    }

    private static long mtime(File f) {
        long t = f.lastModified() / 1000;
        return t > 0 ? t : System.currentTimeMillis() / 1000;
    }

    /** Copies src (a file, or a folder with its contents) into folder dir of the partition. */
    void add(Entry dir, File src) throws IOException {
        if (monitor != null && monitor.cancelled()) throw new Extractor.Cancelled();
        String name = src.getName();
        Entry old = fs.child(dir, name);
        if (old == null) {
            for (Entry e : fs.list(dir)) if (e.name.equalsIgnoreCase(name) && fs instanceof FatFs) old = e;
        }
        if (src.isDirectory()) {
            Entry target = old != null && old.isDir() ? old : null;
            if (old != null && target == null) {
                if (!replace(old)) return;
                fs.delete(dir, old);
            }
            if (target == null) {
                target = fs.mkdir(dir, name, mtime(src));
                dirs++;
            }
            File[] c = src.listFiles();
            if (c == null) throw new IOException(Lang.t("dossier illisible : ") + src);
            Arrays.sort(c);
            for (File f : c) add(target, f);
            return;
        }
        if (!src.isFile()) {
            skipped++;
            return;
        }
        if (old != null) {
            if (!replace(old)) return;
            fs.delete(dir, old);
        }
        final String path = dir.childPath(name);
        InputStream in = new FilterInputStream(new FileInputStream(src)) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (monitor != null && monitor.cancelled()) throw new Extractor.Cancelled();
                int n = super.read(b, off, len);
                if (n > 0) {
                    bytes += n;
                    if (monitor != null) monitor.progress(files, bytes, path);
                }
                return n;
            }
        };
        try {
            fs.addFile(dir, name, in, src.length(), mtime(src));
        } finally {
            in.close();
        }
        files++;
    }

    private boolean replace(Entry old) throws IOException {
        Choice c = ask == null ? Choice.SKIP : ask.exists(old.path, old.isDir());
        if (c == Choice.CANCEL) throw new Extractor.Cancelled();
        if (c == Choice.SKIP) skipped++;
        return c == Choice.REPLACE;
    }
}

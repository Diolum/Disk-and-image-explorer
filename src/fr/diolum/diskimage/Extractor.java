package fr.diolum.diskimage;

import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Copies files from a partition to a folder on the computer, keeping the tree.
 *
 * Anything that cannot exist as is on Windows or macOS is adapted: forbidden characters replaced,
 * names that differ only in case numbered, symbolic links replaced by a copy of the target file.
 * Devices and named pipes are not copied. Everything is recorded in a CSV list.
 */
public final class Extractor {

    /** Progress tracking, and a request to stop. */
    public interface Monitor {
        void progress(long files, long bytes, String current);

        boolean cancelled();

        void message(String text);
    }

    /** Thrown when the user interrupts the copy. */
    public static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;

        Cancelled() { super(Lang.t("Extraction interrompue.")); }
    }

    private static final Set<String> RESERVED = new HashSet<String>(Arrays.asList("CON", "PRN", "AUX", "NUL", "COM1",
            "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5",
            "LPT6", "LPT7", "LPT8", "LPT9"));

    private final Disk disk;
    private final Monitor monitor;
    /** Replace a symbolic link to a file with a copy of that file. */
    public boolean copyLinkTargets = true;
    public long files, dirs, links, specials, bytes, renamed;
    public final List<String> errors = new ArrayList<String>();
    private PrintWriter csv;
    private long lastReport;
    /** Files are read and written by several threads; the list, the dates and the counters follow in order. */
    private Ordered work;

    public Extractor(Disk disk, Monitor monitor) {
        this.disk = disk;
        this.monitor = monitor;
    }

    /** Extracts every readable partition, each into its own folder. */
    public void extractAll(File outDir) throws IOException {
        for (Volume v : disk.volumes) if (v.readable()) extractVolume(v, outDir);
    }

    /** Extracts a partition into outDir/partition_name and writes the list of its contents alongside. */
    public void extractVolume(Volume v, File outDir) throws IOException {
        if (!v.readable()) throw new IOException(Lang.t("La partition ") + v.name + Lang.t(" ne contient pas de système de fichiers lisible."));
        Files.createDirectories(outDir.toPath());
        File target = new File(outDir, v.folderName());
        monitor.message("Partition " + v.name + Lang.t(" vers ") + target);
        csv = openList(new File(outDir, v.folderName() + "_liste.csv"));
        try {
            work = new Ordered(threads(v.fs));
            extractDir(v, v.fs.root(), target);
            work.finish();
        } finally {
            if (work != null) work.close();
            work = null;
            csv.close();
            csv = null;
        }
    }

    /** One thread for a real disk, whose heads would have to go back and forth, and for formats that keep state. */
    private int threads(FileSystem fs) { return disk.isDevice() || !fs.parallel() ? 1 : Ordered.threads(); }

    /** Extracts a selection of files and folders straight into outDir. */
    public void extractEntries(Volume v, List<Entry> entries, File outDir) throws IOException {
        Files.createDirectories(outDir.toPath());
        Set<String> used = new HashSet<String>();
        work = new Ordered(threads(v.fs));
        try {
            for (Entry e : entries) extractOne(v, e, e.parentPath(), outDir, used);
            work.finish();
        } finally {
            work.close();
            work = null;
        }
    }

    /** Writes only the list of a partition's contents, without copying anything. */
    public void listVolume(Volume v, PrintWriter out) throws IOException {
        header(out);
        listDir(v, v.fs.root(), out);
        out.flush();
    }

    private void listDir(Volume v, Entry dir, PrintWriter out) throws IOException {
        List<Entry> list;
        try {
            list = v.fs.list(dir);
        } catch (IOException ex) {
            errors.add(dir.path + Lang.t(" : ") + ex.getMessage());
            return;
        }
        for (Entry e : list) {
            if (monitor.cancelled()) throw new Cancelled();
            row(out, e, "", "");
            count(e);
            if (e.isDir()) listDir(v, e, out);
        }
    }

    private void count(Entry e) {
        if (e.isDir()) dirs++;
        else if (e.isFile()) files++;
        else if (e.isLink()) links++;
        else specials++;
    }

    private void extractDir(Volume v, final Entry dir, final File target) throws IOException {
        if (monitor.cancelled()) throw new Cancelled();
        List<Entry> list;
        try {
            Files.createDirectories(target.toPath());
            list = v.fs.list(dir);
        } catch (final IOException ex) {
            work.then(new Ordered.Step<Void>() {
                @Override public void run(Void r) { error(dir.path, ex); }
            });
            return;
        }
        Set<String> used = new HashSet<String>();
        for (Entry e : list) extractOne(v, e, dir.path, target, used);
        // Once the last file of the folder is written: writing in it would change its date again.
        work.then(new Ordered.Step<Void>() {
            @Override public void run(Void r) { setTime(target, dir.mtime); }
        });
    }

    private void extractOne(Volume v, final Entry e, String dirPath, File target, Set<String> used) throws IOException {
        if (monitor.cancelled()) throw new Cancelled();
        if (e.isDir()) {
            String safe = safeName(e.name, used);
            line(e, safe, "");
            extractDir(v, e, new File(target, safe));
        } else if (e.isFile()) {
            file(e, e, safeName(e.name, used), target, "");
        } else if (e.isLink()) {
            Disk.Target t = null;
            if (copyLinkTargets) {
                try {
                    t = disk.resolve(v, dirPath, e.link, 0);
                } catch (IOException ex) {
                    t = null;
                }
            }
            if (t != null && t.entry.isFile()) file(e, t.entry, safeName(e.name, used), target, Lang.t("lien remplacé par une copie du fichier visé"));
            else if (t != null && t.entry.isDir()) line(e, "", Lang.t("lien vers un dossier, non recopié"));
            else line(e, "", copyLinkTargets ? Lang.t("lien dont la cible est introuvable") : Lang.t("lien non recopié"));
        } else {
            line(e, "", Lang.t("fichier spécial, non copié"));
        }
    }

    /** An item with nothing to copy: its line in the list, in its turn. */
    private void line(final Entry e, final String safe, final String note) throws IOException {
        work.then(new Ordered.Step<Void>() {
            @Override public void run(Void r) {
                count(e);
                row(csv, e, safe, note);
            }
        });
    }

    /** Copies the contents of what (e itself, or the file a link points to) to target/safe, then writes e's line. */
    private void file(final Entry e, final Entry what, final String safe, final File target, final String note) throws IOException {
        work.add(new java.util.concurrent.Callable<IOException>() {
            @Override public IOException call() throws IOException { return write(what, new File(target, safe)); }
        }, new Ordered.Step<IOException>() {
            @Override public void run(IOException failure) {
                count(e);
                if (failure != null) error(what.path, failure);
                row(csv, e, safe, failure != null ? Lang.t("erreur de lecture") : note);
                copied(0, e.path);
            }
        });
    }

    /** Writes a file; returns what went wrong, or null. */
    private IOException write(Entry e, File out) throws IOException {
        if (monitor.cancelled()) throw new Cancelled();
        OutputStream os = null;
        try {
            os = new Counting(new BufferedOutputStream(Files.newOutputStream(out.toPath()), (int) Math.max(512, Math.min(1 << 16, e.size))), e.path);
            e.fs.copy(e, os, Long.MAX_VALUE);
            os.close();
            os = null;
            setTime(out, e.mtime);
            return null;
        } catch (Cancelled c) {
            closeQuietly(os);
            Files.deleteIfExists(out.toPath());
            throw c;
        } catch (IOException ex) {
            closeQuietly(os);
            return ex;
        } catch (java.nio.file.InvalidPathException ex) {
            // A name this computer cannot write (language set without accents): the file is counted as an error.
            closeQuietly(os);
            return new IOException(Lang.t("nom impossible à écrire sur cet ordinateur"));
        }
    }

    /** Restores the original modification date on the extracted file or folder. */
    private static void setTime(File f, long seconds) {
        if (seconds <= 0) return;
        try {
            Files.setLastModifiedTime(f.toPath(), FileTime.fromMillis(seconds * 1000L));
        } catch (IOException | RuntimeException ignored) {
            // the date could not be restored: harmless
        }
    }

    private static void closeQuietly(OutputStream os) {
        try {
            if (os != null) os.close();
        } catch (IOException ignored) {
            // nothing more to do
        }
    }

    private void error(String path, IOException ex) {
        String m = path + Lang.t(" : ") + (ex.getMessage() == null ? ex.toString() : ex.getMessage());
        errors.add(m);
        monitor.message(Lang.t("Erreur : ") + m);
    }

    /** n more bytes written; tells the monitor from time to time. Called by every thread. */
    private synchronized void copied(int n, String current) {
        bytes += n;
        long now = System.currentTimeMillis();
        if (now - lastReport < 100) return;
        lastReport = now;
        monitor.progress(files, bytes, current);
    }

    /** Counts the bytes written and checks regularly whether a stop was requested. */
    private final class Counting extends OutputStream {
        private final OutputStream out;
        private final String path;

        Counting(OutputStream out, String path) {
            this.out = out;
            this.path = path;
        }

        @Override public void write(int b) throws IOException {
            out.write(b);
            copied(1, path);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            if (monitor.cancelled()) throw new Cancelled();
            out.write(b, off, len);
            copied(len, path);
        }

        @Override public void close() throws IOException { out.close(); }
    }

    // ---------------------------------------------------------------- file names

    /**
     * A name usable on Windows, macOS and Linux, unique within its folder regardless of case.
     */
    String safeName(String name, Set<String> used) {
        String r = portable(name, used);
        if (!r.equals(name)) renamed++;
        return r;
    }

    static String portable(String name, Set<String> used) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append(c < 0x20 || (c >= 0x7F && c < 0xA0) || "\\/:*?\"<>|".indexOf(c) >= 0 ? '_' : c);
        }
        String s = sb.toString();
        if (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1) + "_";
        if (s.isEmpty()) s = "_";
        int dot = s.indexOf('.');
        if (RESERVED.contains((dot < 0 ? s : s.substring(0, dot)).toUpperCase(Locale.ROOT))) s = "_" + s;
        String r = s;
        for (int n = 2; !used.add(r.toLowerCase(Locale.ROOT)); n++) r = s + "~" + n;
        return r;
    }

    // ---------------------------------------------------------------- CSV list

    private PrintWriter openList(File f) throws IOException {
        PrintWriter w = new PrintWriter(new BufferedWriter(
                new OutputStreamWriter(Files.newOutputStream(f.toPath()), StandardCharsets.UTF_8)));
        w.print('﻿');
        header(w);
        return w;
    }

    private static void header(PrintWriter w) {
        w.println(Lang.t("chemin;type;taille;modifié le;droits;uid;gid;inode;cible du lien;nom extrait;remarque"));
    }

    private static String q(String s) {
        if (s == null) return "";
        return s.indexOf(';') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0
                ? '"' + s.replace("\"", "\"\"") + '"' : s;
    }

    private static void row(PrintWriter w, Entry e, String extracted, String note) {
        if (w == null) return;
        String dev = e.rdev >= 0 ? Lang.t("périphérique ") + (e.rdev >> 8) + "," + (e.rdev & 0xFF) : "";
        w.println(q(e.path) + ';' + e.typeLabel() + ';' + e.size + ';' + Bin.date(e.mtime) + ';' + e.modeString() + ';'
                + e.uid + ';' + e.gid + ';' + e.id + ';' + q(e.link) + ';' + q(extracted.equals(e.name) ? "" : extracted)
                + ';' + q(note.isEmpty() ? dev : note));
    }
}

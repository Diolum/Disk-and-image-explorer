package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Deleted files found through the file system itself, with their name, folder and date. NTFS, FAT and exFAT only mark a
 * deleted file as such: its description stays until something else needs the place. ext3 and ext4 wipe it, but their
 * journal still holds former copies of it for a while (see ExtDeleted). This search takes seconds where the
 * search by content reads the whole free space, and it also finds text files, which have no recognizable start.
 */
final class Deleted {
    private Deleted() { }

    /** A deleted file: where its contents were, and how to read them. */
    abstract static class Item {
        String folder, name;
        long size, mtime;
        /** The areas its contents took on the disk (start, length); empty for contents kept with the description. */
        final List<long[]> where = new ArrayList<long[]>();
        /** The layout on the disk is a guess (FAT does not keep it). */
        boolean guessed;
        /** Bytes of its areas that another file uses now, or that a more recent deleted file used too. */
        long lost;

        abstract void copy(OutputStream out, long max) throws IOException;

        long length() {
            long n = 0;
            for (long[] w : where) n += w[1];
            return n;
        }
    }

    /** True when this file system keeps enough about its deleted files. */
    static boolean supported(Volume v) { return v != null && (v.fs instanceof NtfsFs || v.fs instanceof ExtFs || v.fs instanceof FatFs || v.fs instanceof ExFatFs); }

    /** The deleted files of a volume that can still be read, whole or in part. */
    static List<Item> search(FileSystem fs, Extractor.Monitor m) throws IOException {
        List<Item> all = fs.deleted(m), out = new ArrayList<Item>();
        if (all == null) return out;
        List<long[]> free = fs.freeExtents();
        for (Item i : all) for (long[] w : i.where) i.lost += w[1] - free(free, w[0], w[1]);
        overlaps(all);
        for (Item i : all) if (i.where.isEmpty() || i.lost < i.length()) out.add(i);
        return out;
    }

    /** How many bytes of an area are free, from the sorted list of free areas. */
    static long free(List<long[]> free, long pos, long len) {
        if (free == null) return len;
        int lo = 0, hi = free.size();
        while (lo < hi) {
            int mid = lo + hi >>> 1;
            if (free.get(mid)[0] + free.get(mid)[1] <= pos) lo = mid + 1;
            else hi = mid;
        }
        long n = 0;
        for (int i = lo; i < free.size() && free.get(i)[0] < pos + len; i++)
            n += Math.min(pos + len, free.get(i)[0] + free.get(i)[1]) - Math.max(pos, free.get(i)[0]);
        return n;
    }

    /** Two deleted files that used the same place: the contents are those of the more recent one. */
    private static void overlaps(List<Item> items) {
        List<Object[]> areas = new ArrayList<Object[]>();
        for (Item i : items) for (long[] w : i.where) areas.add(new Object[] { w[0], w[0] + w[1], i });
        Collections.sort(areas, new Comparator<Object[]>() {
            @Override public int compare(Object[] a, Object[] b) { return Long.compare((Long) a[0], (Long) b[0]); }
        });
        List<Object[]> open = new ArrayList<Object[]>();
        for (Object[] a : areas) {
            for (int k = open.size() - 1; k >= 0; k--) {
                Object[] o = open.get(k);
                if ((Long) o[1] <= (Long) a[0]) {
                    open.remove(k);
                    continue;
                }
                Item x = (Item) o[2], y = (Item) a[2];
                if (x == y) continue;
                long common = Math.min((Long) o[1], (Long) a[1]) - (Long) a[0];
                Item older = x.mtime <= y.mtime ? x : y;
                older.lost = Math.min(older.length(), older.lost + common);
            }
            if (open.size() < 64) open.add(a);
        }
    }

    // ---------------------------------------------------------------- shown as a partition

    /** The files found, in their original folders; those that are damaged are set apart. */
    static final class Fs extends CarvedFs {
        private final Map<String, Map<String, Entry>> folders = new LinkedHashMap<String, Map<String, Entry>>();
        private final int whole, damaged;
        private final long bytes;
        private final String source;

        Fs(List<Item> items, String source) {
            super(new ArrayList<Carver.Found>(), source);
            this.source = source;
            folders.put("/", new java.util.TreeMap<String, Entry>());
            int good = 0, bad = 0;
            long n = 0;
            for (Item i : items) {
                boolean hurt = i.lost > 0;
                if (hurt) bad++;
                else good++;
                n += i.size;
                String dir = folder((hurt ? "/" + Lang.t("en partie écrasés") : "") + i.folder);
                Map<String, Entry> in = folders.get(dir);
                String name = i.name;
                // Several deleted files may have had the same name in the same folder.
                for (int k = 2; in.containsKey(name.toLowerCase(java.util.Locale.ROOT)); k++) {
                    int dot = i.name.lastIndexOf('.');
                    name = dot > 0 ? i.name.substring(0, dot) + " (" + k + ")" + i.name.substring(dot) : i.name + " (" + k + ")";
                }
                in.put(name.toLowerCase(java.util.Locale.ROOT), new Entry(this, name, dir.equals("/") ? "/" + name : dir + "/" + name, '-', i.size, i.mtime, -1, 0, 0, 1,
                        i.where.isEmpty() ? 0 : i.where.get(0)[0] / 512, null, -1, i));
            }
            whole = good;
            damaged = bad;
            bytes = n;
        }

        private String folder(String path) {
            if (path.isEmpty() || path.equals("/")) return "/";
            if (folders.containsKey(path)) return path;
            int cut = path.lastIndexOf('/');
            String above = folder(cut <= 0 ? "/" : path.substring(0, cut)), name = path.substring(cut + 1);
            folders.put(path, new java.util.TreeMap<String, Entry>());
            folders.get(above).put(name.toLowerCase(java.util.Locale.ROOT) + "/", new Entry(this, name, path, 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, path));
            return path;
        }

        @Override int count() { return whole + damaged; }

        int whole() { return whole; }

        @Override public String typeName() { return Lang.t("fichiers effacés"); }

        @Override public List<Entry> list(Entry dir) {
            Map<String, Entry> m = folders.get(dir.handle == null ? "/" : dir.handle);
            return m == null ? new ArrayList<Entry>() : new ArrayList<Entry>(m.values());
        }

        @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
            if (!(file.handle instanceof Item)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
            ((Item) file.handle).copy(out, max);
        }

        @Override public long usedBytes() { return bytes; }

        @Override public List<String[]> info() {
            List<String[]> l = new ArrayList<String[]>();
            l.add(new String[] { Lang.t("Fichiers effacés retrouvés"), whole + damaged + " (" + Bin.size(bytes) + ")" });
            l.add(new String[] { Lang.t("Contenu a priori intact"), String.valueOf(whole) });
            l.add(new String[] { Lang.t("En partie écrasés"), String.valueOf(damaged) });
            l.add(new String[] { Lang.t("Partition"), source });
            l.add(new String[] { Lang.t("Remarque"), Lang.t("ouvrir les fichiers pour vérifier leur contenu : un fichier intact d'après le système de fichiers a pu être écrasé puis effacé") });
            return l;
        }
    }

    /** Keeps, among files found by content, those that were not already found with their name. */
    static List<Carver.Found> unnamed(List<Carver.Found> carved, List<Item> named, DiskImage img) {
        Set<Long> starts = new HashSet<Long>();
        for (Item i : named) if (i.lost == 0 && !i.where.isEmpty()) starts.add(i.where.get(0)[0]);
        List<Carver.Found> out = new ArrayList<Carver.Found>();
        for (Carver.Found f : carved) if (f.img != img || !starts.contains(f.offset)) out.add(f);
        return out;
    }
}

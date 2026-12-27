package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Files recovered by the deleted-file search, shown as a partition: one folder per type (jpg, pdf, docx...),
 * each holding files named after their starting sector, the way PhotoRec does.
 */
class CarvedFs extends FileSystem {
    private final Map<String, List<Carver.Found>> byType = new TreeMap<String, List<Carver.Found>>();
    private final int count;
    private final long total;
    private final String scope;

    CarvedFs(List<Carver.Found> found, String scope) {
        long t = 0;
        for (Carver.Found f : found) {
            List<Carver.Found> l = byType.get(f.ext);
            if (l == null) byType.put(f.ext, l = new ArrayList<Carver.Found>());
            l.add(f);
            t += f.size;
        }
        count = found.size();
        total = t;
        this.scope = scope;
    }

    int count() { return count; }

    @Override public String typeName() { return Lang.t("fichiers retrouvés"); }

    @Override public Entry root() { return new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, null); }

    @Override public List<Entry> list(Entry dir) {
        List<Entry> out = new ArrayList<Entry>();
        if (dir.handle == null) {
            for (Map.Entry<String, List<Carver.Found>> e : byType.entrySet())
                out.add(new Entry(this, e.getKey(), "/" + e.getKey(), 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, e.getKey()));
            return out;
        }
        List<Carver.Found> l = byType.get(dir.handle);
        if (l == null) return out;
        for (Carver.Found f : l) {
            String name = f.name();
            out.add(new Entry(this, name, dir.path + "/" + name, '-', f.size, 0, -1, 0, 0, 1, f.offset / 512, null, -1, f));
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        Carver.Found f = (Carver.Found) file.handle;
        long n = Math.min(f.size, max);
        byte[] buf = new byte[1 << 20];
        for (long p = 0; p < n; p += buf.length) {
            int k = (int) Math.min(buf.length, n - p);
            if (before(out, k)) continue;
            f.img.read(f.offset + p, buf, 0, k);
            out.write(buf, 0, k);
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Fichiers retrouvés"), count + " (" + Bin.size(total) + ")" });
        l.add(new String[] { Lang.t("Zone parcourue"), scope });
        for (Map.Entry<String, List<Carver.Found>> e : byType.entrySet())
            l.add(new String[] { "  " + e.getKey(), String.valueOf(e.getValue().size()) });
        l.add(new String[] { Lang.t("Remarque"), Lang.t("un fichier effacé peut avoir été en partie écrasé ; les noms d'origine sont perdus") });
        return l;
    }

    @Override public long usedBytes() { return total; }
}

package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;

/**
 * Compares two disks file by file: what is only on the first, only on the second, or different from one to the other.
 * The partitions are paired up by name, and the files by path. A partition that no reader understands is compared
 * byte by byte.
 */
final class Compare {

    enum Kind { ONLY_A, ONLY_B, CHANGED, MOVED, ERROR }

    /** One difference. For a folder found on one side only, a single line stands for everything it holds. */
    static final class Item {
        final Kind kind;
        final Volume a, b;
        final Entry ea, eb;
        final String detail;

        Item(Kind kind, Volume a, Entry ea, Volume b, Entry eb, String detail) {
            this.kind = kind;
            this.a = a;
            this.b = b;
            this.ea = ea;
            this.eb = eb;
            this.detail = detail;
        }

        String path() { return ea != null ? ea.path : eb != null ? eb.path : ""; }

        String volume() { return a != null ? a.name : b.name; }

        long size() { return eb != null ? eb.size : ea != null ? ea.size : 0; }
    }

    static String label(Kind k) {
        switch (k) {
            case ONLY_A: return Lang.t("seulement sur le premier");
            case ONLY_B: return Lang.t("seulement sur le second");
            case CHANGED: return Lang.t("différent");
            case MOVED: return Lang.t("déplacé ou renommé");
            default: return Lang.t("illisible");
        }
    }

    final Disk first, second;
    final List<Item> items = new ArrayList<Item>();
    /** The volumes that were compared, and those that have no counterpart. */
    final List<String> notes = new ArrayList<String>();
    long same, files, bytes;
    /** false: two files of the same size and date are taken to be the same, without reading them. */
    private final boolean contents;
    private final Extractor.Monitor m;

    private Compare(Disk first, Disk second, boolean contents, Extractor.Monitor m) {
        this.first = first;
        this.second = second;
        this.contents = contents;
        this.m = m;
    }

    int count(Kind k) {
        int n = 0;
        for (Item i : items) if (i.kind == k) n++;
        return n;
    }

    String summary() {
        if (items.isEmpty()) return Lang.t("Aucune différence : ") + same + Lang.t(" fichiers identiques.");
        return count(Kind.CHANGED) + Lang.t(" différents, ") + count(Kind.ONLY_A) + Lang.t(" seulement sur le premier, ") + count(Kind.ONLY_B)
                + Lang.t(" seulement sur le second") + (count(Kind.MOVED) > 0 ? ", " + count(Kind.MOVED) + Lang.t(" déplacés ou renommés") : "")
                + (count(Kind.ERROR) > 0 ? ", " + count(Kind.ERROR) + Lang.t(" illisibles") : "") + Lang.t(" ; ") + same + Lang.t(" identiques.");
    }

    /** va and vb: compare only these two partitions; null for the whole disks. */
    static Compare run(Disk a, Volume va, Disk b, Volume vb, boolean contents, Extractor.Monitor m) throws IOException {
        Compare c = new Compare(a, b, contents, m);
        if (va != null && vb != null) c.volumes(va, vb);
        else c.disks();
        c.moved();
        return c;
    }

    // ---------------------------------------------------------------- partitions

    private void disks() throws IOException {
        List<Volume> left = usable(first), right = usable(second);
        Map<Volume, Volume> pairs = pair(left, right);
        for (Volume v : left) {
            Volume w = pairs.get(v);
            if (w == null) {
                notes.add(Lang.t("La partition ") + v.label() + Lang.t(" n'existe que sur le premier."));
                items.add(new Item(Kind.ONLY_A, v, null, null, null, Lang.t("partition entière, ") + v.kind + ", " + Bin.size(v.sizeBytes)));
            } else volumes(v, w);
        }
        for (Volume w : right)
            if (!pairs.containsValue(w)) {
                notes.add(Lang.t("La partition ") + w.label() + Lang.t(" n'existe que sur le second."));
                items.add(new Item(Kind.ONLY_B, null, null, w, null, Lang.t("partition entière, ") + w.kind + ", " + Bin.size(w.sizeBytes)));
            }
    }

    private static List<Volume> usable(Disk d) {
        List<Volume> l = new ArrayList<Volume>();
        for (Volume v : d.volumes) if (v.sizeBytes > 0) l.add(v);
        return l;
    }

    /** Pairs by name and format first, then by label, by format, and at last what remains when it is alone on both sides. */
    static Map<Volume, Volume> pair(List<Volume> left, List<Volume> right) {
        Map<Volume, Volume> out = new LinkedHashMap<Volume, Volume>();
        List<Volume> a = new ArrayList<Volume>(left), b = new ArrayList<Volume>(right);
        for (int rule = 0; rule < 5; rule++)
            for (Volume v : new ArrayList<Volume>(a))
                for (Volume w : b) {
                    boolean files = v.readable() == w.readable();
                    boolean ok = rule == 0 ? v.name.equals(w.name) && v.kind.equals(w.kind)
                            : rule == 1 ? files && v.label != null && !v.label.isEmpty() && v.label.equals(w.label)
                            : rule == 2 ? files && v.name.equals(w.name)
                            : rule == 3 ? v.kind.equals(w.kind) && v.readable()
                            : v.readable() && w.readable() && readable(a) == 1 && readable(b) == 1;
                    if (!ok) continue;
                    out.put(v, w);
                    a.remove(v);
                    b.remove(w);
                    break;
                }
        return out;
    }

    private static int readable(List<Volume> l) {
        int n = 0;
        for (Volume v : l) if (v.readable()) n++;
        return n;
    }

    private void volumes(Volume a, Volume b) throws IOException {
        notes.add(a.label() + Lang.t(" comparée à ") + b.label());
        if (a.readable() && b.readable() && !Disk.locked(a) && !Disk.locked(b)) {
            Ordered work = new Ordered(a.fs.parallel() && b.fs.parallel() ? Ordered.threads() : 1);
            try {
                folder(work, a, a.fs.root(), b, b.fs.root(), 0);
                work.finish();
            } finally {
                work.close();
            }
        } else raw(a, b);
    }

    /** Two partitions compared byte by byte: identical or not, and from where. */
    private void raw(Volume a, Volume b) throws IOException {
        DiskImage x = a.own != null ? a.own : first.image, y = b.own != null ? b.own : second.image;
        long xo = a.own != null ? 0 : a.startByte, yo = b.own != null ? 0 : b.startByte, n = Math.min(a.sizeBytes, b.sizeBytes), at = -1, sectors = 0;
        byte[] p = new byte[1 << 20], q = new byte[1 << 20];
        for (long pos = 0; pos < n; pos += p.length) {
            int len = (int) Math.min(p.length, n - pos);
            x.read(xo + pos, p, 0, len);
            y.read(yo + pos, q, 0, len);
            step(len, a.name);
            if (Arrays.equals(p, q)) continue;
            for (int s = 0; s < len; s += 512) {
                boolean diff = false;
                for (int i = s; i < Math.min(len, s + 512) && !diff; i++) diff = p[i] != q[i];
                if (!diff) continue;
                sectors++;
                if (at < 0) at = pos + s;
            }
        }
        if (at < 0 && a.sizeBytes == b.sizeBytes) same++;
        else
            items.add(new Item(Kind.CHANGED, a, null, b, null, at < 0 ? Lang.t("tailles différentes, début identique")
                    : sectors + Lang.t(" secteurs différents, le premier à ") + Bin.size(at) + Lang.t(" du début de la partition")));
    }

    // ---------------------------------------------------------------- folders and files

    private void step(long n, String name) throws IOException {
        bytes += n;
        m.progress(files, bytes, name);
        if (m.cancelled()) throw new Extractor.Cancelled();
    }

    private static TreeMap<String, Entry> names(Volume v, Entry dir) throws IOException {
        TreeMap<String, Entry> t = new TreeMap<String, Entry>();
        // The store of the previous versions of Windows changes all the time and says nothing about the files.
        for (Entry e : v.list(dir)) if (!e.name.toLowerCase(java.util.Locale.ROOT).endsWith("{3808876b-c176-4e48-b7ae-04046e6cc752}")) t.put(java.text.Normalizer.normalize(e.name, java.text.Normalizer.Form.NFC), e);
        return t;
    }

    private void folder(Ordered work, final Volume a, final Entry da, final Volume b, final Entry db, int depth) throws IOException {
        if (depth > 200) return;
        TreeMap<String, Entry> left, right;
        try {
            left = names(a, da);
            right = names(b, db);
        } catch (IOException e) {
            items.add(new Item(Kind.ERROR, a, da, b, db, e.getMessage()));
            return;
        }
        // On file systems that ignore case, a name may have changed from README to readme: it is still the same file.
        Map<String, String> folded = new LinkedHashMap<String, String>();
        for (String k : right.keySet()) if (!left.containsKey(k)) folded.put(k.toLowerCase(java.util.Locale.ROOT), k);
        for (Map.Entry<String, Entry> x : left.entrySet()) {
            step(0, x.getValue().path);
            final Entry ea = x.getValue();
            Entry found = right.remove(x.getKey());
            if (found == null && !caseMatters(a) && !caseMatters(b)) {
                String k = folded.remove(x.getKey().toLowerCase(java.util.Locale.ROOT));
                if (k != null) found = right.remove(k);
            }
            final Entry eb = found;
            if (eb == null) only(work, Kind.ONLY_A, a, ea);
            else if (ea.type != eb.type) add(work, new Item(Kind.CHANGED, a, ea, b, eb, ea.typeLabel() + Lang.t(" d'un côté, ") + eb.typeLabel() + Lang.t(" de l'autre")));
            else if (ea.isDir()) folder(work, a, ea, b, eb, depth + 1);
            else if (ea.isLink()) {
                if (ea.link != null && !ea.link.equals(eb.link)) add(work, new Item(Kind.CHANGED, a, ea, b, eb, ea.link + Lang.t(" d'un côté, ") + eb.link + Lang.t(" de l'autre")));
                else same++;
            } else if (ea.isFile()) {
                files++;
                if (ea.size != eb.size) add(work, new Item(Kind.CHANGED, a, ea, b, eb, Bin.size(ea.size) + Lang.t(" d'un côté, ") + Bin.size(eb.size) + Lang.t(" de l'autre")));
                else if (!contents && Math.abs(ea.mtime - eb.mtime) <= 2) same++;
                else
                    work.add(new Callable<Object>() {
                        @Override public Object call() {
                            try {
                                return difference(a, ea, b, eb);
                            } catch (IOException e) {
                                return e;
                            }
                        }
                    }, new Ordered.Step<Object>() {
                        @Override public void run(Object r) throws IOException {
                            if (r instanceof Extractor.Cancelled) throw (Extractor.Cancelled) r;
                            if (r instanceof IOException) items.add(new Item(Kind.ERROR, a, ea, b, eb, ((IOException) r).getMessage()));
                            else if ((Long) r < 0) same++;
                            else items.add(new Item(Kind.CHANGED, a, ea, b, eb, Lang.t("même taille, contenu différent à partir de l'octet ") + r));
                            step(ea.size, ea.path);
                        }
                    });
            }
        }
        for (Entry eb : right.values()) only(work, Kind.ONLY_B, b, eb);
    }

    private static boolean caseMatters(Volume v) {
        return !(v.fs instanceof FatFs || v.fs instanceof ExFatFs || v.fs instanceof NtfsFs || v.fs instanceof IsoFs);
    }

    private void add(Ordered work, final Item i) throws IOException {
        work.then(new Ordered.Step<Void>() {
            @Override public void run(Void x) { items.add(i); }
        });
    }

    private void only(Ordered work, Kind k, Volume v, Entry e) throws IOException {
        String detail = "";
        if (e.isDir()) {
            long[] t = new long[2];
            total(v, e, t, 0);
            detail = t[0] + Lang.t(" fichiers, ") + Bin.size(t[1]);
        }
        add(work, new Item(k, k == Kind.ONLY_A ? v : null, k == Kind.ONLY_A ? e : null, k == Kind.ONLY_B ? v : null, k == Kind.ONLY_B ? e : null, detail));
    }

    private void total(Volume v, Entry dir, long[] t, int depth) throws IOException {
        if (depth > 200) return;
        try {
            for (Entry e : v.list(dir)) {
                step(0, e.path);
                if (e.isDir()) total(v, e, t, depth + 1);
                else if (e.isFile()) {
                    t[0]++;
                    t[1] += e.size;
                }
            }
        } catch (Extractor.Cancelled c) {
            throw c;
        } catch (IOException e) {
            // an unreadable folder: what could be counted is
        }
    }

    /** Position of the first different byte of two files of the same size, -1 when they are the same. */
    private long difference(Volume a, Entry ea, Volume b, Entry eb) throws IOException {
        int piece = 1 << 20;
        for (long pos = 0; pos < ea.size; pos += piece) {
            if (m.cancelled()) throw new Extractor.Cancelled();
            int n = (int) Math.min(piece, ea.size - pos);
            byte[] p = a.read(ea, pos, n), q = b.read(eb, pos, n);
            if (Arrays.equals(p, q)) continue;
            int i = 0;
            while (p[i] == q[i]) i++;
            return pos + i;
        }
        return -1;
    }

    // ---------------------------------------------------------------- moves

    /** A file missing on one side whose very contents are found under another path on the other side was moved or renamed. */
    private void moved() throws IOException {
        if (!contents) return;
        Map<Long, List<Item>> added = new LinkedHashMap<Long, List<Item>>();
        for (Item i : items)
            if (i.kind == Kind.ONLY_B && i.eb != null && i.eb.isFile() && i.eb.size > 0) {
                List<Item> l = added.get(i.eb.size);
                if (l == null) added.put(i.eb.size, l = new ArrayList<Item>());
                l.add(i);
            }
        if (added.isEmpty()) return;
        List<Item> gone = new ArrayList<Item>(), found = new ArrayList<Item>();
        for (Item i : items) {
            if (i.kind != Kind.ONLY_A || i.ea == null || !i.ea.isFile() || i.ea.size == 0) continue;
            List<Item> l = added.get(i.ea.size);
            if (l == null) continue;
            for (Item j : l) {
                step(0, i.ea.path);
                try {
                    if (difference(i.a, i.ea, j.b, j.eb) >= 0) continue;
                } catch (Extractor.Cancelled c) {
                    throw c;
                } catch (IOException e) {
                    continue;
                }
                gone.add(i);
                gone.add(j);
                l.remove(j);
                found.add(new Item(Kind.MOVED, i.a, i.ea, j.b, j.eb, Lang.t("devenu ") + j.eb.path));
                break;
            }
        }
        java.util.Set<Item> out = Collections.newSetFromMap(new java.util.IdentityHashMap<Item, Boolean>());
        out.addAll(gone);
        List<Item> kept = new ArrayList<Item>();
        for (Item i : items) if (!out.contains(i)) kept.add(i);
        kept.addAll(found);
        items.clear();
        items.addAll(kept);
        Collections.sort(items, new Comparator<Item>() {
            @Override public int compare(Item x, Item y) {
                int c = x.volume().compareTo(y.volume());
                return c != 0 ? c : x.path().compareTo(y.path());
            }
        });
    }

    /** The result as a table for a spreadsheet (CSV, semicolons). */
    String csv() {
        StringBuilder s = new StringBuilder("\uFEFF").append(Lang.t("Différence;Partition;Chemin;Taille sur le premier;Taille sur le second;Détail")).append("\r\n");
        for (Item i : items)
            s.append(cell(label(i.kind))).append(';').append(cell(i.volume())).append(';').append(cell(i.path())).append(';')
                    .append(i.ea != null && i.ea.isFile() ? String.valueOf(i.ea.size) : "").append(';')
                    .append(i.eb != null && i.eb.isFile() ? String.valueOf(i.eb.size) : "").append(';').append(cell(i.detail)).append("\r\n");
        return s.toString();
    }

    static String cell(String s) {
        if (s == null) return "";
        // A cell that starts like a formula would be run by the spreadsheet: an apostrophe makes it a text.
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        return s.indexOf(';') < 0 && s.indexOf('"') < 0 && s.indexOf('\n') < 0 ? s : "\"" + s.replace("\"", "\"\"") + "\"";
    }
}

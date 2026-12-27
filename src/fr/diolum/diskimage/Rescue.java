package fr.diolum.diskimage;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Copies a failing disk to a raw image, the healthy parts first. A damaged area slows a disk down and wears it out: the
 * first passes jump over it, and only once everything that reads easily is safe does the copy come back to it, closing in
 * on the bad sectors from both ends, then trying them one by one.
 *
 * What is done and what remains is kept in a text file next to the image, in the format of GNU ddrescue: the copy can be
 * stopped at any time and taken up again, here or with ddrescue.
 */
final class Rescue implements Closeable {
    /** States of an area, as ddrescue writes them. */
    static final char TODO = '?', FAILED = '*', SCRAPE = '/', BAD = '-', DONE = '+';

    private static final int CLUSTER = 65536, BIG = 1 << 20;
    /** A read that takes longer than this, in milliseconds, announces trouble: the area is left for later. */
    private static final long SLOW = 1500;

    interface Listener {
        void progress(String phase, long pos);
    }

    private final DiskImage src;
    final long size;
    private final int sector;
    private final File image, map;
    private final RandomAccessFile out;
    private final Extractor.Monitor m;
    private final Listener to;
    private final TreeMap<Long, Long> areas = new TreeMap<Long, Long>();   // start: end * 128 + state
    private final byte[] buf = new byte[BIG];
    private final Random random = new Random();
    private String phase = "";
    private char phaseCode = TODO;
    private int pass = 1;
    private long pos, saved = System.currentTimeMillis();
    private final long started = System.currentTimeMillis();
    /** Areas that failed since the last good read, to be given back their state if the disk turns out to be gone. */
    private final List<long[]> streak = new ArrayList<long[]>();
    final boolean resumed;
    int errors;

    /** The map kept next to an image. */
    static File mapOf(File image) { return new File(image.getPath() + ".map"); }

    /** True when a copy to this image was started and can be taken up again. */
    static boolean started(File image) { return image.isFile() && mapOf(image).isFile(); }

    Rescue(DiskImage src, int sector, File image, Extractor.Monitor m, Listener to) throws IOException {
        this.src = src;
        this.sector = Math.max(512, sector);
        this.image = image;
        this.m = m;
        this.to = to;
        size = src.size();
        map = mapOf(image);
        if (size <= 0) throw new IOException(Lang.t("la taille du disque est inconnue"));
        resumed = started(image);
        if (resumed) load();
        else put(0, size, TODO);
        out = new RandomAccessFile(image, "rw");
        boolean ok = false;
        try {
            if (!resumed) out.setLength(0);
            out.setLength(size);
            save();
            ok = true;
        } finally {
            if (!ok) out.close();
        }
        if (src instanceof PhysicalDisks.Device) ((PhysicalDisks.Device) src).strict = true;
    }

    // ---------------------------------------------------------------- the map

    private static long end(long v) { return v >> 7; }

    private static char state(long v) { return (char) (v & 127); }

    /** Gives a state to an area; neighbours in the same state become one. */
    private synchronized void put(long from, long to, char state) {
        if (from >= to) return;
        Map.Entry<Long, Long> b = areas.lowerEntry(from);
        if (b != null && end(b.getValue()) > from) {
            long e = end(b.getValue());
            char s = state(b.getValue());
            areas.put(b.getKey(), from << 7 | s);
            if (e > to) areas.put(to, e << 7 | s);
        }
        while (true) {
            Map.Entry<Long, Long> x = areas.ceilingEntry(from);
            if (x == null || x.getKey() >= to) break;
            areas.remove(x.getKey());
            if (end(x.getValue()) > to) areas.put(to, x.getValue());
        }
        b = areas.lowerEntry(from);
        if (b != null && end(b.getValue()) == from && state(b.getValue()) == state) from = b.getKey();
        Map.Entry<Long, Long> n = areas.ceilingEntry(to);
        if (n != null && n.getKey() == to && state(n.getValue()) == state) {
            areas.remove(n.getKey());
            to = end(n.getValue());
        }
        areas.put(from, to << 7 | state);
    }

    /** The first area in this state that ends after pos, cut to start at pos at the earliest; null when there is none. */
    private synchronized long[] next(long pos, char state) {
        Map.Entry<Long, Long> x = areas.floorEntry(pos);
        if (x == null || end(x.getValue()) <= pos) x = areas.higherEntry(pos);
        for (; x != null; x = areas.higherEntry(x.getKey())) if (state(x.getValue()) == state) return new long[] { Math.max(pos, x.getKey()), end(x.getValue()) };
        return null;
    }

    /** The last area in this state that starts before pos, cut to end at pos at the latest. */
    private synchronized long[] previous(long pos, char state) {
        for (Map.Entry<Long, Long> x = areas.lowerEntry(pos); x != null; x = areas.lowerEntry(x.getKey()))
            if (state(x.getValue()) == state) return new long[] { x.getKey(), Math.min(pos, end(x.getValue())) };
        return null;
    }

    synchronized long total(char state) {
        long n = 0;
        for (Map.Entry<Long, Long> x : areas.entrySet()) if (state(x.getValue()) == state) n += end(x.getValue()) - x.getKey();
        return n;
    }

    /** The disk cut into cells, each with the most worrying state found in it, for display. */
    synchronized char[] overview(int cells) {
        char[] c = new char[cells];
        java.util.Arrays.fill(c, DONE);
        String order = "+?*/-";
        for (Map.Entry<Long, Long> x : areas.entrySet()) {
            char s = state(x.getValue());
            if (s == DONE) continue;
            int a = (int) (x.getKey() * (double) cells / size), b = (int) Math.min(cells - 1, (end(x.getValue()) - 1) * (double) cells / size);
            for (int i = Math.max(0, a); i <= b; i++) if (order.indexOf(s) > order.indexOf(c[i])) c[i] = s;
        }
        return c;
    }

    private void load() throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(map), StandardCharsets.UTF_8));
        try {
            boolean first = true;
            long at = 0;
            for (String l = r.readLine(); l != null; l = r.readLine()) {
                l = l.trim();
                if (l.isEmpty() || l.startsWith("#")) continue;
                String[] f = l.split("\\s+");
                if (first) {
                    first = false;
                    continue;
                }
                long p = Long.decode(f[0]), n = Long.decode(f[1]);
                char s = f.length > 2 && f[2].length() == 1 ? f[2].charAt(0) : 0;
                if (p != at || n <= 0 || "?*/-+".indexOf(s) < 0) throw new IOException(Lang.t("fichier de suivi illisible : ") + map.getName());
                put(p, Math.min(size, p + n), s);
                at = p + n;
            }
            if (at != size)
                throw new IOException(Lang.t("le fichier de suivi ") + map.getName() + Lang.t(" a été fait pour un disque d'une autre taille (") + Bin.size(at) + Lang.t(" au lieu de ") + Bin.size(size) + ")");
        } catch (NumberFormatException e) {
            throw new IOException(Lang.t("fichier de suivi illisible : ") + map.getName());
        } finally {
            r.close();
        }
    }

    private synchronized void save() throws IOException {
        StringBuilder s = new StringBuilder();
        java.text.SimpleDateFormat d = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        s.append("# Mapfile. Created by ").append(Main.NAME).append(' ').append(Main.VERSION).append(", in the format of GNU ddrescue\n");
        s.append("# Start time:   ").append(d.format(new java.util.Date(started))).append("\n# Current time: ").append(d.format(new java.util.Date())).append('\n');
        s.append("# current_pos  current_status  current_pass\n");
        s.append(String.format("0x%08X     %c               %d%n", pos, phaseCode, pass).replace("\r", ""));
        s.append("#      pos        size  status\n");
        for (Map.Entry<Long, Long> x : areas.entrySet())
            s.append(String.format("0x%08X  0x%08X  %c", x.getKey(), end(x.getValue()) - x.getKey(), state(x.getValue()))).append('\n');
        // Written aside then put in place: a power cut never leaves half a map.
        File t = new File(map.getPath() + ".tmp");
        Files.write(t.toPath(), s.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(t.toPath(), map.toPath(), StandardCopyOption.REPLACE_EXISTING);
        saved = System.currentTimeMillis();
    }

    // ---------------------------------------------------------------- reading

    /** Reads an area and writes it to the image; false when the disk refuses it. */
    private boolean copy(long at, int n, char ifBad) throws IOException {
        if (m != null && m.cancelled()) throw new Extractor.Cancelled();
        pos = at;
        boolean good = true;
        try {
            src.read(at, buf, 0, n);
        } catch (IOException e) {
            if (e instanceof Extractor.Cancelled) throw e;
            good = false;
        }
        if (good) {
            out.seek(at);
            out.write(buf, 0, n);
            put(at, at + n, DONE);
            streak.clear();
        } else if (ifBad != 0) {
            Map.Entry<Long, Long> was = areas.floorEntry(at);
            streak.add(new long[] { at, at + n, was == null ? TODO : state(was.getValue()) });
            put(at, at + n, ifBad);
            errors++;
            if (streak.size() % 32 == 0) alive();
        }
        long now = System.currentTimeMillis();
        if (now - saved > 30000) save();
        if (to != null) to.progress(phase, at);
        return good;
    }

    /** After many refusals in a row: does a place that was read before still answer? If not, the disk is gone, not damaged. */
    private void alive() throws IOException {
        long done = total(DONE);
        for (int k = 0; k < 4; k++) {
            if (done == 0) break;
            long skip = (long) (random.nextDouble() * done), at = -1;
            synchronized (this) {
                for (Map.Entry<Long, Long> x : areas.entrySet()) {
                    if (state(x.getValue()) != DONE) continue;
                    long n = end(x.getValue()) - x.getKey();
                    if (skip < n) {
                        at = (x.getKey() + skip) / sector * sector;
                        break;
                    }
                    skip -= n;
                }
            }
            if (at < 0) break;
            try {
                src.read(at, new byte[sector], 0, (int) Math.min(sector, size - at));
                return;
            } catch (IOException e) {
                // tried elsewhere
            }
        }
        if (done == 0 && streak.size() < 512) return;
        for (long[] s : streak) put(s[0], s[1], (char) s[2]);
        streak.clear();
        throw new IOException(Lang.t("le disque ne répond plus du tout. Le débrancher, le laisser refroidir, le rebrancher, puis reprendre la copie : ce qui est fait est gardé."));
    }

    private void phase(String text, char code, int pass) {
        phase = text;
        phaseCode = code;
        this.pass = pass;
    }

    /** The whole copy: returns once nothing remains to be tried. retries: extra attempts on the sectors that resist. */
    void run(int retries) throws IOException {
        try {
            phase(Lang.t("Passage 1 : ce qui se lit bien"), TODO, 1);
            sweep(true, true);
            phase(Lang.t("Passage 2 : ce qui a été sauté, en partant de la fin"), TODO, 2);
            sweep(false, true);
            phase(Lang.t("Passage 3 : le reste"), TODO, 3);
            sweep(true, false);
            phase(Lang.t("Contour des zones abîmées"), FAILED, 1);
            trim();
            phase(Lang.t("Zones abîmées, secteur par secteur"), SCRAPE, 1);
            scrape();
            for (int i = 1; i <= retries && total(BAD) > 0; i++) {
                phase(Lang.t("Nouvel essai ") + i + Lang.t(" sur ") + retries, BAD, i);
                again(i % 2 == 1);
            }
            phase(Lang.t("Terminé"), DONE, 1);
        } finally {
            out.getFD().sync();
            save();
        }
    }

    /** Reads what was never tried, in long stretches; jump: moves away from a damaged or slow area, further each time. */
    private void sweep(boolean forward, boolean jump) throws IOException {
        long most = Math.max(CLUSTER, Math.min(1L << 30, size / 100 / CLUSTER * CLUSTER)), hop = CLUSTER;
        long at = forward ? 0 : size;
        while (true) {
            long[] a = forward ? next(at, TODO) : previous(at, TODO);
            if (a == null) return;
            long from, n = Math.min(BIG, a[1] - a[0]);
            // On the marks of whole clusters, except at the ends of an area.
            if (forward) {
                from = a[0];
                if (n == BIG) n -= (from + n) % CLUSTER;
            } else {
                from = a[1] - n;
                if (n == BIG && from % CLUSTER != 0) {
                    from += CLUSTER - from % CLUSTER;
                    n = a[1] - from;
                }
            }
            long t = System.currentTimeMillis();
            boolean good = copy(from, (int) n, (char) 0);
            boolean slow = System.currentTimeMillis() - t > SLOW;
            if (good && !(slow && jump)) {
                hop = CLUSTER;
                at = forward ? from + n : from;
                continue;
            }
            if (!good) {
                // Refused as a whole: cluster by cluster, up to the one at fault.
                long p = forward ? from : from + n;
                while (forward ? p < from + n : p > from) {
                    int k = (int) Math.min(CLUSTER, forward ? from + n - p : p - from);
                    boolean g = copy(forward ? p : p - k, k, FAILED);
                    p += forward ? k : -k;
                    if (!g && jump) break;
                }
                at = p;
            } else at = forward ? from + n : from;
            if (jump) {
                at += forward ? hop : -hop;
                hop = Math.min(most, hop * 2);
                if (forward ? at >= size : at <= 0) return;
            }
        }
    }

    /** Reads each refused area from its start up to the first bad sector, then from its end back to the last one. */
    private void trim() throws IOException {
        for (long[] a = next(0, FAILED); a != null; a = next(a[0], FAILED)) {
            long p = a[0], q = a[1];
            boolean met = false;
            while (p < q && !met) {
                int n = (int) Math.min(sector, q - p);
                met = !copy(p, n, BAD);
                p += n;
            }
            boolean back = false;
            while (q > p && !back) {
                int n = (int) ((q - 1) % sector + 1);
                n = (int) Math.min(n, q - p);
                back = !copy(q - n, n, BAD);
                q -= n;
            }
            put(p, q, SCRAPE);
        }
    }

    private void scrape() throws IOException {
        for (long[] a = next(0, SCRAPE); a != null; a = next(a[0], SCRAPE))
            for (long p = a[0]; p < a[1];) {
                int n = (int) Math.min(sector - p % sector, a[1] - p);
                copy(p, n, BAD);
                p += n;
            }
    }

    private void again(boolean backward) throws IOException {
        long at = backward ? size : 0;
        while (true) {
            long[] a = backward ? previous(at, BAD) : next(at, BAD);
            if (a == null) return;
            long p = backward ? Math.max(a[0], (a[1] - 1) / sector * sector) : a[0];
            int n = (int) (backward ? a[1] - p : Math.min(sector - p % sector, a[1] - p));
            copy(p, n, BAD);
            at = backward ? p : p + n;
        }
    }

    /** What the copy holds, in one line. */
    String summary() {
        long done = total(DONE), bad = total(BAD), left = size - done - bad;
        StringBuilder s = new StringBuilder(Bin.size(done)).append(Lang.t(" copiés sur ")).append(Bin.size(size));
        s.append(String.format(" (%.2f %%)", 100.0 * done / size));
        if (bad > 0) s.append(", ").append(Bin.size(bad)).append(Lang.t(" illisibles"));
        if (left > 0) s.append(", ").append(Bin.size(left)).append(Lang.t(" restent à essayer"));
        return s.toString();
    }

    /** The unreadable areas, start and length. */
    synchronized List<long[]> bad() {
        List<long[]> l = new ArrayList<long[]>();
        for (Map.Entry<Long, Long> x : areas.entrySet()) if (state(x.getValue()) != DONE) l.add(new long[] { x.getKey(), end(x.getValue()) - x.getKey() });
        return l;
    }

    File image() { return image; }

    @Override public void close() throws IOException {
        try {
            out.close();
        } finally {
            src.close();
        }
    }
}

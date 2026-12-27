package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Looks for a text or for bytes inside the files of a disk, office documents and ZIP archives included, or in the raw
 * disk, sector after sector: what files leave behind when they are deleted is found that way too.
 */
final class ContentSearch {
    private static final int PIECE = 1 << 20;
    /** Beyond this size, an archive is looked at like any other file, without unpacking it. */
    private static final long MAX_ZIP = 256L << 20;

    static final class Hit {
        final Volume volume;
        /** null when the raw disk is searched. */
        final Entry entry;
        /** The file inside an archive or a document, or null. */
        final String member;
        /** Position in the file, or on the disk. */
        final long offset;
        /** Number of occurrences in this file. */
        final int count;
        final String[] excerpt;

        Hit(Volume volume, Entry entry, String member, long offset, int count, String[] excerpt) {
            this.volume = volume;
            this.entry = entry;
            this.member = member;
            this.offset = offset;
            this.count = count;
            this.excerpt = excerpt;
        }

        String where() {
            if (entry == null) return volume == null ? Lang.t("hors partition") : volume.name;
            return volume.name + ":" + entry.path + (member == null ? "" : " > " + member);
        }

        String text() { return excerpt[0] + excerpt[1] + excerpt[2]; }
    }

    interface Listener {
        void found(Hit h);
    }

    final Matcher matcher;
    private final Pattern names;
    private final Extractor.Monitor m;
    private final Listener to;
    long files, bytes, unreadable;
    int hits;
    /** The list stops growing there. */
    static final int MOST = 10000;

    /** names: only the files whose name fits, or null. */
    ContentSearch(Matcher matcher, Pattern names, Extractor.Monitor m, Listener to) {
        this.matcher = matcher;
        this.names = names;
        this.m = m;
        this.to = to;
    }

    String summary() {
        return hits + (hits > 1 ? Lang.t(" résultats") : Lang.t(" résultat")) + (hits >= MOST ? Lang.t(" (liste limitée)") : "")
                + (files > 0 ? Lang.t(" dans ") + files + Lang.t(" fichiers, ") : ", ") + Bin.size(bytes) + Lang.t(" lus")
                + (unreadable > 0 ? ", " + unreadable + Lang.t(" illisibles") : "");
    }

    private void step(long n, String name) throws IOException {
        bytes += n;
        m.progress(files, bytes, name);
        if (m.cancelled()) throw new Extractor.Cancelled();
    }

    private void add(Hit h) {
        if (hits >= MOST) return;
        hits++;
        to.found(h);
    }

    // ---------------------------------------------------------------- files

    /** Searches the files under this folder. */
    void files(Volume v, Entry dir) throws IOException {
        Ordered work = new Ordered(v.fs.parallel() ? Ordered.threads() : 1);
        try {
            folder(work, v, dir, 0);
            work.finish();
        } finally {
            work.close();
        }
    }

    private void folder(Ordered work, final Volume v, Entry dir, int depth) throws IOException {
        if (depth > 200 || hits >= MOST) return;
        List<Entry> l;
        try {
            l = v.list(dir);
        } catch (IOException e) {
            unreadable++;
            return;
        }
        for (final Entry e : l) {
            step(0, e.path);
            if (e.isDir()) folder(work, v, e, depth + 1);
            if (!e.isFile() || e.size == 0 || names != null && !names.matcher(e.name).find()) continue;
            work.add(new Callable<Object>() {
                @Override public Object call() {
                    try {
                        return hits >= MOST ? new ArrayList<Hit>() : file(v, e);
                    } catch (IOException x) {
                        return x;
                    }
                }
            }, new Ordered.Step<Object>() {
                @Override public void run(Object r) throws IOException {
                    if (r instanceof Extractor.Cancelled) throw (Extractor.Cancelled) r;
                    files++;
                    if (r instanceof IOException) unreadable++;
                    else for (Object h : (List<?>) r) add((Hit) h);
                    step(e.size, e.path);
                }
            });
        }
    }

    /** One line for the file, and one for each document it holds. */
    private List<Hit> file(Volume v, Entry e) throws IOException {
        List<Hit> out = new ArrayList<Hit>();
        int keep = matcher.longest - 1, have = 0, count = 0;
        byte[] b = new byte[keep + (int) Math.min(PIECE, e.size)];
        long first = -1;
        String[] text = null;
        boolean zip = false;
        for (long pos = 0; pos < e.size;) {
            if (m.cancelled()) throw new Extractor.Cancelled();
            int n = (int) Math.min(PIECE, e.size - pos);
            byte[] p = v.read(e, pos, n);
            if (pos == 0) zip = n > 30 && p[0] == 'P' && p[1] == 'K' && p[2] == 3 && p[3] == 4;
            System.arraycopy(p, 0, b, have, n);
            int to = have + n;
            for (Matcher.Found f = matcher.find(b, 0, to); f != null; f = matcher.find(b, f.at + f.length, to)) {
                // What lies wholly in the part kept from the piece before was already counted.
                if (f.at + f.length <= have) continue;
                if (count++ == 0) {
                    first = pos - have + f.at;
                    text = Matcher.excerpt(b, to, f);
                }
            }
            pos += n;
            have = Math.min(keep, to);
            System.arraycopy(b, to - have, b, 0, have);
        }
        if (count > 0) out.add(new Hit(v, e, null, first, count, text));
        if (zip && e.size <= MAX_ZIP) zip(v, e, out);
        return out;
    }

    /** Office documents (docx, xlsx, odt...) and ZIP archives: their files are unpacked in memory, one after the other. */
    private void zip(final Volume v, final Entry e, List<Hit> out) {
        InputStream in = new InputStream() {
            private long pos;
            private byte[] b = new byte[0];
            private int at;

            private boolean fill() throws IOException {
                if (at < b.length) return true;
                if (pos >= e.size) return false;
                if (m.cancelled()) throw new Extractor.Cancelled();
                b = v.read(e, pos, (int) Math.min(PIECE, e.size - pos));
                pos += b.length;
                at = 0;
                return true;
            }

            @Override public int read() throws IOException { return fill() ? b[at++] & 0xFF : -1; }

            @Override public int read(byte[] d, int off, int len) throws IOException {
                if (len == 0) return 0;
                if (!fill()) return -1;
                int n = Math.min(len, b.length - at);
                System.arraycopy(b, at, d, off, n);
                at += n;
                return n;
            }
        };
        long total = 0;
        try {
            ZipInputStream z = new ZipInputStream(in, StandardCharsets.UTF_8);
            byte[] t = new byte[65536];
            for (ZipEntry x = z.getNextEntry(); x != null; x = z.getNextEntry()) {
                if (x.isDirectory()) continue;
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                // 64 MB per file and 512 MB per archive: beyond that, an archive made to fill the memory is given up.
                for (int n; o.size() < (64 << 20) && (n = z.read(t)) > 0;) o.write(t, 0, n);
                byte[] b = o.toByteArray();
                total += b.length;
                String low = x.getName().toLowerCase(java.util.Locale.ROOT);
                if (low.endsWith(".xml")) b = words(b);
                int count = 0;
                Matcher.Found one = null;
                for (Matcher.Found f = matcher.find(b, 0, b.length); f != null; f = matcher.find(b, f.at + f.length, b.length)) if (count++ == 0) one = f;
                if (count > 0) out.add(new Hit(v, e, x.getName(), one.at, count, Matcher.excerpt(b, b.length, one)));
                if (total > (512L << 20)) return;
            }
        } catch (IOException | RuntimeException x) {
            // a damaged or encrypted archive: what could be read was searched
        }
    }

    /** The text of an XML document without its tags: a word processor cuts sentences, and even words, into several pieces. */
    private static byte[] words(byte[] b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(b.length);
        for (int i = 0; i < b.length; i++) {
            if (b[i] != '<') {
                o.write(b[i]);
                continue;
            }
            int s = i;
            while (i < b.length && b[i] != '>') i++;
            String tag = Bin.latin1(b, s, Math.min(8, Math.max(0, i - s)));
            // End of a paragraph, of a line or of a cell: words do not run on past it.
            if (tag.startsWith("</w:p") || tag.startsWith("</a:p") || tag.startsWith("</text:") || tag.startsWith("</si") || tag.startsWith("<w:br") || tag.startsWith("<w:tab")) o.write(' ');
        }
        String s = new String(o.toByteArray(), StandardCharsets.UTF_8);
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&").getBytes(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- raw disk

    /** Searches the disk itself, or one partition: every occurrence with its position, in files or not. */
    void raw(Disk d, Volume only) throws IOException {
        DiskImage img = only != null && only.own != null ? only.own : d.image;
        long start = only == null || only.own != null ? 0 : only.startByte, end = only == null ? img.size() : only.own != null ? img.size() : Math.min(img.size(), start + only.sizeBytes);
        int keep = matcher.longest - 1, have = 0;
        byte[] b = new byte[keep + PIECE];
        for (long pos = start; pos < end && hits < MOST;) {
            int n = (int) Math.min(PIECE, end - pos);
            try {
                img.read(pos, b, have, n);
            } catch (IOException e) {
                // unreadable sectors on a real disk: this piece is passed over
                java.util.Arrays.fill(b, have, have + n, (byte) 0);
                unreadable++;
            }
            int to = have + n;
            for (Matcher.Found f = matcher.find(b, 0, to); f != null; f = matcher.find(b, f.at + f.length, to)) {
                if (f.at + f.length <= have) continue;
                long at = pos - have + f.at;
                add(new Hit(only != null ? only : volumeAt(d, at), null, null, at - (only != null ? start : 0), 1, Matcher.excerpt(b, to, f)));
            }
            pos += n;
            have = Math.min(keep, to);
            System.arraycopy(b, to - have, b, 0, have);
            step(n, Bin.size(pos));
        }
    }

    private static Volume volumeAt(Disk d, long pos) {
        for (Volume v : d.volumes) if (v.own == null && v.startByte <= pos && pos < v.startByte + v.sizeBytes) return v;
        return null;
    }
}

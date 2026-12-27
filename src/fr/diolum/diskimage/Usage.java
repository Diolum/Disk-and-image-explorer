package fr.diolum.diskimage;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/** What takes up room on a partition: the size of every folder with all it holds, and the files kept several times. */
final class Usage {
    private Usage() { }

    /** A folder or a file, with the total of what is under it. */
    static final class Node {
        final Volume volume;
        final Entry entry;
        final List<Node> children = new ArrayList<Node>();
        long bytes, files, folders;
        /** Part of the folder could not be read. */
        boolean partial;

        Node(Volume volume, Entry entry) {
            this.volume = volume;
            this.entry = entry;
        }

        @Override public String toString() { return entry.path.equals("/") ? volume.name : entry.name; }
    }

    private static final Comparator<Node> BIGGEST = new Comparator<Node>() {
        @Override public int compare(Node a, Node b) {
            return a.bytes != b.bytes ? Long.compare(b.bytes, a.bytes) : a.toString().compareToIgnoreCase(b.toString());
        }
    };

    static Node measure(Volume v, Entry dir, Extractor.Monitor m) throws IOException {
        Node root = new Node(v, dir);
        fill(root, new HashSet<Long>(), new long[2], m, 0);
        return root;
    }

    private static void fill(Node n, Set<Long> seen, long[] sum, Extractor.Monitor m, int depth) throws IOException {
        if (m.cancelled()) throw new Extractor.Cancelled();
        List<Entry> l;
        try {
            l = depth > 200 ? new ArrayList<Entry>() : n.volume.list(n.entry);
        } catch (IOException e) {
            n.partial = true;
            return;
        }
        for (Entry e : l) {
            Node c = new Node(n.volume, e);
            if (e.isDir()) {
                fill(c, seen, sum, m, depth + 1);
                n.folders += c.folders + 1;
                n.files += c.files;
                n.partial |= c.partial;
            } else {
                // A file with several names takes up room only once.
                c.bytes = e.isFile() && (e.nlink <= 1 || seen.add(e.id)) ? e.size : 0;
                c.files = 1;
                n.files++;
                sum[0]++;
                sum[1] += c.bytes;
            }
            n.bytes += c.bytes;
            n.children.add(c);
        }
        Collections.sort(n.children, BIGGEST);
        m.progress(sum[0], sum[1], n.entry.path);
    }

    /** The biggest files, wherever they are. */
    static List<Node> biggest(Node root, int most) {
        List<Node> l = new ArrayList<Node>();
        files(root, l);
        Collections.sort(l, BIGGEST);
        return l.size() > most ? new ArrayList<Node>(l.subList(0, most)) : l;
    }

    private static void files(Node n, List<Node> out) {
        for (Node c : n.children) if (c.entry.isDir()) files(c, out); else if (c.entry.isFile() && c.bytes > 0) out.add(c);
    }

    // ---------------------------------------------------------------- duplicates

    /** Files with the very same contents. */
    static final class Group {
        final long size;
        final List<Node> files;

        Group(long size, List<Node> files) {
            this.size = size;
            this.files = files;
        }

        /** What would be freed by keeping a single one. */
        long wasted() { return size * (files.size() - 1); }
    }

    /** The files of at least atLeast bytes found several times: same size, then same beginning and end, then same MD5. */
    static List<Group> duplicates(List<Node> roots, long atLeast, final Extractor.Monitor m) throws IOException {
        Map<Long, List<Node>> bySize = new LinkedHashMap<Long, List<Node>>();
        for (Node r : roots) {
            List<Node> l = new ArrayList<Node>();
            files(r, l);
            for (Node n : l) {
                if (n.entry.size < Math.max(1, atLeast)) continue;
                List<Node> s = bySize.get(n.entry.size);
                if (s == null) bySize.put(n.entry.size, s = new ArrayList<Node>());
                s.add(n);
            }
        }
        final long[] done = new long[2];
        List<Group> out = new ArrayList<Group>();
        List<List<Node>> close = new ArrayList<List<Node>>();
        for (List<Node> l : bySize.values()) if (l.size() > 1) close.add(l);
        close = split(close, false, done, m);
        for (List<Node> l : split(close, true, done, m)) out.add(new Group(l.get(0).entry.size, l));
        Collections.sort(out, new Comparator<Group>() {
            @Override public int compare(Group a, Group b) { return Long.compare(b.wasted(), a.wasted()); }
        });
        return out;
    }

    /** Splits each list into the files that have the same digest. */
    private static List<List<Node>> split(List<List<Node>> lists, final boolean whole, final long[] done, final Extractor.Monitor m) throws IOException {
        final List<List<Node>> out = new ArrayList<List<Node>>();
        boolean parallel = true;
        for (List<Node> l : lists) for (Node n : l) parallel &= n.volume.fs.parallel();
        Ordered work = new Ordered(parallel ? Ordered.threads() : 1);
        try {
            for (final List<Node> l : lists) {
                // The first pass read small files entirely already.
                if (whole && l.get(0).entry.size <= 2 * EDGE) {
                    out.add(l);
                    continue;
                }
                final Map<String, List<Node>> same = new HashMap<String, List<Node>>();
                for (final Node n : l)
                    work.add(new Callable<String>() {
                        @Override public String call() throws IOException {
                            try {
                                return digest(n, whole, m);
                            } catch (Extractor.Cancelled c) {
                                throw c;
                            } catch (IOException e) {
                                return null;
                            }
                        }
                    }, new Ordered.Step<String>() {
                        @Override public void run(String d) {
                            done[0]++;
                            done[1] += whole ? n.entry.size : Math.min(n.entry.size, 2 * EDGE);
                            m.progress(done[0], done[1], n.entry.path);
                            if (d == null) return;
                            List<Node> s = same.get(d);
                            if (s == null) same.put(d, s = new ArrayList<Node>());
                            s.add(n);
                        }
                    });
                work.then(new Ordered.Step<Void>() {
                    @Override public void run(Void x) { for (List<Node> s : same.values()) if (s.size() > 1) out.add(s); }
                });
            }
            work.finish();
        } finally {
            work.close();
        }
        return out;
    }

    private static final int EDGE = 8192;

    private static String digest(Node n, boolean whole, Extractor.Monitor m) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        long size = n.entry.size;
        if (whole) {
            for (long pos = 0; pos < size; pos += 1 << 20) {
                if (m.cancelled()) throw new Extractor.Cancelled();
                md.update(n.volume.read(n.entry, pos, (int) Math.min(1 << 20, size - pos)));
            }
        } else {
            if (m.cancelled()) throw new Extractor.Cancelled();
            if (size <= 2 * EDGE) md.update(n.volume.read(n.entry, 0, (int) size));
            else {
                md.update(n.volume.read(n.entry, 0, EDGE));
                md.update(n.volume.read(n.entry, size - EDGE, EDGE));
            }
        }
        return new java.math.BigInteger(1, md.digest()).toString(16);
    }
}

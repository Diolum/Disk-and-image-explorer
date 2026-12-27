package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;

/**
 * The open disk seen as one tree of folders, for the two local servers (NfsServer, DavServer) that let the computer
 * mount it. Nothing here can write: the servers have no way to ask for it. With several partitions, each one is a folder
 * of the top level.
 */
final class MountTree {
    /** Pieces of file kept in memory, and how many are fetched ahead when a file is read in order. */
    private static final int PIECE = 1 << 20, AHEAD = 4;

    /** A folder, a file or a link. Its number never changes: the NFS client keeps it to name the item later. */
    final class Node {
        final int id;
        final Node parent;
        /** Name shown, which may differ from the one on the disk (characters Windows refuses). */
        final String name;
        final Volume volume;
        /** d folder, - file, l link. */
        final char type;
        final long size, mtime;
        final boolean executable;
        /** Target of a link, rewritten so that it stays inside the mounted disk. */
        final String link;
        private final Entry entry;
        private Node[] children;
        private Map<String, Node> byName;

        private Node(Node parent, String name, Volume volume, Entry e, char type, String link) {
            this.parent = parent;
            this.name = name;
            this.volume = volume;
            this.entry = e;
            this.type = type;
            this.link = link;
            size = link != null ? utf8(link).length : e != null && type == '-' ? Math.max(e.size, 0) : 0;
            // FAT and others keep no date for their main folder: 1970 would look odd in the Finder.
            mtime = e != null && (e.mtime > 0 || parent != null && parent.volume != null) ? e.mtime : disk.file.lastModified() / 1000;
            executable = type == 'd' || e != null && e.mode > 0 && (e.mode & 0111) != 0;
            synchronized (nodes) {
                id = nodes.size();
                nodes.add(this);
            }
        }

        boolean isDir() { return type == 'd'; }
    }

    private final Disk disk;
    private final List<Volume> volumes;
    /** True for names that Windows accepts, and links followed: a WebDAV server has none. */
    private final boolean plain;
    private final List<Node> nodes = new ArrayList<Node>();
    private final Node root;
    private final long total;
    private volatile boolean closed;

    MountTree(Disk disk, List<Volume> volumes, boolean plain) throws IOException {
        this.disk = disk;
        this.plain = plain;
        this.volumes = new ArrayList<Volume>(volumes);
        long n = 0;
        for (Volume v : volumes) n += v.sizeBytes;
        total = n;
        if (volumes.size() == 1) {
            Volume v = volumes.get(0);
            root = new Node(null, "", v, v.fs.root(), 'd', null);
        } else {
            root = new Node(null, "", null, null, 'd', null);
            Node[] l = new Node[volumes.size()];
            for (int i = 0; i < l.length; i++) {
                Volume v = volumes.get(i);
                l[i] = new Node(root, folder(v), v, v.fs.root(), 'd', null);
            }
            root.children = l;
        }
    }

    /** The volumes that can be mounted: those whose files are readable. */
    static List<Volume> mountable(Disk d) {
        List<Volume> l = new ArrayList<Volume>();
        for (Volume v : d.volumes) if (v.fs != null && !(v.fs instanceof LockedFs)) l.add(v);
        return l;
    }

    /** The same folder name as « Extract all ». */
    private static String folder(Volume v) { return v.folderName().replace('/', '_').replace(':', '_'); }

    Node root() { return root; }

    long totalBytes() { return total; }

    int count() {
        synchronized (nodes) {
            return nodes.size();
        }
    }

    /** The item with this number, or null. */
    Node node(int id) {
        synchronized (nodes) {
            return id >= 0 && id < nodes.size() ? nodes.get(id) : null;
        }
    }

    // ---------------------------------------------------------------- folders

    /** Contents of a folder, always in the same order. Devices, pipes and sockets are left out, as in the extraction. */
    Node[] list(Node dir) throws IOException {
        if (!dir.isDir()) throw new IOException(Lang.t("ce n'est pas un dossier"));
        synchronized (dir) {
            if (dir.children != null) return dir.children;
            check();
            FileSystem fs = dir.volume.fs;
            List<Entry> l;
            if (fs.parallel()) l = fs.list(dir.entry);
            else
                synchronized (fs) {
                    l = fs.list(dir.entry);
                }
            List<Node> out = new ArrayList<Node>(l.size());
            Set<String> used = new HashSet<String>();
            for (Entry e : l) {
                char type = e.type;
                Entry what = e;
                String link = null;
                if (type == 'l' && plain) {
                    what = target(dir, e);
                    if (what == null) continue;
                    type = '-';
                } else if (type == 'l') {
                    link = inside(dir, e.link);
                }
                if (type != 'd' && type != '-' && type != 'l') continue;
                String name = whole(e.name);
                out.add(new Node(dir, plain ? Extractor.portable(name, used) : unix(name, used), dir.volume, what, type, link));
            }
            dir.children = out.toArray(new Node[0]);
            return dir.children;
        }
    }

    /** An item of a folder by its name, or null. macOS writes accented letters in two parts, the disk often in one. */
    Node child(Node dir, String name) throws IOException {
        Node[] l = list(dir);
        synchronized (dir) {
            if (dir.byName == null) {
                dir.byName = new HashMap<String, Node>(l.length * 2);
                for (Node n : l) {
                    String c = composed(n.name);
                    if (!dir.byName.containsKey(c)) dir.byName.put(c, n);
                }
                for (Node n : l) dir.byName.put(n.name, n);
            }
            Node n = dir.byName.get(name);
            return n != null ? n : dir.byName.get(composed(name));
        }
    }

    private static String composed(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 0x7F) return Normalizer.normalize(s, Normalizer.Form.NFC);
        return s;
    }

    /** The file a link leads to; null for a broken link or a link to a folder (which could loop). */
    private Entry target(Node dir, Entry e) {
        try {
            Disk.Target t = disk.resolve(dir.volume, dir.entry.path, e.link, 0);
            return t != null && t.entry.isFile() ? t.entry : null;
        } catch (IOException x) {
            return null;
        }
    }

    /** Half a character (a damaged name) could not be written in UTF-8 and read again. */
    private static String whole(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (Character.isHighSurrogate(c) && i + 1 < name.length() && Character.isLowSurrogate(name.charAt(i + 1))) i++;
            else return whole(name.substring(0, i) + '_' + name.substring(i + 1));
        }
        return name;
    }

    /** A name with no slash, short enough for the computer, and unique in its folder. */
    private static String unix(String name, Set<String> used) {
        String s = name.replace('/', '_').replace('\0', '_');
        if (s.isEmpty() || s.equals(".") || s.equals("..")) s = "_" + s;
        while (utf8(s).length > 250) s = s.substring(0, s.length() - 1);
        String r = s;
        for (int n = 2; !used.add(r); n++) r = s + "~" + n;
        return r;
    }

    /**
     * The target of a link as seen from the mounted disk. /usr/lib in a link means the folder of that disk, not the one of
     * the computer it is mounted on: an absolute target, or one that climbs out of its partition, is written again from the
     * folder of the partition that holds it.
     */
    private String inside(Node dir, String link) {
        if (link == null || link.isEmpty()) return ".";
        String here = dir.entry.path, mount = dir.volume.mount == null ? "/" : dir.volume.mount;
        List<String> path = new ArrayList<String>();
        boolean climbs = false;
        if (!link.startsWith("/")) {
            add(path, mount);
            int floor = path.size();
            add(path, here);
            for (String p : link.split("/")) {
                if (p.equals("..") && path.size() <= floor) climbs = true;
                step(path, p);
            }
        } else {
            add(path, link);
        }
        StringBuilder full = new StringBuilder();
        for (String p : path) full.append('/').append(p);
        if (full.length() == 0) full.append('/');
        Volume to = dir.volume;
        if (dir.volume.mount != null)
            for (Volume w : volumes)
                if (w.mount != null && under(full.toString(), w.mount) && (!under(full.toString(), to.mount) || w.mount.length() > to.mount.length())) to = w;
        if (!link.startsWith("/") && !climbs && to == dir.volume) return link;
        if (dir.volume.mount != null && !under(full.toString(), to.mount)) to = dir.volume;
        String rest = full.substring(1), base = to.mount == null || to.mount.equals("/") ? "" : to.mount.substring(1);
        if (rest.equals(base)) rest = "";
        else if (!base.isEmpty() && rest.startsWith(base + "/")) rest = rest.substring(base.length() + 1);
        StringBuilder s = new StringBuilder();
        for (Node n = dir; n.parent != null; n = n.parent) s.append("../");
        if (volumes.size() > 1) s.append(folder(to)).append('/');
        s.append(rest);
        String r = s.toString();
        while (r.endsWith("/") && r.length() > 1) r = r.substring(0, r.length() - 1);
        return r.isEmpty() ? "." : r;
    }

    private static boolean under(String path, String mount) { return mount.equals("/") || path.equals(mount) || path.startsWith(mount + "/"); }

    private static void add(List<String> path, String more) { for (String p : more.split("/")) step(path, p); }

    private static void step(List<String> path, String p) {
        if (p.isEmpty() || p.equals(".")) return;
        if (!p.equals("..")) path.add(p);
        else if (!path.isEmpty()) path.remove(path.size() - 1);
    }

    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    // ---------------------------------------------------------------- contents

    private static final class Piece extends FutureTask<byte[]> {
        Piece(Callable<byte[]> c) { super(c); }
    }

    /** Most recent pieces last. The memory they may take depends on what Java was given. */
    private final LinkedHashMap<Long, Piece> pieces = new LinkedHashMap<Long, Piece>(64, 0.75f, true);
    private final int room = (int) Math.max(16, Math.min(256, Runtime.getRuntime().maxMemory() / 4 / PIECE));
    private final ExecutorService ahead = Executors.newFixedThreadPool(2, new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "lecture anticipée");
            t.setDaemon(true);
            return t;
        }
    });

    /** At most len bytes of a file from position pos; an empty array past its end. */
    byte[] read(Node n, long pos, int len) throws IOException {
        if (n.type != '-') throw new IOException(Lang.t("ce n'est pas un fichier : ") + n.name);
        if (pos < 0 || pos >= n.size || len <= 0) return new byte[0];
        byte[] out = new byte[(int) Math.min(len, n.size - pos)];
        for (int done = 0; done < out.length;) {
            long at = pos + done;
            int index = (int) (at / PIECE), from = (int) (at % PIECE), k = Math.min(PIECE - from, out.length - done);
            System.arraycopy(piece(n, index), from, out, done, k);
            done += k;
        }
        return out;
    }

    private byte[] piece(final Node n, int index) throws IOException {
        Piece p;
        List<Piece> next = new ArrayList<Piece>();
        synchronized (pieces) {
            check();
            boolean inOrder = index > 0 && pieces.containsKey(key(n, index - 1));
            p = pieces.get(key(n, index));
            if (p == null) p = add(n, index);
            if (inOrder)
                for (int i = index + 1; i <= index + AHEAD && (long) i * PIECE < n.size; i++)
                    if (!pieces.containsKey(key(n, i))) next.add(add(n, i));
            // The oldest ones go; whoever is still reading one keeps it until done.
            Iterator<Long> old = pieces.keySet().iterator();
            while (pieces.size() > room && old.hasNext()) {
                old.next();
                old.remove();
            }
        }
        try {
            for (Piece a : next) ahead.execute(a);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // being unmounted
        }
        p.run();        // does nothing when another thread is already at it
        try {
            return p.get();
        } catch (ExecutionException e) {
            // Not remembered: the next attempt reads the disk again.
            synchronized (pieces) {
                pieces.values().remove(p);
            }
            if (e.getCause() instanceof IOException) throw (IOException) e.getCause();
            throw new IOException(String.valueOf(e.getCause()), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(Lang.t("lecture interrompue"));
        } catch (java.util.concurrent.CancellationException e) {
            throw new IOException(Lang.t("lecture interrompue"));
        }
    }

    private static Long key(Node n, int index) { return (long) n.id << 32 | index; }

    private Piece add(final Node n, final int index) {
        Piece p = new Piece(new Callable<byte[]>() {
            @Override public byte[] call() throws IOException {
                check();
                long at = (long) index * PIECE;
                int len = (int) Math.min(PIECE, n.size - at);
                // A followed link may lead to another partition.
                FileSystem fs = n.entry.fs;
                if (fs.parallel()) return fs.read(n.entry, at, len);
                synchronized (fs) {
                    return fs.read(n.entry, at, len);
                }
            }
        });
        pieces.put(key(n, index), p);
        return p;
    }

    private void check() throws IOException { if (closed) throw new IOException(Lang.t("le disque a été démonté")); }

    /** After this, everything is refused and the memory is given back. */
    void close() {
        closed = true;
        ahead.shutdownNow();
        synchronized (pieces) {
            pieces.clear();
        }
    }
}

package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Reads a whole disk through the two servers used for mounting (NFS, WebDAV), as macOS and Windows do, and compares every
 * file with a direct reading. Also checks that writing is refused, and that the secret word of the address is needed.
 * Usage : java -cp classes fr.diolum.diskimage.MountTest image...
 */
public final class MountTest {
    private static final int NFS = 100003, MOUNT = 100005;
    private static DataInputStream in;
    private static DataOutputStream out;
    private static int xid, files, folders, errors;

    public static void main(String[] a) throws Exception {
        for (String image : a) {
            files = folders = errors = 0;
            Disk d = new Disk(new File(image));
            MountTree tree = new MountTree(d, MountTree.mountable(d), false);
            NfsServer nfs = new NfsServer(tree, "mot", new Runnable() {
                @Override public void run() { }
            });
            Socket s = new Socket("127.0.0.1", nfs.port());
            s.setTcpNoDelay(true);
            in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 17));
            out = new DataOutputStream(s.getOutputStream());
            check(status(call(MOUNT, 1, text("/autre/disque"))) == 2, "NFS : mot faux refusé");
            byte[] root = Arrays.copyOfRange(call(MOUNT, 1, text("/mot/disque")), 32, 48);
            check(status(call(NFS, 1, text(new byte[16]))) == 70, "NFS : identifiant inventé refusé");
            for (int p : new int[] { 2, 7, 8, 9, 10, 11, 12, 13, 14, 15, 21 }) check(status(call(NFS, p, text(root))) == 30, "NFS : opération " + p + " refusée");
            nfs(tree, tree.root(), root);
            s.close();
            nfs.close();
            tree.close();
            System.out.println(new File(image).getName() + " par NFS : " + files + " fichiers, " + folders + " dossiers, " + errors + " erreurs");

            files = folders = 0;
            tree = new MountTree(d, MountTree.mountable(d), true);
            DavServer dav = new DavServer(tree, "mot", "Mon disque");
            String base = "http:" + dav.address();
            for (String m : new String[] { "PUT", "DELETE", "MKCOL", "MOVE", "COPY", "PROPPATCH", "LOCK" }) {
                String r = raw(dav.port(), m + " /mot/Mon%20disque/essai HTTP/1.1\r\nHost: 127.0.0.1:" + dav.port() + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                check(r.startsWith("HTTP/1.1 40"), "WebDAV : " + m + " refusé");
            }
            check(raw(dav.port(), "GET /mot/ HTTP/1.1\r\nHost: ailleurs.example\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 403"), "WebDAV : autre nom d'hôte refusé");
            check(raw(dav.port(), "PROPFIND /faux/Mon%20disque/ HTTP/1.1\r\nHost: 127.0.0.1:" + dav.port() + "\r\nDepth: 1\r\nConnection: close\r\n\r\n")
                    .startsWith("HTTP/1.1 404"), "WebDAV : mot faux refusé");
            dav(tree, tree.root(), base);
            dav.close();
            tree.close();
            d.close();
            System.out.println(new File(image).getName() + " par WebDAV : " + files + " fichiers, " + folders + " dossiers, " + errors + " erreurs");
            if (errors > 0) System.exit(1);
        }
    }

    private static void check(boolean ok, String what) {
        if (ok) return;
        errors++;
        System.out.println("ERREUR " + what);
    }

    /** Folders already read, by partition and path. */
    private static final java.util.Map<String, java.util.Map<String, Entry>> READ = new java.util.HashMap<String, java.util.Map<String, Entry>>();

    private static java.util.Map<String, Entry> folder(Volume v, Entry dir) throws IOException {
        String key = System.identityHashCode(v) + dir.path;
        java.util.Map<String, Entry> m = READ.get(key);
        if (m == null) {
            m = new java.util.HashMap<String, Entry>();
            for (Entry c : v.fs.list(dir)) m.put(c.name, c);
            READ.put(key, m);
        }
        return m;
    }

    /** The reference: the whole file copied by its file system. Null when it cannot be read (encrypted, damaged). */
    private static String direct(MountTree.Node n, String path) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            Entry e = n.volume.fs.root();
            // Names may have been changed for the computer: the item is found again by its place in the folder.
            java.util.ArrayDeque<MountTree.Node> way = new java.util.ArrayDeque<MountTree.Node>();
            for (MountTree.Node x = n; x.parent != null && x.parent.volume != null; x = x.parent) way.push(x);
            for (MountTree.Node x : way) {
                Entry next = folder(n.volume, e).get(x.name);
                if (next == null || next.isLink()) return "?";
                e = next;
            }
            n.volume.fs.copy(e, new DigestOutputStream(new OutputStream() {
                @Override public void write(int b) { }

                @Override public void write(byte[] b, int o, int l) { }
            }, md), e.size);
            return hex(md);
        } catch (Exception e) {
            return null;
        }
    }

    private static String hex(MessageDigest md) {
        StringBuilder s = new StringBuilder();
        for (byte b : md.digest()) s.append(String.format("%02x", b));
        return s.toString();
    }

    private static void compare(MountTree.Node n, String path, String got) {
        files++;
        String want = direct(n, path);
        if ("?".equals(want) || want == null && got == null) return;
        check(got != null && got.equals(want), "contenu différent : " + path);
    }

    // ---------------------------------------------------------------- NFS

    private static byte[] call(int program, int procedure, byte[] args) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        for (int v : new int[] { ++xid, 0, 2, program, 3, procedure, 0, 0, 0, 0 }) d.writeInt(v);
        d.write(args);
        out.writeInt(b.size() | 0x80000000);
        b.writeTo(out);
        out.flush();
        byte[] r = new byte[in.readInt() & 0x7FFFFFFF];
        in.readFully(r);
        if (Bin.be32(r, 0) != xid) throw new IOException("réponse inattendue");
        return r;
    }

    private static int status(byte[] reply) { return (int) Bin.be32(reply, 24); }

    private static byte[] text(String s) { return text(s.getBytes(StandardCharsets.UTF_8)); }

    private static byte[] text(byte[] s, long... numbers) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4 + (s.length + 3 & ~3) + 8 * numbers.length);
        b.putInt(s.length).put(s).position(4 + (s.length + 3 & ~3));
        for (long n : numbers) b.putLong(n);
        return b.array();
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static void nfs(MountTree tree, MountTree.Node dir, byte[] handle) throws Exception {
        folders++;
        // The list of the folder as the client receives it, in several parts.
        java.util.List<String> names = new java.util.ArrayList<String>();
        long cookie = 0;
        for (boolean end = false; !end;) {
            byte[] r = call(NFS, 16, join(text(handle, cookie, 0), new byte[] { 0, 0, 4, 0 }));
            check(status(r) == 0, "NFS : dossier " + dir.name);
            int at = 28 + 88 + 8;
            for (; Bin.be32(r, at) == 1;) {
                int len = (int) Bin.be32(r, at + 12);
                names.add(new String(r, at + 16, len, StandardCharsets.UTF_8));
                at += 16 + (len + 3 & ~3);
                cookie = Bin.be64(r, at);
                at += 8;
            }
            end = Bin.be32(r, at + 4) == 1;
        }
        MountTree.Node[] l = tree.list(dir);
        check(names.size() == l.length + 2, "NFS : " + names.size() + " noms au lieu de " + (l.length + 2) + " dans " + dir.name);
        for (int i = 0; i < l.length; i++) {
            check(names.get(i + 2).equals(l[i].name), "NFS : nom " + l[i].name);
            byte[] r = call(NFS, 3, join(text(handle), text(l[i].name)));
            if (status(r) != 0) {
                check(false, "NFS : introuvable " + l[i].name);
                continue;
            }
            byte[] h = Arrays.copyOfRange(r, 32, 48);
            if (l[i].isDir()) nfs(tree, l[i], h);
            else if (l[i].type == '-') {
                MessageDigest md = MessageDigest.getInstance("MD5");
                boolean bad = false;
                for (long pos = 0, more = 1; more != 0;) {
                    r = call(NFS, 6, join(text(h, pos), new byte[] { 0, 1, 0, 0 }));
                    bad = status(r) != 0;
                    if (bad) break;
                    int n = (int) Bin.be32(r, 28 + 88);
                    md.update(r, 28 + 88 + 12, n);
                    pos += n;
                    more = Bin.be32(r, 28 + 88 + 4) == 1 ? 0 : 1;
                }
                compare(l[i], l[i].name, bad ? null : hex(md));
            }
        }
    }

    // ---------------------------------------------------------------- WebDAV

    private static String raw(int port, String request) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        try {
            s.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] t = new byte[8192];
            for (int n; (n = s.getInputStream().read(t)) > 0;) b.write(t, 0, n);
            return b.toString("UTF-8");
        } finally {
            s.close();
        }
    }

    private static void dav(MountTree tree, MountTree.Node dir, String url) throws Exception {
        folders++;
        URL u = new URL(url + "/");
        String list = raw(u.getPort(), "PROPFIND " + u.getPath() + " HTTP/1.1\r\nHost: 127.0.0.1:" + u.getPort() + "\r\nDepth: 1\r\nConnection: close\r\n\r\n");
        MountTree.Node[] l = tree.list(dir);
        java.util.Set<String> listed = new java.util.HashSet<String>(Arrays.asList(list.split("</?D:href>")));
        check(list.startsWith("HTTP/1.1 207") && list.split("<D:response>").length == l.length + 2, "WebDAV : dossier " + dir.name);
        for (MountTree.Node n : l) {
            String next = url + "/" + DavServer.encode(n.name);
            check(listed.contains(new URL(next).getPath() + (n.isDir() ? "/" : "")), "WebDAV : absent de la liste, " + n.name);
            if (n.isDir()) {
                dav(tree, n, next);
                continue;
            }
            HttpURLConnection c = (HttpURLConnection) new URL(next).openConnection(java.net.Proxy.NO_PROXY);
            String got = null;
            if (c.getResponseCode() == 200) {
                MessageDigest md = MessageDigest.getInstance("MD5");
                InputStream s = c.getInputStream();
                byte[] t = new byte[1 << 16];
                for (int k; (k = s.read(t)) > 0;) md.update(t, 0, k);
                s.close();
                got = hex(md);
            }
            compare(n, n.name, got);
        }
    }
}

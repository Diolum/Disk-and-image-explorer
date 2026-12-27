package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;

/**
 * A small NFS version 3 server (RFC 1813), read only: macOS mounts it with its own tools, with nothing to install. It
 * listens on this computer only (127.0.0.1), and answers nobody who does not know the secret word of the address. Every
 * request that would change something is refused with « read-only file system ».
 */
final class NfsServer implements Closeable {
    private static final int NFS = 100003, MOUNT = 100005;
    private static final int OK = 0, NOENT = 2, IO = 5, NOTDIR = 20, INVAL = 22, ROFS = 30, STALE = 70, TOOSMALL = 10005;
    private static final int MOST = 1 << 20;

    private final MountTree tree;
    private final String word;
    private final long secret = new SecureRandom().nextLong();
    private final ServerSocket server;
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());
    private final ExecutorService work = Executors.newFixedThreadPool(8, new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "NFS");
            t.setDaemon(true);
            return t;
        }
    });
    /** Called when the computer lets the disk go (the eject button of the Finder, for instance). */
    private final Runnable released;

    /** The client must ask for /word/anything: the word is the secret, the rest is only there to be shown. */
    NfsServer(MountTree tree, String word, Runnable released) throws IOException {
        this.tree = tree;
        this.word = word;
        this.released = released;
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread("serveur NFS") {
            @Override public void run() {
                while (!server.isClosed()) {
                    try {
                        serve(server.accept());
                    } catch (IOException e) {
                        // closed, or a connection that failed before it began
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    int port() { return server.getLocalPort(); }

    @Override public void close() {
        try {
            server.close();
        } catch (IOException e) {
            // nothing more can be done
        }
        synchronized (clients) {
            for (Socket s : clients) quietly(s);
        }
        work.shutdownNow();
    }

    private static void quietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // already gone
        }
    }

    // ---------------------------------------------------------------- remote procedure calls (RFC 5531)

    /** One connection: requests come one after the other, answers leave as soon as each is ready. */
    private void serve(final Socket s) {
        clients.add(s);
        Thread t = new Thread("client NFS") {
            @Override public void run() {
                try {
                    s.setTcpNoDelay(true);
                    DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
                    final OutputStream out = s.getOutputStream();
                    while (true) {
                        final byte[] call = record(in);
                        work.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    byte[] r = answer(call);
                                    if (r == null) return;
                                    synchronized (out) {
                                        out.write(r);
                                        out.flush();
                                    }
                                } catch (IOException e) {
                                    quietly(s);
                                }
                            }
                        });
                    }
                } catch (IOException e) {
                    // end of the connection
                } catch (RejectedExecutionException e) {
                    // the server is closing
                } finally {
                    clients.remove(s);
                    quietly(s);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    /** A record comes in one or several fragments, each preceded by its length; the high bit marks the last one. */
    private static byte[] record(DataInputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        while (true) {
            int h = in.readInt(), n = h & 0x7FFFFFFF;
            if (all.size() + (long) n > 2 * MOST) throw new IOException("NFS");
            byte[] b = new byte[n];
            in.readFully(b);
            if (h < 0 && all.size() == 0) return b;
            all.write(b, 0, n);
            if (h < 0) return all.toByteArray();
        }
    }

    /** Reads the fields of a request (XDR: everything is a multiple of 4 bytes). */
    private static final class In {
        final byte[] b;
        int at;

        In(byte[] b) { this.b = b; }

        int i() throws IOException {
            if (at + 4 > b.length) throw new EOFException();
            at += 4;
            return (int) Bin.be32(b, at - 4);
        }

        long l() throws IOException { return (long) i() << 32 | i() & 0xFFFFFFFFL; }

        byte[] bytes() throws IOException {
            int n = i();
            if (n < 0 || n > b.length - at) throw new EOFException();
            byte[] r = java.util.Arrays.copyOfRange(b, at, at + n);
            at += n + 3 & ~3;
            return r;
        }

        String text() throws IOException { return new String(bytes(), StandardCharsets.UTF_8); }
    }

    private static final class Out {
        byte[] b = new byte[512];
        int n = 4;      // room for the length of the record

        private void room(int k) { if (n + k > b.length) b = java.util.Arrays.copyOf(b, Math.max(b.length * 2, n + k)); }

        Out i(int v) {
            room(4);
            b[n++] = (byte) (v >>> 24);
            b[n++] = (byte) (v >>> 16);
            b[n++] = (byte) (v >>> 8);
            b[n++] = (byte) v;
            return this;
        }

        Out l(long v) { return i((int) (v >>> 32)).i((int) v); }

        Out bytes(byte[] d) {
            i(d.length);
            room(d.length + 3);
            System.arraycopy(d, 0, b, n, d.length);
            n += d.length;
            while ((n & 3) != 0) b[n++] = 0;
            return this;
        }

        byte[] record() {
            int len = n - 4;
            n = 0;
            i(len | 0x80000000);
            return java.util.Arrays.copyOf(b, len + 4);
        }
    }

    private byte[] answer(byte[] call) throws IOException {
        In in = new In(call);
        int id = in.i();
        if (in.i() != 0) return null;       // an answer, not a request
        Out out = new Out().i(id).i(1);
        if (in.i() != 2) return out.i(1).i(0).i(2).i(2).record();
        int program = in.i(), version = in.i(), procedure = in.i();
        // Who asks: the items are shown as belonging to that user, or the computer would refuse to open them.
        int[] who = { 0, 0 };
        int kind = in.i();
        In c = new In(in.bytes());
        if (kind == 1) {
            c.i();
            c.bytes();
            who[0] = c.i();
            who[1] = c.i();
        }
        in.i();
        in.bytes();
        out.i(0).i(0).i(0);
        int start = out.n;
        try {
            if (program == NFS && version == 3) nfs(procedure, in, out.i(0), who);
            else if (program == MOUNT && (version == 3 || version == 1)) mount(procedure, in, out.i(0));
            else if (program == NFS || program == MOUNT) out.i(2).i(3).i(3);
            else out.i(1);
        } catch (EOFException e) {
            out.n = start;
            out.i(4);                       // arguments that cannot be read
        } catch (UnsupportedOperationException e) {
            out.n = start;
            out.i(3);                       // unknown procedure
        }
        return out.record();
    }

    // ---------------------------------------------------------------- mounting

    private void mount(int procedure, In in, Out out) throws IOException {
        switch (procedure) {
            case 0:
                return;
            case 1: {
                if (!known(in.text())) {
                    out.i(NOENT);
                    return;
                }
                out.i(OK).bytes(handle(tree.root())).i(1).i(1);
                return;
            }
            case 2:
            case 5:
                out.i(0);
                return;
            case 3:
            case 4:
                if (procedure == 4 || known(in.text())) released.run();
                return;
            default:
                throw new UnsupportedOperationException();
        }
    }

    private boolean known(String path) { return (path + "/").startsWith("/" + word + "/"); }

    // ---------------------------------------------------------------- files

    private byte[] handle(MountTree.Node n) {
        byte[] h = new byte[16];
        for (int i = 0; i < 8; i++) h[i] = (byte) (secret >>> 56 - 8 * i);
        for (int i = 0; i < 4; i++) {
            h[8 + i] = (byte) (n.id >>> 24 - 8 * i);
            h[12 + i] = (byte) ~h[8 + i];
        }
        return h;
    }

    /** The item a handle names, or null: a handle of another session, or made up. */
    private MountTree.Node node(byte[] h) {
        if (h.length != 16 || (Bin.be32(h, 0) << 32 | Bin.be32(h, 4)) != secret || (int) Bin.be32(h, 8) != ~(int) Bin.be32(h, 12)) return null;
        return tree.node((int) Bin.be32(h, 8));
    }

    private void attributes(MountTree.Node n, Out out, int[] who) {
        long time = Math.max(0, Math.min(n.mtime, 0xFFFFFFFFL));
        out.i(n.type == 'd' ? 2 : n.type == 'l' ? 5 : 1).i(n.type == 'l' ? 0777 : n.executable ? 0555 : 0444).i(n.isDir() ? 2 : 1);
        out.i(who[0]).i(who[1]).l(n.isDir() ? 4096 : n.size).l(n.isDir() ? 4096 : n.size).l(0).l(1).l(n.id + 2);
        for (int i = 0; i < 3; i++) out.i((int) time).i(0);
    }

    private void maybe(MountTree.Node n, Out out, int[] who) {
        if (n == null) out.i(0);
        else attributes(n, out.i(1), who);
    }

    private void nfs(int procedure, In in, Out out, int[] who) throws IOException {
        if (procedure == 0) return;
        MountTree.Node n = node(in.bytes());
        int start = out.n;
        try {
            if (procedure == 1) {
                if (n == null) out.i(STALE);
                else attributes(n, out.i(OK), who);
                return;
            }
            switch (procedure) {
                case 2: case 7: case 8: case 9: case 10: case 11: case 12: case 13: case 21:
                    out.i(ROFS).i(0).i(0);          // write, create, delete...
                    return;
                case 14:
                    out.i(ROFS).i(0).i(0).i(0).i(0); // rename
                    return;
                case 15:
                    out.i(ROFS).i(0).i(0).i(0);     // link
                    return;
                default:
            }
            if (procedure > 20) throw new UnsupportedOperationException();
            if (n == null) {
                out.i(STALE).i(0);
                return;
            }
            read(procedure, n, in, out, who);
        } catch (EOFException e) {
            throw e;
        } catch (IOException e) {
            out.n = start;                          // a sector that cannot be read, a damaged folder...
            out.i(IO).i(0);
        } catch (UnsupportedOperationException e) {
            throw e;
        } catch (RuntimeException e) {
            out.n = start;
            out.i(IO).i(0);
        }
    }

    private void read(int procedure, MountTree.Node n, In in, Out out, int[] who) throws IOException {
        switch (procedure) {
            case 3: {
                String name = in.text();
                if (!n.isDir()) {
                    maybe(n, out.i(NOTDIR), who);
                    return;
                }
                MountTree.Node c = name.equals(".") ? n : name.equals("..") ? n.parent == null ? n : n.parent : tree.child(n, name);
                if (c == null) {
                    maybe(n, out.i(NOENT), who);
                    return;
                }
                maybe(c, out.i(OK).bytes(handle(c)), who);
                maybe(n, out, who);
                return;
            }
            case 4: {
                int asked = in.i(), allowed = n.isDir() ? 1 | 2 | 0x20 : n.executable ? 1 | 0x20 : 1;
                maybe(n, out.i(OK), who);
                out.i(asked & allowed);
                return;
            }
            case 5:
                maybe(n, out.i(n.link == null ? INVAL : OK), who);
                if (n.link != null) out.bytes(MountTree.utf8(n.link));
                return;
            case 6: {
                long pos = in.l();
                int count = in.i();
                if (n.type != '-') {
                    maybe(n, out.i(INVAL), who);
                    return;
                }
                byte[] d = tree.read(n, pos, count < 0 || count > MOST ? MOST : count);
                maybe(n, out.i(OK), who);
                out.i(d.length).i(pos + d.length >= n.size ? 1 : 0).bytes(d);
                return;
            }
            case 16:
            case 17:
                folder(procedure == 17, n, in, out, who);
                return;
            case 18:
                maybe(n, out.i(OK), who);
                out.l(tree.totalBytes()).l(0).l(0).l(Math.max(tree.count(), 1)).l(0).l(0).i(0);
                return;
            case 19:
                maybe(n, out.i(OK), who);
                out.i(MOST).i(MOST).i(512).i(MOST).i(MOST).i(512).i(1 << 16).l(Long.MAX_VALUE).i(1).i(0).i(2 | 8);
                return;
            case 20:
                maybe(n, out.i(OK), who);
                out.i(1).i(255).i(1).i(1).i(0).i(1);
                return;
            default:
                throw new UnsupportedOperationException();
        }
    }

    /** A part of a folder: the client gives the place where the previous part stopped, and the room it has. */
    private void folder(boolean plus, MountTree.Node n, In in, Out out, int[] who) throws IOException {
        long from = in.l();
        in.l();
        int room = in.i();
        if (plus) room = in.i();
        if (room < 0 || room > MOST) room = MOST;
        if (!n.isDir()) {
            maybe(n, out.i(NOTDIR), who);
            return;
        }
        MountTree.Node[] l = tree.list(n);
        int start = out.n;
        maybe(n, out.i(OK), who);
        out.l(0);
        long i = Math.max(0, from);
        int sent = 0;
        for (; i < l.length + 2L; i++) {
            MountTree.Node c = i == 0 ? n : i == 1 ? n.parent == null ? n : n.parent : l[(int) i - 2];
            byte[] name = MountTree.utf8(i == 0 ? "." : i == 1 ? ".." : c.name);
            // What this item takes, plus the end of the list.
            int size = 4 + 8 + 4 + (name.length + 3 & ~3) + 8 + (plus ? 4 + 84 + 4 + 4 + 16 : 0);
            if (out.n - start + size + 8 > room) break;
            out.i(1).l(c.id + 2).bytes(name).l(i + 1);
            if (plus) {
                maybe(c, out, who);
                out.i(1).bytes(handle(c));
            }
            sent++;
        }
        if (sent == 0 && i < l.length + 2L) {
            out.n = start;
            maybe(n, out.i(TOOSMALL), who);
            return;
        }
        out.i(0).i(i >= l.length + 2L ? 1 : 0);
    }
}

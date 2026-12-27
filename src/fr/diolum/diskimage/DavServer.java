package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * A small WebDAV server (RFC 4918), read only: Windows can connect a drive letter to it with its own tools, with nothing
 * to install. It listens on this computer only (127.0.0.1) and its address holds a secret word, so that neither another
 * user nor a web page can reach the files. Only the requests that read are known; all the others are refused.
 */
final class DavServer implements Closeable {
    private static final String METHODS = "OPTIONS, PROPFIND, GET, HEAD";

    private final MountTree tree;
    /** Secret word, then the name of the disk. */
    private final String word, name;
    private final ServerSocket server;
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());

    DavServer(MountTree tree, String word, String name) throws IOException {
        this.tree = tree;
        this.word = word;
        this.name = name;
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread("serveur WebDAV") {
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

    /** Address of the disk, without the « http: » part. */
    String address() { return "//127.0.0.1:" + port() + "/" + word + "/" + encode(name); }

    @Override public void close() {
        try {
            server.close();
        } catch (IOException e) {
            // nothing more can be done
        }
        synchronized (clients) {
            for (Socket s : clients) quietly(s);
        }
    }

    private static void quietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // already gone
        }
    }

    // ---------------------------------------------------------------- HTTP

    private static final class Request {
        String method, target;
        final Map<String, String> headers = new HashMap<String, String>();

        String header(String n) { return headers.get(n); }
    }

    private void serve(final Socket s) {
        clients.add(s);
        Thread t = new Thread("client WebDAV") {
            @Override public void run() {
                try {
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(300000);
                    InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 14);
                    OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16);
                    Request r;
                    while ((r = request(in)) != null) {
                        boolean more = answer(r, out);
                        out.flush();
                        if (!more || "close".equalsIgnoreCase(r.header("connection"))) break;
                    }
                } catch (IOException e) {
                    // end of the connection
                } catch (RuntimeException e) {
                    // a request that makes no sense: the connection is dropped
                } finally {
                    clients.remove(s);
                    quietly(s);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') b.append((char) c);
            if (b.length() > 16384) throw new IOException("HTTP");
        }
        return c < 0 && b.length() == 0 ? null : b.toString();
    }

    /** The next request, its body thrown away (it only says which properties are wanted, and all are always given). */
    private static Request request(InputStream in) throws IOException {
        String first = line(in);
        while (first != null && first.isEmpty()) first = line(in);
        if (first == null) return null;
        String[] p = first.split(" ");
        if (p.length != 3) throw new IOException("HTTP");
        Request r = new Request();
        r.method = p[0];
        r.target = p[1];
        String l;
        while ((l = line(in)) != null && !l.isEmpty()) {
            int i = l.indexOf(':');
            if (i > 0 && r.headers.size() < 100) r.headers.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
        }
        if ("chunked".equalsIgnoreCase(r.header("transfer-encoding"))) {
            while (true) {
                String n = line(in);
                if (n == null) throw new EOFException();
                int size = Integer.parseInt(n.split(";")[0].trim(), 16);
                skip(in, size);
                line(in);
                if (size == 0) break;
            }
        } else if (r.header("content-length") != null) {
            skip(in, Long.parseLong(r.header("content-length")));
        }
        return r;
    }

    private static void skip(InputStream in, long n) throws IOException {
        if (n < 0 || n > 16 << 20) throw new IOException("HTTP");     // nobody has anything that big to say here
        byte[] b = new byte[8192];
        while (n > 0) {
            int k = in.read(b, 0, (int) Math.min(b.length, n));
            if (k < 0) throw new EOFException();
            n -= k;
        }
    }

    /** The two ways of writing a date; these formats cannot be shared between threads. */
    private static final ThreadLocal<SimpleDateFormat[]> DATES = new ThreadLocal<SimpleDateFormat[]>() {
        @Override protected SimpleDateFormat[] initialValue() {
            SimpleDateFormat[] f = { new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US), new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US) };
            for (SimpleDateFormat x : f) x.setTimeZone(TimeZone.getTimeZone("GMT"));
            return f;
        }
    };

    private static String httpDate(long seconds) { return DATES.get()[0].format(new Date(seconds * 1000)); }

    private static String isoDate(long seconds) { return DATES.get()[1].format(new Date(seconds * 1000)); }

    private static void head(OutputStream out, String status, long length, String... headers) throws IOException {
        StringBuilder b = new StringBuilder("HTTP/1.1 ").append(status).append("\r\nDate: ").append(httpDate(System.currentTimeMillis() / 1000));
        b.append("\r\nServer: DiskImageExplorer\r\nDAV: 1\r\nMS-Author-Via: DAV\r\nContent-Length: ").append(length).append("\r\n");
        for (int i = 0; i + 1 < headers.length; i += 2) b.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
        out.write(b.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    // ---------------------------------------------------------------- requests

    /** Returns false when the connection cannot go on (an answer cut short). */
    private boolean answer(Request r, OutputStream out) throws IOException {
        // A web page could have a name of its own lead to this address: only the address itself is accepted.
        String host = r.header("host");
        if (host == null || !host.equalsIgnoreCase("127.0.0.1:" + port()) && !host.equalsIgnoreCase("localhost:" + port())) {
            head(out, "403 Forbidden", 0);
            return true;
        }
        if (r.method.equals("OPTIONS")) {
            head(out, "200 OK", 0, "Allow", METHODS, "Public", METHODS);
            return true;
        }
        String t = r.target;
        if (t.startsWith("http://")) t = t.indexOf('/', 7) < 0 ? "/" : t.substring(t.indexOf('/', 7));
        if (t.indexOf('?') >= 0) t = t.substring(0, t.indexOf('?'));
        String path;
        try {
            path = URLDecoder.decode(t.replace("+", "%2B"), "UTF-8");
        } catch (IllegalArgumentException e) {
            head(out, "400 Bad Request", 0);
            return true;
        }
        boolean find = r.method.equals("PROPFIND"), get = r.method.equals("GET"), only = r.method.equals("HEAD");
        if (!find && !get && !only) {
            head(out, r.method.equals("LOCK") || r.method.equals("UNLOCK") ? "405 Method Not Allowed" : "403 Forbidden", 0, "Allow", METHODS);
            return true;
        }
        String[] parts = path.split("/");
        int first = parts.length > 0 && parts[0].isEmpty() ? 1 : 0;
        // Windows asks for the folders above first: they are shown empty, which gives nothing away.
        if (parts.length <= first || parts.length == first + 1 && parts[first].equals(word)) {
            if (find) multi(out, "<D:response><D:href>" + (path.endsWith("/") ? path : path + "/") + "</D:href>" + properties(null, "") + "</D:response>");
            else head(out, "403 Forbidden", 0);
            return true;
        }
        MountTree.Node n = null;
        try {
            if (parts.length >= first + 2 && parts[first].equals(word) && parts[first + 1].equalsIgnoreCase(name)) {
                n = tree.root();
                for (int i = first + 2; i < parts.length && n != null; i++) {
                    if (parts[i].isEmpty()) continue;
                    n = n.isDir() ? child(n, parts[i]) : null;
                }
            }
            if (n == null) {
                head(out, "404 Not Found", 0);
                return true;
            }
            if (find) {
                String depth = r.header("depth");
                if (depth == null || depth.equalsIgnoreCase("infinity")) {
                    head(out, "403 Forbidden", 0);
                    return true;
                }
                StringBuilder b = new StringBuilder();
                String href = "/" + word + "/" + encode(name) + "/" + href(n);
                item(b, href, n);
                if (n.isDir() && depth.startsWith("1")) for (MountTree.Node c : tree.list(n)) item(b, href + encode(c.name) + (c.isDir() ? "/" : ""), c);
                multi(out, b.toString());
                return true;
            }
        } catch (IOException e) {
            head(out, "500 Internal Server Error", 0);
            return true;
        }
        if (n.isDir()) {
            head(out, "403 Forbidden", 0);
            return true;
        }
        return contents(r, n, only, out);
    }

    /** Windows does not care about case; the disk sometimes does. */
    private MountTree.Node child(MountTree.Node dir, String wanted) throws IOException {
        MountTree.Node n = tree.child(dir, wanted);
        if (n != null) return n;
        for (MountTree.Node c : tree.list(dir)) if (c.name.equalsIgnoreCase(wanted)) return c;
        return null;
    }

    private boolean contents(Request r, MountTree.Node n, boolean only, OutputStream out) throws IOException {
        long from = 0, to = n.size - 1;
        String range = r.header("range");
        boolean part = false;
        if (range != null && range.startsWith("bytes=") && range.indexOf(',') < 0) {
            String[] p = range.substring(6).trim().split("-", -1);
            try {
                if (p.length == 2 && p[0].isEmpty()) from = Math.max(0, n.size - Long.parseLong(p[1]));
                else if (p.length == 2) {
                    from = Long.parseLong(p[0]);
                    if (!p[1].isEmpty()) to = Math.min(to, Long.parseLong(p[1]));
                }
                part = p.length == 2;
            } catch (NumberFormatException e) {
                from = 0;
            }
            if (part && (from >= n.size || from > to)) {
                head(out, "416 Range Not Satisfiable", 0, "Content-Range", "bytes */" + n.size);
                return true;
            }
        }
        // The first piece is read before answering: a file that cannot be read gives an error, not an empty file.
        byte[] b;
        try {
            b = only ? new byte[0] : tree.read(n, from, (int) Math.min(1 << 20, to - from + 1));
        } catch (IOException e) {
            head(out, "500 Internal Server Error", 0);
            return true;
        }
        String[] h = { "Content-Type", "application/octet-stream", "Accept-Ranges", "bytes", "Last-Modified", httpDate(n.mtime), "ETag", tag(n),
            "Content-Range", "bytes " + from + "-" + to + "/" + n.size };
        head(out, part ? "206 Partial Content" : "200 OK", to - from + 1, part ? h : java.util.Arrays.copyOf(h, 8));
        if (only) return true;
        while (b.length > 0) {
            out.write(b);
            from += b.length;
            if (from > to) return true;
            try {
                b = tree.read(n, from, (int) Math.min(1 << 20, to - from + 1));
            } catch (IOException e) {
                return false;       // the length was announced: cutting the connection is the only way to tell
            }
        }
        return from > to;
    }

    private static String tag(MountTree.Node n) { return "\"" + Long.toHexString(n.id) + "-" + Long.toHexString(n.size) + "-" + Long.toHexString(n.mtime) + "\""; }

    // ---------------------------------------------------------------- description of the items

    private static void multi(OutputStream out, String responses) throws IOException {
        byte[] b = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\" xmlns:Z=\"urn:schemas-microsoft-com:\">" + responses
                + "</D:multistatus>").getBytes(StandardCharsets.UTF_8);
        head(out, "207 Multi-Status", b.length, "Content-Type", "application/xml; charset=\"utf-8\"");
        out.write(b);
    }

    private String href(MountTree.Node n) {
        StringBuilder s = new StringBuilder(n.isDir() && n.parent != null ? "/" : "");
        for (; n.parent != null; n = n.parent) {
            s.insert(0, encode(n.name));
            if (n.parent.parent != null) s.insert(0, '/');
        }
        return s.toString();
    }

    private void item(StringBuilder b, String href, MountTree.Node n) {
        b.append("<D:response><D:href>").append(href).append("</D:href>").append(properties(n, n.parent == null ? name : n.name)).append("</D:response>");
    }

    private String properties(MountTree.Node n, String shown) {
        StringBuilder b = new StringBuilder("<D:propstat><D:prop><D:displayname>").append(escape(shown)).append("</D:displayname>");
        if (n == null || n.isDir()) {
            b.append("<D:resourcetype><D:collection/></D:resourcetype>");
            if (n != null && n.parent == null)
                b.append("<D:quota-available-bytes>0</D:quota-available-bytes><D:quota-used-bytes>").append(tree.totalBytes()).append("</D:quota-used-bytes>");
        } else {
            b.append("<D:resourcetype/><D:getcontentlength>").append(n.size).append("</D:getcontentlength><D:getetag>").append(escape(tag(n)))
                    .append("</D:getetag>");
        }
        long time = n == null ? 0 : n.mtime;
        b.append("<D:creationdate>").append(isoDate(time)).append("</D:creationdate>");
        b.append("<D:getlastmodified>").append(httpDate(time)).append("</D:getlastmodified>");
        // 1 read only, 10 folder, 20 ordinary file: what Windows shows in the properties of the item.
        b.append("<Z:Win32FileAttributes>").append(n == null || n.isDir() ? "00000010" : "00000021").append("</Z:Win32FileAttributes>");
        return b.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>").toString();
    }

    private static String escape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') b.append("&amp;");
            else if (c == '<') b.append("&lt;");
            else if (c == '>') b.append("&gt;");
            else if (c == '"') b.append("&quot;");
            // XML has no way to write these; a name can still hold them.
            else if (c < 0x20 || c == 0xFFFE || c == 0xFFFF) b.append('_');
            else b.append(c);
        }
        return b.toString();
    }

    /** A name as written in an address: only letters, digits and - . _ ~ stay as they are. */
    static String encode(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            int c = x & 0xFF;
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~') b.append((char) c);
            else b.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15));
        }
        return b.toString();
    }
}

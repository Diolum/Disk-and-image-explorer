package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

/**
 * The file system of CDs and DVDs: ISO 9660, with its Joliet (long Windows names, in UTF-16) and Rock Ridge
 * (UNIX names, permissions, symbolic links and devices) extensions.
 *
 * The volume descriptors start at sector 16. The primary descriptor (type 1) and the Joliet supplementary
 * descriptor (type 2) each hold the root directory entry. A directory is a sequence of variable-length entries,
 * which never straddle two sectors. Rock Ridge stores its information in the "system" area at the end of each
 * entry.
 */
public final class IsoFs extends FileSystem {
    private static final int SECTOR = 2048;

    private final DiskImage img;
    private final long session;
    private final int blockSize;
    private final long volumeBlocks;
    private final String volumeId, flavour;
    private final boolean joliet;
    private boolean rockRidge, rrNames;
    private int susSkip;
    private final byte[] rootRecord;
    private final long created;

    /** Contents of a file: one or more contiguous areas {sector, length}. */
    private static final class Node {
        final List<long[]> extents = new ArrayList<long[]>();
    }

    private IsoFs(DiskImage img, long session, byte[] pvd, byte[] jol, boolean preferJoliet) throws IOException {
        this.img = img;
        this.session = session;
        blockSize = Bin.u16(pvd, 128) == 0 ? SECTOR : Bin.u16(pvd, 128);
        volumeBlocks = Bin.u32(pvd, 80);
        created = descDate(pvd, 813);
        byte[] base = pvd;
        rootRecord = new byte[34];
        System.arraycopy(pvd, 156, rootRecord, 0, 34);
        // Rock Ridge is recognized by the "SP" entry of the root directory's first entry.
        detectRockRidge();
        // Some images (macOS ones in particular) have a Rock Ridge without the names (no NM entry):
        // the real names are then in Joliet, which is preferred.
        boolean useJoliet = jol != null && (!rockRidge || !rrNames || preferJoliet);
        joliet = useJoliet;
        if (useJoliet) {
            System.arraycopy(jol, 156, rootRecord, 0, 34);
            rockRidge = false;
            base = jol;
        }
        String id = joliet ? new String(base, 40, 32, StandardCharsets.UTF_16BE) : Bin.latin1(base, 40, 32);
        volumeId = id.trim();
        flavour = rockRidge ? "ISO 9660 + Rock Ridge" : joliet ? "ISO 9660 + Joliet" : "ISO 9660";
    }

    /** Looks for an ISO 9660 volume in the session that starts at sector session. */
    public static IsoFs probe(DiskImage img, long session) {
        try {
            byte[] pvd = null, jol = null;
            for (int i = 0; i < 64; i++) {
                long pos = (session + 16 + i) * SECTOR;
                if (pos + SECTOR > img.size()) break;
                byte[] d = img.read(pos, SECTOR);
                if (!Bin.latin1(d, 1, 5).equals("CD001")) break;
                int type = Bin.u8(d, 0);
                if (type == 255) break;
                if (type == 1 && pvd == null) pvd = d;
                if (type == 2 && Bin.u8(d, 88) == 0x25 && Bin.u8(d, 89) == 0x2F
                        && (d[90] == 0x40 || d[90] == 0x43 || d[90] == 0x45)) jol = d;
            }
            if (pvd == null) return null;
            return new IsoFs(img, session, pvd, jol, false);
        } catch (IOException e) {
            return null;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return flavour; }

    @Override public String label() { return volumeId.isEmpty() ? null : volumeId; }

    @Override public long usedBytes() { return volumeBlocks * blockSize; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), flavour });
        l.add(new String[] { Lang.t("Taille"), Bin.size(volumeBlocks * blockSize) });
        if (label() != null) l.add(new String[] { Lang.t("Nom du volume"), label() });
        if (created > 0) l.add(new String[] { Lang.t("Créé le"), Bin.date(created) });
        if (session > 0) l.add(new String[] { Lang.t("Début de la session"), Lang.t("secteur ") + session });
        return l;
    }

    // ---------------------------------------------------------------- dates

    /** An entry's date: 7 bytes (years since 1900, month, day, hour, minute, second, time zone in quarter-hours). */
    private static long recDate(byte[] b, int o) {
        if (b[o] == 0 && b[o + 1] == 0) return 0;
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.clear();
        c.set(1900 + Bin.u8(b, o), Bin.u8(b, o + 1) - 1, Bin.u8(b, o + 2), Bin.u8(b, o + 3), Bin.u8(b, o + 4), Bin.u8(b, o + 5));
        return c.getTimeInMillis() / 1000 - b[o + 6] * 15L * 60;
    }

    /** A volume descriptor's date: 17 bytes as ASCII digits (YYYYMMDDHHMMSScc) and time zone. */
    private static long descDate(byte[] b, int o) {
        try {
            String s = Bin.latin1(b, o, 16);
            if (s.startsWith("0000") || !s.matches("\\d{16}")) return 0;
            Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            c.clear();
            c.set(Integer.parseInt(s.substring(0, 4)), Integer.parseInt(s.substring(4, 6)) - 1, Integer.parseInt(s.substring(6, 8)),
                    Integer.parseInt(s.substring(8, 10)), Integer.parseInt(s.substring(10, 12)), Integer.parseInt(s.substring(12, 14)));
            return c.getTimeInMillis() / 1000 - b[o + 16] * 15L * 60;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- reading

    private byte[] readExtents(List<long[]> extents, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        copyExtents(extents, b, max);
        return b.toByteArray();
    }

    private void copyExtents(List<long[]> extents, OutputStream out, long max) throws IOException {
        byte[] buf = buffer(max);
        long left = max;
        for (long[] e : extents) {
            long pos = e[0] * blockSize, end = Math.min(e[1], left);
            for (long done = 0; done < end; ) {
                int n = (int) Math.min(buf.length, end - done);
                if (!before(out, n)) {
                    img.read(pos + done, buf, 0, n);
                    out.write(buf, 0, n);
                }
                done += n;
            }
            left -= end;
            if (left <= 0) break;
        }
    }

    private void detectRockRidge() throws IOException {
        List<long[]> ext = new ArrayList<long[]>();
        ext.add(new long[] { Bin.u32(rootRecord, 2), Math.min(Bin.u32(rootRecord, 10), 16 * SECTOR) });
        byte[] d = readExtents(ext, 16 * SECTOR);
        int len = Bin.u8(d, 0);
        if (len < 34) return;
        int nl = Bin.u8(d, 32), su = 33 + nl + ((nl & 1) == 0 ? 1 : 0);
        if (su + 7 <= len && Bin.latin1(d, su, 2).equals("SP") && Bin.u8(d, su + 4) == 0xBE && Bin.u8(d, su + 5) == 0xEF) {
            rockRidge = true;
            susSkip = Bin.u8(d, su + 6);
            // Are the Rock Ridge names (NM) present in the root directory's entries?
            for (int p = 0; p + 34 <= d.length && !rrNames; ) {
                int l = Bin.u8(d, p);
                if (l == 0) {
                    p = (p / SECTOR + 1) * SECTOR;
                    continue;
                }
                if (l < 34 || p + l > d.length) break;
                int n = Bin.u8(d, p + 32);
                if (!(n == 1 && (d[p + 33] == 0 || d[p + 33] == 1))) {
                    RR rr = new RR();
                    parseSusp(d, p + 33 + n + ((n & 1) == 0 ? 1 : 0) + susSkip, p + l, rr, 0);
                    if (rr.name != null) rrNames = true;
                }
                p += l;
            }
            if (!rrNames) {
                // Root directory with no entry other than "." and "..": keep Rock Ridge.
                boolean other = false;
                for (int p = 0; p + 34 <= d.length; ) {
                    int l = Bin.u8(d, p);
                    if (l < 34) break;
                    int n = Bin.u8(d, p + 32);
                    if (!(n == 1 && (d[p + 33] == 0 || d[p + 33] == 1))) other = true;
                    p += l;
                }
                if (!other) rrNames = true;
            }
        }
    }

    /** What Rock Ridge adds to an entry. */
    private static final class RR {
        StringBuilder name;
        boolean nameDone;
        int mode = -1, nlink = 1;
        long uid, gid, mtime;
        StringBuilder link;
        boolean linkSep;
        long childLink = -1;
        boolean relocated;
        int rdev = -1;
    }

    /** Walks the entries of the system area (SUSP), continuation areas (CE) included. */
    private void parseSusp(byte[] b, int start, int end, RR rr, int depth) throws IOException {
        int p = start;
        while (p + 4 <= end) {
            String sig = Bin.latin1(b, p, 2);
            int len = Bin.u8(b, p + 2);
            if (len < 4 || p + len > end) break;
            if (sig.equals("NM")) {
                int flags = Bin.u8(b, p + 4);
                if (rr.name == null || rr.nameDone) {
                    rr.name = new StringBuilder();
                    rr.nameDone = false;
                }
                if ((flags & 6) == 0) rr.name.append(new String(b, p + 5, len - 5, StandardCharsets.UTF_8));
                if ((flags & 1) == 0) rr.nameDone = true;
            } else if (sig.equals("PX") && len >= 36) {
                rr.mode = (int) Bin.u32(b, p + 4);
                rr.nlink = (int) Bin.u32(b, p + 12);
                rr.uid = Bin.u32(b, p + 20);
                rr.gid = Bin.u32(b, p + 28);
            } else if (sig.equals("PN") && len >= 20) {
                long hi = Bin.u32(b, p + 4), lo = Bin.u32(b, p + 12);
                rr.rdev = (int) (hi == 0 ? ((lo >> 8) & 0xFF) << 8 | (lo & 0xFF) : (hi & 0xFF) << 8 | (lo & 0xFF));
            } else if (sig.equals("SL")) {
                // A link's target: a sequence of components. "Continue" (1): the component carries on into the next one;
                // "." (2), ".." (4), root (8).
                if (rr.link == null) rr.link = new StringBuilder();
                for (int q = p + 5; q + 2 <= p + len; ) {
                    int cf = Bin.u8(b, q), cl = Bin.u8(b, q + 1);
                    if (q + 2 + cl > p + len) break;
                    if ((cf & 8) != 0) {
                        rr.link.setLength(0);
                        rr.link.append('/');
                        rr.linkSep = false;
                    } else {
                        String comp = (cf & 2) != 0 ? "." : (cf & 4) != 0 ? ".." : new String(b, q + 2, cl, StandardCharsets.UTF_8);
                        if (rr.linkSep) rr.link.append('/');
                        rr.link.append(comp);
                        rr.linkSep = (cf & 1) == 0;
                    }
                    q += 2 + cl;
                }
            } else if (sig.equals("TF")) {
                int flags = Bin.u8(b, p + 4), q = p + 5, size = (flags & 0x80) != 0 ? 17 : 7;
                for (int bit = 0; bit < 7; bit++) {
                    if ((flags & (1 << bit)) == 0) continue;
                    if (q + size > p + len) break;
                    long t = size == 7 ? recDate(b, q) : descDate(b, q);
                    if (bit == 1) rr.mtime = t;
                    q += size;
                }
            } else if (sig.equals("CL") && len >= 12) {
                rr.childLink = Bin.u32(b, p + 4);
            } else if (sig.equals("RE")) {
                rr.relocated = true;
            } else if (sig.equals("CE") && len >= 28 && depth < 16) {
                long block = Bin.u32(b, p + 4), off = Bin.u32(b, p + 12), clen = Bin.u32(b, p + 20);
                if (clen > 0 && clen < 65536) {
                    byte[] c = img.read(block * blockSize + off, (int) clen);
                    parseSusp(c, 0, c.length, rr, depth + 1);
                }
            } else if (sig.equals("ST")) {
                break;
            }
            p += len;
        }
    }

    @Override public Entry root() {
        Node n = new Node();
        n.extents.add(new long[] { Bin.u32(rootRecord, 2), Bin.u32(rootRecord, 10) });
        return new Entry(this, "", "/", 'd', 0, recDate(rootRecord, 18), -1, 0, 0, 1, Bin.u32(rootRecord, 2), null, -1, n);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (!(dir.handle instanceof Node)) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        byte[] d = readExtents(((Node) dir.handle).extents, 64L << 20);
        List<Entry> l = new ArrayList<Entry>();
        Entry pending = null;
        Node pendingNode = null;
        int p = 0;
        while (p < d.length) {
            int len = Bin.u8(d, p);
            if (len == 0) {
                // The rest of the sector is empty: the next entry starts at the following sector.
                p = (p / blockSize + 1) * blockSize;
                continue;
            }
            if (len < 34 || p + len > d.length) break;
            int flags = Bin.u8(d, p + 25), nl = Bin.u8(d, p + 32);
            long extent = Bin.u32(d, p + 2), size = Bin.u32(d, p + 10);
            int extAttr = Bin.u8(d, p + 1);
            boolean isDir = (flags & 2) != 0, more = (flags & 0x80) != 0;
            String name;
            if (nl == 1 && (d[p + 33] == 0 || d[p + 33] == 1)) {
                p += len;
                continue;       // "." and ".."
            }
            if (joliet) {
                name = new String(d, p + 33, nl & ~1, StandardCharsets.UTF_16BE);
            } else {
                name = Bin.latin1(d, p + 33, nl);
            }
            RR rr = null;
            if (rockRidge) {
                rr = new RR();
                int su = 33 + nl + ((nl & 1) == 0 ? 1 : 0) + susSkip;
                parseSusp(d, p + su, p + len, rr, 0);
                if (rr.relocated) {
                    p += len;
                    continue;   // a directory moved by Rock Ridge: it shows up in its real place thanks to CL
                }
                if (rr.name != null && rr.name.length() > 0) name = rr.name.toString();
            }
            if (!rockRidge || rr.name == null) {
                // ISO name: "NAME.EXT;1". The version number and a trailing dot are removed.
                int semi = name.lastIndexOf(';');
                if (semi > 0 && name.substring(semi + 1).matches("\\d+")) name = name.substring(0, semi);
                if (name.endsWith(".") && name.length() > 1) name = name.substring(0, name.length() - 1);
            }
            long mtime = recDate(d, p + 18);
            long first = extent + extAttr;
            // A file in several pieces (over 4 GB): successive entries with the same name.
            if (pending != null && pending.name.equals(name)) {
                pendingNode.extents.add(new long[] { first, size });
                pending = new Entry(this, name, pending.path, '-', pending.size + size, pending.mtime, pending.mode,
                        pending.uid, pending.gid, pending.nlink, pending.id, null, -1, pendingNode);
                l.set(l.size() - 1, pending);
                if (!more) pending = null;
                p += len;
                continue;
            }
            pending = null;
            Node n = new Node();
            char type = isDir ? 'd' : '-';
            int mode = -1, nlink = 1, rdev = -1;
            long uid = 0, gid = 0;
            String link = null;
            if (rr != null) {
                if (rr.childLink >= 0) {
                    type = 'd';
                    first = rr.childLink;
                    byte[] c = img.read(first * blockSize, 34);
                    size = Bin.u32(c, 10);
                }
                if (rr.mode >= 0) {
                    mode = rr.mode & 07777;
                    switch (rr.mode & 0xF000) {
                        case 0x4000: type = 'd'; break;
                        case 0xA000: type = 'l'; break;
                        case 0x2000: type = 'c'; break;
                        case 0x6000: type = 'b'; break;
                        case 0x1000: type = 'p'; break;
                        case 0xC000: type = 's'; break;
                        default: break;
                    }
                    nlink = rr.nlink;
                    uid = rr.uid;
                    gid = rr.gid;
                }
                if (rr.mtime > 0) mtime = rr.mtime;
                if (type == 'l' && rr.link != null) link = rr.link.toString();
                if (type == 'c' || type == 'b') rdev = rr.rdev;
            }
            n.extents.add(new long[] { first, size });
            Entry e = new Entry(this, name, dir.childPath(name), type, type == 'd' || type == 'l' ? 0 : size, mtime, mode,
                    uid, gid, nlink, first, link, rdev, n);
            l.add(e);
            if (more && type == '-') {
                pending = e;
                pendingNode = n;
            }
            p += len;
        }
        return l;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || !(file.handle instanceof Node)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        copyExtents(((Node) file.handle).extents, out, max);
    }
}

package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * The UDF file system (DVD, Blu-ray, packet-written CDs), versions 1.02 to 2.60.
 *
 * Sector 256 holds the anchor that leads to the chain of volume descriptors: the partition descriptor (where the
 * partition starts on the disc) and the logical volume descriptor (block size, partition map, location of the
 * file set descriptor). Each file is described by a "File Entry" that gives its blocks, and each directory is a
 * sequence of "File Identifier Descriptors" tying a name to the address of a File Entry. Since UDF 2.50, File
 * Entries are stored in a metadata file, which adds an address-translation step.
 */
public final class UdfFs extends FileSystem {
    private static final int TAG_PD = 5, TAG_LVD = 6, TAG_TD = 8, TAG_FSD = 256, TAG_FID = 257, TAG_AED = 258,
            TAG_FE = 261, TAG_EFE = 266;

    private final DiskImage img;
    private final long session;
    private int blockSize = 2048;
    private String volumeName, revision = "";
    private final Map<Integer, long[]> partitions = new HashMap<Integer, long[]>();   // number -> {start, length}
    private final List<PartMap> maps = new ArrayList<PartMap>();
    private long[] rootIcb;
    private long totalBlocks;

    /**
     * An entry of the logical volume's partition map: a physical partition, a virtual partition (blocks go through
     * the VAT of packet-written discs) or a metadata partition (UDF 2.50).
     */
    private static final class PartMap {
        int partNum, physRef = -1;
        boolean metadata, virtual;
        long metadataFile;
        /** Blocks of the metadata file: {position in the file, block, length in bytes}. */
        List<long[]> metaExtents;
        /** VAT table: virtual block to physical-partition block. */
        long[] vat;
    }

    /** A File Entry: type, size, dates, and contents as areas {kind, partition, block, length}. */
    private static final class Node {
        int type, perms, nlink;
        long uid, gid, size, mtime;
        byte[] embedded;
        final List<long[]> extents = new ArrayList<long[]>();
    }

    private UdfFs(DiskImage img, long session) {
        this.img = img;
        this.session = session;
    }

    /** Looks for a UDF volume in the session that starts at sector session. */
    public static UdfFs probe(DiskImage img, long session) {
        try {
            boolean nsr = false;
            for (int i = 0; i < 64; i++) {
                long pos = (session + 16 + i) * 2048L;
                if (pos + 2048 > img.size()) break;
                String id = Bin.latin1(img.read(pos + 1, 5), 0, 5);
                if (id.equals("NSR02") || id.equals("NSR03")) nsr = true;
                if (!id.equals("CD001") && !id.equals("BEA01") && !id.equals("NSR02") && !id.equals("NSR03")
                        && !id.equals("BOOT2") && !id.equals("TEA01")) break;
            }
            if (!nsr) return null;
            UdfFs fs = new UdfFs(img, session);
            fs.load();
            return fs;
        } catch (IOException | RuntimeException e) {
            if (System.getProperty("diskimage.debug") != null) e.printStackTrace();
            return null;
        }
    }

    private byte[] sector(long s) throws IOException { return img.read(s * 2048L, 2048); }

    private static int tag(byte[] b, int o) { return Bin.u16(b, o); }

    private void load() throws IOException {
        long last = img.size() / 2048 - 1;
        byte[] avdp = null;
        for (long s : new long[] { session + 256, last, last - 256, 512 }) {
            if (s < 0 || s > last) continue;
            byte[] b = sector(s);
            if (tag(b, 0) == 2) {
                avdp = b;
                break;
            }
        }
        if (avdp == null) throw new IOException(Lang.t("ancre UDF introuvable"));
        long len = Bin.u32(avdp, 16), loc = Bin.u32(avdp, 20);
        byte[] lvd = null;
        for (long i = 0; i < Math.min(len / 2048, 256); i++) {
            byte[] b = sector(loc + i);
            int t = tag(b, 0);
            if (t == TAG_PD) partitions.put(Bin.u16(b, 22), new long[] { Bin.u32(b, 188), Bin.u32(b, 192) });
            else if (t == TAG_LVD && lvd == null) lvd = b;
            else if (t == TAG_TD || t == 0) break;
        }
        if (lvd == null || partitions.isEmpty()) throw new IOException(Lang.t("descripteurs de volume UDF incomplets"));
        blockSize = (int) Bin.u32(lvd, 212);
        if (blockSize != 2048) throw new IOException(Lang.t("taille de bloc UDF non prise en charge (") + blockSize + ")");
        volumeName = dstring(lvd, 84, 128);
        String domain = Bin.latin1(lvd, 217, 23).trim();
        int rev = Bin.u16(lvd, 216 + 24);
        if (domain.startsWith("*OSTA UDF") && rev > 0) revision = String.format(" %x.%02x", rev >> 8, rev & 0xFF);
        int nmaps = (int) Bin.u32(lvd, 268);
        for (int i = 0, p = 440; i < nmaps && p + 2 <= lvd.length; i++) {
            int type = Bin.u8(lvd, p), mlen = Bin.u8(lvd, p + 1);
            if (mlen < 6 || p + mlen > lvd.length) break;
            PartMap m = new PartMap();
            if (type == 1) {
                m.partNum = Bin.u16(lvd, p + 4);
            } else if (type == 2) {
                String id = Bin.latin1(lvd, p + 5, 23).trim();
                m.partNum = Bin.u16(lvd, p + 38);
                if (id.startsWith("*UDF Metadata Partition")) {
                    m.metadata = true;
                    m.metadataFile = Bin.u32(lvd, p + 40);
                } else if (id.startsWith("*UDF Virtual Partition")) {
                    m.virtual = true;
                }
            }
            maps.add(m);
            p += mlen;
        }
        for (int i = 0; i < maps.size(); i++) if (maps.get(i).virtual) loadVat(maps.get(i), i);
        for (PartMap m : maps) {
            if (!m.metadata) continue;
            // The metadata file is a File Entry of the underlying partition (virtual on a BD-R).
            for (int i = 0; i < maps.size(); i++) {
                PartMap o = maps.get(i);
                if (o != m && !o.metadata && o.partNum == m.partNum && (m.physRef < 0 || o.virtual)) m.physRef = i;
            }
            if (m.physRef < 0) throw new IOException(Lang.t("partition UDF sous les métadonnées introuvable"));
            Node n = parseEntry(img.read(position(m.metadataFile, m.physRef), blockSize), m.physRef);
            m.metaExtents = new ArrayList<long[]>();
            long pos = 0;
            for (long[] e : n.extents) {
                m.metaExtents.add(new long[] { pos, e[2], e[3] });
                pos += e[3];
            }
        }
        for (long[] pd : partitions.values()) totalBlocks += pd[1];
        long fsdLb = Bin.u32(lvd, 252);
        int fsdRef = Bin.u16(lvd, 256);
        byte[] fsd = img.read(position(fsdLb, fsdRef), 2048);
        if (tag(fsd, 0) != TAG_FSD) throw new IOException(Lang.t("descripteur d'ensemble de fichiers UDF introuvable"));
        rootIcb = new long[] { Bin.u32(fsd, 404), Bin.u16(fsd, 408) };
        if (readNode(rootIcb[0], (int) rootIcb[1]).type != 4) throw new IOException(Lang.t("racine UDF invalide"));
    }

    /**
     * VAT table: a file written after the last data, so in the last non-empty sector of the image. UDF 2.00 and
     * later: a type-248 File Entry, a header then a 4-byte address per virtual block. UDF 1.50: the addresses
     * first, followed by a 36-byte identifier.
     */
    private void loadVat(PartMap m, int index) throws IOException {
        int phys = -1;
        for (int i = 0; i < maps.size(); i++) {
            PartMap o = maps.get(i);
            if (!o.virtual && !o.metadata && o.partNum == m.partNum) phys = i;
        }
        if (phys < 0) throw new IOException(Lang.t("partition physique sous la table VAT introuvable"));
        long last = img.size() / 2048 - 1;
        byte[] zero = new byte[2048];
        for (long s = last; s >= 0 && s > last - 262144; s--) {
            byte[] b = sector(s);
            if (Arrays.equals(b, zero)) continue;
            int t = tag(b, 0);
            if (t != TAG_FE && t != TAG_EFE) break;
            Node n = parseEntry(b, phys);
            byte[] v = content(n, 64L << 20);
            int start, count;
            if (n.type == 248) {
                start = Bin.u16(v, 0);
                count = (v.length - start) / 4;
            } else {
                if (v.length < 36 || !Bin.latin1(v, v.length - 35, 22).startsWith("*UDF Virtual Alloc Tbl")) break;
                start = 0;
                count = (v.length - 36) / 4;
            }
            m.vat = new long[Math.max(0, count)];
            for (int i = 0; i < m.vat.length; i++) m.vat[i] = Bin.u32(v, start + 4 * i);
            m.physRef = phys;
            return;
        }
        throw new IOException(Lang.t("table VAT de la partition virtuelle UDF introuvable"));
    }

    /** true if the consecutive blocks of logical partition ref follow one another on the disc. */
    private boolean linear(int ref) {
        PartMap m = maps.get(ref);
        return !m.metadata && !m.virtual;
    }

    /** Byte position, on the disc, of block lb of logical partition ref. */
    private long position(long lb, int ref) throws IOException {
        if (ref < 0 || ref >= maps.size()) throw new IOException(Lang.t("référence de partition UDF invalide (") + ref + ")");
        PartMap m = maps.get(ref);
        long[] pd = partitions.get(m.partNum);
        if (pd == null) throw new IOException(Lang.t("partition UDF introuvable"));
        if (m.virtual) {
            if (m.vat == null) throw new IOException(Lang.t("table VAT non chargée"));
            if (lb < 0 || lb >= m.vat.length) throw new IOException(Lang.t("bloc virtuel UDF hors de la table VAT (") + lb + ")");
            return (pd[0] + m.vat[(int) lb]) * blockSize;
        }
        if (!m.metadata) return (pd[0] + lb) * blockSize;
        long off = lb * blockSize;
        for (long[] e : m.metaExtents) {
            if (off >= e[0] && off < e[0] + e[2]) return position(e[1] + (off - e[0]) / blockSize, m.physRef);
        }
        throw new IOException(Lang.t("bloc de métadonnées UDF hors limites"));
    }

    // ---------------------------------------------------------------- File Entry

    private Node readNode(long lb, int ref) throws IOException {
        return parseEntry(img.read(position(lb, ref), blockSize), ref);
    }

    /** Reads a File Entry. ref is the entry's logical partition: the short addresses refer to it. */
    private Node parseEntry(byte[] b, int ref) throws IOException {
        int t = tag(b, 0);
        if (t != TAG_FE && t != TAG_EFE) throw new IOException(Lang.t("File Entry UDF attendue (étiquette ") + t + ")");
        boolean ext = t == TAG_EFE;
        Node n = new Node();
        n.type = Bin.u8(b, 27);
        int flags = Bin.u16(b, 34);
        n.uid = Bin.u32(b, 36);
        n.gid = Bin.u32(b, 40);
        n.perms = (int) Bin.u32(b, 44);
        n.nlink = Bin.u16(b, 48);
        n.size = Bin.u64(b, 56);
        n.mtime = timestamp(b, ext ? 92 : 84);
        int lea = (int) Bin.u32(b, ext ? 208 : 168), lad = (int) Bin.u32(b, ext ? 212 : 172);
        int ad = (ext ? 216 : 176) + lea;
        if (ad + lad > b.length || lea < 0 || lad < 0) throw new IOException(Lang.t("File Entry UDF endommagée"));
        int adType = flags & 7;
        if (adType == 3) {
            n.embedded = Arrays.copyOfRange(b, ad, ad + (int) Math.min(lad, n.size));
            return n;
        }
        allocations(b, ad, ad + lad, adType, ref, n, 0);
        return n;
    }

    private void allocations(byte[] b, int p, int end, int adType, int ref, Node n, int depth) throws IOException {
        int size = adType == 0 ? 8 : adType == 1 ? 16 : 20;
        while (p + size <= end) {
            long raw = Bin.u32(b, p), len = raw & 0x3FFFFFFF;
            int kind = (int) (raw >>> 30);
            if (len == 0) break;
            long lb;
            int r = ref;
            if (adType == 0) {
                lb = Bin.u32(b, p + 4);
            } else if (adType == 1) {
                lb = Bin.u32(b, p + 4);
                r = Bin.u16(b, p + 8);
            } else {
                lb = Bin.u32(b, p + 12);
                r = Bin.u16(b, p + 16);
            }
            if (kind == 3) {
                // The list continues elsewhere: an "Allocation Extent Descriptor" block.
                if (depth > 64) throw new IOException(Lang.t("liste de blocs UDF trop longue"));
                byte[] c = img.read(position(lb, r), blockSize);
                if (tag(c, 0) != TAG_AED) throw new IOException(Lang.t("suite de liste de blocs UDF introuvable"));
                int l2 = (int) Bin.u32(c, 20);
                allocations(c, 24, Math.min(24 + l2, c.length), adType, ref, n, depth + 1);
                return;
            }
            n.extents.add(new long[] { kind, r, lb, len });
            p += size;
        }
    }

    /** UDF date: time zone in minutes (12-bit signed, -2047 = unknown), year, month, day, hour, minute, second. */
    private static long timestamp(byte[] b, int o) {
        int tz = Bin.u16(b, o) & 0xFFF;
        if (tz >= 0x800) tz -= 0x1000;
        int year = (short) Bin.u16(b, o + 2);
        if (year <= 0) return 0;
        boolean known = tz != -2047;
        Calendar c = Calendar.getInstance(known ? TimeZone.getTimeZone("UTC") : TimeZone.getDefault());
        c.clear();
        c.set(year, Bin.u8(b, o + 4) - 1, Bin.u8(b, o + 5), Bin.u8(b, o + 6), Bin.u8(b, o + 7), Bin.u8(b, o + 8));
        return c.getTimeInMillis() / 1000 - (known ? tz * 60L : 0);
    }

    /** OSTA string: first byte 8 (one byte per character) or 16 (big-endian UTF-16). */
    private static String osta(byte[] b, int o, int len) {
        if (len <= 0) return "";
        int comp = Bin.u8(b, o);
        if (comp == 16 || comp == 255) return new String(b, o + 1, (len - 1) & ~1, StandardCharsets.UTF_16BE);
        // On 8 bits the standard calls for Latin-1, but some software (mkisofs, genisoimage) writes
        // UTF-8: if it is valid and holds accented characters, it is read as such.
        boolean high = false;
        for (int i = o + 1; i < o + len; i++) if (b[i] < 0) high = true;
        if (high) {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(b, o + 1, len - 1)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                // not UTF-8: Latin-1
            }
        }
        return Bin.latin1(b, o + 1, len - 1);
    }

    private static String dstring(byte[] b, int o, int size) {
        int len = Bin.u8(b, o + size - 1);
        return len == 0 ? "" : osta(b, o, Math.min(len, size - 1)).trim();
    }

    // ---------------------------------------------------------------- contents

    private void copyNode(Node n, OutputStream out, long max) throws IOException {
        long total = Math.min(n.size, max);
        if (n.embedded != null) {
            out.write(n.embedded, 0, (int) Math.min(total, n.embedded.length));
            return;
        }
        byte[] buf = buffer(total);
        long done = 0;
        for (long[] e : n.extents) {
            long len = Math.min(e[3], total - done);
            int ref = (int) e[1];
            boolean lin = e[0] == 0 && linear(ref);
            long base = lin ? position(e[2], ref) : 0;
            for (long k = 0; k < len; ) {
                // A linear partition: read in one go. Otherwise block by block, each translated separately.
                int c = (int) Math.min(lin ? buf.length : blockSize - k % blockSize, len - k);
                if (before(out, c)) {
                    k += c;
                    continue;
                }
                if (e[0] != 0) Arrays.fill(buf, 0, c, (byte) 0);
                else if (lin) img.read(base + k, buf, 0, c);
                else img.read(position(e[2] + k / blockSize, ref) + k % blockSize, buf, 0, c);
                out.write(buf, 0, c);
                k += c;
            }
            done += len;
            if (done >= total) break;
        }
        Arrays.fill(buf, (byte) 0);
        while (done < total) {
            int c = (int) Math.min(buf.length, total - done);
            out.write(buf, 0, c);
            done += c;
        }
    }

    private byte[] content(Node n, long max) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        copyNode(n, b, max);
        return b.toByteArray();
    }

    /** A link's target: a sequence of components (root, parent, current directory, name). */
    private static String linkPath(byte[] d) {
        StringBuilder s = new StringBuilder();
        for (int p = 0; p + 4 <= d.length; ) {
            int type = Bin.u8(d, p), l = Bin.u8(d, p + 1);
            if (p + 4 + l > d.length) break;
            String c = type == 3 ? ".." : type == 4 ? "." : type == 5 ? osta(d, p + 4, l) : null;
            if (type == 1 || type == 2) s.setLength(0);
            if (type == 1 || type == 2) s.append('/');
            else if (c != null) {
                if (s.length() > 0 && s.charAt(s.length() - 1) != '/') s.append('/');
                s.append(c);
            }
            p += 4 + l;
        }
        return s.toString();
    }

    // ---------------------------------------------------------------- interface

    private static final class Handle {
        final Node node;
        final int ref;

        Handle(Node node, int ref) {
            this.node = node;
            this.ref = ref;
        }
    }

    /** UDF permissions (5 bits per category: others, group, owner) converted to UNIX permissions. */
    private static int unixMode(int p) {
        int o = p & 7, g = (p >> 5) & 7, u = (p >> 10) & 7;
        return u << 6 | g << 3 | o;
    }

    private Entry entry(String path, String name, long id, Node n, int ref) {
        char type;
        String link = null;
        switch (n.type) {
            case 4: type = 'd'; break;
            case 12:
                type = 'l';
                try {
                    link = linkPath(content(n, 4096));
                } catch (IOException e) {
                    link = "?";
                }
                break;
            case 6: type = 'b'; break;
            case 7: type = 'c'; break;
            case 9: type = 'p'; break;
            case 10: type = 's'; break;
            default: type = '-';
        }
        long uid = n.uid == 0xFFFFFFFFL ? 0 : n.uid, gid = n.gid == 0xFFFFFFFFL ? 0 : n.gid;   // -1: not provided
        return new Entry(this, name, path, type, type == '-' ? n.size : 0, n.mtime, unixMode(n.perms), uid, gid, n.nlink,
                id, link, -1, new Handle(n, ref));
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "UDF" + revision; }

    @Override public String label() { return volumeName == null || volumeName.isEmpty() ? null : volumeName; }

    @Override public long usedBytes() { return totalBlocks * blockSize; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBlocks * blockSize) });
        if (label() != null) l.add(new String[] { Lang.t("Nom du volume"), label() });
        for (PartMap m : maps) {
            if (m.metadata) l.add(new String[] { Lang.t("Métadonnées"), Lang.t("partition de métadonnées (UDF 2.50 et plus)") });
            if (m.virtual) l.add(new String[] { Lang.t("Écriture"), Lang.t("gravure par paquets (table VAT)") });
        }
        return l;
    }

    @Override public Entry root() throws IOException {
        return entry("/", "", rootIcb[0], readNode(rootIcb[0], (int) rootIcb[1]), (int) rootIcb[1]);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (!(dir.handle instanceof Handle)) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        byte[] d = content(((Handle) dir.handle).node, 64L << 20);
        List<Entry> l = new ArrayList<Entry>();
        int p = 0;
        while (p + 38 <= d.length) {
            if (tag(d, p) != TAG_FID) break;
            int chars = Bin.u8(d, p + 18), lfi = Bin.u8(d, p + 19), liu = Bin.u16(d, p + 36);
            int total = (38 + liu + lfi + 3) & ~3;
            if (p + 38 + liu + lfi > d.length) break;
            long lb = Bin.u32(d, p + 24);
            int ref = Bin.u16(d, p + 28);
            boolean deleted = (chars & 4) != 0, parent = (chars & 8) != 0;
            if (!deleted && !parent && lfi > 0) {
                String name = osta(d, p + 38 + liu, lfi);
                try {
                    l.add(entry(dir.childPath(name), name, lb, readNode(lb, ref), ref));
                } catch (IOException e) {
                    l.add(new Entry(this, name, dir.childPath(name), '?', 0, 0, -1, 0, 0, 0, lb, null, -1, null));
                }
            }
            p += total;
        }
        return l;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || !(file.handle instanceof Handle)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        copyNode(((Handle) file.handle).node, out, max);
    }
}

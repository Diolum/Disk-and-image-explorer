package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Dynamic disks of Windows (Logical Disk Manager): simple, spanned, striped, mirrored and RAID 5 volumes. The last megabyte of
 * each disk, or a small partition on GPT disks, holds a database that describes the volumes of the whole group.
 */
final class Ldm {
    private Ldm() { }

    /** Says who a disk is, and where its database and its data are, in bytes. */
    private static final class Head {
        DiskImage img;
        String disk, group, name;
        long data, config;
    }

    private static final class Part {
        long start, offset, size;
        int parent, disk, index, order;
    }

    private static final class Component {
        int parent, type, columns;
        long chunk;
    }

    private static final class Vol {
        String name, hint;
        int id;
        long size;
    }

    private static Head head(DiskImage img) throws IOException {
        byte[] b = img.read(6 * 512, 512);
        if (!Bin.latin1(b, 0, 8).equals("PRIVHEAD")) {
            // On a GPT disk: the last sector of the partition kept for it.
            byte[] g = img.read(512, 512);
            if (!Bin.latin1(g, 0, 8).equals("EFI PART") || Bin.u32(g, 84) != 128) return null;
            byte[] t = img.read(Bin.u64(g, 72) * 512, (int) Math.min(1024, Bin.u32(g, 80)) * 128);
            boolean found = false;
            for (int o = 0; o < t.length && !found; o += 128) {
                if (Bin.u32(t, o) != 0x5808C8AAL || Bin.u16(t, o + 4) != 0x7E8F || Bin.u16(t, o + 6) != 0x42E0) continue;
                b = img.read(Bin.u64(t, o + 40) * 512, 512);
                found = Bin.latin1(b, 0, 8).equals("PRIVHEAD");
            }
            if (!found) return null;
        }
        Head h = new Head();
        h.img = img;
        h.disk = Schemes.cstr(b, 48, 64).toLowerCase(java.util.Locale.ROOT);
        h.group = Schemes.cstr(b, 176, 64);
        h.name = Schemes.cstr(b, 240, 32);
        h.data = Bin.be64(b, 283) * 512;
        h.config = Bin.be64(b, 299) * 512;
        return h;
    }

    /** The group of disks that this one belongs to: { identifier, name, number of disks }, or null. */
    static String[] group(DiskImage img) throws IOException {
        Head h = head(img);
        if (h == null) return null;
        Base b = new Base(h);
        return new String[] { h.group, h.name, String.valueOf(b.disks.size()) };
    }

    /** The database: volumes, made of one component or of two for a mirror, themselves made of parts of disks. */
    private static final class Base {
        final Map<Integer, Vol> volumes = new LinkedHashMap<Integer, Vol>();
        final Map<Integer, Component> components = new LinkedHashMap<Integer, Component>();
        final List<Part> parts = new ArrayList<Part>();
        final Map<Integer, String> disks = new LinkedHashMap<Integer, String>();
        private byte[] b;
        private int p;

        Base(Head h) throws IOException {
            byte[] toc = null;
            // Several copies of the table of contents: at the start of the area and at its end.
            for (long at : new long[] { 1, 2, 2045, 2046 }) {
                byte[] t = h.img.read(h.config + at * 512, 512);
                if (toc == null && Bin.latin1(t, 0, 8).equals("TOCBLOCK")) toc = t;
            }
            if (toc == null || !Bin.latin1(toc, 36, 6).equals("config")) throw new IOException(Lang.t("description des disques dynamiques illisible"));
            long at = h.config + Bin.be64(toc, 46) * 512;
            byte[] v = h.img.read(at, 512);
            if (!Bin.latin1(v, 0, 4).equals("VMDB")) throw new IOException(Lang.t("description des disques dynamiques illisible"));
            int count = (int) Bin.be32(v, 4), size = (int) Bin.be32(v, 8), first = (int) Bin.be32(v, 12);
            if (size < 64 || size > 4096 || count < 0 || count > 100000) throw new IOException(Lang.t("description des disques dynamiques illisible"));
            byte[] all = h.img.read(at + first, count * size);
            // A long record is cut into several pieces, in any order.
            Map<Long, TreeMap<Integer, byte[]>> pieces = new LinkedHashMap<Long, TreeMap<Integer, byte[]>>();
            for (int o = 0; o + size <= all.length; o += size) {
                if (!Bin.latin1(all, o, 4).equals("VBLK") || Bin.u16be(all, o + 14) == 0) continue;
                long id = Bin.be32(all, o + 8);
                if (pieces.get(id) == null) pieces.put(id, new TreeMap<Integer, byte[]>());
                pieces.get(id).put(Bin.u16be(all, o + 12), java.util.Arrays.copyOfRange(all, o + 16, o + size));
            }
            for (TreeMap<Integer, byte[]> r : pieces.values()) {
                ByteArrayOutputStream s = new ByteArrayOutputStream();
                for (byte[] x : r.values()) s.write(x, 0, x.length);
                try {
                    record(s.toByteArray());
                } catch (RuntimeException e) {
                    // a record of a kind unknown here
                }
            }
        }

        /** A number or a text preceded by its length. */
        private long number() {
            int n = b[p++] & 0xFF;
            long x = 0;
            for (int i = 0; i < n; i++) x = x << 8 | b[p++] & 0xFF;
            return x;
        }

        private String text() {
            int n = b[p++] & 0xFF;
            p += n;
            return Bin.latin1(b, p - n, n);
        }

        private void record(byte[] r) {
            b = r;
            p = 8;
            int flags = r[2] & 0xFF, type = r[3] & 15, version = r[3] >> 4 & 15;
            int id = (int) number();
            if (type == 1) {
                Vol v = new Vol();
                v.id = id;
                v.name = text();
                text();
                text();
                p += 14 + 1 + 1 + 1 + 3 + 1;
                number();
                p += 16;
                v.size = number() * 512;
                p += 4 + 1 + 16;
                if ((flags & 0x08) != 0) text();
                if ((flags & 0x20) != 0) text();
                if ((flags & 0x80) != 0) number();
                if ((flags & 0x02) != 0) v.hint = text();
                volumes.put(id, v);
            } else if (type == 2) {
                Component c = new Component();
                text();
                text();
                c.type = r[p++];
                p += 4;
                number();
                p += 16;
                c.parent = (int) number();
                p++;
                if ((flags & 0x10) != 0) {
                    c.chunk = number() * 512;
                    c.columns = (int) number();
                }
                components.put(id, c);
            } else if (type == 3) {
                Part x = new Part();
                text();
                p += 12;
                x.start = Bin.be64(r, p) * 512;
                x.offset = Bin.be64(r, p + 8) * 512;
                p += 16;
                x.size = number() * 512;
                x.parent = (int) number();
                x.disk = (int) number();
                x.index = (flags & 0x08) != 0 ? (int) number() : 0;
                parts.add(x);
            } else if (type == 4) {
                text();
                String guid;
                if (version == 3) guid = text();
                else {
                    StringBuilder s = new StringBuilder();
                    for (int i = 0; i < 16; i++) s.append(i == 4 || i == 6 || i == 8 || i == 10 ? "-" : "").append(String.format("%02x", r[p + i]));
                    guid = s.toString();
                }
                disks.put(id, guid.toLowerCase(java.util.Locale.ROOT));
            }
        }
    }

    /** A volume that cannot be read: some of its disks are not there. */
    static final class Lacking extends IOException {
        private static final long serialVersionUID = 1L;

        Lacking() { super(Lang.t("il manque un des disques de ce volume")); }
    }

    /** The volumes of the group: name, then image, or null instead of the image when disks are missing. */
    static Map<String, DiskImage> volumes(DiskImage img) throws IOException {
        Map<String, DiskImage> out = new LinkedHashMap<String, DiskImage>();
        Head h = head(img);
        if (h == null) return out;
        Base b = new Base(h);
        Map<String, Head> here = new LinkedHashMap<String, Head>();
        here.put(h.disk, h);
        if (img.pool != null)
            for (int i = 1; i < img.pool.count(); i++) {
                Head o = head(img.pool.disk(i));
                if (o != null && o.group.equals(h.group) && !here.containsKey(o.disk)) here.put(o.disk, o);
            }
        for (Vol v : b.volumes.values()) {
            String name = v.hint == null || v.hint.isEmpty() ? v.name : v.name + "_" + v.hint.replace(":", "");
            DiskImage d = null;
            for (Map.Entry<Integer, Component> c : b.components.entrySet()) {
                if (c.getValue().parent != v.id || d != null) continue;
                try {
                    d = component(b, c.getKey(), c.getValue(), here, name, v.size);
                } catch (Lacking e) {
                    // the other half of a mirror may be there
                }
            }
            out.put(name, d);
        }
        return out;
    }

    private static DiskImage component(Base b, int id, Component c, Map<String, Head> here, String name, long size) throws IOException {
        List<Part> l = new ArrayList<Part>();
        for (Part x : b.parts) if (x.parent == id) l.add(x);
        final boolean spanned = c.type == 2;
        Collections.sort(l, new Comparator<Part>() {
            @Override public int compare(Part x, Part y) { return spanned ? Long.compare(x.offset, y.offset) : x.index - y.index; }
        });
        List<Raid.Member> m = new ArrayList<Raid.Member>();
        for (int i = 0; i < l.size(); i++) {
            Part x = l.get(i);
            Head h = here.get(b.disks.get(x.disk));
            Raid.Member r = new Raid.Member();
            r.name = "";
            r.level = c.type == 3 ? 5 : spanned ? -1 : 0;
            // Windows turns the parity like Linux does by default.
            r.layout = 2;
            r.disks = l.size();
            r.role = i;
            r.chunk = c.chunk;
            r.bytes = x.size;
            if (h == null) continue;
            r.img = h.img;
            r.data = h.data + x.start;
            m.add(r);
        }
        if (m.isEmpty() || Raid.lack(m) != null) throw new Lacking();
        return Raid.build(m);
    }
}

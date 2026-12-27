package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/**
 * Linux software RAID (md), that of most network storage boxes: levels 0, 1, 4, 5, 6, 10 and linear, put back together from
 * the images of the disks. A missing or unreadable disk is computed from the others wherever the level allows it.
 */
final class Raid {
    private Raid() { }

    /** A disk, or a partition of one, that belongs to an array. */
    static final class Member {
        DiskImage img;
        /** Where the partition starts, where the data starts and how much of it there is. */
        long base, data, bytes;
        String set, name;
        int level, layout, disks, role;
        /** In bytes. */
        long chunk;
        /** Changes seen by this member: one that left the array earlier has seen fewer. */
        long events;
        boolean moving;
    }

    /** Reads the description that md leaves on each member, or returns null. */
    static Member member(DiskImage img, long base, long bytes) throws IOException {
        if (bytes < 128 * 1024) return null;
        for (long a : new long[] { 4096, 0, (bytes - 8192) & ~4095L }) {
            byte[] s = img.read(base + a, 1024);
            if (Bin.u32(s, 0) != 0xA92B4EFCL || Bin.u32(s, 4) != 1 || Bin.u64(s, 144) * 512 != a) continue;
            Member m = new Member();
            m.img = img;
            m.base = base;
            m.set = Bin.latin1(s, 16, 16);
            m.name = Schemes.cstr(s, 32, 32);
            m.level = Bin.i32(s, 72);
            m.layout = Bin.i32(s, 76);
            m.chunk = Bin.u32(s, 88) * 512;
            m.disks = Bin.i32(s, 92);
            m.data = base + Bin.u64(s, 128) * 512;
            m.bytes = m.level == 0 || m.level == -1 ? Bin.u64(s, 136) * 512 : Bin.u64(s, 80) * 512;
            m.events = Bin.u64(s, 200);
            m.moving = (Bin.u32(s, 8) & 4) != 0;
            int number = Bin.i32(s, 160);
            m.role = number >= 0 && number < 384 ? Bin.u16(s, 256 + 2 * number) : 0xFFFF;
            if (m.disks < 1 || m.disks > 384) return null;
            return m;
        }
        long end = (bytes & ~65535L) - 65536;
        byte[] s = img.read(base + end, 4096);
        if (Bin.u32(s, 0) != 0xA92B4EFCL || Bin.u32(s, 4) != 0) return null;
        Member m = new Member();
        m.img = img;
        m.base = m.data = base;
        m.set = Bin.latin1(s, 20, 4) + Bin.latin1(s, 52, 12);
        m.name = "md" + Bin.u32(s, 44);
        m.level = Bin.i32(s, 28);
        m.disks = Bin.i32(s, 40);
        m.bytes = m.level == 0 || m.level == -1 ? end : Bin.u32(s, 32) * 1024;
        m.events = Bin.u32(s, 156) | Bin.u32(s, 160) << 32;
        m.layout = Bin.i32(s, 256);
        m.chunk = Bin.u32(s, 260);
        m.role = Bin.i32(s, 3968 + 12);
        m.moving = Bin.u32(s, 8) >= 91 && Bin.u64(s, 176) != 0 && Bin.u64(s, 176) != -1L;
        return m.disks < 1 || m.disks > 27 ? null : m;
    }

    static String level(int level) { return level == -1 ? Lang.t("RAID linéaire") : "RAID " + level; }

    /** Why this set of members cannot be read, or null: it can, possibly with some of them computed. */
    static String lack(List<Member> all) {
        Member m = all.get(0);
        if (m.moving) return Lang.t("il était en cours de transformation");
        int here = 0;
        boolean[] seen = new boolean[m.disks];
        for (Member x : all) if (x.role < m.disks && !seen[x.role]) {
            seen[x.role] = true;
            here++;
        }
        int need;
        switch (m.level) {
            case 0: case -1: need = m.disks; break;
            case 1: need = 1; break;
            case 4: case 5: need = m.disks - 1; break;
            case 6: need = m.disks - 2; break;
            case 10: need = pairs(seen, m.layout) ? here : here + 1; break;
            default: return Lang.t("niveau non pris en charge");
        }
        return here >= need && here > 0 ? null : here + Lang.t(" disques sur ") + m.disks + Lang.t(", il en faut au moins ") + Math.max(need, here + 1);
    }

    /** For RAID 10: at least one copy of everything is there. */
    private static boolean pairs(boolean[] seen, int layout) {
        Ten t = new Ten(seen.length, layout, 1, 1L << 20);
        for (long c = 0; c < 4L * seen.length * seen.length; c++) {
            boolean some = false;
            for (long[] p : t.copies(c)) some |= seen[(int) p[0]];
            if (!some) return false;
        }
        return true;
    }

    /** The members that count: one per place, those that are up to date before those that left the array earlier. */
    static List<Member> best(List<Member> all) {
        List<Member> l = new ArrayList<Member>(all), out = new ArrayList<Member>();
        Collections.sort(l, new Comparator<Member>() {
            @Override public int compare(Member a, Member b) { return Long.compare(b.events, a.events); }
        });
        long newest = l.get(0).events;
        boolean[] seen = new boolean[l.get(0).disks];
        for (int round = 0; round < 2; round++) {
            for (Member m : l) {
                if (m.role >= seen.length || seen[m.role] || round == 0 && m.events + 1 < newest) continue;
                seen[m.role] = true;
                out.add(m);
            }
            // An outdated member is better than nothing, but only then.
            if (!out.isEmpty() && lack(out) == null) break;
        }
        return out.isEmpty() ? l : out;
    }

    static DiskImage build(List<Member> all) throws IOException {
        Member m = all.get(0);
        Member[] d = new Member[m.disks];
        long least = Long.MAX_VALUE;
        for (Member x : all) if (x.role < d.length) {
            d[x.role] = x;
            least = Math.min(least, x.bytes);
        }
        if (m.level != 1 && m.level != -1 && (m.chunk < 512 || m.chunk > 1L << 30)) throw new IOException(Lang.t("description du RAID illisible"));
        if (m.level == 0 || m.level == -1) return new Zero(d, m);
        if (m.level == 1) return new Schemes.Mapped(all.get(0).img, Collections.singletonList(new long[] { 0, all.get(0).data, least }), m.name);
        if (m.level == 10) return new Ten(d, m, least);
        return new Parity(d, m, least);
    }

    /** What the arrays have in common: a name, and no writing. */
    private abstract static class Array extends DiskImage {
        final Member[] d;
        final String name;
        long chunk, size;

        Array(Member[] d, Member m) {
            this.d = d;
            name = level(m.level) + Lang.t(" Linux") + (m.name.isEmpty() ? "" : Lang.t(" « ") + m.name + Lang.t(" »"));
            chunk = m.chunk;
        }

        @Override public long size() { return size; }

        @Override public String description() { return name; }

        @Override public String writeRefusal() { return Lang.t("un RAID reconstitué est en lecture seule"); }

        @Override public void close() { }

        /** Reads within one chunk. */
        abstract void piece(long pos, byte[] buf, int off, int n) throws IOException;

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int n = (int) Math.min(len, chunk - pos % chunk);
                if (pos >= size) Arrays.fill(buf, off, off + n, (byte) 0);
                else piece(pos, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }
    }

    // ---------------------------------------------------------------- RAID 0, linear

    private static final class Zero extends Array {
        /** For each zone: where it starts, where it ends, where it starts on its disks. */
        private final List<long[]> zones = new ArrayList<long[]>();
        private final List<Member[]> members = new ArrayList<Member[]>();
        private final boolean absolute;

        Zero(Member[] d, Member m) {
            super(d, m);
            absolute = m.layout == 1;
            if (m.level == -1) {
                chunk = 1L << 30;
                for (Member x : d) {
                    zones.add(new long[] { size, size + x.bytes, 0 });
                    members.add(new Member[] { x });
                    size += x.bytes;
                }
                return;
            }
            // Disks of different sizes: once the smallest is full, the stripes go on over the others.
            for (long done = 0; ; ) {
                long next = Long.MAX_VALUE;
                List<Member> l = new ArrayList<Member>();
                for (Member x : d) {
                    long b = x.bytes / chunk * chunk;
                    if (b <= done) continue;
                    l.add(x);
                    next = Math.min(next, b);
                }
                if (l.isEmpty()) break;
                long bytes = (next - done) * l.size();
                zones.add(new long[] { size, size + bytes, done });
                members.add(l.toArray(new Member[0]));
                size += bytes;
                done = next;
            }
        }

        @Override void piece(long pos, byte[] buf, int off, int n) throws IOException {
            while (n > 0) {
                int z = 0;
                while (pos >= zones.get(z)[1]) z++;
                long[] a = zones.get(z);
                Member[] l = members.get(z);
                long in = pos - a[0];
                int k = (int) Math.min(n, a[1] - pos);
                if (l.length == 1) l[0].img.read(l[0].data + a[2] + in, buf, off, k);
                else {
                    long c = in / chunk;
                    Member x = l[(int) ((absolute ? pos / chunk : c) % l.length)];
                    x.img.read(x.data + a[2] + c / l.length * chunk + in % chunk, buf, off, k);
                }
                pos += k;
                off += k;
                n -= k;
            }
        }
    }

    // ---------------------------------------------------------------- RAID 10

    private static final class Ten extends Array {
        private final int near, far, disks;
        private final boolean offset;
        private final long perDisk;

        private Ten(Member[] d, Member m, long bytes) {
            super(d, m);
            near = Math.max(1, m.layout & 0xFF);
            far = Math.max(1, m.layout >> 8 & 0xFF);
            offset = (m.layout & 0x10000) != 0;
            disks = d.length;
            perDisk = bytes / chunk;
            size = perDisk / far * disks / near * chunk;
        }

        /** Only to know where the copies are. */
        Ten(int disks, int layout, long chunk, long perDisk) { this(new Member[disks], plan(layout, chunk), perDisk * chunk); }

        private static Member plan(int layout, long chunk) {
            Member m = new Member();
            m.level = 10;
            m.name = "";
            m.layout = layout;
            m.chunk = chunk;
            return m;
        }

        /** The copies of a chunk: { disk, chunk on that disk }. */
        List<long[]> copies(long c) {
            List<long[]> l = new ArrayList<long[]>();
            long first = c * near, stripe = first / disks;
            int dev = (int) (first % disks);
            if (offset) stripe *= far;
            // The far copies start halfway down the disks, or on the next line with the "offset" arrangement.
            long stride = offset ? 1 : perDisk / far;
            for (int n = 0; n < near; n++) {
                for (int f = 0; f < far; f++) l.add(new long[] { (dev + (long) f * near) % disks, stripe + f * stride });
                if (++dev >= disks) {
                    dev = 0;
                    stripe++;
                }
            }
            return l;
        }

        @Override void piece(long pos, byte[] buf, int off, int n) throws IOException {
            IOException trouble = null;
            for (long[] p : copies(pos / chunk)) {
                Member x = d[(int) p[0]];
                if (x == null) continue;
                try {
                    x.img.read(x.data + p[1] * chunk + pos % chunk, buf, off, n);
                    return;
                } catch (IOException e) {
                    trouble = e;
                }
            }
            throw trouble != null ? trouble : new IOException(Lang.t("aucune copie de cette zone n'est sur les disques présents"));
        }
    }

    // ---------------------------------------------------------------- RAID 4, 5, 6

    static final byte[] EXP = new byte[512];
    static final int[] LOG = new int[256];

    static {
        for (int i = 0, x = 1; i < 255; i++) {
            EXP[i] = EXP[i + 255] = (byte) x;
            LOG[x] = i;
            x <<= 1;
            if (x > 255) x ^= 0x11D;
        }
    }

    /** b multiplied by 2 to the power e, in the arithmetic of RAID 6. */
    static byte times(int b, int e) { return b == 0 ? 0 : EXP[LOG[b] + e % 255]; }

    /** Where the parity of a stripe is, and the place of the disk that holds a chunk. */
    static final class Place {
        int disk, p, q = -1;
        /** The first disk in the order of the calculation of Q. */
        int start;
        boolean plain;
    }

    /** n: disks; stripe: line of the array; c: rank of the chunk in this line. */
    static Place place(int level, int layout, int n, long stripe, int c) {
        Place x = new Place();
        int data = n - (level == 6 ? 2 : 1), s = (int) (stripe % n);
        x.disk = c;
        if (level == 4) {
            x.p = data;
            return x;
        }
        if (level == 5) {
            if (layout == 4) x.p = 0;
            else if (layout == 5) x.p = data;
            else x.p = layout == 1 || layout == 3 ? s : data - s;
            if (layout == 2 || layout == 3) x.disk = (x.p + 1 + c) % n;
            else if (c >= x.p) x.disk++;
            return x;
        }
        x.p = layout == 1 || layout == 3 || layout == 8 ? s : layout == 4 ? 0 : layout == 5 ? data : layout == 9 ? n - 1 - (int) ((stripe + 1) % n) : n - 1 - s;
        x.q = layout == 10 ? (x.p + n - 1) % n : (x.p + 1) % n;
        if (layout == 2 || layout == 3) x.disk = (x.p + 2 + c) % n;
        else if (layout == 10) x.disk = (x.p + 1 + c) % n;
        else if (x.q == 0 && x.p == n - 1) x.disk = c + 1;
        else if (c >= x.p) x.disk += 2;
        x.plain = layout >= 8;
        x.start = x.plain ? 0 : (x.q + 1) % n;
        return x;
    }

    private static final class Parity extends Array {
        private final int level, layout, n, dataDisks;

        Parity(Member[] d, Member m, long bytes) {
            super(d, m);
            level = m.level;
            layout = m.layout;
            n = d.length;
            dataDisks = n - (level == 6 ? 2 : 1);
            size = bytes / chunk * chunk * dataDisks;
        }

        private boolean get(int disk, long at, byte[] b, int off, int len) {
            if (d[disk] == null) return false;
            try {
                d[disk].img.read(d[disk].data + at, b, off, len);
                return true;
            } catch (IOException e) {
                return false;   // damaged sectors: computed like those of a missing disk
            }
        }

        @Override void piece(long pos, byte[] buf, int off, int len) throws IOException {
            long c = pos / chunk, stripe = c / dataDisks, at = stripe * chunk + pos % chunk;
            Place w = place(level, layout, n, stripe, (int) (c % dataDisks));
            if (get(w.disk, at, buf, off, len)) return;
            // The other disks of the line: their data in the order of the calculation of Q, then P and Q.
            List<byte[]> data = new ArrayList<byte[]>();
            List<Integer> powers = new ArrayList<Integer>();
            byte[] p = null, q = null;
            int want = -1;
            for (int k = 0, e = 0; k < n; k++) {
                int i = level == 6 ? (w.start + k) % n : k;
                byte[] b = i == w.disk ? null : new byte[len];
                if (b != null && !get(i, at, b, 0, len)) b = null;
                if (i == w.p) p = b;
                else if (i == w.q) q = b;
                else {
                    if (i == w.disk) want = data.size();
                    data.add(b);
                    powers.add(e);
                }
                if (w.plain || i != w.p && i != w.q) e++;
            }
            System.arraycopy(solve(data, powers, p, q, want), 0, buf, off, len);
        }

    }

    private static void xor(byte[] r, byte[] b) { for (int i = 0; i < r.length; i++) r[i] ^= b[i]; }

    /**
     * Computes a missing piece of data from the rest of its line. data: the pieces, null for those that are missing;
     * powers: the power of 2 that each is multiplied by in Q; p and q: the two parities, null when missing.
     */
    static byte[] solve(List<byte[]> data, List<Integer> powers, byte[] p, byte[] q, int want) throws IOException {
        int other = -1;
        for (int i = 0; i < data.size(); i++) if (data.get(i) == null && i != want) {
            if (other >= 0) other = -2;
            else if (other == -1) other = i;
        }
        if (other == -1 && p != null) {
            byte[] r = p.clone();
            for (int i = 0; i < data.size(); i++) if (i != want) xor(r, data.get(i));
            return r;
        }
        if (other == -2 || q == null || other >= 0 && p == null) throw new IOException(Lang.t("trop de disques illisibles à cet endroit du RAID"));
        // Q less all that is known: what is left is the missing pieces, each times its power of 2.
        byte[] r = q.clone();
        for (int i = 0; i < data.size(); i++) {
            byte[] b = data.get(i);
            if (b != null) for (int k = 0; k < r.length; k++) r[k] ^= times(b[k] & 0xFF, powers.get(i));
        }
        int x = powers.get(want) % 255;
        if (other == -1) {
            for (int k = 0; k < r.length; k++) r[k] = times(r[k] & 0xFF, 255 - x);
            return r;
        }
        // Two missing, two equations: (2^x + 2^y) * D = 2^y * P + Q
        byte[] s = p.clone();
        for (byte[] b : data) if (b != null) xor(s, b);
        int y = powers.get(other) % 255, back = 255 - LOG[(EXP[x] ^ EXP[y]) & 0xFF];
        for (int k = 0; k < r.length; k++) r[k] = times((times(s[k] & 0xFF, y) ^ r[k]) & 0xFF, back);
        return r;
    }

    /** Groups the members found by array. */
    static List<List<Member>> sets(List<Member> all) {
        TreeMap<String, List<Member>> m = new TreeMap<String, List<Member>>();
        for (Member x : all) {
            if (m.get(x.set) == null) m.put(x.set, new ArrayList<Member>());
            m.get(x.set).add(x);
        }
        return new ArrayList<List<Member>>(m.values());
    }
}

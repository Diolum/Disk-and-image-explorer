package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * EnCase and SMART images (EWF format: .E01, .E02... or .s01), used for forensic copies. The disk is split
 * into chunks, usually 32 KB, zlib-compressed or not, spread across one or more files.
 */
final class Ewf extends DiskImage {
    private static final byte[] SIG = { 'E', 'V', 'F', 9, 13, 10, (byte) 0xFF, 0 };

    private final List<RandomAccessFile> files = new ArrayList<RandomAccessFile>();
    private final String name;
    private long size;
    private int chunkSize;
    /** For each chunk: file, offset, length, compressed (bit 63). */
    private int[] chunkFile;
    private long[] chunkPos;
    private int[] chunkLen;
    private boolean[] chunkZ;
    private final LinkedHashMap<Integer, byte[]> cache = new LinkedHashMap<Integer, byte[]>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> e) { return size() > 64; }
    };

    static DiskImage probe(File f) throws IOException {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            byte[] h = new byte[8];
            if (r.length() < 13) return null;
            r.readFully(h);
            if (!Arrays.equals(h, SIG)) return null;
        } finally {
            r.close();
        }
        return new Ewf(f);
    }

    private static String ext(char first, int i, boolean lower) {
        if (i <= 99) return String.format("%c%02d", first, i);
        int j = i - 100;
        char a = (char) ((lower ? 'a' : 'A') + j / 26), b = (char) ((lower ? 'a' : 'A') + j % 26);
        return "" + first + a + b;
    }

    private Ewf(File f) throws IOException {
        name = f.getName();
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        String base = dot >= 0 ? n.substring(0, dot + 1) : n + ".";
        char first = dot >= 0 && dot + 1 < n.length() ? n.charAt(dot + 1) : 'E';
        boolean lower = Character.isLowerCase(first);
        List<Long> pos = new ArrayList<Long>();
        List<Integer> file = new ArrayList<Integer>(), len = new ArrayList<Integer>();
        List<Boolean> z = new ArrayList<Boolean>();
        long sectors = 0;
        int bps = 512;
        for (int seg = 1; seg < 1500; seg++) {
            File p = seg == 1 ? f : new File(f.getParentFile(), base + ext(first, seg, lower));
            if (!p.isFile()) break;
            RandomAccessFile r = new RandomAccessFile(p, "r");
            files.add(r);
            int fi = files.size() - 1;
            long at = 13, sectorsEnd = -1;
            boolean more = false;
            for (int guard = 0; guard < 100000 && at + 76 <= r.length(); guard++) {
                byte[] d = new byte[76];
                r.seek(at);
                r.readFully(d);
                String type = Bin.latin1(d, 0, 16).trim().replace("\0", "");
                long next = Bin.u64(d, 16), ssize = Bin.u64(d, 24);
                if (type.equals("volume") || type.equals("disk")) {
                    byte[] v = new byte[94];
                    r.readFully(v);
                    chunkSize = (int) (Bin.u32(v, 8) * Bin.u32(v, 12));
                    bps = (int) Bin.u32(v, 12);
                    sectors = ssize - 76 == 94 ? Bin.u32(v, 16) : Bin.u64(v, 16);
                } else if (type.equals("sectors")) {
                    sectorsEnd = at + ssize;
                } else if (type.equals("table")) {
                    byte[] t = new byte[24];
                    r.readFully(t);
                    int count = (int) Bin.u32(t, 0);
                    long tbase = Bin.u64(t, 8);
                    byte[] e = new byte[4 * count];
                    r.readFully(e);
                    long end = sectorsEnd > 0 && sectorsEnd <= at ? sectorsEnd : at;
                    for (int i = 0; i < count; i++) {
                        long v = Bin.u32(e, 4 * i);
                        long o = tbase + (v & 0x7FFFFFFFL);
                        long nx = i + 1 < count ? tbase + (Bin.u32(e, 4 * i + 4) & 0x7FFFFFFFL) : end;
                        pos.add(o);
                        file.add(fi);
                        len.add((int) Math.max(0, nx - o));
                        z.add((v & 0x80000000L) != 0);
                    }
                } else if (type.equals("next")) {
                    more = true;
                    break;
                } else if (type.equals("done")) {
                    break;
                }
                if (next <= at) break;
                at = next;
            }
            if (!more) break;
        }
        if (chunkSize <= 0 || pos.isEmpty()) throw new IOException(Lang.t("image EWF incomplète (volume ou tables absents)"));
        int count = pos.size();
        chunkFile = new int[count];
        chunkPos = new long[count];
        chunkLen = new int[count];
        chunkZ = new boolean[count];
        for (int i = 0; i < count; i++) {
            chunkFile[i] = file.get(i);
            chunkPos[i] = pos.get(i);
            chunkLen[i] = len.get(i);
            chunkZ[i] = z.get(i);
        }
        size = sectors > 0 ? sectors * bps : (long) count * chunkSize;
    }

    @Override public long size() { return size; }

    @Override public String description() {
        return name + Lang.t(" (image EnCase/EWF") + (files.size() > 1 ? Lang.t(" en ") + files.size() + Lang.t(" fichiers") : "") + ", " + Bin.size(size) + ")";
    }

    private byte[] chunk(int i) throws IOException {
        byte[] c = cache.get(i);
        if (c != null) return c;
        RandomAccessFile r = files.get(chunkFile[i]);
        int l = chunkZ[i] ? chunkLen[i] : Math.min(chunkLen[i], chunkSize);
        byte[] in = new byte[l];
        r.seek(chunkPos[i]);
        r.readFully(in);
        c = chunkZ[i] ? Codecs.inflate(in, 0, l, chunkSize, false) : in;
        if (c.length < chunkSize) c = Arrays.copyOf(c, chunkSize);
        cache.put(i, c);
        return c;
    }

    @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
        while (len > 0) {
            int i = (int) (pos / chunkSize);
            int o = (int) (pos % chunkSize), n = Math.min(len, chunkSize - o);
            if (i >= chunkPos.length || pos >= size) Arrays.fill(buf, off, off + n, (byte) 0);
            else System.arraycopy(chunk(i), o, buf, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    @Override public void close() throws IOException {
        for (RandomAccessFile r : files) r.close();
    }
}

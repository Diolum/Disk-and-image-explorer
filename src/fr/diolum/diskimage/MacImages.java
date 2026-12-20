package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Apple disk images: DMG (UDIF: raw, ADC, zlib, bzip2, LZFSE, LZMA), .sparseimage and .sparsebundle.
 */
final class MacImages {
    private MacImages() { }

    static long be32(byte[] b, int o) { return Bin.be32(b, o); }

    static long be64(byte[] b, int o) { return Bin.be64(b, o); }

    /** Recognizes an Apple image; null otherwise. */
    static DiskImage probe(File f) throws IOException {
        if (f.isDirectory() || f.getName().equals("Info.plist") || f.getName().equals("token")) {
            File dir = f.isDirectory() ? f : f.getParentFile();
            if (new File(dir, "bands").isDirectory() && new File(dir, "Info.plist").isFile()) return new SparseBundle(dir);
            return null;
        }
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long len = r.length();
            if (len < 512) return null;
            byte[] head = new byte[8];
            r.readFully(head);
            String h = Bin.latin1(head, 0, 8);
            if (h.startsWith("sprs")) return new SparseImage(f);
            if (h.equals("encrcdsa") || h.startsWith("cdsaencr"))
                throw new IOException(Lang.t("image DMG chiffrée (mot de passe) : non prise en charge"));
            byte[] k = new byte[512];
            r.seek(len - 512);
            r.readFully(k);
            if (Bin.latin1(k, 0, 4).equals("koly")) return new Dmg(f, k);
            byte[] tail = new byte[8];
            r.seek(len - 8);
            r.readFully(tail);
            if (Bin.latin1(tail, 0, 8).equals("cdsaencr")) throw new IOException(Lang.t("image DMG chiffrée (mot de passe) : non prise en charge"));
            return null;
        } finally {
            r.close();
        }
    }

    // ================================================================ DMG (UDIF)

    static final class Dmg extends DiskImage {
        private final RandomAccessFile raf;
        private final String name;
        private final long size;
        /** Sorted chunks: first sector, number of sectors, type, position and length in the file. */
        private long[] start, count, offset, length;
        private int[] type;
        private final LinkedHashMap<Integer, byte[]> cache = new LinkedHashMap<Integer, byte[]>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> e) { return size() > 16; }
        };
        private String compression = "";

        Dmg(File f, byte[] koly) throws IOException {
            raf = new RandomAccessFile(f, "r");
            name = f.getName();
            long dataFork = be64(koly, 24);
            long xmlOff = be64(koly, 216), xmlLen = be64(koly, 224);
            long rsrcOff = be64(koly, 40), rsrcLen = be64(koly, 48);
            List<byte[]> blocks = new ArrayList<byte[]>();
            if (xmlLen > 0 && xmlLen < (64 << 20)) {
                byte[] x = new byte[(int) xmlLen];
                raf.seek(xmlOff);
                raf.readFully(x);
                String xml = new String(x, StandardCharsets.UTF_8);
                int blkx = xml.indexOf("<key>blkx</key>");
                if (blkx < 0) throw new IOException(Lang.t("DMG : liste des blocs absente"));
                Matcher m = Pattern.compile("<key>Data</key>\\s*<data>([^<]*)</data>").matcher(xml);
                m.region(blkx, xml.length());
                while (m.find()) blocks.add(Base64.getMimeDecoder().decode(m.group(1)));
            } else if (rsrcLen > 0) {
                blocks.addAll(resourceBlkx(rsrcOff, rsrcLen));
            }
            List<long[]> chunks = new ArrayList<long[]>();
            long maxSector = 0;
            for (byte[] b : blocks) {
                if (b.length < 204 || !Bin.latin1(b, 0, 4).equals("mish")) continue;
                long first = be64(b, 8), dataOff = be64(b, 24);
                int n = (int) be32(b, 200);
                for (int i = 0; i < n && 204 + 40 * i + 40 <= b.length; i++) {
                    int o = 204 + 40 * i;
                    long t = be32(b, o);
                    if (t == 0x7FFFFFFEL || t == 0xFFFFFFFFL) continue;
                    long s = first + be64(b, o + 8), c = be64(b, o + 16);
                    if (c == 0) continue;
                    chunks.add(new long[] { s, c, t, dataFork + dataOff + be64(b, o + 24), be64(b, o + 32) });
                    maxSector = Math.max(maxSector, s + c);
                    if (t >= 0x80000004L) compression = codecName((int) t);
                }
            }
            if (chunks.isEmpty()) throw new IOException(Lang.t("DMG : aucun bloc de données"));
            java.util.Collections.sort(chunks, (a, b) -> Long.compare(a[0], b[0]));
            int n = chunks.size();
            start = new long[n];
            count = new long[n];
            offset = new long[n];
            length = new long[n];
            type = new int[n];
            for (int i = 0; i < n; i++) {
                long[] c = chunks.get(i);
                start[i] = c[0];
                count[i] = c[1];
                type[i] = (int) c[2];
                offset[i] = c[3];
                length[i] = c[4];
            }
            long sectors = be64(koly, 492);
            size = Math.max(sectors, maxSector) * 512;
        }

        /** Older images with no plist: "blkx" resources from the resource fork. */
        private List<byte[]> resourceBlkx(long off, long len) throws IOException {
            List<byte[]> out = new ArrayList<byte[]>();
            byte[] r = new byte[(int) Math.min(len, 64 << 20)];
            raf.seek(off);
            raf.readFully(r);
            long dataOff = be32(r, 0), mapOff = be32(r, 4);
            int typeList = (int) (mapOff + Bin.u16be(r, (int) mapOff + 24));
            int nTypes = Bin.u16be(r, typeList) + 1;
            for (int t = 0; t < nTypes; t++) {
                int e = typeList + 2 + 8 * t;
                if (!Bin.latin1(r, e, 4).equals("blkx")) continue;
                int nRes = Bin.u16be(r, e + 4) + 1, refs = typeList + Bin.u16be(r, e + 6);
                for (int k = 0; k < nRes; k++) {
                    int ref = refs + 12 * k;
                    long d = dataOff + (be32(r, ref + 4) & 0xFFFFFF);
                    int l = (int) be32(r, (int) d);
                    out.add(Arrays.copyOfRange(r, (int) d + 4, (int) d + 4 + l));
                }
            }
            return out;
        }

        private static String codecName(int t) {
            switch (t) {
                case 0x80000004: return "ADC";
                case 0x80000005: return "zlib";
                case 0x80000006: return "bzip2";
                case 0x80000007: return "LZFSE";
                case 0x80000008: return "LZMA";
                default: return String.format("0x%08X", t);
            }
        }

        @Override public long size() { return size; }

        @Override public String description() {
            return name + Lang.t(" (image disque Apple DMG") + (compression.isEmpty() ? "" : Lang.t(", compressée en ") + compression) + ", " + Bin.size(size) + ")";
        }

        private byte[] chunk(int i) throws IOException {
            byte[] c = cache.get(i);
            if (c != null) return c;
            int out = (int) (count[i] * 512);
            byte[] in = new byte[(int) length[i]];
            raf.seek(offset[i]);
            raf.readFully(in);
            switch (type[i]) {
                case 0x80000004: c = Codecs.adc(in, 0, in.length, out); break;
                case 0x80000005: c = Codecs.inflate(in, 0, in.length, out, false); break;
                case 0x80000006: c = Codecs.bzip2(in, 0, in.length, out); break;
                case 0x80000007: c = Codecs.lzfse(in, 0, in.length, out); break;
                case 0x80000008: c = in.length > 6 && (in[0] & 0xFF) == 0xFD ? Codecs.xz(in, 0, in.length, out) : Codecs.lzmaAlone(in, 0, in.length, out); break;
                default: throw new IOException(Lang.t("DMG : compression ") + codecName(type[i]) + Lang.t(" non prise en charge"));
            }
            if (c.length < out) c = Arrays.copyOf(c, out);
            cache.put(i, c);
            return c;
        }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                long sec = pos / 512;
                int i = Arrays.binarySearch(start, sec);
                if (i < 0) i = -i - 2;
                int n;
                if (i < 0 || sec >= start[i] + count[i]) {
                    long next = i + 1 < start.length ? start[i + 1] * 512 : Long.MAX_VALUE;
                    n = (int) Math.min(len, next - pos);
                    Arrays.fill(buf, off, off + n, (byte) 0);
                } else {
                    long cs = start[i] * 512, ce = cs + count[i] * 512;
                    n = (int) Math.min(len, ce - pos);
                    int t = type[i];
                    if (t == 0 || t == 2) {
                        Arrays.fill(buf, off, off + n, (byte) 0);
                    } else if (t == 1) {
                        raf.seek(offset[i] + (pos - cs));
                        raf.readFully(buf, off, n);
                    } else {
                        System.arraycopy(chunk(i), (int) (pos - cs), buf, off, n);
                    }
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    // ================================================================ .sparseimage

    static final class SparseImage extends DiskImage {
        private final RandomAccessFile raf;
        private final String name;
        private final long size, bandBytes;
        private final long[] fileOffset;

        SparseImage(File f) throws IOException {
            raf = new RandomAccessFile(f, "r");
            name = f.getName();
            byte[] h = new byte[4096];
            raf.readFully(h);
            long perBand = be32(h, 8);
            bandBytes = perBand * 512;
            size = be32(h, 16) * 512;
            if (bandBytes <= 0) throw new IOException(Lang.t("sparseimage : en-tête invalide"));
            int bands = (int) ((size + bandBytes - 1) / bandBytes);
            fileOffset = new long[bands];
            Arrays.fill(fileOffset, -1);
            for (int i = 0; 64 + 4 * i + 4 <= 4096; i++) {
                long b = be32(h, 64 + 4 * i);
                if (b > 0 && b <= bands) fileOffset[(int) b - 1] = 4096 + i * bandBytes;
            }
        }

        @Override public long size() { return size; }

        @Override public String description() { return name + Lang.t(" (image disque Apple .sparseimage, ") + Bin.size(size) + ")"; }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int b = (int) (pos / bandBytes);
                int o = (int) (pos % bandBytes), n = (int) Math.min(len, bandBytes - o);
                long fo = b < fileOffset.length ? fileOffset[b] : -1;
                if (fo < 0 || fo + o >= raf.length()) {
                    Arrays.fill(buf, off, off + n, (byte) 0);
                } else {
                    raf.seek(fo + o);
                    int got = (int) Math.min(n, raf.length() - fo - o);
                    raf.readFully(buf, off, got);
                    Arrays.fill(buf, off + got, off + n, (byte) 0);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    // ================================================================ .sparsebundle

    static final class SparseBundle extends DiskImage {
        private final File bands;
        private final String name;
        private final long size, bandSize;
        private final LinkedHashMap<Long, RandomAccessFile> open = new LinkedHashMap<Long, RandomAccessFile>(16, 0.75f, true);

        SparseBundle(File dir) throws IOException {
            name = dir.getName();
            bands = new File(dir, "bands");
            String p = new String(java.nio.file.Files.readAllBytes(new File(dir, "Info.plist").toPath()), StandardCharsets.UTF_8);
            bandSize = plistNumber(p, "band-size");
            size = plistNumber(p, "size");
            if (bandSize <= 0 || size <= 0) throw new IOException(Lang.t("sparsebundle : Info.plist incomplet"));
        }

        private static long plistNumber(String p, String key) {
            Matcher m = Pattern.compile("<key>" + Pattern.quote(key) + "</key>\\s*<(?:integer|string)>\\s*(\\d+)").matcher(p);
            return m.find() ? Long.parseLong(m.group(1)) : -1;
        }

        @Override public long size() { return size; }

        @Override public String description() { return name + Lang.t(" (image disque Apple .sparsebundle, ") + Bin.size(size) + ")"; }

        private RandomAccessFile band(long b) throws IOException {
            if (open.containsKey(b)) return open.get(b);
            File f = new File(bands, Long.toHexString(b));
            RandomAccessFile r = f.isFile() ? new RandomAccessFile(f, "r") : null;
            open.put(b, r);
            if (open.size() > 32) {
                Long first = open.keySet().iterator().next();
                RandomAccessFile old = open.remove(first);
                if (old != null) old.close();
            }
            return r;
        }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                long b = pos / bandSize;
                int o = (int) (pos % bandSize), n = (int) Math.min(len, bandSize - o);
                RandomAccessFile r = band(b);
                int got = 0;
                if (r != null && o < r.length()) {
                    got = (int) Math.min(n, r.length() - o);
                    r.seek(o);
                    r.readFully(buf, off, got);
                }
                Arrays.fill(buf, off + got, off + n, (byte) 0);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() throws IOException {
            for (RandomAccessFile r : open.values()) if (r != null) r.close();
        }
    }
}

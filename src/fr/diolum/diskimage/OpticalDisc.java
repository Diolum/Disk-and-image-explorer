package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A CD or DVD image: an ISO file, a Nero image (.nrg), a BIN/CUE pair or a raw CD image.
 *
 * A CD is a sequence of numbered sectors (LBA). Depending on the track, a sector carries 2048 bytes of data
 * (mode 1, mode 2 form 1) or 2352 bytes of audio (an audio track). A raw image keeps the whole 2352-byte sector:
 * sync, header, data, error-correction codes. This class presents all the data tracks as a single sequence of
 * 2048-byte sectors, at their real number on the disc, which is what the ISO 9660 and UDF file systems expect.
 */
public final class OpticalDisc {
    /** Size of a sector's useful data. */
    public static final int SECTOR = 2048;
    private static final byte[] SYNC = { 0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0 };

    /** A track of the disc. */
    public static final class Track {
        public int number, session;
        public boolean audio;
        /** Number of the track's first sector on the disc (INDEX 01). */
        public long startLba;
        public long sectors;
        /** File, position of the first sector, sector size in the file, position of the data. */
        File file;
        long fileOffset;
        int sectorSize, dataOffset;
        /** Mode read from the raw sectors (1 or 2), 0 if unknown. */
        public int mode;

        public String describe() {
            if (audio) return "audio";
            return Lang.t("données") + (mode == 2 ? ", mode 2" : mode == 1 ? ", mode 1" : "");
        }
    }

    public final File file;
    public final String format;
    public final List<Track> tracks = new ArrayList<Track>();
    /** Data tracks seen as 2048-byte sectors, at their number on the disc. */
    public DiskImage image;
    private final List<RandomAccessFile> opened = new ArrayList<RandomAccessFile>();

    private OpticalDisc(File file, String format) {
        this.file = file;
        this.format = format;
    }

    /** Recognizes an optical disc image. Returns null if the file is not one. */
    public static OpticalDisc open(File f) throws IOException {
        if (f.isDirectory()) return null;
        String name = f.getName().toLowerCase(Locale.ROOT);
        OpticalDisc d = null;
        if (name.endsWith(".cue")) d = cue(f);
        if (d == null) d = nrg(f);
        if (d == null && !name.endsWith(".vmdk")) d = raw(f);
        if (d == null) return null;
        d.build();
        return d;
    }

    // ---------------------------------------------------------------- formats

    /**
     * A Nero image. The end of the file holds "NER5" followed by the position (8 bytes) of a chain of information
     * blocks, or "NERO" followed by a 4-byte position for the older versions. The CUES/CUEX blocks give the position
     * of the tracks on the disc, DAOI/DAOX (disc-at-once) or ETNF/ETN2 (track by track) their position in the file.
     */
    private static OpticalDisc nrg(File f) throws IOException {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long len = r.length();
            if (len < 12) return null;
            byte[] tail = new byte[12];
            r.seek(len - 12);
            r.readFully(tail);
            long pos;
            boolean v2;
            if (Bin.latin1(tail, 0, 4).equals("NER5")) {
                pos = be64(tail, 4);
                v2 = true;
            } else if (Bin.latin1(tail, 4, 4).equals("NERO")) {
                pos = be32(tail, 8);
                v2 = false;
            } else {
                return null;
            }
            if (pos <= 0 || pos >= len) return null;
            OpticalDisc d = new OpticalDisc(f, v2 ? Lang.t("image Nero (NRG version 2)") : Lang.t("image Nero (NRG version 1)"));
            List<long[]> cue = new ArrayList<long[]>();     // {track, index, lba}
            int session = 0;
            for (int guard = 0; guard < 4096 && pos + 8 <= len; guard++) {
                byte[] h = new byte[8];
                r.seek(pos);
                r.readFully(h);
                String id = Bin.latin1(h, 0, 4);
                long size = be32(h, 4);
                if (id.equals("END!")) break;
                if (size < 0 || pos + 8 + size > len) throw new IOException(Lang.t("image Nero endommagée (bloc ") + id + ")");
                byte[] b = new byte[(int) Math.min(size, 1 << 20)];
                r.readFully(b);
                if (id.equals("CUES") || id.equals("CUEX")) {
                    for (int p = 0; p + 8 <= b.length; p += 8) {
                        int track = bcd(b[p + 1] & 0xFF), index = bcd(b[p + 2] & 0xFF);
                        long lba = id.equals("CUEX") ? (int) be32(b, p + 4)
                                : ((b[p + 5] & 0xFF) * 60 + (b[p + 6] & 0xFF)) * 75 + (b[p + 7] & 0xFF) - 150;
                        if ((b[p + 1] & 0xFF) == 0xAA) track = 0xAA;
                        cue.add(new long[] { track, index, lba });
                    }
                } else if (id.equals("DAOI") || id.equals("DAOX")) {
                    session++;
                    boolean x = id.equals("DAOX");
                    int first = b[20] & 0xFF;
                    int entry = x ? 42 : 30;
                    for (int p = 22, n = 0; p + entry <= b.length; p += entry, n++) {
                        Track t = new Track();
                        t.number = first + n;
                        t.session = session;
                        t.file = f;
                        t.sectorSize = Bin.u8(b, p + 13) | Bin.u8(b, p + 12) << 8;
                        int mode = Bin.u8(b, p + 14);
                        long i0 = x ? be64(b, p + 18) : be32(b, p + 18);
                        long i1 = x ? be64(b, p + 26) : be32(b, p + 22);
                        long end = x ? be64(b, p + 34) : be32(b, p + 26);
                        t.audio = mode == 0x07 || mode == 0x10;
                        t.fileOffset = i1;
                        t.sectors = t.sectorSize > 0 ? (end - i1) / t.sectorSize : 0;
                        t.startLba = Long.MIN_VALUE;
                        if (i0 < 0 || i1 < i0 || end < i1) throw new IOException(Lang.t("image Nero endommagée (piste ") + t.number + ")");
                        d.tracks.add(t);
                    }
                } else if (id.equals("ETNF") || id.equals("ETN2")) {
                    session++;
                    boolean x = id.equals("ETN2");
                    int entry = x ? 32 : 20;
                    for (int p = 0; p + entry <= b.length; p += entry) {
                        Track t = new Track();
                        t.number = d.tracks.size() + 1;
                        t.session = session;
                        t.file = f;
                        long off = x ? be64(b, p) : be32(b, p), length = x ? be64(b, p + 8) : be32(b, p + 4);
                        int mode = (int) be32(b, p + (x ? 16 : 8));
                        t.startLba = be32(b, p + (x ? 20 : 12));
                        t.sectorSize = taoSectorSize(mode);
                        t.audio = mode == 7 || mode == 0x10;
                        t.fileOffset = off;
                        t.sectors = length / t.sectorSize;
                        d.tracks.add(t);
                    }
                }
                pos += 8 + size;
            }
            if (d.tracks.isEmpty()) throw new IOException(Lang.t("image Nero sans piste lisible"));
            // Sector numbers: from the CUE table if there is one, otherwise by chaining the tracks.
            Map<Integer, Long> index1 = new HashMap<Integer, Long>();
            for (long[] c : cue) if (c[1] == 1 && c[0] > 0 && c[0] < 100) index1.put((int) c[0], c[2]);
            long next = 0;
            for (Track t : d.tracks) {
                if (t.startLba == Long.MIN_VALUE) t.startLba = index1.containsKey(t.number) ? index1.get(t.number) : next;
                next = t.startLba + t.sectors;
            }
            return d;
        } finally {
            r.close();
        }
    }

    private static int taoSectorSize(int mode) {
        switch (mode) {
            case 0: case 2: return 2048;
            case 3: return 2336;
            case 0x0F: case 0x10: case 0x11: return 2448;
            default: return 2352;
        }
    }

    private static final Pattern CUE_FILE = Pattern.compile("^\\s*FILE\\s+(?:\"([^\"]+)\"|(\\S+))\\s*(\\S*)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CUE_TRACK = Pattern.compile("^\\s*TRACK\\s+(\\d+)\\s+(\\S+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CUE_INDEX = Pattern.compile("^\\s*INDEX\\s+(\\d+)\\s+(\\d+):(\\d+):(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CUE_GAP = Pattern.compile("^\\s*(PREGAP|POSTGAP)\\s+(\\d+):(\\d+):(\\d+)\\s*$", Pattern.CASE_INSENSITIVE);

    /**
     * A CUE file: text that describes the tracks of one or more BIN files. Each INDEX gives a position in minutes,
     * seconds and sectors (75 per second) from the start of the BIN file.
     */
    private static OpticalDisc cue(File f) throws IOException {
        String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.ISO_8859_1);
        OpticalDisc d = new OpticalDisc(f, Lang.t("image BIN/CUE"));
        File bin = null;
        long fileBase = 0;          // sector number of the start of the current BIN file
        long gaps = 0;              // PREGAP sectors absent from the files
        Track cur = null;
        long curIndexFrame = -1;    // position of the track's first INDEX in the file, in sectors
        long fileByte = 0;          // byte position of that first INDEX
        List<long[]> firstIndex = new ArrayList<long[]>();   // {track, sector of the first index in its file}
        Map<Track, Long> fileStart = new HashMap<Track, Long>();
        for (String line : text.split("\\r?\\n")) {
            Matcher m;
            if ((m = CUE_FILE.matcher(line)).matches()) {
                String n = m.group(1) != null ? m.group(1) : m.group(2);
                File nb = new File(n);
                if (!nb.isAbsolute()) nb = new File(f.getParentFile(), n);
                if (!nb.isFile()) nb = new File(f.getParentFile(), new File(n).getName());
                if (!nb.isFile()) throw new IOException(Lang.t("fichier introuvable, cité par le CUE : ") + n);
                if (bin != null) fileBase += sectorsOfFile(d, bin);
                bin = nb;
                cur = null;
            } else if ((m = CUE_TRACK.matcher(line)).matches()) {
                if (bin == null) throw new IOException(Lang.t("CUE : piste avant tout fichier"));
                cur = new Track();
                cur.number = Integer.parseInt(m.group(1));
                cur.session = 1;
                cur.file = bin;
                String type = m.group(2).toUpperCase(Locale.ROOT);
                cur.audio = type.equals("AUDIO");
                if (type.startsWith("MODE1/2048")) cur.sectorSize = 2048;
                else if (type.startsWith("MODE2/2336")) cur.sectorSize = 2336;
                else if (type.endsWith("/2048")) cur.sectorSize = 2048;
                else cur.sectorSize = 2352;
                cur.startLba = Long.MIN_VALUE;
                d.tracks.add(cur);
            } else if ((m = CUE_GAP.matcher(line)).matches() && cur != null) {
                if (m.group(1).equalsIgnoreCase("PREGAP")) gaps += msf(m);
            } else if ((m = CUE_INDEX.matcher(line)).matches() && cur != null) {
                int idx = Integer.parseInt(m.group(1));
                long frame = msf(m, 2);
                if (!fileStart.containsKey(cur)) fileStart.put(cur, frame);
                if (idx == 1) {
                    cur.startLba = fileBase + frame + gaps;
                    cur.fileOffset = frame;     // in sectors, converted below
                }
            }
        }
        if (d.tracks.isEmpty()) throw new IOException(Lang.t("CUE sans piste"));
        // Byte positions: tracks of the same file follow one another, each with its own sector size.
        File curFile = null;
        long bytePos = 0, framePos = 0;
        for (int i = 0; i < d.tracks.size(); i++) {
            Track t = d.tracks.get(i);
            if (t.file != curFile) {
                curFile = t.file;
                bytePos = 0;
                framePos = 0;
            }
            long first = fileStart.containsKey(t) ? fileStart.get(t) : t.fileOffset;
            bytePos += (first - framePos) * (i > 0 && d.tracks.get(i - 1).file == t.file ? d.tracks.get(i - 1).sectorSize : t.sectorSize);
            framePos = first;
            long i1 = t.fileOffset;
            t.fileOffset = bytePos + (i1 - first) * t.sectorSize;
            Track nx = i + 1 < d.tracks.size() ? d.tracks.get(i + 1) : null;
            long endFrame;
            if (nx != null && nx.file == t.file) endFrame = fileStart.containsKey(nx) ? fileStart.get(nx) : nx.fileOffset;
            else endFrame = first + (t.file.length() - bytePos) / t.sectorSize;
            t.sectors = Math.max(0, endFrame - i1);
            if (t.startLba == Long.MIN_VALUE) throw new IOException(Lang.t("CUE : piste ") + t.number + Lang.t(" sans INDEX 01"));
        }
        // By convention sector 0 of the disc is INDEX 01 of the first track.
        long shift = d.tracks.get(0).startLba;
        for (Track t : d.tracks) t.startLba -= shift;
        return d;
    }

    private static long sectorsOfFile(OpticalDisc d, File bin) {
        int size = 2352;
        for (Track t : d.tracks) if (t.file == bin) size = t.sectorSize;
        return bin.length() / size;
    }

    private static long msf(Matcher m) { return msf(m, 2); }

    private static long msf(Matcher m, int g) {
        return (Long.parseLong(m.group(g)) * 60 + Long.parseLong(m.group(g + 1))) * 75 + Long.parseLong(m.group(g + 2));
    }

    /**
     * A file with no description: an ISO image (2048-byte sectors, "CD001" signature or UDF at sector 16) or a
     * raw CD image (2352-byte sectors starting with the sync 00 FF...FF 00).
     */
    private static OpticalDisc raw(File f) throws IOException {
        RandomAccessFile r = new RandomAccessFile(f, "r");
        try {
            long len = r.length();
            if (len < 17 * 2048L) return null;
            byte[] s = new byte[16];
            r.seek(0);
            r.readFully(s);
            if (Arrays.equals(Arrays.copyOf(s, 12), SYNC)) {
                for (int size : new int[] { 2352, 2448 }) {
                    if (len < 17L * size) continue;
                    byte[] v = new byte[8];
                    int mode = s[15];
                    int off = mode == 2 ? 24 : 16;
                    r.seek(16L * size + off);
                    r.readFully(v);
                    if (!vrs(v)) continue;
                    OpticalDisc d = new OpticalDisc(f, Lang.t("image brute de CD (secteurs de ") + size + Lang.t(" octets)"));
                    Track t = new Track();
                    t.number = 1;
                    t.session = 1;
                    t.file = f;
                    t.sectorSize = size;
                    t.sectors = len / size;
                    d.tracks.add(t);
                    return d;
                }
                return null;
            }
            byte[] v = new byte[8];
            r.seek(16L * 2048);
            r.readFully(v);
            if (!vrs(v)) return null;
            OpticalDisc d = new OpticalDisc(f, Lang.t("image ISO"));
            Track t = new Track();
            t.number = 1;
            t.session = 1;
            t.file = f;
            t.sectorSize = 2048;
            t.sectors = len / 2048;
            d.tracks.add(t);
            return d;
        } finally {
            r.close();
        }
    }

    /** An ISO 9660 (CD001) or UDF (BEA01, NSR02, NSR03) volume descriptor at the start of a sector. */
    private static boolean vrs(byte[] v) {
        String id = Bin.latin1(v, 1, 5);
        return id.equals("CD001") || id.equals("BEA01") || id.equals("NSR02") || id.equals("NSR03");
    }

    // ---------------------------------------------------------------- view as 2048-byte sectors

    private void build() throws IOException {
        Map<File, RandomAccessFile> files = new HashMap<File, RandomAccessFile>();
        for (Track t : tracks) {
            if (!files.containsKey(t.file)) {
                RandomAccessFile r = new RandomAccessFile(t.file, "r");
                files.put(t.file, r);
                opened.add(r);
            }
            if (t.sectors <= 0) continue;
            if (t.audio) continue;
            // Cooked size (2048): the data fills the whole sector. 2336: mode 2 without sync or
            // header, the data follows the 8-byte sub-header. Raw (2352, 2448 with a sub-channel):
            // the mode is written in the sector header.
            if (t.sectorSize == 2048) {
                t.dataOffset = 0;
            } else if (t.sectorSize == 2336) {
                t.dataOffset = 8;
                t.mode = 2;
            } else {
                byte[] h = new byte[16];
                RandomAccessFile r = files.get(t.file);
                r.seek(t.fileOffset);
                r.readFully(h);
                if (!Arrays.equals(Arrays.copyOf(h, 12), SYNC)) {
                    t.audio = true;     // no sync: an audio track wrongly announced
                    continue;
                }
                t.mode = h[15];
                t.dataOffset = t.mode == 2 ? 24 : 16;
            }
        }
        image = new LbaImage(this, files);
    }

    /** Closes the open files. */
    void close() throws IOException {
        for (RandomAccessFile r : opened) r.close();
    }

    /** Reads a track's raw bytes (whole sectors), for audio tracks. */
    void readRaw(Track t, long pos, byte[] buf, int off, int len) throws IOException {
        RandomAccessFile r = ((LbaImage) image).files.get(t.file);
        synchronized (r) {
            long n = Math.max(0, Math.min(len, t.sectors * t.sectorSize - pos));
            if (n > 0) {
                r.seek(t.fileOffset + pos);
                r.readFully(buf, off, (int) n);
            }
            Arrays.fill(buf, off + (int) n, off + len, (byte) 0);
        }
    }

    private static final class LbaImage extends DiskImage {
        private final OpticalDisc disc;
        final Map<File, RandomAccessFile> files;
        private final long size;

        LbaImage(OpticalDisc disc, Map<File, RandomAccessFile> files) {
            this.disc = disc;
            this.files = files;
            long end = 0;
            for (Track t : disc.tracks) if (!t.audio) end = Math.max(end, t.startLba + t.sectors);
            size = Math.max(0, end) * SECTOR;
        }

        @Override public long size() { return size; }

        @Override public String description() { return disc.file.getName() + " (" + disc.format + ")"; }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                long lba = Math.floorDiv(pos, (long) SECTOR);
                int o = (int) Math.floorMod(pos, (long) SECTOR), n = Math.min(len, SECTOR - o);
                Track hit = null;
                for (Track t : disc.tracks) {
                    if (!t.audio && lba >= t.startLba && lba < t.startLba + t.sectors) {
                        hit = t;
                        break;
                    }
                }
                if (hit == null) {
                    Arrays.fill(buf, off, off + n, (byte) 0);
                } else {
                    // Consecutive sectors of a cooked track: read in one go.
                    if (hit.sectorSize == SECTOR) n = (int) Math.min(len, (hit.startLba + hit.sectors) * SECTOR - pos);
                    RandomAccessFile r = files.get(hit.file);
                    synchronized (r) {
                        r.seek(hit.fileOffset + (lba - hit.startLba) * hit.sectorSize + hit.dataOffset + o);
                        r.readFully(buf, off, n);
                    }
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() throws IOException { disc.close(); }
    }

    // ---------------------------------------------------------------- helpers

    private static long be32(byte[] b, int o) {
        return (long) (b[o] & 0xFF) << 24 | (b[o + 1] & 0xFF) << 16 | (b[o + 2] & 0xFF) << 8 | (b[o + 3] & 0xFF);
    }

    private static long be64(byte[] b, int o) { return be32(b, o) << 32 | be32(b, o + 4); }

    private static int bcd(int v) { return (v >> 4) * 10 + (v & 15); }
}

package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Deleted-file search ("carving"), like PhotoRec: the free areas are read sector by sector, the start of a file
 * is recognized by its signature (JPEG, PNG, PDF, ZIP...), then its end is found by following its structure (JPEG
 * segments, PNG chunks, ZIP central directory, MP4 boxes...). The file must be in one piece on the disk, which is
 * the most common case.
 */
final class Carver {
    private static final int SECTOR = 512;

    /** Families offered in the search window. */
    static final String[][] FAMILIES = {
            { "images", Lang.t("Images : JPEG, PNG, GIF, BMP, TIFF, WebP, HEIC, SVG, Photoshop (PSD, PSB)") },
            { "raw", Lang.t("Photos RAW : CR2, CR3, NEF, ARW, DNG, ORF, RW2, RAF, PEF, SRW") },
            { "documents", Lang.t("Documents : PDF, Word, Excel, PowerPoint, OpenDocument, Pages, Numbers, Keynote, RTF, EPUB, Outlook, Visio") },
            { "cad", Lang.t("Plans, CAO et 3D : AutoCAD (DWG), Revit (RVT, RFA), 3MF, STL, OBJ") },
            { "archives", Lang.t("Archives : ZIP, RAR, 7z, TAR, GZIP, JAR, APK") },
            { "programs", Lang.t("Programmes : EXE, DLL, SYS (Windows), sources et classes Java") },
            { "diskimages", Lang.t("Images de disque : ISO, DMG, VMDK, VDI, VHD, VHDX, QCOW2, E01, IMG") },
            { "media", Lang.t("Son et vidéo : MP3, WAV, OGG, WMA, MP4, MOV, AVI, MKV, WebM, WMV") },
            { "databases", Lang.t("Bases de données SQLite") } };

    /** Bytes read past the examined sector, for signatures placed far from the start (ISO: 32 KB). */
    private static final int LOOK = 128 << 10;
    private static final boolean DEBUG = Boolean.getBoolean("diskimage.debug");

    /** Analysis of a candidate file given up: too long, or the search was stopped. */
    static final class Abandon extends IOException {
        private static final long serialVersionUID = 1L;
        final boolean cancelled;

        Abandon(boolean cancelled) {
            super(cancelled ? Lang.t("arrêté") : Lang.t("trop long"));
            this.cancelled = cancelled;
        }
    }

    /** Maximum read to analyze a single candidate (a real file is measured by reading far less). */
    private static final long CANDIDATE_BUDGET = 1L << 30;
    /** What the search is examining right now ("ZIP at 56.1 MB"), for the progress window. */
    volatile String activity;
    private Progress progress;
    private long reportDone, reportTotal, lastPing;
    /** Pieces of 64 KB that could not be read during the last scan (damaged sectors). */
    int unreadable;

    /** An area to scan: image, start and length in bytes. */
    static final class Zone {
        final DiskImage img;
        final long start, length;

        Zone(DiskImage img, long start, long length) {
            this.img = img;
            this.start = start;
            this.length = length;
        }
    }

    /** A recovered file. */
    static final class Found {
        final DiskImage img;
        final long offset, size;
        final String ext;

        Found(DiskImage img, long offset, long size, String ext) {
            this.img = img;
            this.offset = offset;
            this.size = size;
            this.ext = ext;
        }

        String name() { return String.format("f%010d.%s", offset / SECTOR, ext); }
    }

    interface Progress {
        void update(long done, long total, int found);

        boolean cancelled();
    }

    private final Set<String> families;
    private final List<Found> found = new ArrayList<Found>();

    Carver(Set<String> families) { this.families = new HashSet<String>(families); }

    List<Found> results() { return found; }

    /** Scans the areas; can be interrupted (the files already found are kept). */
    void scan(List<Zone> zones, Progress p) throws IOException {
        unreadable = 0;
        long total = 0;
        for (Zone z : zones) total += z.length;
        progress = p;
        reportTotal = total;
        final int main = 4 << 20;
        byte[] buf = new byte[main + LOOK];
        boolean dmg = families.contains("diskimages");
        java.util.Map<DiskImage, Src> sources = new java.util.IdentityHashMap<DiskImage, Src>();
        ReadAhead ahead = new ReadAhead();
        try {
            scan(zones, p, total, main, buf, dmg, sources, ahead);
        } finally {
            ahead.close();
        }
        if (p != null && !p.cancelled()) p.update(total, total, found.size());
    }

    private void scan(List<Zone> zones, Progress p, long total, int main, byte[] buf, boolean dmg, java.util.Map<DiskImage, Src> sources,
            ReadAhead ahead) throws IOException {
        long done = 0, lastReport = 0;
        for (Zone z : zones) {
            Src src = sources.get(z.img);
            if (src == null) sources.put(z.img, src = new Src(z.img, this));
            long pos = (z.start + SECTOR - 1) / SECTOR * SECTOR, end = Math.min(z.start + z.length, z.img.size());
            long skipTo = pos;
            while (pos < end) {
                if (p != null && p.cancelled()) return;
                int n = (int) Math.min(main, end - pos);
                int look = (int) Math.max(0, Math.min(LOOK, z.img.size() - (pos + n)));
                unreadable += ahead.read(z.img, pos, buf, n + look, n, end);
                java.util.Arrays.fill(buf, n + look, n + LOOK, (byte) 0);
                if (dmg) koly(z.img, src, buf, n, pos);
                for (int o = 0; o < n; o += SECTOR) {
                    long at = pos + o;
                    if (at < skipTo) continue;
                    String type = signature(buf, o);
                    if (type == null) continue;
                    long size;
                    String ext;
                    reportDone = done + o;
                    activity = type.toUpperCase(Locale.ROOT) + Lang.t(" à ") + Bin.size(at);
                    try {
                        String[] r = new String[1];
                        src.budget = CANDIDATE_BUDGET;
                        size = measure(src, at, type, r);
                        ext = r[0];
                    } catch (Abandon e) {
                        activity = null;
                        if (e.cancelled) return;
                        size = -1;
                        ext = null;
                    } catch (IOException | RuntimeException e) {
                        size = -1;
                        ext = null;
                    }
                    activity = null;
                    if (DEBUG) System.err.println("candidat " + type + Lang.t(" au secteur ") + at / SECTOR + Lang.t(" : ") + size + " " + ext);
                    if (size <= 0 || ext == null || at + size > z.img.size()) continue;
                    // A disk image must fit entirely inside the free area: otherwise it is a leftover partition table.
                    if (type.endsWith("img") && at + size > z.start + z.length) continue;
                    found.add(new Found(z.img, at, size, ext));
                    // A raw disk image is kept, but the files it contains are searched for too.
                    if (!ext.equals("img")) skipTo = at + (size + SECTOR - 1) / SECTOR * SECTOR;
                }
                pos += n;
                done += n;
                // Inside a large file that was just found, there is nothing left to look for: go straight to its end.
                if (Math.min(skipTo, end) - pos > main) {
                    long jump = (Math.min(skipTo, end) - pos) / SECTOR * SECTOR;
                    pos += jump;
                    done += jump;
                }
                if (p != null && done - lastReport > (16 << 20)) {
                    p.update(done, total, found.size());
                    lastReport = done;
                }
            }
        }
    }

    /**
     * Apple disk images (DMG): they have no signature at the start, but end with a "koly" block that gives the
     * position of each part. The start is therefore found working back from the end; it must fall on a sector
     * boundary.
     */
    private void koly(DiskImage img, Src src, byte[] b, int n, long pos) {
        for (int i = 0; i < n; i++) {
            if (b[i] != 'k' || b[i + 1] != 'o' || b[i + 2] != 'l' || b[i + 3] != 'y') continue;
            if (Bin.be32(b, i + 4) != 4 || Bin.be32(b, i + 8) != 512) continue;
            long dataEnd = Bin.be64(b, i + 24) + Bin.be64(b, i + 32), rsrcEnd = Bin.be64(b, i + 40) + Bin.be64(b, i + 48);
            long xmlOff = Bin.be64(b, i + 216), xmlLen = Bin.be64(b, i + 224), signEnd = Bin.be64(b, i + 296) + Bin.be64(b, i + 304);
            long body = Math.max(Math.max(dataEnd, rsrcEnd), Math.max(xmlOff + xmlLen, signEnd < (1L << 40) ? signEnd : 0));
            long start = pos + i - body;
            if (body <= 0 || body > (1L << 40) || start < 0 || start % SECTOR != 0) continue;
            try {
                src.budget = 1 << 20;
                if (xmlLen > 0 ? !src.str(start + xmlOff, 5).equals("<?xml") : Bin.be64(b, i + 48) == 0) continue;
            } catch (IOException e) {
                continue;
            }
            boolean dup = false;
            for (Found f : found) if (f.img == img && f.offset == start && f.ext.equals("dmg")) dup = true;
            if (!dup) found.add(new Found(img, start, body + 512, "dmg"));
        }
    }

    /** Called while analyzing a candidate: on-screen progress, stop requested. */
    void tick() throws Abandon {
        if (progress == null) return;
        long now = System.currentTimeMillis();
        if (now - lastPing < 400) return;
        lastPing = now;
        if (progress.cancelled()) throw new Abandon(true);
        progress.update(reportDone, reportTotal, found.size());
    }

    // ---------------------------------------------------------------- signatures

    private static boolean at(byte[] b, int o, int... sig) {
        for (int i = 0; i < sig.length; i++) if (sig[i] >= 0 && (b[o + i] & 0xFF) != sig[i]) return false;
        return true;
    }

    private static boolean ascii(byte[] b, int o, String s) {
        for (int i = 0; i < s.length(); i++) if (b[o + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    /** Likely type of a file that would start at b[o] (start of a sector), or null. */
    private static Carver anyType;

    /** True when this sector looks like the start of a file of a known type. */
    static synchronized boolean known(byte[] sector) {
        if (anyType == null) {
            java.util.Set<String> all = new java.util.HashSet<String>();
            for (String[] f : FAMILIES) all.add(f[0]);
            anyType = new Carver(all);
        }
        try {
            return anyType.signature(java.util.Arrays.copyOf(sector, sector.length + LOOK), 0) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private String signature(byte[] b, int o) {
        boolean img = families.contains("images"), doc = families.contains("documents"), arc = families.contains("archives"),
                med = families.contains("media"), db = families.contains("databases"), raw = families.contains("raw"),
                cad = families.contains("cad");
        String more = CarverMore.early(b, o, families);
        if (more != null) return more;
        int b0 = b[o] & 0xFF;
        if (b0 == 0 && b[o + 4] != 'f') return null;
        if (img && at(b, o, 0xFF, 0xD8, 0xFF)) {
            int m = b[o + 3] & 0xFF;
            if ((m >= 0xE0 && m <= 0xEF) || m == 0xDB || m == 0xC0 || m == 0xC4 || m == 0xFE) return "jpg";
        }
        if (img && at(b, o, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) return "png";
        if (img && (ascii(b, o, "GIF87a") || ascii(b, o, "GIF89a"))) return "gif";
        if (img && ascii(b, o, "BM")) {
            long size = Bin.u32(b, o + 2), off = Bin.u32(b, o + 10), dib = Bin.u32(b, o + 14);
            if (size >= 30 && size < (256L << 20) && Bin.u32(b, o + 6) == 0 && off >= 26 && off < 4096
                    && (dib == 12 || dib == 40 || dib == 52 || dib == 56 || dib == 108 || dib == 124)) return "bmp";
        }
        if (doc && ascii(b, o, "%PDF-")) return "pdf";
        if ((doc || arc || cad) && at(b, o, 'P', 'K', 3, 4)) return "zip";
        if ((doc || cad) && at(b, o, 0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1)) return "ole";
        if ((img || raw) && (at(b, o, 'I', 'I', 0x2A, 0) || at(b, o, 'M', 'M', 0, 0x2A) || at(b, o, 'I', 'I', 'R', 'O')
                || at(b, o, 'I', 'I', 'R', 'S') || at(b, o, 'M', 'M', 'O', 'R') || at(b, o, 'I', 'I', 'U', 0))) {
            long ifd = b[o] == 'I' ? Bin.u32(b, o + 4) : Bin.be32(b, o + 4);
            if (ifd >= 8 && ifd < (256L << 20)) return "tiff";
        }
        if (raw && ascii(b, o, "FUJIFILMCCD-RAW ")) return "raf";
        if (img && ascii(b, o, "8BPS") && b[o + 4] == 0 && (b[o + 5] == 1 || b[o + 5] == 2)) return "psd";
        if (cad && ascii(b, o, "AC10") && b[o + 4] >= '0' && b[o + 4] <= '3' && b[o + 5] >= '0' && b[o + 5] <= '9') return "dwg";
        if (doc && ascii(b, o, "{\\rtf")) return "rtf";
        if (doc && ascii(b, o, "!BDN") && ascii(b, o + 8, "SM")) return "pst";
        if (med && at(b, o, 0x1A, 0x45, 0xDF, 0xA3)) return "mkv";
        if (med && ascii(b, o, "OggS") && b[o + 4] == 0 && (b[o + 5] & 2) != 0) return "ogg";
        if (med && at(b, o, 0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11, 0xA6, 0xD9, 0x00, 0xAA, 0x00, 0x62, 0xCE, 0x6C)) return "asf";
        if (ascii(b, o, "RIFF")) {
            if (med && (ascii(b, o + 8, "WAVE") || ascii(b, o + 8, "AVI "))) return "riff";
            if (img && ascii(b, o + 8, "WEBP")) return "riff";
        }
        if ((med || img || raw) && ascii(b, o + 4, "ftyp")) {
            long box = Bin.be32(b, o);
            if (box >= 12 && box <= 512) return "mp4";
        }
        if (med && ascii(b, o, "ID3") && (b[o + 3] >= 2 && b[o + 3] <= 4) && (b[o + 6] & 0x80) == 0) return "mp3";
        if (db && ascii(b, o, "SQLite format 3")) return "sqlite";
        if (arc && at(b, o, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return "7z";
        if (arc && at(b, o, 0x1F, 0x8B, 0x08) && (b[o + 3] & 0xE0) == 0) return "gz";
        return CarverMore.late(b, o, families);
    }

    // ---------------------------------------------------------------- end of files

    /** Size of the file that starts at p, -1 if the structure is not valid; r[0] receives the extension. */
    private long measure(Src s, long p, String type, String[] r) throws IOException {
        switch (type) {
            case "jpg":
                r[0] = "jpg";
                return jpeg(s, p);
            case "png":
                r[0] = "png";
                return png(s, p);
            case "gif":
                r[0] = "gif";
                return gif(s, p);
            case "bmp":
                r[0] = "bmp";
                return s.u32(p + 2);
            case "pdf":
                r[0] = "pdf";
                return pdf(s, p);
            case "zip":
                return zip(s, p, r);
            case "ole":
                return ole(s, p, r);
            case "riff": {
                String t = s.str(p + 8, 4);
                r[0] = t.equals("WAVE") ? "wav" : t.equals("WEBP") ? "webp" : "avi";
                if (r[0].equals("webp") ? !families.contains("images") : !families.contains("media")) return -1;
                long size = s.u32(p + 4) + 8;
                return size > 16 ? size : -1;
            }
            case "mp4":
                return mp4(s, p, r);
            case "mp3":
                r[0] = "mp3";
                return mp3(s, p);
            case "sqlite": {
                r[0] = "sqlite";
                int page = s.u16be(p + 16);
                long pageSize = page == 1 ? 65536 : page, pages = s.be32(p + 28);
                if (pageSize < 512 || Long.bitCount(pageSize) != 1 || pages == 0) return -1;
                return pageSize * pages;
            }
            case "7z": {
                r[0] = "7z";
                long off = s.u64(p + 12), len = s.u64(p + 20);
                if (off < 0 || len <= 0 || off > (1L << 40) || len > (1L << 32)) return -1;
                return 32 + off + len;
            }
            case "gz":
                r[0] = "gz";
                return gzip(s, p);
            case "tiff":
                return tiff(s, p, r);
            case "raf": {
                r[0] = "raf";
                long end = 0;
                for (int k = 84; k <= 100; k += 8) end = Math.max(end, s.be32(p + k) + s.be32(p + k + 4));
                return end > 160 && end < (1L << 31) ? end : -1;
            }
            case "psd":
                r[0] = s.u8(p + 5) == 2 ? "psb" : "psd";
                return psd(s, p);
            case "dwg":
                r[0] = "dwg";
                return dwg(s, p);
            case "rtf":
                r[0] = "rtf";
                return rtf(s, p);
            case "pst": {
                r[0] = "pst";
                int ver = s.u16(p + 10);
                long size = ver >= 23 ? s.u64(p + 0xB8) : s.u32(p + 0xA8);
                return size >= 0x4400 && size < (100L << 30) ? size : -1;
            }
            case "mkv":
                return matroska(s, p, r);
            case "ogg":
                return ogg(s, p, r);
            case "asf":
                return asf(s, p, r);
            default:
                return CarverMore.measure(families, s, p, type, r);
        }
    }

    private static long jpeg(Src s, long p) throws IOException {
        long q = p + 2, max = p + (128L << 20);
        while (q < max) {
            if (s.u8(q) != 0xFF) return -1;
            int m = s.u8(q + 1);
            while (m == 0xFF) {
                q++;
                m = s.u8(q + 1);
            }
            if (m == 0xD9) return q + 2 - p;
            if (m == 0x01 || (m >= 0xD0 && m <= 0xD7)) {
                q += 2;
                continue;
            }
            int len = s.u16be(q + 2);
            if (len < 2) return -1;
            q += 2 + len;
            if (m == 0xDA) {
                // Compressed data: up to the next marker (FF followed by something other than 00 or RSTn).
                while (q < max) {
                    long f = s.indexOf((byte) 0xFF, q, Math.min(max, q + (1 << 20)));
                    if (f < 0) return -1;
                    int n = s.u8(f + 1);
                    if (n == 0 || (n >= 0xD0 && n <= 0xD7) || n == 0xFF) {
                        q = f + (n == 0xFF ? 1 : 2);
                        continue;
                    }
                    q = f;
                    break;
                }
            }
        }
        return -1;
    }

    private static long png(Src s, long p) throws IOException {
        long q = p + 8, max = p + (512L << 20);
        while (q < max) {
            long len = s.be32(q);
            String t = s.str(q + 4, 4);
            for (int i = 0; i < 4; i++) {
                char c = t.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return -1;
            }
            if (len > (256L << 20)) return -1;
            q += 12 + len;
            if (t.equals("IEND")) return q - p;
        }
        return -1;
    }

    private static long gif(Src s, long p) throws IOException {
        long q = p + 6;
        int flags = s.u8(q + 4);
        q += 7 + ((flags & 0x80) != 0 ? 3 * (1 << ((flags & 7) + 1)) : 0);
        long max = p + (128L << 20);
        while (q < max) {
            int b = s.u8(q);
            if (b == 0x3B) return q + 1 - p;
            if (b == 0x21) {
                q += 2;
            } else if (b == 0x2C) {
                int f = s.u8(q + 9);
                q += 10 + ((f & 0x80) != 0 ? 3 * (1 << ((f & 7) + 1)) : 0) + 1;
            } else {
                return -1;
            }
            int n;
            while ((n = s.u8(q)) != 0) {
                q += n + 1;
                if (q > max) return -1;
            }
            q++;
        }
        return -1;
    }

    private static long pdf(Src s, long p) throws IOException {
        // Linearized PDF: the exact length is in the /Linearized dictionary.
        String head = s.str(p, 1024);
        int lin = head.indexOf("/Linearized");
        if (lin >= 0) {
            int l = head.indexOf("/L ", lin);
            if (l > 0) {
                int e = l + 3;
                while (e < head.length() && Character.isDigit(head.charAt(e))) e++;
                try {
                    long len = Long.parseLong(head.substring(l + 3, e));
                    if (len > 64 && s.str(p + len - 16, 16).contains("EOF")) return len;
                } catch (NumberFormatException ignored) {
                    // length unreadable
                }
            }
        }
        // Otherwise: up to %%EOF. A revised PDF holds several: continue only if what follows immediately
        // is still PDF (a "12 0 obj" object or an "xref" table), not padding or another file.
        byte[] eof = "%%EOF".getBytes(StandardCharsets.ISO_8859_1);
        long end = -1, q = p, max = p + (1L << 30);
        while (q < max) {
            long f = s.find("eof", eof, q, Math.min(max, (end < 0 ? q : end) + (16L << 20)));
            if (f < 0) break;
            end = f + 5;
            if (end >= s.img.size()) break;
            int c = s.u8(end);
            if (c == '\r') {
                end++;
                if (s.u8(end) == '\n') end++;
            } else if (c == '\n') {
                end++;
            }
            int avail = (int) Math.min(24, s.img.size() - end);
            if (avail < 8) break;
            String next = s.str(end, avail);
            if (!next.matches("(?s)[\\r\\n ]*(\\d+ \\d+ obj|xref).*")) break;
            q = f + 5;
        }
        return end < 0 ? -1 : end - p;
    }

    /**
     * A ZIP archive (and recent Office documents, OpenDocument, JAR...): the entries are followed one by one (local
     * headers, central directory) up to the end of the directory. An archive with part of it overwritten is rejected
     * right away instead of being searched for further on.
     */
    private long zip(Src s, long p, String[] r) throws IOException {
        long q = p, max = p + (8L << 30), cd = -1, cdSize = 0;
        while (q < max) {
            long sig = s.u32(q);
            if (sig == 0x04034b50L) {
                int flags = s.u16(q + 6);
                long comp = s.u32(q + 18);
                long data = q + 30 + s.u16(q + 26) + s.u16(q + 28);
                int method = s.u16(q + 8);
                if (comp == 0xFFFFFFFFL && (flags & 8) == 0) {
                    // ZIP64: the size is in the 0x0001 extra field.
                    int nameLen = s.u16(q + 26), extraLen = s.u16(q + 28);
                    byte[] extra = s.read(q + 30 + nameLen, extraLen);
                    long real = -1;
                    for (int e = 0; e + 4 <= extra.length;) {
                        int id = Bin.u16(extra, e), len = Bin.u16(extra, e + 2);
                        if (id == 1 && len >= 16 && e + 20 <= extra.length) real = Bin.u64(extra, e + 12);
                        e += 4 + len;
                    }
                    if (real < 0 || real > (64L << 30)) return -1;
                    q = data + real;
                } else if ((flags & 8) != 0) {
                    // Size recorded after the data (a descriptor).
                    long endData;
                    if (method == 8) {
                        // Compressed data: it is decompressed to find its exact end; data that is not a real stream
                        // fails right away.
                        endData = inflateEnd(s, data, data + (4L << 30));
                        if (endData < 0) return -1;
                    } else {
                        endData = nextZipSignature(s, data, data + (64L << 20));
                        if (endData < 0) return -1;
                        if (s.u32(endData) != 0x08074b50L) {
                            q = endData;
                            continue;
                        }
                    }
                    if (s.u32(endData) == 0x08074b50L) {
                        long a16 = endData + 16, a24 = endData + 24;
                        q = isZipSignature(s, a16) ? a16 : isZipSignature(s, a24) ? a24 : -1;
                    } else {
                        long a12 = endData + 12, a20 = endData + 20;
                        q = isZipSignature(s, a12) ? a12 : isZipSignature(s, a20) ? a20 : -1;
                    }
                    if (q < 0) return -1;
                } else {
                    q = data + comp;
                }
            } else if (sig == 0x02014b50L) {
                if (cd < 0) cd = q;
                long next = q + 46 + s.u16(q + 28) + s.u16(q + 30) + s.u16(q + 32);
                cdSize += next - q;
                q = next;
            } else if (sig == 0x06064b50L) {
                q += 12 + s.u64(q + 4);
            } else if (sig == 0x07064b50L) {
                q += 20;
            } else if (sig == 0x06054b50L) {
                long size = q + 22 + s.u16(q + 20) - p;
                r[0] = zipKind(s, p, cd, cdSize);
                return r[0] == null ? -1 : size;
            } else if (sig == 0x08074b50L) {
                q += 16;
            } else {
                return -1;
            }
        }
        return -1;
    }

    private static boolean isZipSignature(Src s, long q) throws IOException {
        long sig = s.u32(q);
        return sig == 0x04034b50L || sig == 0x02014b50L || sig == 0x08074b50L || sig == 0x06054b50L || sig == 0x06064b50L;
    }

    /** End of a raw deflate stream that starts at from, or -1 if it is not valid. */
    private static long inflateEnd(Src s, long from, long max) throws IOException {
        Inflater inf = new Inflater(true);
        try {
            byte[] out = new byte[1 << 16];
            long at = from;
            while (!inf.finished()) {
                if (inf.needsInput()) {
                    if (at >= max) return -1;
                    byte[] in = s.read(at, 1 << 16);
                    inf.setInput(in);
                    at += in.length;
                }
                if (inf.inflate(out) == 0 && inf.needsDictionary()) return -1;
            }
            return at - inf.getRemaining();
        } catch (DataFormatException e) {
            return -1;
        } finally {
            inf.end();
        }
    }

    private static long nextZipSignature(Src s, long from, long to) throws IOException {
        byte[] pk = { 'P', 'K' };
        long q = from;
        while (q < to) {
            long f = s.find("pk", pk, q, to);
            if (f < 0) return -1;
            int a = s.u8(f + 2), b = s.u8(f + 3);
            if ((a == 7 && b == 8) || (a == 3 && b == 4) || (a == 1 && b == 2)) return f;
            q = f + 1;
        }
        return -1;
    }

    /** Type of a ZIP archive from its file names: docx, xlsx, pptx, odt, epub, jar, apk or zip. */
    private String zipKind(Src s, long p, long cd, long cdSize) throws IOException {
        int nameLen = s.u16(p + 26), extra = s.u16(p + 28);
        String first = s.str(p + 30, Math.min(nameLen, 200));
        String kind = "zip";
        if (first.equals("mimetype")) {
            String mime = s.str(p + 30 + nameLen + extra, 60);
            if (mime.startsWith("application/epub+zip")) kind = "epub";
            else if (mime.startsWith("application/vnd.oasis.opendocument.text")) kind = "odt";
            else if (mime.startsWith("application/vnd.oasis.opendocument.spreadsheet")) kind = "ods";
            else if (mime.startsWith("application/vnd.oasis.opendocument.presentation")) kind = "odp";
            else if (mime.startsWith("application/vnd.oasis.opendocument.graphics")) kind = "odg";
        } else if (cd >= 0 && cdSize > 0) {
            String names = s.str(cd, (int) Math.min(cdSize, 4 << 20));
            if (names.contains("word/document.xml")) kind = "docx";
            else if (names.contains("xl/workbook.xml")) kind = "xlsx";
            else if (names.contains("ppt/presentation.xml")) kind = "pptx";
            else if (names.contains("classes.dex") && names.contains("AndroidManifest.xml")) kind = "apk";
            else if (names.contains("META-INF/MANIFEST.MF")) kind = "jar";
            else {
                String k = CarverMore.zipKind(s, p, cd, cdSize, names);
                if (k != null) kind = k;
            }
        }
        boolean archive = kind.equals("zip") || kind.equals("jar") || kind.equals("apk");
        if (!families.contains(archive ? "archives" : kind.equals("3mf") ? "cad" : "documents")) return null;
        return kind;
    }

    /**
     * An OLE document (Word, Excel, PowerPoint 97-2003, Outlook, Visio, Revit...): the size comes from the highest
     * sector used in the allocation table, the type from the names in the directory.
     */
    private long ole(Src s, long p, String[] r) throws IOException {
        int shift = s.u16(p + 30);
        if (shift != 9 && shift != 12) return -1;
        final long ss = 1L << shift, fatSectors = s.u32(p + 44), dirStart = s.u32(p + 48);
        if (fatSectors == 0 || fatSectors > (1 << 20)) return -1;
        final List<Long> fat = new ArrayList<Long>();
        for (int i = 0; i < 109 && fat.size() < fatSectors; i++) fat.add(s.u32(p + 76 + 4 * i));
        long difat = s.u32(p + 68);
        int guard = 0;
        while (fat.size() < fatSectors && difat < 0xFFFFFFFAL && guard++ < 100000) {
            long at = p + ss + difat * ss;
            for (int i = 0; i < ss / 4 - 1 && fat.size() < fatSectors; i++) fat.add(s.u32(at + 4 * i));
            difat = s.u32(at + ss - 4);
        }
        long highest = -1, perSector = ss / 4;
        for (int k = fat.size() - 1; k >= 0 && highest < 0; k--) {
            long sec = fat.get(k);
            if (sec >= 0xFFFFFFFAL) continue;
            byte[] t = s.read(p + ss + sec * ss, (int) ss);
            for (int i = (int) perSector - 1; i >= 0; i--) {
                if (Bin.u32(t, 4 * i) != 0xFFFFFFFFL) {
                    highest = k * perSector + i;
                    break;
                }
            }
        }
        if (highest < 0) return -1;
        // Directory names (a sector chain followed through the allocation table).
        StringBuilder names = new StringBuilder("|");
        long sec = dirStart;
        for (int n = 0; n < 256 && sec < 0xFFFFFFFAL; n++) {
            byte[] d = s.read(p + ss + sec * ss, (int) ss);
            for (int e = 0; e + 128 <= d.length; e += 128) {
                int len = Bin.u16(d, e + 64);
                if (len >= 2 && len <= 64) names.append(new String(d, e, len - 2, StandardCharsets.UTF_16LE)).append('|');
            }
            int k = (int) (sec / perSector);
            if (k >= fat.size() || fat.get(k) >= 0xFFFFFFFAL) break;
            sec = s.u32(p + ss + fat.get(k) * ss + 4 * (sec % perSector));
        }
        String nm = names.toString();
        String ext = nm.contains("|WordDocument|") ? "doc" : nm.contains("|Workbook|") || nm.contains("|Book|") ? "xls"
                : nm.contains("|PowerPoint Document|") ? "ppt" : nm.contains("|BasicFileInfo|") ? "rvt"
                : nm.contains("|VisioDocument|") ? "vsd" : nm.contains("|Quill|") ? "pub" : nm.contains("__substg1.0_") ? "msg"
                : nm.contains("|Catalog|") && nm.contains("|1|") ? "db" : "ole";
        boolean isCad = ext.equals("rvt");
        if (isCad ? !families.contains("cad") : !families.contains("documents")) return -1;
        r[0] = ext;
        return (highest + 2) * ss;
    }

    // ---------------------------------------------------------------- photos, Photoshop, CAD

    private static int tiffTypeSize(int t) {
        switch (t) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: case 13: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    /** TIFF and RAW photos built on TIFF: the end is the farthest of the data named by the directories (IFDs). */
    private long tiff(Src s, long p, String[] r) throws IOException {
        final boolean le = s.u8(p) == 'I';
        int magic = le ? s.u16(p + 2) : s.u16be(p + 2);
        long first = le ? s.u32(p + 4) : s.be32(p + 4);
        long end = 8;
        String make = "";
        boolean dng = false;
        java.util.ArrayDeque<Long> todo = new java.util.ArrayDeque<Long>();
        Set<Long> seen = new HashSet<Long>();
        int valid = 0;
        todo.add(first);
        while (!todo.isEmpty() && seen.size() < 256) {
            long ifd = todo.poll();
            if (ifd < 8 || ifd > (2L << 30) || !seen.add(ifd)) continue;
            int n = le ? s.u16(p + ifd) : s.u16be(p + ifd);
            boolean isFirst = ifd == first;
            if (n == 0 || n > 2000) {
                if (isFirst) return -1;
                continue;
            }
            byte[] t = s.read(p + ifd + 2, n * 12 + 4);
            boolean bad = false;
            for (int i = 0; i < n && !bad; i++) {
                int type = le ? Bin.u16(t, i * 12 + 2) : Bin.u16be(t, i * 12 + 2);
                bad = type < 1 || type > 13;
            }
            if (bad) {
                if (isFirst) return -1;
                continue;
            }
            valid++;
            end = Math.max(end, ifd + 2 + n * 12 + 4);
            long[] strips = null, counts = null;
            long jpegOff = -1, jpegLen = 0, rawOffset = -1;
            for (int i = 0; i < n; i++) {
                int e = i * 12;
                int tag = le ? Bin.u16(t, e) : Bin.u16be(t, e), type = le ? Bin.u16(t, e + 2) : Bin.u16be(t, e + 2);
                long count = le ? Bin.u32(t, e + 4) : Bin.be32(t, e + 4);
                long value = le ? Bin.u32(t, e + 8) : Bin.be32(t, e + 8);
                int ts = tiffTypeSize(type);
                long bytes = count * ts;
                if (ts == 0 || count > (64L << 20)) continue;
                if (tag == 280 && magic == 0x55) {
                    rawOffset = value; // Panasonic: position of the raw data when StripOffsets is 0xFFFFFFFF
                    continue;
                }
                if (bytes > 4) end = Math.max(end, value + bytes);
                if (tag == 273 || tag == 324 || tag == 279 || tag == 325 || tag == 330) {
                    long[] v = new long[(int) Math.min(count, 1 << 20)];
                    if (bytes <= 4) {
                        for (int k = 0; k < v.length; k++) {
                            v[k] = ts == 2 ? (le ? Bin.u16(t, e + 8 + 2 * k) : Bin.u16be(t, e + 8 + 2 * k)) : value;
                        }
                    } else {
                        byte[] a = s.read(p + value, (int) Math.min(bytes, 8 << 20));
                        for (int k = 0; k < v.length && (k + 1) * ts <= a.length; k++) {
                            v[k] = ts == 2 ? (le ? Bin.u16(a, 2 * k) : Bin.u16be(a, 2 * k)) : (le ? Bin.u32(a, 4 * k) : Bin.be32(a, 4 * k));
                        }
                    }
                    if (tag == 273 || tag == 324) strips = v;
                    else if (tag == 279 || tag == 325) counts = v;
                    else for (long x : v) todo.add(x);
                } else if (tag == 513) {
                    jpegOff = value;
                } else if (tag == 514) {
                    jpegLen = value;
                } else if (tag == 34665 || tag == 34853 || tag == 40965) {
                    todo.add(value);
                } else if (tag == 271 && type == 2) {
                    make = new String(bytes <= 4 ? Arrays.copyOfRange(t, e + 8, e + 8 + (int) bytes) : s.read(p + value, (int) Math.min(bytes, 64)),
                            StandardCharsets.ISO_8859_1).trim().toUpperCase(Locale.ROOT);
                } else if (tag == 50706) {
                    dng = true;
                }
            }
            if (strips != null && counts != null) {
                for (int k = 0; k < Math.min(strips.length, counts.length); k++) {
                    long so = strips[k] == 0xFFFFFFFFL && rawOffset > 0 ? rawOffset : strips[k];
                    if (so != 0xFFFFFFFFL) end = Math.max(end, so + counts[k]);
                }
            }
            if (jpegOff > 0 && jpegLen > 0) end = Math.max(end, jpegOff + jpegLen);
            long next = le ? Bin.u32(t, n * 12) : Bin.be32(t, n * 12);
            if (next != 0) todo.add(next);
        }
        if (valid == 0 || end < 64 || end > (4L << 30)) return -1;
        String ext;
        if (magic == 0x4F52 || magic == 0x5352) ext = "orf";
        else if (magic == 0x55) ext = "rw2";
        else if (s.str(p + 8, 2).equals("CR")) ext = "cr2";
        else if (dng) ext = "dng";
        else if (make.startsWith("NIKON")) ext = "nef";
        else if (make.startsWith("SONY")) ext = "arw";
        else if (make.startsWith("PENTAX") || make.startsWith("RICOH")) ext = "pef";
        else if (make.startsWith("SAMSUNG")) ext = "srw";
        else if (make.startsWith("OLYMPUS")) ext = "orf";
        else ext = "tif";
        boolean isRaw = !ext.equals("tif");
        if (isRaw ? !families.contains("raw") : !families.contains("images")) return -1;
        r[0] = ext;
        return end;
    }

    /** Photoshop: header, then sections of known length, then the image (raw or RLE-compressed). */
    private static long psd(Src s, long p) throws IOException {
        boolean big = s.u8(p + 5) == 2;
        int channels = s.u16be(p + 12), depth = s.u16be(p + 22);
        long height = s.be32(p + 14), width = s.be32(p + 18);
        if (channels < 1 || channels > 56 || height < 1 || width < 1 || height > 300000 || width > 300000
                || (depth != 1 && depth != 8 && depth != 16 && depth != 32)) return -1;
        long q = p + 26;
        q += 4 + s.be32(q);
        q += 4 + s.be32(q);
        q += big ? 8 + s.be64(q) : 4 + s.be32(q);
        int comp = s.u16be(q);
        q += 2;
        long rows = channels * height;
        if (comp == 0) {
            q += rows * ((width * depth + 7) / 8);
        } else if (comp == 1) {
            int each = big ? 4 : 2;
            long sum = 0;
            for (long k = 0; k < rows;) {
                int n = (int) Math.min(rows - k, 1 << 18);
                byte[] c = s.read(q + k * each, n * each);
                for (int i = 0; i < n; i++) sum += big ? Bin.be32(c, 4 * i) : Bin.u16be(c, 2 * i);
                k += n;
            }
            q += rows * each + sum;
        } else {
            return -1;
        }
        return q - p;
    }

    /** AutoCAD DWG: a section table (R13 to 2000), or a copy of the encrypted header at the end of the file (2004 and later). */
    private static long dwg(Src s, long p) throws IOException {
        String v = s.str(p, 6);
        if (v.equals("AC1012") || v.equals("AC1014") || v.equals("AC1015")) {
            long n = s.u32(p + 0x15), end = 0;
            if (n < 1 || n > 16) return -1;
            for (int i = 0; i < n; i++) {
                long seek = s.u32(p + 0x19 + 9 * i + 1), size = s.u32(p + 0x19 + 9 * i + 5);
                end = Math.max(end, seek + size);
            }
            return end > 0x100 ? end : -1;
        }
        if (v.equals("AC1018") || v.equals("AC1024") || v.equals("AC1027") || v.equals("AC1032")) {
            byte[] h = s.read(p + 0x80, 0x6C);
            long seed = 1;
            for (int i = 0; i < h.length; i++) {
                seed = (seed * 0x343FDL + 0x269EC3L) & 0xFFFFFFFFL;
                h[i] ^= (byte) (seed >> 16);
            }
            if (!new String(h, 0, 11, StandardCharsets.ISO_8859_1).equals("AcFssFcAJMB")) return -1;
            long second = Bin.u64(h, 0x34);
            return second > 0x100 && second < (4L << 30) ? second + 0x6C : -1;
        }
        return -1;
    }

    /** RTF: up to the brace that closes the first one. */
    private static long rtf(Src s, long p) throws IOException {
        int depth = 0;
        long q = p, max = p + (64L << 20);
        while (q < max) {
            byte[] b = s.read(q, 1 << 16);
            for (int i = 0; i < b.length; i++) {
                byte c = b[i];
                if (c == '\\') {
                    i++;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    if (--depth == 0) return q + i + 1 - p;
                } else if (c == 0) {
                    return -1;
                }
            }
            q += b.length;
        }
        return -1;
    }

    // ---------------------------------------------------------------- Matroska, Ogg, ASF

    private static long[] vint(Src s, long q, boolean id) throws IOException {
        int b = s.u8(q), len = Integer.numberOfLeadingZeros(b) - 23;
        if (len < 1 || len > 8) return null;
        long v = id ? b : b & (0xFF >> len);
        boolean unknown = (b & (0xFF >> len)) == (0xFF >> len);
        for (int i = 1; i < len; i++) {
            int x = s.u8(q + i);
            v = (v << 8) | x;
            if (x != 0xFF) unknown = false;
        }
        return new long[] { v, len, unknown && !id ? 1 : 0 };
    }

    /** Matroska and WebM: an EBML header then a segment of known size. */
    private static long matroska(Src s, long p, String[] r) throws IOException {
        long[] id = vint(s, p, true), size = id == null ? null : vint(s, p + id[1], false);
        if (size == null || size[0] > 4096) return -1;
        long headerEnd = p + id[1] + size[1] + size[0];
        String doc = s.str(p, (int) (headerEnd - p));
        r[0] = doc.contains("webm") ? "webm" : "mkv";
        long[] sid = vint(s, headerEnd, true);
        if (sid == null || sid[0] != 0x18538067L) return -1;
        long[] ssize = vint(s, headerEnd + sid[1], false);
        if (ssize == null || ssize[2] == 1 || ssize[0] > (64L << 30)) return -1;
        return headerEnd + sid[1] + ssize[1] + ssize[0] - p;
    }

    /** Ogg: pages chained up to the end of all the streams. */
    private static long ogg(Src s, long p, String[] r) throws IOException {
        long q = p, max = p + (8L << 30);
        Set<Long> open = new HashSet<Long>();
        String codec = s.str(p + 28, 8);
        r[0] = codec.contains("theora") ? "ogv" : codec.startsWith("OpusHead") ? "opus" : "ogg";
        while (q < max) {
            if (!s.str(q, 4).equals("OggS")) break;
            int type = s.u8(q + 5), segs = s.u8(q + 26);
            long serial = s.u32(q + 14);
            if ((type & 2) != 0) open.add(serial);
            byte[] table = s.read(q + 27, segs);
            long len = 27 + segs;
            for (byte x : table) len += x & 0xFF;
            q += len;
            if ((type & 4) != 0) {
                open.remove(serial);
                if (open.isEmpty()) return q - p;
            }
        }
        return -1;
    }

    private static final byte[] ASF_FILE_PROPERTIES = { (byte) 0xA1, (byte) 0xDC, (byte) 0xAB, (byte) 0x8C, 0x47, (byte) 0xA9, (byte) 0xCF, 0x11,
            (byte) 0x8E, (byte) 0xE4, 0x00, (byte) 0xC0, 0x0C, 0x20, 0x53, 0x65 };
    private static final byte[] ASF_VIDEO = { (byte) 0xC0, (byte) 0xEF, 0x19, (byte) 0xBC, 0x4D, 0x5B, (byte) 0xCF, 0x11, (byte) 0xA8,
            (byte) 0xFD, 0x00, (byte) 0x80, 0x5F, 0x5C, 0x44, 0x2B };

    /** Windows Media (WMV, WMA): the file size is written in the header's "File Properties" object. */
    private static long asf(Src s, long p, String[] r) throws IOException {
        long headerSize = s.u64(p + 16);
        if (headerSize < 30 || headerSize > (16 << 20)) return -1;
        byte[] h = s.read(p, (int) headerSize);
        long fileSize = -1;
        boolean video = false;
        for (int i = 30; i + 16 <= h.length; i++) {
            if (h[i] == ASF_FILE_PROPERTIES[0] && Arrays.equals(Arrays.copyOfRange(h, i, i + 16), ASF_FILE_PROPERTIES) && i + 48 <= h.length)
                fileSize = Bin.u64(h, i + 40);
            if (h[i] == ASF_VIDEO[0] && Arrays.equals(Arrays.copyOfRange(h, i, i + 16), ASF_VIDEO)) video = true;
        }
        r[0] = video ? "wmv" : "wma";
        return fileSize > headerSize && fileSize < (64L << 30) ? fileSize : -1;
    }

    private static final String[] BOX_TYPES = { "ftyp", "moov", "mdat", "free", "skip", "wide", "uuid", "pdin", "moof", "mfra",
            "meta", "sidx", "styp", "pnot", "prfl", "junk", "PICT", "emsg", "prft", "iinf", "iloc", "idat" };

    private long mp4(Src s, long p, String[] r) throws IOException {
        String brand = s.str(p + 8, 4);
        boolean heic = brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("avif"), cr3 = brand.startsWith("crx");
        if (cr3 ? !families.contains("raw") : heic ? !families.contains("images") : !families.contains("media")) return -1;
        r[0] = cr3 ? "cr3" : heic ? (brand.startsWith("avif") ? "avif" : "heic") : brand.startsWith("qt") ? "mov" : brand.startsWith("M4A") ? "m4a"
                : brand.startsWith("3g") ? "3gp" : brand.startsWith("M4V") ? "m4v" : "mp4";
        long q = p, max = p + (64L << 30);
        boolean moov = false;
        while (q < max) {
            long size = s.be32(q);
            String t = s.str(q + 4, 4);
            if (!Arrays.asList(BOX_TYPES).contains(t)) break;
            if (size == 1) size = s.be64(q + 8);
            if (size < 8 || size > (64L << 30)) break;
            if (t.equals("moov") || t.equals("meta")) moov = true;
            q += size;
            if (q > s.img.size()) break;
        }
        return moov && q > p ? q - p : -1;
    }

    private static final int[][] BITRATES = {
            { 0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448 }, // MPEG1 layer I
            { 0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384 }, // MPEG1 layer II
            { 0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320 }, // MPEG1 layer III
            { 0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256 }, // MPEG2 layer I
            { 0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160 } }; // MPEG2 layers II and III
    private static final int[][] RATES = { { 11025, 12000, 8000 }, { 0, 0, 0 }, { 22050, 24000, 16000 }, { 44100, 48000, 32000 } };

    private static long mp3(Src s, long p) throws IOException {
        long q = p + 10 + ((s.u8(p + 6) & 0x7F) << 21 | (s.u8(p + 7) & 0x7F) << 14 | (s.u8(p + 8) & 0x7F) << 7 | (s.u8(p + 9) & 0x7F));
        if ((s.u8(p + 5) & 0x10) != 0) q += 10;
        long max = p + (512L << 20);
        int frames = 0;
        while (q < max) {
            int h = (int) s.be32(q);
            if ((h & 0xFFE00000) != 0xFFE00000) break;
            int ver = (h >> 19) & 3, layer = (h >> 17) & 3, br = (h >> 12) & 15, sr = (h >> 10) & 3, pad = (h >> 9) & 1;
            if (ver == 1 || layer == 0 || br == 0 || br == 15 || sr == 3) break;
            int rate = RATES[ver][sr];
            int table = ver == 3 ? 3 - layer : layer == 3 ? 3 : 4;
            int kbps = BITRATES[table][br];
            int len;
            if (layer == 3) len = (12 * kbps * 1000 / rate + pad) * 4;
            else if (layer == 1 && ver != 3) len = 72 * kbps * 1000 / rate + pad;
            else len = 144 * kbps * 1000 / rate + pad;
            if (len < 24) break;
            q += len;
            frames++;
        }
        if (frames < 8) return -1;
        if (s.str(q, 3).equals("TAG")) q += 128;
        return q - p;
    }

    private static long gzip(Src s, long p) throws IOException {
        int flags = s.u8(p + 3);
        long q = p + 10;
        if ((flags & 4) != 0) q += 2 + s.u16(q);
        if ((flags & 8) != 0) q = s.indexOf((byte) 0, q, q + 4096) + 1;
        if ((flags & 16) != 0) q = s.indexOf((byte) 0, q, q + 65536) + 1;
        if ((flags & 2) != 0) q += 2;
        if (q <= p) return -1;
        Inflater inf = new Inflater(true);
        try {
            byte[] out = new byte[1 << 16];
            long max = p + (1L << 30), at = q, total = 0;
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            while (!inf.finished()) {
                if (inf.needsInput()) {
                    if (at >= max) return -1;
                    byte[] in = s.read(at, 1 << 16);
                    inf.setInput(in);
                    at += in.length;
                }
                int n = inf.inflate(out);
                if (n == 0 && (inf.needsDictionary() || (inf.needsInput() && at >= max))) return -1;
                crc.update(out, 0, n);
                total += n;
            }
            long end = at - inf.getRemaining();
            // The last 8 bytes give the CRC and the size of the data: a fake file does not pass this check.
            if (s.u32(end) != crc.getValue() || s.u32(end + 4) != (total & 0xFFFFFFFFL) || total == 0) return -1;
            return end + 8 - p;
        } catch (DataFormatException e) {
            return -1;
        } finally {
            inf.end();
        }
    }

    // ---------------------------------------------------------------- reading

    /** Reads an image in 1 MB windows, to follow the structure of the files. */
    static final class Src {
        final DiskImage img;
        private final Carver owner;
        private final byte[] win = new byte[1 << 17];
        /** Last search of each pattern: { from, to, result }. Avoids re-reading the same areas for every candidate. */
        private final java.util.Map<String, long[]> searches = new java.util.HashMap<String, long[]>();

        /** Like indexOf, but remembers the last search of the same pattern. */
        long find(String key, byte[] pat, long from, long to) throws IOException {
            long[] last = searches.get(key);
            if (last != null && from >= last[0]) {
                if (last[2] >= from) return last[2] < to ? last[2] : -1;
                if (last[2] < 0 && to <= last[1]) return -1;
                if (last[2] < 0 && from < last[1]) {
                    long r = indexOf(pat, Math.max(from, last[1] - pat.length), to);
                    searches.put(key, new long[] { last[0], r < 0 ? to : r, r });
                    return r;
                }
            }
            long r = indexOf(pat, from, to);
            searches.put(key, new long[] { from, r < 0 ? Math.min(to, img.size()) : r, r });
            return r;
        }
        private long winPos = -1;
        long budget = Long.MAX_VALUE;

        Src(DiskImage img) { this(img, null); }

        Src(DiskImage img, Carver owner) {
            this.img = img;
            this.owner = owner;
        }

        private void spend(long n) throws IOException {
            budget -= n;
            if (budget < 0) throw new Abandon(false);
            if (owner != null) owner.tick();
        }

        private void load(long p) throws IOException {
            if (winPos >= 0 && p >= winPos && p < winPos + win.length) return;
            winPos = p / SECTOR * SECTOR;
            spend(win.length);
            img.read(winPos, win, 0, win.length);
        }

        int u8(long p) throws IOException {
            if (p < 0 || p >= img.size()) throw new IOException(Lang.t("fin du disque"));
            load(p);
            return win[(int) (p - winPos)] & 0xFF;
        }

        byte[] read(long p, int n) throws IOException {
            if (p < 0 || p >= img.size()) throw new IOException(Lang.t("fin du disque"));
            byte[] b = new byte[n];
            if (n <= win.length / 2) {
                load(p);
                if (p + n <= winPos + win.length) {
                    System.arraycopy(win, (int) (p - winPos), b, 0, n);
                    return b;
                }
            }
            spend(n);
            img.read(p, b, 0, n);
            return b;
        }

        int u16(long p) throws IOException { return u8(p) | u8(p + 1) << 8; }

        int u16be(long p) throws IOException { return u8(p) << 8 | u8(p + 1); }

        long u32(long p) throws IOException { return Bin.u32(read(p, 4), 0); }

        long be32(long p) throws IOException { return Bin.be32(read(p, 4), 0); }

        long u64(long p) throws IOException { return Bin.u64(read(p, 8), 0); }

        long be64(long p) throws IOException { return Bin.be64(read(p, 8), 0); }

        String str(long p, int n) throws IOException { return new String(read(p, n), StandardCharsets.ISO_8859_1); }

        long indexOf(byte v, long from, long to) throws IOException { return indexOf(new byte[] { v }, from, to); }

        /** First position of pat between from and to, or -1. */
        long indexOf(byte[] pat, long from, long to) throws IOException {
            to = Math.min(to, img.size());
            long p = from;
            while (p < to) {
                load(p);
                int start = (int) (p - winPos), lim = (int) Math.min(win.length, to - winPos);
                for (int i = start; i < lim; i++) {
                    if (win[i] != pat[0]) continue;
                    if (pat.length == 1) return winPos + i;
                    if (i + pat.length <= win.length) {
                        int k = 1;
                        while (k < pat.length && win[i + k] == pat[k]) k++;
                        if (k == pat.length) return winPos + i;
                    } else {
                        byte[] t = read(winPos + i, pat.length);
                        if (Arrays.equals(t, pat)) return winPos + i;
                        load(p);
                    }
                }
                p = winPos + lim;
                if (lim < win.length) break;
            }
            return -1;
        }
    }

    // ---------------------------------------------------------------- areas

    /** Areas to scan: free space of the known partitions, unreadable partitions and areas outside partitions. */
    static List<Zone> freeZones(Disk disk, List<String> notes) throws IOException {
        List<Zone> out = new ArrayList<Zone>();
        List<long[]> used = new ArrayList<long[]>();
        for (Volume v : disk.volumes) {
            if (v.fs instanceof CarvedFs) continue;
            used.add(new long[] { v.startByte, v.sizeBytes });
            if (v.fs == null) {
                if (v.kind != null && v.kind.toLowerCase(Locale.ROOT).startsWith("swap")) continue;
                out.add(new Zone(disk.image, v.startByte, v.sizeBytes));
                notes.add(v.name + Lang.t(" : partition illisible, parcourue en entier"));
                continue;
            }
            List<long[]> free = null;
            try {
                free = v.fs.freeExtents();
            } catch (IOException | RuntimeException e) {
                free = null;
            }
            if (free == null) {
                notes.add(v.name + " (" + v.kind + Lang.t(") : espace libre inconnu, partition non parcourue"));
                continue;
            }
            long n = 0;
            for (long[] r : free) {
                out.add(new Zone(v.fs.freeImage(), r[0], r[1]));
                n += r[1];
            }
            notes.add(v.name + " (" + v.kind + Lang.t(") : ") + Bin.size(n) + Lang.t(" d'espace libre"));
        }
        // Areas outside the partitions.
        used.sort((a, b) -> Long.compare(a[0], b[0]));
        long pos = 0, size = disk.image.size(), gaps = 0;
        for (long[] u : used) {
            if (u[0] > pos) {
                out.add(new Zone(disk.image, pos, u[0] - pos));
                gaps += u[0] - pos;
            }
            pos = Math.max(pos, u[0] + u[1]);
        }
        if (pos < size) {
            out.add(new Zone(disk.image, pos, size - pos));
            gaps += size - pos;
        }
        if (used.isEmpty()) notes.add(Lang.t("Aucune partition : le disque entier est parcouru"));
        else if (gaps > 0) notes.add(Bin.size(gaps) + Lang.t(" hors des partitions"));
        return out;
    }

    /** Free space of a single partition. */
    static List<Zone> volumeZones(Volume v) throws IOException {
        List<Zone> out = new ArrayList<Zone>();
        List<long[]> free = v.fs == null ? null : v.fs.freeExtents();
        if (free == null) return null;
        for (long[] r : free) out.add(new Zone(v.fs.freeImage(), r[0], r[1]));
        return out;
    }
}

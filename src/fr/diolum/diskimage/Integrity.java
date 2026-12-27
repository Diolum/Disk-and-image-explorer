package fr.diolum.diskimage;

import java.awt.image.Raster;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.event.IIOReadWarningListener;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;

/**
 * Tells whether a file is whole, by decoding it or by checking the sums it carries. It matters above all for recovered
 * files: their name and size say nothing about what another file wrote over them. Formats without any sum can only be
 * checked for their structure, and the answer says so.
 */
final class Integrity {
    private Integrity() { }

    enum Verdict { INTACT, PLAUSIBLE, UNKNOWN, DAMAGED }

    static final class Result {
        final Verdict verdict;
        final String why;

        Result(Verdict verdict, String why) {
            this.verdict = verdict;
            this.why = why;
        }
    }

    static String label(Verdict v) {
        switch (v) {
            case INTACT: return Lang.t("intact");
            case PLAUSIBLE: return Lang.t("structure correcte");
            case DAMAGED: return Lang.t("abîmé");
            default: return Lang.t("non vérifiable");
        }
    }

    /** The file is damaged, for this reason. */
    private static final class Broken extends IOException {
        private static final long serialVersionUID = 1L;

        Broken(String why) { super(why); }
    }

    private static Result intact(String why) { return new Result(Verdict.INTACT, why); }

    private static Result plausible(String why) { return new Result(Verdict.PLAUSIBLE, why); }

    /** A file read by position, through a few pieces kept in memory. */
    private static final class Data {
        private static final int PIECE = 1 << 18;
        final Volume v;
        final Entry e;
        /** The part looked at: all the file, or something stored in it. */
        private final long base;
        final long size;
        private final Extractor.Monitor m;
        private long at = -1, before = -1;
        private byte[] now, last;

        Data(Volume v, Entry e, Extractor.Monitor m) {
            this.v = v;
            this.e = e;
            this.m = m;
            base = 0;
            size = e.size;
        }

        Data(Data d, long from, long length) {
            v = d.v;
            e = d.e;
            m = d.m;
            base = d.base + from;
            size = length;
        }

        private byte[] piece(long i) throws IOException {
            if (i == at) return now;
            if (i == before) {
                byte[] t = now;
                now = last;
                last = t;
                before = at;
                at = i;
                return now;
            }
            if (m != null && m.cancelled()) throw new Extractor.Cancelled();
            last = now;
            before = at;
            now = v.read(e, base + i * PIECE, (int) Math.min(PIECE, size - i * PIECE));
            at = i;
            return now;
        }

        int u8(long p) throws IOException {
            if (p < 0 || p >= size) throw new Broken(Lang.t("la fin du fichier manque"));
            return piece(p / PIECE)[(int) (p % PIECE)] & 0xFF;
        }

        byte[] get(long p, int n) throws IOException {
            if (p < 0 || p + n > size) throw new Broken(Lang.t("la fin du fichier manque"));
            byte[] b = new byte[n];
            read(p, b, 0, n);
            return b;
        }

        void read(long p, byte[] b, int off, int n) throws IOException {
            while (n > 0) {
                byte[] x = piece(p / PIECE);
                int o = (int) (p % PIECE), k = Math.min(n, x.length - o);
                System.arraycopy(x, o, b, off, k);
                p += k;
                off += k;
                n -= k;
            }
        }

        InputStream stream(final long from) {
            return new InputStream() {
                private long p = from;

                @Override public int read() throws IOException { return p < size ? u8(p++) : -1; }

                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    int n = (int) Math.min(len, size - p);
                    if (n <= 0) return -1;
                    Data.this.read(p, b, off, n);
                    p += n;
                    return n;
                }

                @Override public int available() { return (int) Math.min(Integer.MAX_VALUE, size - p); }
            };
        }

        /** Last position of a text in the last bytes of the file, -1 if it is not there. */
        long lastIndexOf(String s, int within) throws IOException {
            int n = (int) Math.min(within, size);
            String t = Bin.latin1(get(size - n, n), 0, n);
            int i = t.lastIndexOf(s);
            return i < 0 ? -1 : size - n + i;
        }
    }

    // ---------------------------------------------------------------- which check for which file

    private static final Map<String, String> KINDS = new HashMap<String, String>();

    static {
        String[][] k = { { "jpeg", "jpg jpeg jpe jfif" }, { "png", "png" }, { "gif", "gif" }, { "bmp", "bmp" },
                { "zip", "zip docx xlsx pptx docm xlsm pptm odt ods odp odg jar apk epub war kmz xpi 3mf vsdx sketch" }, { "pdf", "pdf ai" },
                { "gz", "gz tgz svgz emz" }, { "7z", "7z" }, { "riff", "wav avi webp" }, { "mp4", "mp4 m4a m4v mov 3gp heic heif cr3 avif" }, { "mp3", "mp3" },
                { "ogg", "ogg oga ogv opus" }, { "ole", "doc xls ppt msi msg vsd dot xlt pps" }, { "sqlite", "sqlite sqlite3 db" }, { "pe", "exe dll sys ocx cpl scr drv" }, { "tiff", "tif tiff nef cr2 arw dng" } };
        for (String[] x : k) for (String e : x[1].split(" ")) KINDS.put(e, x[0]);
    }

    /** The kind that the first bytes announce, or null. */
    private static String signature(byte[] b) {
        String s = Bin.latin1(b, 0, b.length);
        if (s.startsWith("\u00FF\u00D8\u00FF")) return "jpeg";
        if (s.startsWith("\u0089PNG\r\n\u001A\n")) return "png";
        if (s.startsWith("GIF87a") || s.startsWith("GIF89a")) return "gif";
        if (s.startsWith("PK\u0003\u0004")) return "zip";
        if (s.startsWith("%PDF-")) return "pdf";
        if (s.startsWith("\u001F\u008B\b")) return "gz";
        if (s.startsWith("7z\u00BC\u00AF'\u001C")) return "7z";
        if (s.startsWith("RIFF") || s.startsWith("RIFX") || s.startsWith("RF64")) return "riff";
        if (s.length() >= 8 && s.substring(4, 8).matches("ftyp|moov|mdat|free|wide|skip")) return "mp4";
        if (s.startsWith("OggS")) return "ogg";
        if (s.startsWith("\u00D0\u00CF\u0011\u00E0\u00A1\u00B1\u001A\u00E1")) return "ole";
        if (s.startsWith("SQLite format 3\u0000")) return "sqlite";
        if (s.startsWith("ID3")) return "mp3";
        if (s.startsWith("MZ")) return "pe";
        if (s.startsWith("II*\u0000") || s.startsWith("MM\u0000*")) return "tiff";
        if (s.startsWith("BM")) return "bmp";
        return null;
    }

    static Result check(Volume v, Entry e, Extractor.Monitor m) throws IOException {
        if (e.size == 0) return new Result(Verdict.UNKNOWN, Lang.t("fichier vide"));
        Data d = new Data(v, e, m);
        try {
            int dot = e.name.lastIndexOf('.');
            String expected = dot < 0 ? null : KINDS.get(e.name.substring(dot + 1).toLowerCase(Locale.ROOT));
            byte[] head = d.get(0, (int) Math.min(64, e.size));
            if (zero(head)) {
                // Freed areas of an SSD read as zeros: the file is only a name.
                long p = head.length;
                byte[] b = new byte[1 << 16];
                boolean all = true;
                for (; p < e.size && all; p += b.length) {
                    int n = (int) Math.min(b.length, e.size - p);
                    d.read(p, b, 0, n);
                    for (int i = 0; i < n && all; i++) all = b[i] == 0;
                }
                if (all) return new Result(Verdict.DAMAGED, Lang.t("ne contient que des zéros : le contenu a disparu du disque"));
            }
            String kind = signature(head);
            if (kind == null && expected != null && !expected.equals("mp3")) {
                if (expected.equals("sqlite") && !e.name.toLowerCase(Locale.ROOT).contains("sqlite")) return new Result(Verdict.UNKNOWN, Lang.t("format non reconnu"));
                return new Result(Verdict.DAMAGED, Lang.t("le début ne correspond pas au type du fichier"));
            }
            if (kind == null) kind = expected;
            if (kind == null) return new Result(Verdict.UNKNOWN, Lang.t("ce format ne contient rien qui permette de le vérifier"));
            // A few letters are not enough to call a file damaged when its name says nothing of the sort.
            boolean sure = expected != null || !kind.equals("bmp") && !kind.equals("pe") && !kind.equals("mp4");
            try {
                return run(kind, d);
            } catch (Broken x) {
                return new Result(sure ? Verdict.DAMAGED : Verdict.UNKNOWN, x.getMessage());
            } catch (EOFException x) {
                return new Result(sure ? Verdict.DAMAGED : Verdict.UNKNOWN, Lang.t("la fin du fichier manque"));
            }
        } catch (Extractor.Cancelled x) {
            throw x;
        } catch (IOException x) {
            return new Result(Verdict.DAMAGED, Lang.t("lecture impossible : ") + x.getMessage());
        } catch (RuntimeException x) {
            return new Result(Verdict.DAMAGED, Lang.t("structure incohérente"));
        }
    }

    private static boolean zero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static Result run(String kind, Data d) throws IOException {
        if (kind.equals("jpeg") || kind.equals("gif")) return picture(d, kind);
        if (kind.equals("png")) return png(d);
        if (kind.equals("bmp")) return bmp(d);
        if (kind.equals("zip")) return zip(d);
        if (kind.equals("pdf")) return pdf(d);
        if (kind.equals("gz")) return gzip(d);
        if (kind.equals("7z")) return sevenZip(d);
        if (kind.equals("riff")) return riff(d);
        if (kind.equals("mp4")) return mp4(d);
        if (kind.equals("mp3")) return mp3(d);
        if (kind.equals("ogg")) return ogg(d);
        if (kind.equals("ole")) return ole(d);
        if (kind.equals("sqlite")) return sqlite(d);
        if (kind.equals("tiff")) return tiff(d);
        return pe(d);
    }

    // ---------------------------------------------------------------- pictures

    /** Decodes the whole picture; Java's decoder reports what does not hold together. */
    private static Result picture(Data d, String kind) throws IOException {
        Iterator<ImageReader> it = ImageIO.getImageReadersByFormatName(kind);
        if (!it.hasNext()) return new Result(Verdict.UNKNOWN, Lang.t("décodeur absent de cette version de Java"));
        ImageReader r = it.next();
        final String[] warned = new String[1];
        r.addIIOReadWarningListener(new IIOReadWarningListener() {
            @Override public void warningOccurred(ImageReader source, String warning) { if (warned[0] == null) warned[0] = warning; }
        });
        ImageInputStream in = new MemoryCacheImageInputStream(d.stream(0));
        try {
            r.setInput(in, false, true);
            int n = kind.equals("gif") ? r.getNumImages(true) : 1;
            if (n == 0) throw new Broken(Lang.t("aucune image dans le fichier"));
            int w = r.getWidth(0), h = r.getHeight(0);
            for (int i = 0; i < n; i++) {
                ImageReadParam p = r.getDefaultReadParam();
                // Everything is decoded, one pixel in 64 is kept: a picture of 100 million pixels fits in memory.
                if (r.getWidth(i) > 64 && r.getHeight(i) > 64) p.setSourceSubsampling(8, 8, 0, 0);
                if (r.canReadRaster()) {
                    Raster x = r.readRaster(i, p);
                    if (x == null) throw new Broken(Lang.t("image illisible"));
                } else r.read(i, p);
            }
            if (warned[0] != null) throw new Broken(Lang.t("image abîmée : ") + warned[0]);
            if (kind.equals("gif") && d.lastIndexOf(";", 64) < 0) throw new Broken(Lang.t("la fin du fichier manque"));
            if (kind.equals("jpeg") && !ended(d)) throw new Broken(Lang.t("la fin de l'image manque"));
            return intact(w + " x " + h + Lang.t(", image décodée en entier"));
        } catch (Extractor.Cancelled e) {
            throw e;
        } catch (Broken e) {
            throw e;
        } catch (IOException e) {
            throw new Broken(Lang.t("image abîmée : ") + e.getMessage());
        } catch (RuntimeException e) {
            throw new Broken(Lang.t("image abîmée"));
        } finally {
            r.dispose();
            try {
                in.close();
            } catch (IOException e) {
                // nothing to free
            }
        }
    }

    /** The end mark of a JPEG, possibly followed by what cameras add after it. */
    private static boolean ended(Data d) throws IOException {
        if (d.size >= 2 && d.u8(d.size - 2) == 0xFF && d.u8(d.size - 1) == 0xD9) return true;
        return d.lastIndexOf("\u00FF\u00D9", (int) Math.min(d.size, 32 << 20)) >= 0;
    }

    private static Result png(Data d) throws IOException {
        Inflater z = new Inflater();
        byte[] sink = new byte[1 << 16];
        long out = 0;
        int w = 0, h = 0;
        try {
            for (long p = 8;;) {
                long n = Bin.be32(d.get(p, 4), 0) & 0xFFFFFFFFL;
                if (p + 12 + n > d.size) throw new Broken(Lang.t("la fin du fichier manque"));
                String type = Bin.latin1(d.get(p + 4, 4), 0, 4);
                CRC32 c = new CRC32();
                c.update(d.get(p + 4, 4));
                for (long q = 0; q < n; q += 1 << 16) {
                    byte[] b = d.get(p + 8 + q, (int) Math.min(1 << 16, n - q));
                    c.update(b, 0, b.length);
                    if (type.equals("IHDR")) {
                        w = (int) Bin.be32(b, 0);
                        h = (int) Bin.be32(b, 4);
                    }
                    if (!type.equals("IDAT")) continue;
                    z.setInput(b);
                    for (int k; !z.finished() && (k = z.inflate(sink)) > 0;) out += k;
                }
                if (c.getValue() != (Bin.be32(d.get(p + 8 + n, 4), 0) & 0xFFFFFFFFL)) throw new Broken(Lang.t("somme de contrôle fausse dans le bloc ") + type);
                if (type.equals("IEND")) break;
                p += 12 + n;
            }
            if (out == 0 || !z.finished()) throw new Broken(Lang.t("image incomplète"));
        } catch (DataFormatException e) {
            throw new Broken(Lang.t("image abîmée"));
        } finally {
            z.end();
        }
        return intact(w + " x " + h + Lang.t(", sommes de contrôle justes"));
    }

    private static Result bmp(Data d) throws IOException {
        byte[] b = d.get(0, 54);
        long size = Bin.u32(b, 2), data = Bin.u32(b, 10);
        int w = Bin.i32(b, 18), h = Math.abs(Bin.i32(b, 22)), bits = Bin.u16(b, 28), pack = Bin.i32(b, 30);
        if (Bin.u32(b, 14) < 40 || w <= 0 || h <= 0 || data < 26) throw new Broken(Lang.t("en-tête incohérent"));
        long need = pack == 0 || pack == 3 ? data + ((long) w * bits + 31) / 32 * 4 * h : size;
        if (need > d.size) throw new Broken(Lang.t("la fin du fichier manque"));
        return plausible(w + " x " + h + Lang.t(", taille exacte ; ce format n'a pas de somme de contrôle"));
    }

    // ---------------------------------------------------------------- archives and documents

    private static Result zip(Data d) throws IOException {
        long end = d.lastIndexOf("PK\u0005\u0006", 65557);
        if (end < 0) throw new Broken(Lang.t("la table des matières de l'archive manque"));
        int listed = Bin.u16(d.get(end, 22), 10), found = 0;
        ZipInputStream z = new ZipInputStream(d.stream(0), java.nio.charset.Charset.forName("IBM437"));
        byte[] b = new byte[1 << 16];
        try {
            for (ZipEntry x = z.getNextEntry(); x != null; x = z.getNextEntry()) {
                found++;
                try {
                    while (z.read(b) > 0) { /* the reader compares the sums at the end of each file */ }
                } catch (EOFException e) {
                    throw new Broken(x.getName() + Lang.t(" : la fin manque"));
                } catch (ZipException e) {
                    if (String.valueOf(e.getMessage()).contains("encrypted")) return new Result(Verdict.UNKNOWN, Lang.t("archive protégée par un mot de passe"));
                    throw new Broken(x.getName() + Lang.t(" : contenu abîmé"));
                }
            }
        } catch (ZipException e) {
            String t = String.valueOf(e.getMessage());
            if (t.contains("encrypted")) return new Result(Verdict.UNKNOWN, Lang.t("archive protégée par un mot de passe"));
            if (t.contains("DEFLATED") || t.contains("compression method")) return plausible(Lang.t("table des matières présente ; compression inconnue de Java"));
            throw new Broken(Lang.t("archive abîmée"));
        }
        if (listed != 0xFFFF && found < listed) throw new Broken(found + Lang.t(" fichiers sur ") + listed + Lang.t(" dans l'archive"));
        return intact(found + (found > 1 ? Lang.t(" fichiers, sommes de contrôle justes") : Lang.t(" fichier, somme de contrôle juste")));
    }

    private static Result gzip(Data d) throws IOException {
        GZIPInputStream z = new GZIPInputStream(d.stream(0), 1 << 16);
        byte[] b = new byte[1 << 16];
        long n = 0;
        try {
            for (int k; (k = z.read(b)) > 0;) n += k;
        } catch (ZipException e) {
            throw new Broken(Lang.t("contenu abîmé"));
        }
        return intact(Bin.size(n) + Lang.t(" décompressés, somme de contrôle juste"));
    }

    private static Result sevenZip(Data d) throws IOException {
        byte[] h = d.get(0, 32);
        CRC32 c = new CRC32();
        c.update(h, 12, 20);
        if (c.getValue() != Bin.u32(h, 8)) throw new Broken(Lang.t("en-tête incohérent"));
        long at = 32 + Bin.u64(h, 12), n = Bin.u64(h, 20);
        if (at < 32 || n < 0 || at + n > d.size) throw new Broken(Lang.t("la fin du fichier manque"));
        c.reset();
        for (long p = 0; p < n; p += 1 << 16) c.update(d.get(at + p, (int) Math.min(1 << 16, n - p)));
        if (c.getValue() != Bin.u32(h, 28)) throw new Broken(Lang.t("la table des matières de l'archive est abîmée"));
        return plausible(Lang.t("début et table des matières justes ; le contenu n'est pas décompressé"));
    }

    /** Decompresses every stream of the document that can be: one byte changed is enough to spoil it. */
    private static Result pdf(Data d) throws IOException {
        if (d.lastIndexOf("%%EOF", 4096) < 0) throw new Broken(Lang.t("la fin du document manque"));
        int good = 0, other = 0;
        byte[] sink = new byte[1 << 16];
        byte[] mark = { 's', 't', 'r', 'e', 'a', 'm' };
        int seen = 0;
        for (long p = 0; p < d.size; p++) {
            int x = d.u8(p);
            seen = x == mark[seen] ? seen + 1 : x == 's' ? 1 : 0;
            if (seen < 6) continue;
            seen = 0;
            if (p >= 8 && Bin.latin1(d.get(p - 8, 3), 0, 3).equals("end")) continue;
            long q = p + 1;
            if (q < d.size && d.u8(q) == '\r') q++;
            if (q >= d.size || d.u8(q) != '\n') continue;
            q++;
            int from = (int) Math.min(700, p);
            String dict = Bin.latin1(d.get(p - from, from), 0, from);
            dict = dict.substring(Math.max(0, dict.lastIndexOf(" obj")));
            java.util.regex.Matcher len = java.util.regex.Pattern.compile("/Length\\s+(\\d{1,10})(?!\\s+\\d+\\s+R)").matcher(dict);
            long length = len.find() ? Long.parseLong(len.group(1)) : 0;
            if (length > 0 && q + length > d.size) throw new Broken(Lang.t("la fin du document manque"));
            if (dict.matches("(?s).*/Filter\\s*(\\[\\s*)?/DCTDecode.*") && length > 0 && d.u8(q) == 0xFF) {
                // A photograph stored as it is.
                picture(new Data(d, q, length), "jpeg");
                good++;
                p = q + length - 1;
                continue;
            }
            if (dict.contains("/Filter") && !dict.contains("/FlateDecode")) other++;
            if (!dict.contains("/FlateDecode") && !dict.contains("/Fl ") || dict.contains("/ASCII85Decode") || dict.contains("/ASCIIHexDecode") || dict.contains("/Crypt")) continue;
            Inflater z = new Inflater();
            try {
                long r = q;
                while (!z.finished()) {
                    if (z.needsInput()) {
                        int n = (int) Math.min(1 << 14, d.size - r);
                        if (n <= 0) throw new Broken(Lang.t("la fin du document manque"));
                        z.setInput(d.get(r, n));
                        r += n;
                    }
                    if (z.inflate(sink) == 0 && !z.needsInput() && !z.finished()) throw new DataFormatException();
                }
                good++;
                p = q + z.getBytesRead() - 1;
            } catch (DataFormatException e) {
                // An encrypted document: its streams are not compressed data until it is opened.
                if (d.lastIndexOf("/Encrypt", (int) Math.min(d.size, 1 << 20)) >= 0) return new Result(Verdict.UNKNOWN, Lang.t("document protégé par un mot de passe"));
                throw new Broken(Lang.t("contenu abîmé à ") + Bin.size(p) + Lang.t(" du début"));
            } finally {
                z.end();
            }
        }
        return good > 0 && other == 0 ? intact(good + Lang.t(" blocs décompressés sans erreur")) : plausible(Lang.t("début et fin du document présents"));
    }

    private static Result ole(Data d) throws IOException {
        byte[] h = d.get(0, 512);
        int shift = Bin.u16(h, 30);
        long fats = Bin.u32(h, 44), per = 1L << shift;
        if (shift != 9 && shift != 12) throw new Broken(Lang.t("en-tête incohérent"));
        long sectors = (d.size - per + per - 1) / per;
        long[] table = new long[(int) Math.min(fats, 1 << 20)];
        int k = 0;
        for (int i = 0; i < 109 && k < table.length; i++) table[k++] = Bin.u32(h, 76 + 4 * i);
        for (long x = Bin.u32(h, 68), turns = 0; k < table.length && x < 0xFFFFFFFAL && turns < 1 << 16; turns++) {
            byte[] s = d.get((x + 1) * per, (int) per);
            for (int i = 0; i < per / 4 - 1 && k < table.length; i++) table[k++] = Bin.u32(s, 4 * i);
            x = Bin.u32(s, (int) per - 4);
        }
        for (int f = 0; f < k; f++) {
            if (table[f] >= sectors) throw new Broken(Lang.t("la fin du document manque"));
            byte[] s = d.get((table[f] + 1) * per, (int) per);
            for (int i = 0; i < per / 4; i++) {
                long x = Bin.u32(s, 4 * i), self = (long) f * (per / 4) + i;
                if (x < 0xFFFFFFFAL && x >= sectors) throw new Broken(self < sectors ? Lang.t("chaîne de secteurs qui sort du document") : Lang.t("structure incohérente"));
            }
        }
        byte[] dir = d.get((Bin.u32(h, 48) + 1) * per, 128);
        if (Bin.u8(dir, 66) != 5) throw new Broken(Lang.t("sommaire du document abîmé"));
        return plausible(Lang.t("table des secteurs et sommaire corrects ; ce format n'a pas de somme de contrôle"));
    }

    private static Result sqlite(Data d) throws IOException {
        byte[] h = d.get(0, 100);
        int page = Bin.u16be(h, 16) == 1 ? 65536 : Bin.u16be(h, 16);
        long pages = Bin.be32(h, 28) & 0xFFFFFFFFL;
        if (page < 512 || (page & page - 1) != 0) throw new Broken(Lang.t("en-tête incohérent"));
        if (Bin.be32(h, 24) == Bin.be32(h, 92) && pages * page > d.size) throw new Broken(Lang.t("la fin de la base manque"));
        int root = d.u8(100);
        if (root != 13 && root != 5) throw new Broken(Lang.t("sommaire de la base abîmé"));
        return plausible(pages + Lang.t(" pages, taille exacte ; ce format n'a pas de somme de contrôle"));
    }

    private static Result pe(Data d) throws IOException {
        long at = Bin.u32(d.get(0x3C, 4), 0);
        if (at + 24 > d.size || Bin.u32(d.get(at, 4), 0) != 0x4550) return plausible(Lang.t("programme DOS, sans somme de contrôle"));
        byte[] h = d.get(at, 24);
        int sections = Bin.u16(h, 6), opt = Bin.u16(h, 20);
        for (int i = 0; i < sections; i++) {
            byte[] s = d.get(at + 24 + opt + 40L * i, 40);
            if (Bin.u32(s, 16) > 0 && Bin.u32(s, 20) + Bin.u32(s, 16) > d.size) throw new Broken(Lang.t("la fin du programme manque"));
        }
        long expected = opt >= 68 ? Bin.u32(d.get(at + 24 + 64, 4), 0) : 0;
        if (expected == 0) return plausible(Lang.t("structure correcte ; ce programme n'a pas de somme de contrôle"));
        long sum = 0, skip = at + 24 + 64;
        for (long p = 0; p < d.size; p += 2) {
            if (p == skip || p == skip + 2) continue;
            sum += d.u8(p) | (p + 1 < d.size ? d.u8(p + 1) << 8 : 0);
            sum = (sum & 0xFFFF) + (sum >> 16);
        }
        sum = (sum & 0xFFFF) + (sum >> 16) + d.size;
        // Many programs carry a sum that was never brought up to date: a wrong one proves nothing.
        return sum == expected ? intact(Lang.t("somme de contrôle juste")) : plausible(Lang.t("structure correcte, mais la somme de contrôle ne correspond pas"));
    }

    // ---------------------------------------------------------------- sound and video

    private static Result riff(Data d) throws IOException {
        byte[] h = d.get(0, 12);
        if (h[3] != 'F') return new Result(Verdict.UNKNOWN, Lang.t("variante peu courante de ce format"));
        long size = Bin.u32(h, 4) + 8;
        if (size > d.size + 1) throw new Broken(Lang.t("la fin du fichier manque : ") + Bin.size(d.size) + Lang.t(" sur ") + Bin.size(size));
        for (long p = 12; p + 8 <= size - 1;) {
            byte[] c = d.get(p, 8);
            for (int i = 0; i < 4; i++) if (c[i] < 32 || c[i] > 126) throw new Broken(Lang.t("structure interrompue à ") + Bin.size(p) + Lang.t(" du début"));
            p += 8 + Bin.u32(c, 4) + (Bin.u32(c, 4) & 1);
            if (p > size + 1) throw new Broken(Lang.t("un bloc dépasse la fin du fichier"));
        }
        return plausible(Bin.latin1(h, 8, 4).trim() + Lang.t(", tous les blocs sont présents ; ce format n'a pas de somme de contrôle"));
    }

    private static Result mp4(Data d) throws IOException {
        boolean index = false, media = false;
        for (long p = 0; p < d.size;) {
            if (d.size - p < 8) {
                if (zero(d.get(p, (int) (d.size - p)))) break;
                throw new Broken(Lang.t("la fin du fichier manque"));
            }
            byte[] b = d.get(p, 8);
            long n = Bin.be32(b, 0) & 0xFFFFFFFFL;
            String type = Bin.latin1(b, 4, 4);
            if (n == 1) n = Bin.be64(d.get(p + 8, 8), 0);
            else if (n == 0) n = d.size - p;
            for (int i = 4; i < 8; i++) if (b[i] < 32 || b[i] > 126) throw new Broken(Lang.t("structure interrompue à ") + Bin.size(p) + Lang.t(" du début"));
            if (n < 8 || p + n > d.size) throw new Broken(Lang.t("un bloc dépasse la fin du fichier"));
            index |= type.equals("moov") || type.equals("meta") || type.equals("moof");
            media |= type.equals("mdat");
            p += n;
        }
        if (!index) throw new Broken(Lang.t("l'index de la vidéo manque : elle ne peut pas être lue telle quelle"));
        if (!media) throw new Broken(Lang.t("les images et le son manquent"));
        return plausible(Lang.t("index et contenu présents ; ce format n'a pas de somme de contrôle"));
    }

    private static final int[] RATES = { 0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0 }, RATES2 = { 0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0 };

    private static Result mp3(Data d) throws IOException {
        long p = 0, frames = 0, lost = 0, end = d.size;
        byte[] h = d.get(0, 10);
        if (h[0] == 'I' && h[1] == 'D' && h[2] == '3') p = 10 + ((h[6] & 127) << 21 | (h[7] & 127) << 14 | (h[8] & 127) << 7 | h[9] & 127);
        if (end > 128 && Bin.latin1(d.get(end - 128, 3), 0, 3).equals("TAG")) end -= 128;
        long start = p, announced = 0;
        // The first block may tell how many follow.
        for (int o : new int[] { 13, 21, 36 })
            if (p + o + 12 <= end && Bin.latin1(d.get(p + o, 4), 0, 4).matches("Xing|Info") && (d.u8(p + o + 7) & 1) != 0) announced = Bin.be32(d.get(p + o + 8, 4), 0);
        while (p + 4 <= end) {
            int n = 0, a = d.u8(p), b = d.u8(p + 1), c = d.u8(p + 2), version = b >> 3 & 3, layer = b >> 1 & 3, rate = c >> 4, freq = c >> 2 & 3;
            if (a == 0xFF && (b & 0xE0) == 0xE0 && version != 1 && layer == 1 && rate > 0 && rate < 15 && freq < 3) {
                int hz = new int[] { 44100, 48000, 32000 }[freq] >> (version == 3 ? 0 : version == 2 ? 1 : 2);
                n = (version == 3 ? 144 : 72) * (version == 3 ? RATES : RATES2)[rate] * 1000 / hz + (c >> 1 & 1);
            }
            if (n == 0) {
                lost++;
                p++;
            } else {
                frames++;
                p += n;
            }
        }
        if (frames < 3) throw new Broken(Lang.t("aucun son reconnu"));
        if (lost > 4096 && lost > (end - start) / 200) throw new Broken(Bin.size(lost) + Lang.t(" ne sont pas du son MP3"));
        if (frames < announced) throw new Broken(frames + Lang.t(" blocs de son sur ") + announced + Lang.t(" : la fin manque"));
        return plausible(frames + Lang.t(" blocs de son à la suite ; ce format n'a pas de somme de contrôle"));
    }

    private static final int[] OGG = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int k = 0; k < 8; k++) r = r << 1 ^ (r < 0 ? 0x04C11DB7 : 0);
            OGG[i] = r;
        }
    }

    private static Result ogg(Data d) throws IOException {
        int pages = 0;
        boolean last = false;
        for (long p = 0; p < d.size; pages++) {
            byte[] h = d.get(p, 27);
            if (!Bin.latin1(h, 0, 4).equals("OggS")) throw new Broken(Lang.t("structure interrompue à ") + Bin.size(p) + Lang.t(" du début"));
            int segments = h[26] & 0xFF, n = 27 + segments;
            for (int i = 0; i < segments; i++) n += d.u8(p + 27 + i);
            byte[] b = d.get(p, n);
            int sum = Bin.i32(b, 22), c = 0;
            b[22] = b[23] = b[24] = b[25] = 0;
            for (byte x : b) c = c << 8 ^ OGG[(c >>> 24 ^ x) & 0xFF];
            if (c != sum) throw new Broken(Lang.t("somme de contrôle fausse à ") + Bin.size(p) + Lang.t(" du début"));
            last = (h[5] & 4) != 0;
            p += n;
        }
        if (!last) throw new Broken(Lang.t("la fin du fichier manque"));
        return intact(pages + Lang.t(" pages, sommes de contrôle justes"));
    }

    private static Result tiff(Data d) throws IOException {
        byte[] h = d.get(0, 8);
        boolean le = h[0] == 'I';
        long at = le ? Bin.u32(h, 4) : Bin.be32(h, 4) & 0xFFFFFFFFL;
        int pages = 0;
        for (; at != 0 && pages < 10000; pages++) {
            byte[] c = d.get(at, 2);
            int n = le ? Bin.u16(c, 0) : Bin.u16be(c, 0);
            byte[] t = d.get(at + 2, 12 * n + 4);
            long[] places = null, lengths = null;
            for (int i = 0; i < n; i++) {
                int type = le ? Bin.u16(t, 12 * i + 2) : Bin.u16be(t, 12 * i + 2);
                long count = le ? Bin.u32(t, 12 * i + 4) : Bin.be32(t, 12 * i + 4) & 0xFFFFFFFFL, where = le ? Bin.u32(t, 12 * i + 8) : Bin.be32(t, 12 * i + 8) & 0xFFFFFFFFL;
                int one = type == 3 || type == 8 ? 2 : type == 4 || type == 9 || type == 11 || type == 13 ? 4 : type == 5 || type == 10 || type == 12 ? 8 : 1;
                if (count * one > 4 && where + count * one > d.size) throw new Broken(Lang.t("la fin du fichier manque"));
                int tag = le ? Bin.u16(t, 12 * i) : Bin.u16be(t, 12 * i);
                if ((tag == 273 || tag == 279 || tag == 324 || tag == 325) && (type == 3 || type == 4) && count > 0 && count < 1 << 20) {
                    byte[] b = count * one > 4 ? d.get(where, (int) count * one) : java.util.Arrays.copyOfRange(t, 12 * i + 8, 12 * i + 12);
                    long[] l = new long[(int) count];
                    for (int j = 0; j < l.length; j++) l[j] = type == 3 ? le ? Bin.u16(b, 2 * j) : Bin.u16be(b, 2 * j) : le ? Bin.u32(b, 4 * j) : Bin.be32(b, 4 * j) & 0xFFFFFFFFL;
                    if (tag == 273 || tag == 324) places = l;
                    else lengths = l;
                }
            }
            if (places != null && lengths != null)
                for (int j = 0; j < Math.min(places.length, lengths.length); j++) if (places[j] + lengths[j] > d.size) throw new Broken(Lang.t("la fin de l'image manque"));
            at = le ? Bin.u32(t, 12 * n) : Bin.be32(t, 12 * n) & 0xFFFFFFFFL;
        }
        if (pages == 0) throw new Broken(Lang.t("aucune image dans le fichier"));
        return plausible(pages + (pages > 1 ? Lang.t(" images décrites") : Lang.t(" image décrite")) + Lang.t(" ; ce format n'a pas de somme de contrôle"));
    }
}

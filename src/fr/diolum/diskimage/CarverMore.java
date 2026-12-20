package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * More of the deleted-file search: RAR and TAR archives, Windows programs, Java classes and sources, 3D models
 * (STL, OBJ), SVG drawings and disk images (ISO, VMDK, VDI, VHD, VHDX, QCOW2, E01, raw images).
 */
final class CarverMore {
    private CarverMore() { }

    private static boolean ascii(byte[] b, int o, String s) {
        for (int i = 0; i < s.length(); i++) if (b[o + i] != (byte) s.charAt(i)) return false;
        return true;
    }

    private static boolean zero(byte[] b, int o, int n) {
        for (int i = 0; i < n; i++) if (b[o + i] != 0) return false;
        return true;
    }

    // ---------------------------------------------------------------- signatures

    /** Types whose first byte may be zero; tested before the others. */
    static String early(byte[] b, int o, Set<String> fam) {
        boolean dsk = fam.contains("diskimages"), cad = fam.contains("cad");
        if (dsk && b[o + 0x8000] == 1 && ascii(b, o + 0x8001, "CD001")) return "iso";
        if (dsk && (b[o + 510] & 0xFF) == 0x55 && (b[o + 511] & 0xFF) == 0xAA) {
            String t = partitionTable(b, o);
            if (t != null) return t;
        }
        if (cad && b[o + 132] == 0 && b[o + 133] == 0 && stlBinary(b, o)) return "stlb";
        return null;
    }

    /** Types recognized by their first bytes. */
    static String late(byte[] b, int o, Set<String> fam) {
        boolean dsk = fam.contains("diskimages"), cad = fam.contains("cad"), arc = fam.contains("archives"),
                prg = fam.contains("programs"), img = fam.contains("images");
        int c = b[o] & 0xFF;
        if (arc && c == 'R' && ascii(b, o, "Rar!") && b[o + 4] == 0x1A && b[o + 5] == 7 && (b[o + 6] == 0 || (b[o + 6] == 1 && b[o + 7] == 0)))
            return "rar";
        if (arc && ascii(b, o + 257, "ustar") && tarChecksum(b, o)) return "tar";
        if (prg && c == 'M' && b[o + 1] == 'Z') {
            long lfa = Bin.u32(b, o + 0x3C);
            if (lfa >= 0x40 && lfa <= 0x1000 && ascii(b, o + (int) lfa, "PE") && b[o + (int) lfa + 2] == 0 && b[o + (int) lfa + 3] == 0) return "pe";
        }
        if (prg && c == 0xCA && (b[o + 1] & 0xFF) == 0xFE && (b[o + 2] & 0xFF) == 0xBA && (b[o + 3] & 0xFF) == 0xBE) {
            int major = Bin.u16be(b, o + 6);
            if (major >= 45 && major <= 80 && Bin.u16be(b, o + 8) > 1) return "class";
        }
        if (dsk) {
            if (c == 'K' && ascii(b, o, "KDMV") && Bin.u32(b, o + 4) >= 1 && Bin.u32(b, o + 4) <= 3) return "vmdk";
            if (c == '<' && ascii(b, o, "<<<") && Bin.u32(b, o + 0x40) == 0xBEDA107FL) return "vdi";
            if (c == 'c' && ascii(b, o, "conectix") && ascii(b, o + 512, "cxsparse")) return "vhd";
            if (c == 'v' && ascii(b, o, "vhdxfile")) return "vhdx";
            if (c == 'Q' && b[o + 1] == 'F' && b[o + 2] == 'I' && (b[o + 3] & 0xFF) == 0xFB && (Bin.be32(b, o + 4) == 2 || Bin.be32(b, o + 4) == 3))
                return "qcow2";
            if (c == 'E' && ascii(b, o, "EVF") && b[o + 3] == 9 && b[o + 4] == 0x0D && b[o + 5] == 0x0A && (b[o + 6] & 0xFF) == 0xFF && b[o + 7] == 0)
                return "e01";
        }
        // Text formats: the sector must start with text.
        if (c == '<' && img) {
            if ((ascii(b, o, "<?xml") || ascii(b, o, "<svg") || ascii(b, o, "<!DOCTYPE svg") || ascii(b, o, "<!--")) && text(b, o, 2048).contains("<svg"))
                return "svg";
        }
        if (cad) {
            if (c == 's' && ascii(b, o, "solid") && (b[o + 5] == ' ' || b[o + 5] == '\n' || b[o + 5] == '\r')) {
                String t = text(b, o, 2048);
                if (t.contains("facet") || t.contains("endsolid")) return "stla";
            }
            if ((c == '#' || c == 'v' || c == 'm' || c == 'o' || c == 'g') && objText(b, o)) return "obj";
        }
        if (prg && (c == 'p' || c == 'i' || c == '/' || c == '@') && javaText(b, o)) return "java";
        return null;
    }

    /** Text at the start of the sector (up to the first null byte), or an empty string if it is not text. */
    private static String text(byte[] b, int o, int max) {
        int n = 0;
        while (n < max) {
            int c = b[o + n] & 0xFF;
            if (c == 0) break;
            if (c < 32 && c != 9 && c != 10 && c != 13 && c != 12) return "";
            n++;
        }
        return new String(b, o, n, StandardCharsets.ISO_8859_1);
    }

    private static final Pattern OBJ_VERTEX = Pattern.compile("(?m)^v\\s+-?[0-9.]+(e[-+]?[0-9]+)?\\s+-?[0-9.]+(e[-+]?[0-9]+)?\\s+-?[0-9.]+");
    private static final Pattern OBJ_LINE = Pattern.compile("^(#.*|v |vt |vn |vp |f |g|o |s |l |usemtl |mtllib |\\s*$)");

    /** Wavefront OBJ: text whose lines are OBJ commands, with several vertices. */
    private static boolean objText(byte[] b, int o) {
        String t = text(b, o, 8192);
        if (t.length() < 40) return false;
        String[] lines = t.split("\r?\n");
        int known = 0, total = Math.min(lines.length - 1, 40);
        if (total < 3) return false;
        for (int i = 0; i < total; i++) if (OBJ_LINE.matcher(lines[i]).find()) known++;
        if (known < total) return false;
        java.util.regex.Matcher m = OBJ_VERTEX.matcher(t);
        int v = 0;
        while (v < 3 && m.find()) v++;
        return v >= 3;
    }

    private static final Pattern JAVA_DECL = Pattern.compile("(?m)^\\s*(package\\s+[A-Za-z_][\\w]*(\\.[A-Za-z_][\\w]*)*\\s*;|import\\s+(static\\s+)?[A-Za-z_][\\w]*(\\.[\\w*]+)+\\s*;)");
    private static final Pattern JAVA_TYPE = Pattern.compile("\\b(class|interface|enum|record|@interface)\\s+[A-Za-z_]");

    /** A Java source: starts with a comment, "package" or "import", and holds a Java declaration. */
    private static boolean javaText(byte[] b, int o) {
        if (!(ascii(b, o, "package ") || ascii(b, o, "import ") || ascii(b, o, "/*") || ascii(b, o, "//") || ascii(b, o, "@"))) return false;
        String t = text(b, o, 16384);
        if (t.length() < 30 || t.contains("syntax = \"proto") || t.contains("#include")) return false;
        return JAVA_DECL.matcher(t).find() && (t.length() >= 16000 || JAVA_TYPE.matcher(t).find());
    }

    private static boolean tarChecksum(byte[] h, int o) {
        long want = 0;
        boolean digits = false;
        for (int i = 148; i < 156; i++) {
            int c = h[o + i];
            if (c >= '0' && c <= '7') {
                want = want * 8 + (c - '0');
                digits = true;
            } else if (c != ' ' && c != 0) {
                return false;
            }
        }
        if (!digits) return false;
        long sum = 0;
        for (int i = 0; i < 512; i++) sum += i >= 148 && i < 156 ? ' ' : h[o + i] & 0xFF;
        return sum == want;
    }

    /** Binary STL: an 80-byte header, a triangle count, then 50 bytes per triangle (12 numbers and 2 null bytes). */
    private static boolean stlBinary(byte[] b, int o) {
        long n = Bin.u32(b, o + 80);
        if (n < 1 || n > 80_000_000L) return false;
        int check = (int) Math.min(n, 8);
        for (int t = 0; t < check; t++) {
            int q = o + 84 + 50 * t;
            if (b[q + 48] != 0 || b[q + 49] != 0) return false;
            float[] f = new float[12];
            boolean any = false;
            for (int i = 0; i < 12; i++) {
                f[i] = Float.intBitsToFloat((int) Bin.u32(b, q + 4 * i));
                float a = Math.abs(f[i]);
                if (Float.isNaN(f[i]) || Float.isInfinite(f[i]) || (a != 0 && (a < 1e-12f || a > 1e9f))) return false;
                if (i >= 3 && f[i] != 0) any = true;
            }
            if (!any) return false;
            if (Math.abs(f[0]) > 1e6f || Math.abs(f[1]) > 1e6f || Math.abs(f[2]) > 1e6f) return false;
            if (f[3] == f[6] && f[4] == f[7] && f[5] == f[8] && f[3] == f[9] && f[4] == f[10] && f[5] == f[11]) return false;
        }
        return true;
    }

    /** A partition-table sector at the start of a raw image: GPT (with its protective MBR) or a classic MBR. */
    private static String partitionTable(byte[] b, int o) {
        int used = 0;
        boolean protective = false;
        long[][] parts = new long[4][];
        for (int i = 0; i < 4; i++) {
            int e = o + 446 + 16 * i, status = b[e] & 0xFF, type = b[e + 4] & 0xFF;
            long lba = Bin.u32(b, e + 8), num = Bin.u32(b, e + 12);
            if (type == 0) {
                if (!zero(b, e, 16)) return null;
                continue;
            }
            if ((status != 0 && status != 0x80) || lba == 0 || num == 0) return null;
            if (type == 0xEE) protective = true;
            parts[used++] = new long[] { lba, num };
        }
        if (used == 0) return null;
        if (protective) return ascii(b, o + 512, "EFI PART") ? "gptimg" : null;
        // A sector with no boot code or disk identifier is a link in an extended partition, not the
        // start of a disk image.
        if (zero(b, o, 446)) return null;
        for (int i = 0; i < used; i++)
            for (int k = 0; k < i; k++)
                if (parts[i][0] < parts[k][0] + parts[k][1] && parts[k][0] < parts[i][0] + parts[i][1]) return null;
        return "mbrimg";
    }

    // ---------------------------------------------------------------- sizes

    static long measure(Set<String> fam, Carver.Src s, long p, String type, String[] r) throws IOException {
        switch (type) {
            case "rar":
                r[0] = "rar";
                return rar(s, p);
            case "tar":
                r[0] = "tar";
                return tar(s, p);
            case "pe":
                return pe(s, p, r);
            case "class":
                r[0] = "class";
                return javaClass(s, p);
            case "java":
                r[0] = "java";
                return textEnd(s, p, 16 << 20);
            case "obj":
                r[0] = "obj";
                return textEnd(s, p, 2L << 30);
            case "svg":
                r[0] = "svg";
                return closing(s, p, "</svg>", "svgend", 256L << 20);
            case "stla":
                r[0] = "stl";
                return closing(s, p, "endsolid", "endsolid", 2L << 30);
            case "stlb": {
                r[0] = "stl";
                long size = 84 + 50L * s.u32(p + 80);
                byte[] last = s.read(p + size - 50, 50);
                if (last[48] != 0 || last[49] != 0) return -1;
                for (int i = 0; i < 12; i++) {
                    float f = Float.intBitsToFloat((int) Bin.u32(last, 4 * i));
                    if (Float.isNaN(f) || Float.isInfinite(f) || (f != 0 && (Math.abs(f) < 1e-12f || Math.abs(f) > 1e9f))) return -1;
                }
                return size;
            }
            case "iso": {
                r[0] = "iso";
                long blocks = s.u32(p + 0x8000 + 80), bs = s.u16(p + 0x8000 + 128);
                if (s.be32(p + 0x8000 + 84) != blocks || (bs != 2048 && bs != 512 && bs != 1024 && bs != 4096) || blocks < 18) return -1;
                return blocks * bs;
            }
            case "gptimg": {
                r[0] = "img";
                if (p == 0) return -1;
                long alt = s.u64(p + 512 + 32);
                return alt > 34 && alt < (1L << 37) ? (alt + 1) * 512 : -1;
            }
            case "mbrimg":
                r[0] = "img";
                return p == 0 ? -1 : mbrImage(s, p);
            case "vmdk":
                r[0] = "vmdk";
                return vmdk(s, p);
            case "vdi": {
                r[0] = "vdi";
                long kind = s.u32(p + 0x4C), offData = s.u32(p + 0x158), block = s.u32(p + 0x178), extra = s.u32(p + 0x17C);
                long blocks = s.u32(p + 0x180), alloc = s.u32(p + 0x184);
                if (block < 4096 || Long.bitCount(block) != 1 || alloc > blocks || offData < 512 || extra > block) return -1;
                return offData + (kind == 2 ? blocks : alloc) * (block + extra);
            }
            case "vhd":
                r[0] = "vhd";
                return vhd(s, p);
            case "vhdx":
                r[0] = "vhdx";
                return vhdx(s, p);
            case "qcow2":
                r[0] = "qcow2";
                return qcow2(s, p);
            case "e01":
                r[0] = s.u8(p + 2) == 'F' ? "E01" : "e01";
                return ewf(s, p);
            default:
                return -1;
        }
    }

    /** End of a text file: the first byte that is not text. */
    private static long textEnd(Carver.Src s, long p, long max) throws IOException {
        long q = p, size = s.img.size();
        while (q - p < max && q < size) {
            byte[] b = s.read(q, (int) Math.min(1 << 16, size - q));
            for (int i = 0; i < b.length; i++) {
                int c = b[i] & 0xFF;
                if (c == 0 || (c < 32 && c != 9 && c != 10 && c != 13 && c != 12)) return q + i - p >= 30 ? q + i - p : -1;
            }
            q += b.length;
        }
        return q - p;
    }

    /** A text file closed by a word ("</svg>", "endsolid"): up to the end of that word's line, with no null byte before. */
    private static long closing(Carver.Src s, long p, String word, String key, long max) throws IOException {
        byte[] pat = word.getBytes(StandardCharsets.ISO_8859_1);
        long f = s.find(key, pat, p + 5, p + max);
        if (f < 0) return -1;
        long nul = s.find("nul", new byte[] { 0 }, p, f);
        if (nul >= 0) return -1;
        long end = f + pat.length;
        int avail = (int) Math.min(128, s.img.size() - end);
        if (avail <= 0) return end - p;
        byte[] tail = s.read(end, avail);
        int i = 0;
        if (word.equals("endsolid")) while (i < tail.length && tail[i] != '\n' && tail[i] != '\r' && tail[i] != 0) i++;
        if (i < tail.length && tail[i] == '\r') i++;
        if (i < tail.length && tail[i] == '\n') i++;
        return end + i - p;
    }

    private static long[] vint(Carver.Src s, long q) throws IOException {
        long v = 0;
        for (int i = 0; i < 10; i++) {
            int b = s.u8(q + i);
            v |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) return new long[] { v, i + 1 };
        }
        throw new IOException(Lang.t("entier RAR invalide"));
    }

    /** RAR: the blocks are followed up to the end-of-archive block. */
    private static long rar(Carver.Src s, long p) throws IOException {
        long max = p + (64L << 30);
        if (s.u8(p + 6) == 0) {
            long q = p + 7;
            int n = 0;
            boolean main = false;
            while (q < max) {
                int type = s.u8(q + 2), flags = s.u16(q + 3), hsize = s.u16(q + 5);
                if (type < 0x72 || type > 0x7B || hsize < 7) break;
                long add = 0;
                if (type == 0x74 || type == 0x7A) {
                    add = s.u32(q + 7);
                    if ((flags & 0x100) != 0) add |= s.u32(q + 32) << 32;
                } else if ((flags & 0x8000) != 0) {
                    add = s.u32(q + 7);
                }
                if (type == 0x73) main = true;
                if (!main) return -1;
                q += hsize + add;
                n++;
                if (type == 0x7B) return q - p;
            }
            return main && n >= 2 ? q - p : -1;
        }
        long q = p + 8;
        while (q < max) {
            long[] hs = vint(s, q + 4);
            if (hs[0] < 2 || hs[0] > (2 << 20)) return -1;
            long h = q + 4 + hs[1];
            long[] type = vint(s, h), flags = vint(s, h + type[1]);
            long cur = h + type[1] + flags[1], data = 0;
            if (type[0] < 1 || type[0] > 5) return -1;
            if ((flags[0] & 1) != 0) cur += vint(s, cur)[1];
            if ((flags[0] & 2) != 0) data = vint(s, cur)[0];
            if (data < 0 || data > (64L << 30)) return -1;
            q = h + hs[0] + data;
            if (type[0] == 5) return q - p;
        }
        return -1;
    }

    /** TAR: 512-byte headers chained together, up to the two null blocks at the end and the padding after them. */
    private static long tar(Carver.Src s, long p) throws IOException {
        long q = p, max = p + (64L << 30);
        int files = 0;
        while (q < max) {
            byte[] h = s.read(q, 512);
            if (zero(h, 0, 512)) {
                if (files == 0) return -1;
                long end = q + 512;
                if (zero(s.read(end, 512), 0, 512)) end += 512;
                long padded = p + (end - p + 10239) / 10240 * 10240;
                while (end < padded && end + 512 <= s.img.size() && zero(s.read(end, 512), 0, 512)) end += 512;
                return end - p;
            }
            if (!tarChecksum(h, 0)) return files > 0 ? q - p : -1;
            long size = 0;
            if ((h[124] & 0x80) != 0) {
                for (int i = 125; i < 136; i++) size = size << 8 | (h[i] & 0xFF);
            } else {
                for (int i = 124; i < 136; i++) {
                    int c = h[i];
                    if (c >= '0' && c <= '7') size = size * 8 + (c - '0');
                }
            }
            int type = h[156];
            if (type >= '1' && type <= '6') size = 0;
            if (size < 0 || size > (64L << 30)) return -1;
            q += 512 + (size + 511) / 512 * 512;
            files++;
        }
        return -1;
    }

    /** A Windows program (PE): the end of the last section, and of the digital signature if there is one. */
    private static long pe(Carver.Src s, long p, String[] r) throws IOException {
        long lfa = s.u32(p + 0x3C);
        byte[] h = s.read(p + lfa, 24);
        int machine = Bin.u16(h, 4), sections = Bin.u16(h, 6), optSize = Bin.u16(h, 20), chars = Bin.u16(h, 22);
        if (sections < 1 || sections > 96 || optSize < 96 || optSize > 1024) return -1;
        if (machine != 0x14C && machine != 0x8664 && machine != 0xAA64 && machine != 0x1C0 && machine != 0x1C4 && machine != 0x1C2
                && machine != 0x200 && machine != 0xEBC && machine != 0x5064) return -1;
        byte[] opt = s.read(p + lfa + 24, optSize);
        int magic = Bin.u16(opt, 0);
        if (magic != 0x10B && magic != 0x20B) return -1;
        boolean plus = magic == 0x20B;
        int subsystem = Bin.u16(opt, 68);
        long end = Bin.u32(opt, 60);
        int dirs = plus ? 112 : 96;
        long count = Bin.u32(opt, dirs - 4);
        if (count > 4 && dirs + 40 <= optSize) {
            long certOff = Bin.u32(opt, dirs + 32), certSize = Bin.u32(opt, dirs + 36);
            if (certOff > 0 && certSize > 0 && certSize < (64 << 20)) end = Math.max(end, certOff + certSize);
        }
        byte[] st = s.read(p + lfa + 24 + optSize, sections * 40);
        for (int i = 0; i < sections; i++) {
            long rawSize = Bin.u32(st, i * 40 + 16), rawPtr = Bin.u32(st, i * 40 + 20);
            if (rawPtr > 0 && rawSize > 0) end = Math.max(end, rawPtr + rawSize);
        }
        if (end < 512 || end > (2L << 30)) return -1;
        r[0] = (chars & 0x2000) != 0 ? "dll" : subsystem == 1 ? "sys" : subsystem >= 10 && subsystem <= 13 ? "efi" : "exe";
        return end;
    }

    /** A compiled Java class: the constant pool, fields, methods and attributes are followed. */
    private static long javaClass(Carver.Src s, long p) throws IOException {
        int cp = s.u16be(p + 8);
        long q = p + 10;
        for (int i = 1; i < cp; i++) {
            int tag = s.u8(q);
            switch (tag) {
                case 1: q += 3 + s.u16be(q + 1); break;
                case 3: case 4: q += 5; break;
                case 5: case 6: q += 9; i++; break;
                case 7: case 8: case 16: case 19: case 20: q += 3; break;
                case 9: case 10: case 11: case 12: case 17: case 18: q += 5; break;
                case 15: q += 4; break;
                default: return -1;
            }
        }
        q += 6;
        q += 2 + 2L * s.u16be(q);
        for (int pass = 0; pass < 2; pass++) {
            int n = s.u16be(q);
            q += 2;
            for (int i = 0; i < n; i++) {
                int a = s.u16be(q + 6);
                q += 8;
                for (int k = 0; k < a; k++) q += 6 + s.be32(q + 2);
                if (q - p > (64 << 20)) return -1;
            }
        }
        int a = s.u16be(q);
        q += 2;
        for (int k = 0; k < a; k++) q += 6 + s.be32(q + 2);
        return q - p > 32 && q - p < (64 << 20) ? q - p : -1;
    }

    /** A raw image with an MBR table: the first partition must carry a file system; size = end of the last one. */
    private static long mbrImage(Carver.Src s, long p) throws IOException {
        byte[] m = s.read(p, 512);
        long end = 0, first = -1;
        for (int i = 0; i < 4; i++) {
            int e = 446 + 16 * i;
            if (m[e + 4] == 0) continue;
            long lba = Bin.u32(m, e + 8), num = Bin.u32(m, e + 12);
            int type = m[e + 4] & 0xFF;
            if (first < 0 && type != 5 && type != 0x0F && type != 0x85) first = lba;
            end = Math.max(end, lba + num);
        }
        if (first < 0 || p + first * 512 + 2048 > s.img.size()) return -1;
        byte[] f = s.read(p + first * 512, 2048);
        boolean boot = (f[510] & 0xFF) == 0x55 && (f[511] & 0xFF) == 0xAA && ((f[0] & 0xFF) == 0xEB || (f[0] & 0xFF) == 0xE9);
        boolean ext = Bin.u16(f, 1024 + 56) == 0xEF53, hfs = Bin.u16be(f, 1024) == 0x482B || Bin.u16be(f, 1024) == 0x4858;
        boolean other = ascii(f, 0, "XFSB") || ascii(f, 512, "LABELONE") || ascii(f, 0, "LUKS") || ascii(f, 32, "NXSB");
        return boot || ext || hfs || other ? end * 512 : -1;
    }

    /** A VMware VMDK: the end of the last grain named by the tables (or the end marker for a compressed disk). */
    private static long vmdk(Carver.Src s, long p) throws IOException {
        long flags = s.u32(p + 8), capacity = s.u64(p + 12), grain = s.u64(p + 20), descOff = s.u64(p + 28), descSize = s.u64(p + 36);
        long gtes = s.u32(p + 44), gd = s.u64(p + 56), overhead = s.u64(p + 64);
        if (grain < 1 || grain > 65536 || Long.bitCount(grain) != 1 || gtes < 1 || gtes > 65536 || capacity <= 0 || capacity > (1L << 40)
                || overhead <= 0 || overhead > (1 << 24)) return -1;
        boolean compressed = (flags & 0x10000) != 0;
        if (gd == -1L) {
            long q = p + overhead * 512;
            for (long n = 0; n < (1L << 32); n++) {
                long val = s.u64(q), size = s.u32(q + 8);
                if (size > 0) {
                    if (size > grain * 512 * 2 + 4096) return -1;
                    q += (12 + size + 511) / 512 * 512;
                } else {
                    long type = s.u32(q + 12);
                    if (type == 0) return q + 512 - p;
                    if (type > 3 || val > (1 << 22)) return -1;
                    q += 512 + val * 512;
                }
            }
            return -1;
        }
        long end = Math.max(overhead, descOff + descSize);
        long gdes = (capacity + grain * gtes - 1) / (grain * gtes);
        if (gdes > (1 << 22) || gd <= 0 || gd > (1L << 33)) return -1;
        byte[] dir = s.read(p + gd * 512, (int) (gdes * 4));
        int gtBytes = (int) (gtes * 4);
        for (int i = 0; i < gdes; i++) {
            long gt = Bin.u32(dir, 4 * i);
            if (gt == 0) continue;
            end = Math.max(end, gt + (gtBytes + 511) / 512);
            byte[] t = s.read(p + gt * 512, gtBytes);
            for (int k = 0; k < gtes; k++) {
                long g = Bin.u32(t, 4 * k);
                if (g > 1) end = Math.max(end, g + grain);
            }
        }
        if (compressed && end * 512 > s.img.size() - p) {
            // Compressed grains: the last one may be shorter than its decompressed size.
            long last = end - grain;
            end = last + (12 + s.u32(p + last * 512 + 8) + 511) / 512;
        }
        return end * 512;
    }

    /** A dynamic VHD: the end of the last block of the table, plus the 512-byte footer. */
    private static long vhd(Carver.Src s, long p) throws IOException {
        long bat = s.be64(p + 512 + 16), entries = s.be32(p + 512 + 28), block = s.be32(p + 512 + 32);
        if (entries < 1 || entries > (1 << 22) || block < 4096 || Long.bitCount(block) != 1 || bat < 1536 || bat > (1L << 32)) return -1;
        long bitmap = (block / 512 / 8 + 511) / 512 * 512, end = bat + (entries * 4 + 511) / 512 * 512;
        byte[] t = s.read(p + bat, (int) (entries * 4));
        for (int i = 0; i < entries; i++) {
            long e = Bin.be32(t, 4 * i);
            if (e != 0xFFFFFFFFL) end = Math.max(end, e * 512 + bitmap + block);
        }
        return end + 512;
    }

    private static final String VHDX_BAT = "2dc27766f62342009d64115e9bfd4a08", VHDX_META = "8b7ca20647904b9ab8fe575f050f886e",
            VHDX_FILE_PARAMS = "caa16737fa364d43b3b633f0aa44e76b";

    private static String guid(byte[] b, int o) {
        return String.format("%08x%04x%04x%02x%02x%02x%02x%02x%02x%02x%02x", Bin.u32(b, o), Bin.u16(b, o + 4), Bin.u16(b, o + 6), b[o + 8],
                b[o + 9], b[o + 10], b[o + 11], b[o + 12], b[o + 13], b[o + 14], b[o + 15]);
    }

    /** VHDX: the end of the farthest of the regions, the log and the blocks present. */
    private static long vhdx(Carver.Src s, long p) throws IOException {
        long end = 1 << 20;
        for (long h : new long[] { 0x10000, 0x20000 }) {
            if (!s.str(p + h, 4).equals("head")) continue;
            end = Math.max(end, s.u64(p + h + 72) + s.u32(p + h + 68));
        }
        byte[] reg = s.read(p + 0x30000, 65536);
        if (!ascii(reg, 0, "regi")) return -1;
        long count = Bin.u32(reg, 8), batOff = 0, batLen = 0, metaOff = 0;
        if (count > 2047) return -1;
        for (int i = 0; i < count; i++) {
            int e = 16 + 32 * i;
            long off = Bin.u64(reg, e + 16), len = Bin.u32(reg, e + 24);
            String g = guid(reg, e);
            end = Math.max(end, off + len);
            if (g.equals(VHDX_BAT)) {
                batOff = off;
                batLen = len;
            } else if (g.equals(VHDX_META)) {
                metaOff = off;
            }
        }
        if (batOff == 0 || metaOff == 0) return -1;
        byte[] meta = s.read(p + metaOff, 65536);
        if (!ascii(meta, 0, "metadata")) return -1;
        long block = 0;
        int items = Bin.u16(meta, 10);
        for (int i = 0; i < items && 32 + 32 * i + 32 <= meta.length; i++) {
            int e = 32 + 32 * i;
            if (guid(meta, e).equals(VHDX_FILE_PARAMS)) block = s.u32(p + metaOff + Bin.u32(meta, e + 16));
        }
        if (block < (1 << 20) || block > (256 << 20)) return -1;
        for (long q = 0; q < batLen; q += 1 << 16) {
            byte[] t = s.read(p + batOff + q, (int) Math.min(1 << 16, batLen - q));
            for (int i = 0; i + 8 <= t.length; i += 8) {
                long e = Bin.u64(t, i);
                if ((e & 7) >= 6) end = Math.max(end, (e >>> 20 << 20) + block);
            }
        }
        return (end + (1 << 20) - 1) >>> 20 << 20;
    }

    /** QCOW2: the last cluster whose reference count is not zero. */
    private static long qcow2(Carver.Src s, long p) throws IOException {
        long version = s.be32(p + 4), bits = s.be32(p + 20), rt = s.be64(p + 48), rtClusters = s.be32(p + 56);
        if (bits < 9 || bits > 21 || rt <= 0 || rtClusters < 1 || rtClusters > (1 << 16)) return -1;
        long cluster = 1L << bits;
        int order = 4;
        if (version == 3 && s.be32(p + 100) >= 104) order = (int) s.be32(p + 96);
        if (order < 0 || order > 6) return -1;
        long perBlock = cluster * 8 >> order, entries = rtClusters * cluster / 8;
        byte[] table = s.read(p + rt, (int) Math.min(entries * 8, 8 << 20));
        for (int i = table.length / 8 - 1; i >= 0; i--) {
            long block = Bin.be64(table, 8 * i) & 0x00FFFFFFFFFFFE00L;
            if (block == 0) continue;
            byte[] rb = s.read(p + block, (int) cluster);
            int bytes = Math.max(1, (1 << order) / 8);
            for (int k = rb.length - 1; k >= 0; k--) {
                if (rb[k] == 0) continue;
                long idx = order >= 3 ? k / bytes : (long) k * (8 >> order) + (8 >> order) - 1;
                long end = ((long) i * perBlock + idx + 1) * cluster;
                long used = qcow2Used(s, p, bits);
                return used > end - cluster && used < end ? used : end;
            }
        }
        return -1;
    }

    /** End of the data named by the L1 and L2 tables (compressed clusters do not fill their last cluster). */
    private static long qcow2Used(Carver.Src s, long p, long bits) throws IOException {
        long cluster = 1L << bits, l1Size = s.be32(p + 36), l1 = s.be64(p + 40), end = 0;
        if (l1Size > (1 << 22) || l1 <= 0) return -1;
        int shift = (int) (62 - (bits - 8));
        long sizeMask = (1L << (bits - 8)) - 1, offMask = (1L << shift) - 1;
        byte[] t1 = s.read(p + l1, (int) (l1Size * 8));
        end = l1 + l1Size * 8;
        for (int i = 0; i < l1Size; i++) {
            long l2 = Bin.be64(t1, 8 * i) & 0x00FFFFFFFFFFFE00L;
            if (l2 == 0) continue;
            end = Math.max(end, l2 + cluster);
            byte[] t2 = s.read(p + l2, (int) cluster);
            for (int k = 0; k + 8 <= t2.length; k += 8) {
                long e = Bin.be64(t2, k);
                if (e == 0) continue;
                if ((e & (1L << 62)) != 0) {
                    long off = e & offMask, sectors = ((e >>> shift) & sizeMask) + 1;
                    end = Math.max(end, (off & ~511L) + sectors * 512);
                } else {
                    long off = e & 0x00FFFFFFFFFFFE00L;
                    if (off != 0) end = Math.max(end, off + cluster);
                }
            }
        }
        return end;
    }

    /** EnCase E01: sections chained up to "done" or "next". */
    private static long ewf(Carver.Src s, long p) throws IOException {
        long q = 13;
        for (int n = 0; n < 1_000_000; n++) {
            byte[] d = s.read(p + q, 76);
            String type = new String(d, 0, 16, StandardCharsets.ISO_8859_1).trim().replace("\0", "");
            long next = Bin.u64(d, 16);
            if (type.isEmpty() || !type.matches("[a-z0-9]+")) return -1;
            if (type.equals("done") || type.equals("next")) return q + 76;
            if (next <= q || next > (64L << 30)) return -1;
            q = next;
        }
        return -1;
    }

    // ---------------------------------------------------------------- iWork, 3MF

    /** Refines the type of a ZIP archive from its file names: 3MF, Pages, Numbers, Keynote; null otherwise. */
    static String zipKind(Carver.Src s, long p, long cd, long cdSize, String names) throws IOException {
        if (names.contains("3D/") && names.toLowerCase(Locale.ROOT).contains(".model")) return "3mf";
        if (names.contains("buildVersionHistory.plist")) {
            // iWork '09: the document is an XML file whose root tells the type.
            if (names.contains("index.apxl")) return "key";
            if (!names.contains("index.xml")) return null;
            byte[] head = entryHead(s, p, cd, cdSize, "index.xml", 400);
            String h = head == null ? "" : new String(head, StandardCharsets.ISO_8859_1);
            return h.contains("<ls:document") ? "numbers" : h.contains("<sl:document") ? "pages" : null;
        }
        if (!names.contains("Index/Document.iwa")) return null;
        if (names.contains("Index/Slide") || names.contains("Index/MasterSlide") || names.contains("Index/TemplateSlide")) return "key";
        long type = -1;
        try {
            type = iworkType(s, p, cd, cdSize);
        } catch (IOException | RuntimeException e) {
            type = -1;
        }
        if (type == 10000) return "pages";
        if (type == 1) return "numbers";
        return names.contains("Index/Tables/") && !names.contains("Index/DocumentStylesheet") ? "numbers" : "pages";
    }

    /** The first bytes, decompressed, of a file inside a ZIP archive; null if it is missing or unreadable. */
    private static byte[] entryHead(Carver.Src s, long p, long cd, long cdSize, String wanted, int len) throws IOException {
        long q = cd, end = cd + cdSize;
        while (q + 46 <= end && s.u32(q) == 0x02014b50L) {
            int n = s.u16(q + 28), e = s.u16(q + 30), c = s.u16(q + 32);
            if (n == wanted.length() && s.str(q + 46, n).equals(wanted)) {
                long local = p + s.u32(q + 42);
                int method = s.u16(local + 8);
                long data = local + 30 + s.u16(local + 26) + s.u16(local + 28);
                if (method == 0) return s.read(data, len);
                if (method != 8) return null;
                java.util.zip.Inflater inf = new java.util.zip.Inflater(true);
                byte[] out = new byte[len];
                try {
                    inf.setInput(s.read(data, len + 4096));
                    inf.inflate(out);
                } catch (java.util.zip.DataFormatException ex) {
                    return null;
                } finally {
                    inf.end();
                }
                return out;
            }
            q += 46 + n + e + c;
        }
        return null;
    }

    /** Type of the first message of Index/Document.iwa (10000: Pages; 1: Numbers or Keynote). */
    private static long iworkType(Carver.Src s, long p, long cd, long cdSize) throws IOException {
        byte[] d = entryHead(s, p, cd, cdSize, "Index/Document.iwa", 96);
        if (d == null) return -1;
        // Apple Snappy block: 0x00, a 3-byte length, then the decompressed length and the first literal.
        int i = 4;
        while ((d[i] & 0x80) != 0) i++;
        i++;
        int tag = d[i] & 0xFF;
        if ((tag & 3) != 0) return -1;
        int lenBytes = (tag >> 2) >= 60 ? (tag >> 2) - 59 : 0;
        i += 1 + lenBytes;
        while ((d[i] & 0x80) != 0) i++;   // length of ArchiveInfo
        i++;
        if (d[i] != 0x08) return -1;
        i++;
        while ((d[i] & 0x80) != 0) i++;   // identifier
        i++;
        if (d[i] != 0x12) return -1;
        i++;
        while ((d[i] & 0x80) != 0) i++;   // length of MessageInfo
        i++;
        if (d[i] != 0x08) return -1;
        i++;
        long v = 0;
        for (int k = 0; k < 5; k++) {
            v |= (long) (d[i + k] & 0x7F) << (7 * k);
            if ((d[i + k] & 0x80) == 0) break;
        }
        return v;
    }
}

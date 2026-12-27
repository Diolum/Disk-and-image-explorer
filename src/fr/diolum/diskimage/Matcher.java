package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Looks for a text, or for bytes, in blocks of data. A text is looked for in every way it may be stored: UTF-8, the
 * Western code page of Windows, that of DOS, and the two bytes per character of Windows.
 */
final class Matcher {

    /** One way of writing what is looked for: at each place, the two bytes accepted (upper and lower case), or any byte. */
    private static final class Form {
        final byte[] low, up;
        final boolean[] any;
        final int[] shift = new int[256];
        final Charset charset;

        Form(byte[] low, byte[] up, boolean[] any, Charset charset) {
            this.low = low;
            this.up = up;
            this.any = any;
            this.charset = charset;
            // Horspool: how far to move on, from the byte facing the end of the pattern.
            int n = low.length, start = 0;
            for (int i = 0; i < n - 1; i++) if (any != null && any[i]) start = i + 1;
            Arrays.fill(shift, n - start);
            if (any != null && any[n - 1]) Arrays.fill(shift, 1);
            else
                for (int i = start; i < n - 1; i++) shift[low[i] & 0xFF] = shift[up[i] & 0xFF] = n - 1 - i;
        }

        int find(byte[] b, int from, int to) {
            int n = low.length;
            for (int i = from; i + n <= to; i += shift[b[i + n - 1] & 0xFF]) {
                int k = n - 1;
                while (k >= 0 && (b[i + k] == low[k] || b[i + k] == up[k] || any != null && any[k])) k--;
                if (k < 0) return i;
            }
            return -1;
        }
    }

    private final List<Form> forms = new ArrayList<Form>();
    /** Length of the longest form. */
    final int longest;

    private Matcher(List<Form> f) throws IOException {
        forms.addAll(f);
        int n = 0;
        for (Form x : f) n = Math.max(n, x.low.length);
        longest = n;
    }

    static Matcher text(String text, boolean matchCase) throws IOException {
        if (text.isEmpty()) throw new IOException(Lang.t("Rien à chercher : le texte est vide."));
        List<Form> forms = new ArrayList<Form>();
        List<Charset> sets = new ArrayList<Charset>();
        sets.add(StandardCharsets.UTF_8);
        for (String n : new String[] { "windows-1252", "IBM850" }) if (Charset.isSupported(n)) sets.add(Charset.forName(n));
        sets.add(StandardCharsets.UTF_16LE);
        sets.add(StandardCharsets.UTF_16BE);
        next:
        for (Charset c : sets) {
            if (!c.newEncoder().canEncode(text)) continue;
            byte[][] both = matchCase ? new byte[][] { text.getBytes(c), text.getBytes(c) } : cases(text, c);
            for (Form f : forms) if (Arrays.equals(f.low, both[0]) && Arrays.equals(f.up, both[1])) continue next;
            forms.add(new Form(both[0], both[1], null, c));
        }
        return new Matcher(forms);
    }

    /** The text in lower and in upper case; a letter whose two cases do not have the same length is kept as it was typed. */
    private static byte[][] cases(String text, Charset c) {
        java.io.ByteArrayOutputStream low = new java.io.ByteArrayOutputStream(), up = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            String s = new String(Character.toChars(cp));
            i += s.length();
            byte[] l = s.toLowerCase(Locale.ROOT).getBytes(c), u = s.toUpperCase(Locale.ROOT).getBytes(c);
            boolean known = c.newEncoder().canEncode(s.toLowerCase(Locale.ROOT)) && c.newEncoder().canEncode(s.toUpperCase(Locale.ROOT));
            if (!known || l.length != u.length) l = u = s.getBytes(c);
            low.write(l, 0, l.length);
            up.write(u, 0, u.length);
        }
        return new byte[][] { low.toByteArray(), up.toByteArray() };
    }

    /** Bytes in hexadecimal, with or without spaces; ?? stands for any byte. */
    static Matcher hex(String text) throws IOException {
        String s = text.replaceAll("(?i)0x|[\\s,;:-]", "");
        if (s.isEmpty() || s.length() % 2 != 0 || !s.matches("([0-9A-Fa-f]{2}|\\?\\?)+") || s.matches("\\?+"))
            throw new IOException(Lang.t("Octets attendus en hexadécimal, par exemple 55 AA ou 4D 5A ?? 00."));
        byte[] b = new byte[s.length() / 2];
        boolean[] any = new boolean[b.length];
        boolean some = false;
        for (int i = 0; i < b.length; i++) {
            String h = s.substring(2 * i, 2 * i + 2);
            if (h.equals("??")) some = any[i] = true;
            else b[i] = (byte) Integer.parseInt(h, 16);
        }
        List<Form> f = new ArrayList<Form>();
        f.add(new Form(b, b, some ? any : null, null));
        return new Matcher(f);
    }

    /** What was found in a block: the place, the number of bytes, and how it was written (null for bytes). */
    static final class Found {
        int at, length;
        Charset charset;
    }

    /** The first occurrence between from and to, whatever the form, or null. */
    Found find(byte[] b, int from, int to) {
        Found best = null;
        for (Form f : forms) {
            int i = f.find(b, from, best == null ? to : Math.min(to, best.at + f.low.length - 1));
            if (i < 0) continue;
            best = new Found();
            best.at = i;
            best.length = f.low.length;
            best.charset = f.charset;
        }
        return best;
    }

    /** What surrounds an occurrence, on one line, fit for reading: { before, the occurrence, after }. */
    static String[] excerpt(byte[] b, int to, Found f) {
        if (f.charset == null) {
            return new String[] { hex(b, Math.max(0, f.at - 8), f.at) + " ", hex(b, f.at, f.at + f.length), " " + hex(b, f.at + f.length, Math.min(to, f.at + f.length + 16)) };
        }
        boolean wide = f.charset.name().startsWith("UTF-16");
        int before = Math.min(f.at, wide ? 80 : 40), after = Math.min(to - f.at - f.length, wide ? 160 : 80);
        if (wide) {
            before &= ~1;
            after &= ~1;
        }
        return new String[] { clean(new String(b, f.at - before, before, f.charset), true), clean(new String(b, f.at, f.length, f.charset), false),
                clean(new String(b, f.at + f.length, after, f.charset), false) };
    }

    private static String hex(byte[] b, int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) s.append(i > from ? " " : "").append(String.format("%02X", b[i] & 0xFF));
        return s.toString();
    }

    /** The text next to the occurrence, cut at the first thing that is not text. */
    private static String clean(String s, boolean before) {
        StringBuilder o = new StringBuilder();
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(before ? s.length() - 1 - k : k);
            if (c == '\t' || c == '\r' || c == '\n') c = ' ';
            if (c < ' ' || c == '\uFFFD' || c >= 0x7F && c < 0xA0 || Character.getType(c) == Character.UNASSIGNED || Character.getType(c) == Character.PRIVATE_USE) break;
            if (c == ' ' && o.length() > 0 && o.charAt(o.length() - 1) == ' ') continue;
            o.append(c);
        }
        return before ? o.reverse().toString() : o.toString();
    }
}

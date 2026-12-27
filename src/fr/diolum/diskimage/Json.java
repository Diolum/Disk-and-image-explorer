package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Just enough JSON to read the header of a LUKS2 volume: objects become maps, arrays lists, numbers and texts strings. */
final class Json {
    private final String s;
    private int p;

    private Json(String s) { this.s = s; }

    static Map<String, Object> object(String text) throws IOException {
        Json j = new Json(text);
        try {
            return j.map(0);
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            throw j.bad();
        }
    }

    private IOException bad() { return new IOException(Lang.t("texte JSON invalide au caractère ") + p); }

    private char next() {
        while (Character.isWhitespace(s.charAt(p))) p++;
        return s.charAt(p);
    }

    private void expect(char c) throws IOException {
        if (next() != c) throw bad();
        p++;
    }

    private Map<String, Object> map(int depth) throws IOException {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        expect('{');
        if (next() == '}') {
            p++;
            return m;
        }
        while (true) {
            next();
            String k = text();
            expect(':');
            m.put(k, value(depth + 1));
            if (next() == ',') {
                p++;
                continue;
            }
            expect('}');
            return m;
        }
    }

    private Object value(int depth) throws IOException {
        if (depth > 64) throw bad();
        char c = next();
        if (c == '{') return map(depth);
        if (c == '"') return text();
        if (c == '[') {
            List<Object> l = new ArrayList<Object>();
            p++;
            if (next() == ']') {
                p++;
                return l;
            }
            while (true) {
                l.add(value(depth + 1));
                if (next() == ',') {
                    p++;
                    continue;
                }
                expect(']');
                return l;
            }
        }
        int from = p;
        while (",]} \t\r\n".indexOf(s.charAt(p)) < 0) p++;
        if (p == from) throw bad();
        return s.substring(from, p);
    }

    private String text() throws IOException {
        if (s.charAt(p++) != '"') throw bad();
        StringBuilder b = new StringBuilder();
        while (true) {
            char c = s.charAt(p++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                c = s.charAt(p++);
                if (c == 'u') {
                    c = (char) Integer.parseInt(s.substring(p, p + 4), 16);
                    p += 4;
                } else if (c == 'n') {
                    c = '\n';
                } else if (c == 't') {
                    c = '\t';
                } else if (c == 'r') {
                    c = '\r';
                } else if (c == 'b') {
                    c = '\b';
                } else if (c == 'f') {
                    c = '\f';
                }
            }
            b.append(c);
        }
    }
}

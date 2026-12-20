package fr.diolum.diskimage;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.prefs.Preferences;

/**
 * The program's language. The texts in the sources are in French; Lang.t(text) returns their translation when
 * another language is chosen, or the French text when it has none.
 *
 * A translation is a lang_xx.txt file (xx: the language code) stored with the classes; a file of the same name
 * placed next to the .jar completes or corrects it, and is enough to add a language. Format: pairs of quoted
 * lines, the French text then its translation, with Java escapes (\n, \", \\).
 * Empty lines and those starting with # are ignored; "# langue : Name" gives the displayed name.
 *
 * Language choice, by priority: the --langue option or the diskimage.langue property, the Options-menu setting,
 * then the system language (French if the system is in French, English otherwise).
 */
final class Lang {
    private Lang() { }

    private static final String PROPERTY = "diskimage.langue", PREF = "langue";
    private static volatile String code = "fr";
    private static volatile Map<String, String> map = Collections.<String, String>emptyMap();
    /** With -Ddiskimage.langue.manquants=file: texts asked for that have no translation are noted there. */
    private static PrintWriter missing;
    private static final Set<String> reported = new HashSet<String>();

    static {
        String c = System.getProperty(PROPERTY);
        if (c == null) c = saved();
        if (c == null) c = "fr".equals(Locale.getDefault().getLanguage()) ? "fr" : "en";
        set(c);
    }

    /** Translation of a source text, or that text if it has none. */
    static String t(String fr) {
        Map<String, String> m = map;
        if (m.isEmpty()) return fr;
        String s = m.get(fr);
        if (s != null) return s;
        miss(fr);
        return fr;
    }

    /** Code of the current language: fr, en... */
    static String code() { return code; }

    static boolean french() { return "fr".equals(code); }

    /** Number-writing conventions of the current language. */
    static Locale locale() { return french() ? Locale.FRANCE : "en".equals(code) ? Locale.ENGLISH : new Locale(code); }

    /** Switches language. A code with no known translation falls back to French. */
    static void set(String c) {
        c = c == null ? "fr" : c.trim().toLowerCase(Locale.ROOT);
        if (c.equals("français") || c.equals("francais") || c.equals("french")) c = "fr";
        if (c.equals("anglais") || c.equals("english")) c = "en";
        Map<String, String> m = new HashMap<String, String>();
        if (!c.equals("fr") && c.matches("[a-z]{2,8}")) {
            load(Lang.class.getResourceAsStream("lang_" + c + ".txt"), m, null);
            File beside = beside(c);
            if (beside != null && beside.isFile()) {
                try {
                    load(new FileInputStream(beside), m, null);
                } catch (IOException e) {
                    // unreadable file: the built-in translation is enough
                }
            }
        }
        if (m.isEmpty()) c = "fr";
        map = m;
        code = c;
        try {
            Locale.setDefault(locale());
            javax.swing.JComponent.setDefaultLocale(locale());
        } catch (RuntimeException e) {
            // no effect on the program's texts
        }
        String log = System.getProperty(PROPERTY + ".manquants");
        if (log != null && missing == null && !m.isEmpty()) {
            try {
                missing = new PrintWriter(new FileWriter(log, true), true);
            } catch (IOException e) {
                missing = null;
            }
        }
    }

    /** Removes --langue xx (or --language xx) from the arguments and applies that choice. */
    static String[] fromArgs(String[] args) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < args.length; i++) {
            if ((args[i].equals("--langue") || args[i].equals("--language")) && i + 1 < args.length) set(args[++i]);
            else out.add(args[i]);
        }
        return out.toArray(new String[0]);
    }

    /** Available languages: (code, displayed name) pairs, French first. */
    static List<String[]> available() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { "fr", "Français" });
        Set<String> seen = new HashSet<String>();
        seen.add("fr");
        for (String c : new String[] { "en" }) {
            String[] name = { null };
            Map<String, String> m = new HashMap<String, String>();
            load(Lang.class.getResourceAsStream("lang_" + c + ".txt"), m, name);
            if (!m.isEmpty() && seen.add(c)) l.add(new String[] { c, name[0] == null ? c : name[0] });
        }
        File dir = jarFolder();
        File[] files = dir == null ? null : dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName();
                if (!n.matches("lang_[a-z]{2,8}\\.txt")) continue;
                String c = n.substring(5, n.length() - 4);
                String[] name = { null };
                try {
                    load(new FileInputStream(f), new HashMap<String, String>(), name);
                } catch (IOException e) {
                    continue;
                }
                if (seen.add(c)) l.add(new String[] { c, name[0] == null ? c : name[0] });
            }
        }
        return l;
    }

    /** Language chosen in the Options menu, or null. */
    static String saved() {
        try {
            quiet();
            return Preferences.userRoot().node("fr/diolum/diskimage").get(PREF, null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Remembers the language chosen in the Options menu: it takes effect the next time the program starts. */
    static void save(String c) {
        try {
            quiet();
            Preferences p = Preferences.userRoot().node("fr/diolum/diskimage");
            p.put(PREF, c);
            p.flush();
        } catch (Exception e) {
            // setting not saved: the system language will keep being used
        }
    }

    /** On Linux, Java's settings storage prints messages to standard error: silence them. */
    private static void quiet() {
        java.util.logging.Logger.getLogger("java.util.prefs").setLevel(java.util.logging.Level.OFF);
    }

    private static File jarFolder() {
        try {
            File f = new File(Lang.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return f.isFile() ? f.getParentFile() : f;
        } catch (Exception e) {
            return null;
        }
    }

    private static File beside(String c) {
        File dir = jarFolder();
        return dir == null ? null : new File(dir, "lang_" + c + ".txt");
    }

    private static synchronized void miss(String fr) {
        if (missing != null && reported.add(fr)) missing.println(quote(fr));
    }

    private static void load(InputStream in, Map<String, String> m, String[] name) {
        if (in == null) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line, key = null;
            while ((line = r.readLine()) != null) {
                String s = line.trim();
                if (s.startsWith("#")) {
                    if (name != null && s.matches("#\\s*langue\\s*:.*")) name[0] = s.substring(s.indexOf(':') + 1).trim();
                    continue;
                }
                if (s.length() < 2 || s.charAt(0) != '"' || s.charAt(s.length() - 1) != '"') continue;
                String text = unquote(s.substring(1, s.length() - 1));
                if (key == null) key = text;
                else {
                    m.put(key, text);
                    key = null;
                }
            }
        } catch (IOException e) {
            // incomplete translation: the missing texts stay in French
        } finally {
            try {
                in.close();
            } catch (IOException e) {
                // nothing to do
            }
        }
    }

    private static String unquote(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                b.append(c);
                continue;
            }
            char e = s.charAt(++i);
            if (e == 'n') b.append('\n');
            else if (e == 't') b.append('\t');
            else if (e == 'r') b.append('\r');
            else if (e == '0') b.append('\0');
            else if (e == 'u' && i + 4 < s.length()) {
                b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                i += 4;
            } else b.append(e);
        }
        return b.toString();
    }

    private static String quote(String s) {
        return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
                .replace("\0", "\\0") + '"';
    }
}

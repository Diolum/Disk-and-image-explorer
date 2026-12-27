package fr.diolum.diskimage;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.GeneralPath;
import java.awt.geom.Line2D;
import java.awt.geom.RoundRectangle2D;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.swing.Icon;
import javax.swing.UIManager;

/**
 * Icons drawn as vectors (crisp at every size and on high-density screens): toolbar, folders, files by type,
 * disks and partitions. Folders are blue on macOS, yellow elsewhere.
 */
final class Icons {
    private Icons() { }

    static final boolean MAC = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    private static final Map<String, Icon> CACHE = new HashMap<String, Icon>();

    static Icon get(String name, int size) {
        String key = name + "@" + size;
        Icon i = CACHE.get(key);
        if (i == null) {
            i = new Vector(name, size);
            CACHE.put(key, i);
        }
        return i;
    }

    /** Type of a file from its extension, to pick its icon and the text of the Type column. */
    static String kind(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        switch (ext) {
            case "txt": case "log": case "ini": case "cfg": case "conf": case "csv": case "md": case "nfo": case "inf": case "lst":
                return "text";
            case "png": case "jpg": case "jpeg": case "gif": case "bmp": case "tif": case "tiff": case "ico": case "pcx": case "tga":
            case "heic": case "webp": case "svg": case "avif": case "psd": case "psb":
            case "cr2": case "cr3": case "nef": case "arw": case "dng": case "orf": case "rw2": case "raf": case "pef": case "srw":
                return "image";
            case "pdf":
                return "pdf";
            case "zip": case "gz": case "tgz": case "bz2": case "xz": case "7z": case "rar": case "tar": case "z": case "lzh": case "arj":
            case "cab": case "zst":
                return "archive";
            case "wav": case "mp3": case "aif": case "aiff": case "flac": case "ogg": case "m4a": case "wma": case "mid": case "opus":
                return "audio";
            case "mp4": case "mov": case "avi": case "mkv": case "mpg": case "mpeg": case "wmv": case "m4v": case "webm": case "ogv": case "3gp":
                return "video";
            case "c": case "h": case "cpp": case "java": case "py": case "sh": case "js": case "html": case "htm": case "xml": case "json":
            case "pl": case "php": case "css": case "bat": case "cmd": case "asm": case "s": case "pas": case "bas":
                return "code";
            case "exe": case "com": case "dll": case "sys": case "so": case "dylib": case "app": case "bin": case "elf": case "o":
            case "class": case "efi":
                return "exec";
            case "iso": case "img": case "vmdk": case "vdi": case "vhd": case "vhdx": case "qcow2": case "dmg": case "nrg": case "cue":
            case "e01": case "ova": case "hds": case "sparseimage": case "raw":
                return "diskimage";
            case "doc": case "docx": case "rtf": case "odt": case "pages": case "wpd":
                return "word";
            case "xls": case "xlsx": case "ods": case "numbers":
                return "sheet";
            default:
                return "file";
        }
    }

    static String kindLabel(Entry e) {
        if (e.isDir()) return Lang.t("Dossier");
        if (e.isLink()) return Lang.t("Lien");
        if (!e.isFile()) return e.type == 'c' ? Lang.t("Périphérique caractère") : e.type == 'b' ? Lang.t("Périphérique bloc") : e.typeLabel();
        int d = e.name.lastIndexOf('.');
        switch (d > 0 ? e.name.substring(d + 1).toLowerCase(Locale.ROOT) : "") {
            case "cr2": case "cr3": case "nef": case "arw": case "dng": case "orf": case "rw2": case "raf": case "pef": case "srw":
                return Lang.t("Photo RAW");
            case "psd": case "psb": return Lang.t("Image Photoshop");
            case "dwg": return Lang.t("Plan AutoCAD");
            case "rvt": case "rfa": return Lang.t("Maquette Revit");
            case "3mf": case "stl": case "obj": return Lang.t("Modèle 3D");
            case "svg": return Lang.t("Image vectorielle");
            case "key": return Lang.t("Présentation");
            case "pages": return Lang.t("Document Pages");
            case "numbers": return Lang.t("Feuille Numbers");
            case "class": return Lang.t("Classe Java");
            case "java": return Lang.t("Source Java");
            case "dll": case "sys": return Lang.t("Bibliothèque Windows");
            case "exe": return Lang.t("Programme Windows");
            case "ppt": case "pptx": case "odp": return Lang.t("Présentation");
            case "msg": case "pst": return Lang.t("Courrier Outlook");
            case "vsd": return Lang.t("Dessin Visio");
            case "sqlite": return Lang.t("Base SQLite");
            default: break;
        }
        switch (kind(e.name)) {
            case "text": return Lang.t("Texte");
            case "image": return "Image";
            case "pdf": return Lang.t("Document PDF");
            case "archive": return "Archive";
            case "audio": return "Audio";
            case "video": return Lang.t("Vidéo");
            case "code": return Lang.t("Code source");
            case "exec": return Lang.t("Programme");
            case "diskimage": return Lang.t("Image disque");
            case "word": return "Document";
            case "sheet": return Lang.t("Feuille de calcul");
            default:
                int dot = e.name.lastIndexOf('.');
                return dot > 0 && dot < e.name.length() - 1 ? String.format(Lang.t("Fichier %s"), e.name.substring(dot + 1).toUpperCase(Locale.ROOT)) : Lang.t("Fichier");
        }
    }

    static Icon forEntry(Entry e, int size) {
        if (e.isDir()) return get("folder", size);
        if (e.isLink()) return get("link", size);
        if (!e.isFile()) return get("device", size);
        return get(kind(e.name), size);
    }

    static Icon forVolume(Volume v, int size) {
        if (v.fs == null) return get("partition-off", size);
        if (Disk.locked(v)) return get("drive-locked", size);
        if (v.fs instanceof CarvedFs) return get("folder", size);
        String k = v.kind.toLowerCase(Locale.ROOT);
        if (k.contains("iso") || k.contains("udf") || v.name.startsWith(Lang.t("piste"))) return get(k.contains("audio") || v.fs instanceof AudioFs ? "cdaudio" : "cd", size);
        return get("drive", size);
    }

    /** Colour of the toolbar glyphs, matched to the light or dark theme. */
    static Color glyph() {
        if (Theme.dark) return new Color(222, 222, 226);
        Color fg = UIManager.getColor("Label.foreground");
        if (fg == null) fg = Color.DARK_GRAY;
        float[] hsb = Color.RGBtoHSB(fg.getRed(), fg.getGreen(), fg.getBlue(), null);
        return hsb[2] > 0.6f ? new Color(225, 225, 225) : new Color(75, 75, 80);
    }

    private static final class Vector implements Icon {
        final String name;
        final int size;

        Vector(String name, int size) {
            this.name = name;
            this.size = size;
        }

        @Override public int getIconWidth() { return size; }

        @Override public int getIconHeight() { return size; }

        @Override public void paintIcon(Component c, Graphics g0, int x, int y) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.translate(x, y);
            g.scale(size / 32.0, size / 32.0);
            boolean disabled = c != null && !c.isEnabled();
            if (disabled) g.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.35f));
            draw(g);
            g.dispose();
        }

        private void draw(Graphics2D g) {
            switch (name) {
                case "folder": folder(g); break;
                case "file": page(g, null); break;
                case "text": page(g, "text"); break;
                case "code": page(g, "code"); break;
                case "image": page(g, "image"); break;
                case "pdf": page(g, "pdf"); break;
                case "archive": page(g, "archive"); break;
                case "audio": page(g, "audio"); break;
                case "video": page(g, "video"); break;
                case "exec": page(g, "exec"); break;
                case "word": page(g, "word"); break;
                case "sheet": page(g, "sheet"); break;
                case "diskimage": diskImage(g); break;
                case "link": page(g, null); linkBadge(g); break;
                case "device": device(g); break;
                case "drive": drive(g, new Color(150, 156, 166), new Color(105, 110, 120)); break;
                case "usb": usb(g); break;
                case "partition-off": drive(g, new Color(200, 200, 204), new Color(160, 160, 165)); break;
                case "drive-locked": drive(g, new Color(150, 156, 166), new Color(105, 110, 120)); padlock(g); break;
                case "cd": disc(g, false); break;
                case "cdaudio": disc(g, true); break;
                case "image-file": diskImage(g); break;
                default: tool(g); break;
            }
        }

        // ------------------------------------------------------------ items

        private static void folder(Graphics2D g) {
            Color top, bottom, edge, tab;
            if (MAC) {
                top = new Color(120, 190, 250);
                bottom = new Color(70, 155, 238);
                edge = new Color(52, 130, 214);
                tab = new Color(95, 170, 240);
            } else {
                top = new Color(255, 223, 128);
                bottom = new Color(240, 190, 70);
                edge = new Color(205, 150, 40);
                tab = new Color(230, 180, 60);
            }
            GeneralPath back = new GeneralPath();
            back.moveTo(3, 8);
            back.lineTo(3, 6.5);
            back.quadTo(3, 5, 4.5, 5);
            back.lineTo(11.5, 5);
            back.lineTo(14, 7.5);
            back.lineTo(27.5, 7.5);
            back.quadTo(29, 7.5, 29, 9);
            back.lineTo(29, 12);
            back.lineTo(3, 12);
            back.closePath();
            g.setColor(tab);
            g.fill(back);
            RoundRectangle2D body = new RoundRectangle2D.Double(2.5, 10, 27, 17.5, 3, 3);
            g.setPaint(new GradientPaint(0, 10, top, 0, 27, bottom));
            g.fill(body);
            g.setColor(edge);
            g.setStroke(new BasicStroke(0.8f));
            g.draw(body);
            g.setColor(new Color(255, 255, 255, 90));
            g.draw(new Line2D.Double(3.5, 11.2, 28.5, 11.2));
        }

        private static GeneralPath pageShape() {
            GeneralPath p = new GeneralPath();
            p.moveTo(7, 2.5);
            p.lineTo(19.5, 2.5);
            p.lineTo(26, 9);
            p.lineTo(26, 29.5);
            p.lineTo(7, 29.5);
            p.closePath();
            return p;
        }

        private static void page(Graphics2D g, String badge) {
            GeneralPath p = pageShape();
            g.setColor(new Color(0, 0, 0, 30));
            g.translate(0.4, 0.6);
            g.fill(p);
            g.translate(-0.4, -0.6);
            g.setColor(Color.WHITE);
            g.fill(p);
            g.setColor(new Color(165, 168, 175));
            g.setStroke(new BasicStroke(0.9f));
            g.draw(p);
            GeneralPath fold = new GeneralPath();
            fold.moveTo(19.5, 2.5);
            fold.lineTo(19.5, 9);
            fold.lineTo(26, 9);
            g.setColor(new Color(235, 236, 240));
            GeneralPath tri = new GeneralPath(fold);
            tri.closePath();
            g.fill(tri);
            g.setColor(new Color(165, 168, 175));
            g.draw(fold);
            if (badge == null) return;
            switch (badge) {
                case "text":
                    g.setColor(new Color(150, 155, 165));
                    g.setStroke(new BasicStroke(1.1f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    for (int i = 0; i < 6; i++) g.draw(new Line2D.Double(10, 12 + 2.8 * i, i % 3 == 2 ? 18 : 23, 12 + 2.8 * i));
                    break;
                case "code":
                    g.setColor(new Color(70, 120, 210));
                    g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    GeneralPath l = new GeneralPath();
                    l.moveTo(13.5, 14);
                    l.lineTo(10, 18.5);
                    l.lineTo(13.5, 23);
                    g.draw(l);
                    GeneralPath r = new GeneralPath();
                    r.moveTo(19.5, 14);
                    r.lineTo(23, 18.5);
                    r.lineTo(19.5, 23);
                    g.draw(r);
                    g.draw(new Line2D.Double(17.5, 13, 15.5, 24));
                    break;
                case "image": {
                    RoundRectangle2D fr = new RoundRectangle2D.Double(9, 12, 15, 13, 2, 2);
                    g.setPaint(new GradientPaint(0, 12, new Color(130, 195, 250), 0, 25, new Color(200, 230, 255)));
                    g.fill(fr);
                    GeneralPath m = new GeneralPath();
                    m.moveTo(9, 25);
                    m.lineTo(14.5, 18);
                    m.lineTo(18, 22);
                    m.lineTo(20, 20);
                    m.lineTo(24, 25);
                    m.closePath();
                    g.setColor(new Color(70, 165, 90));
                    g.fill(m);
                    g.setColor(new Color(250, 200, 60));
                    g.fill(new Ellipse2D.Double(19.5, 14, 3, 3));
                    break;
                }
                case "pdf":
                    g.setColor(new Color(225, 55, 45));
                    g.fill(new RoundRectangle2D.Double(8.5, 17, 16, 8, 2, 2));
                    label(g, "PDF", 16.5, 23.3, 6.2);
                    break;
                case "word":
                    g.setColor(new Color(45, 105, 200));
                    g.fill(new RoundRectangle2D.Double(8.5, 17, 16, 8, 2, 2));
                    label(g, "DOC", 16.5, 23.3, 5.8);
                    break;
                case "sheet":
                    g.setColor(new Color(40, 150, 80));
                    g.fill(new RoundRectangle2D.Double(8.5, 17, 16, 8, 2, 2));
                    label(g, "XLS", 16.5, 23.3, 6);
                    break;
                case "archive":
                    g.setColor(new Color(120, 120, 128));
                    for (int i = 0; i < 6; i++) g.fill(new java.awt.geom.Rectangle2D.Double(i % 2 == 0 ? 15 : 17, 3 + 2.2 * i, 2, 2));
                    g.setColor(new Color(160, 120, 70));
                    g.fill(new RoundRectangle2D.Double(13.5, 17, 6, 6, 1.5, 1.5));
                    g.setColor(Color.WHITE);
                    g.fill(new java.awt.geom.Rectangle2D.Double(15, 19.5, 3, 1));
                    break;
                case "audio":
                    g.setColor(new Color(235, 75, 120));
                    g.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g.draw(new Line2D.Double(14, 23, 14, 13.5));
                    g.draw(new Line2D.Double(21, 21.5, 21, 12));
                    g.draw(new Line2D.Double(14, 13.5, 21, 12));
                    g.fill(new Ellipse2D.Double(10.5, 21, 4.5, 3.5));
                    g.fill(new Ellipse2D.Double(17.5, 19.5, 4.5, 3.5));
                    break;
                case "video": {
                    g.setColor(new Color(110, 80, 200));
                    g.fill(new RoundRectangle2D.Double(9, 13, 15, 11, 2, 2));
                    GeneralPath t = new GeneralPath();
                    t.moveTo(14.5, 15.5);
                    t.lineTo(19.5, 18.5);
                    t.lineTo(14.5, 21.5);
                    t.closePath();
                    g.setColor(Color.WHITE);
                    g.fill(t);
                    break;
                }
                case "exec":
                    gear(g, 16.5, 19, new Color(110, 115, 125));
                    break;
                default:
                    break;
            }
        }

        private static void label(Graphics2D g, String s, double cx, double base, double size) {
            g.setColor(Color.WHITE);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 10).deriveFont((float) size));
            int w = g.getFontMetrics().stringWidth(s);
            g.drawString(s, (float) (cx - w / 2.0), (float) base);
        }

        private static void gear(Graphics2D g, double cx, double cy, Color c) {
            g.setColor(c);
            for (int i = 0; i < 8; i++) {
                double a = Math.PI * i / 4;
                java.awt.geom.AffineTransform t = g.getTransform();
                g.rotate(a, cx, cy);
                g.fill(new java.awt.geom.Rectangle2D.Double(cx - 1.2, cy - 6.5, 2.4, 3));
                g.setTransform(t);
            }
            g.fill(new Ellipse2D.Double(cx - 4.5, cy - 4.5, 9, 9));
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(cx - 1.8, cy - 1.8, 3.6, 3.6));
        }

        private static void linkBadge(Graphics2D g) {
            g.setColor(Color.WHITE);
            g.fill(new RoundRectangle2D.Double(4, 19, 10, 10, 2.5, 2.5));
            g.setColor(new Color(80, 80, 90));
            g.setStroke(new BasicStroke(0.8f));
            g.draw(new RoundRectangle2D.Double(4, 19, 10, 10, 2.5, 2.5));
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            GeneralPath a = new GeneralPath();
            a.moveTo(6.5, 26.5);
            a.quadTo(6.5, 21.5, 11.5, 21.5);
            g.draw(a);
            GeneralPath h = new GeneralPath();
            h.moveTo(9.5, 19.8);
            h.lineTo(11.6, 21.5);
            h.lineTo(9.5, 23.3);
            g.draw(h);
        }

        private static void device(Graphics2D g) {
            g.setColor(new Color(120, 125, 135));
            g.fill(new RoundRectangle2D.Double(6, 8, 20, 16, 3, 3));
            g.setColor(new Color(200, 205, 210));
            for (int i = 0; i < 5; i++) g.fill(new java.awt.geom.Rectangle2D.Double(8 + 3.5 * i, 24, 2, 4));
            for (int i = 0; i < 5; i++) g.fill(new java.awt.geom.Rectangle2D.Double(8 + 3.5 * i, 4, 2, 4));
        }

        /** A small padlock at the bottom right, for an encrypted volume still locked. */
        private static void padlock(Graphics2D g) {
            g.setColor(new Color(70, 70, 78));
            g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            GeneralPath arc = new GeneralPath();
            arc.moveTo(20.5, 21);
            arc.lineTo(20.5, 18.5);
            arc.quadTo(20.5, 15, 24, 15);
            arc.quadTo(27.5, 15, 27.5, 18.5);
            arc.lineTo(27.5, 21);
            g.draw(arc);
            g.setColor(new Color(245, 190, 60));
            g.fill(new RoundRectangle2D.Double(18, 20.5, 12, 9.5, 2.5, 2.5));
            g.setColor(new Color(150, 105, 20));
            g.setStroke(new BasicStroke(0.8f));
            g.draw(new RoundRectangle2D.Double(18, 20.5, 12, 9.5, 2.5, 2.5));
            g.fill(new Ellipse2D.Double(22.8, 23.6, 2.4, 2.4));
        }

        private static void drive(Graphics2D g, Color a, Color b) {
            RoundRectangle2D box = new RoundRectangle2D.Double(3, 9, 26, 15, 4, 4);
            g.setPaint(new GradientPaint(0, 9, a.brighter(), 0, 24, a));
            g.fill(box);
            g.setColor(b);
            g.setStroke(new BasicStroke(0.9f));
            g.draw(box);
            g.setColor(new Color(255, 255, 255, 110));
            g.draw(new Line2D.Double(5, 10.3, 27, 10.3));
            g.setColor(b.darker());
            g.fill(new java.awt.geom.Rectangle2D.Double(6, 19.5, 12, 1.4));
            g.setColor(new Color(90, 220, 110));
            g.fill(new Ellipse2D.Double(23, 18.6, 3, 3));
        }

        private static void usb(Graphics2D g) {
            g.setColor(new Color(176, 182, 192));
            g.fill(new RoundRectangle2D.Double(19.5, 12, 9, 8, 1.5, 1.5));
            g.setColor(new Color(120, 126, 136));
            g.setStroke(new BasicStroke(0.8f));
            g.draw(new RoundRectangle2D.Double(19.5, 12, 9, 8, 1.5, 1.5));
            g.fill(new java.awt.geom.Rectangle2D.Double(22.5, 14, 2, 1.5));
            g.fill(new java.awt.geom.Rectangle2D.Double(22.5, 16.8, 2, 1.5));
            RoundRectangle2D body = new RoundRectangle2D.Double(3, 9.5, 18, 13, 4, 4);
            g.setPaint(new GradientPaint(0, 9, new Color(80, 150, 235), 0, 23, new Color(40, 105, 205)));
            g.fill(body);
            g.setColor(new Color(30, 85, 175));
            g.draw(body);
            g.setColor(new Color(255, 255, 255, 120));
            g.draw(new Line2D.Double(6, 11, 18, 11));
        }

        private static void disc(Graphics2D g, boolean audio) {
            Ellipse2D d = new Ellipse2D.Double(3, 3, 26, 26);
            g.setPaint(new GradientPaint(3, 3, new Color(235, 238, 245), 29, 29, new Color(175, 185, 205)));
            g.fill(d);
            g.setPaint(new GradientPaint(8, 26, new Color(255, 170, 210, 110), 26, 8, new Color(150, 220, 255, 120)));
            g.fill(new Ellipse2D.Double(6, 6, 20, 20));
            g.setColor(new Color(140, 145, 160));
            g.setStroke(new BasicStroke(0.9f));
            g.draw(d);
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(12.5, 12.5, 7, 7));
            g.setColor(new Color(140, 145, 160));
            g.draw(new Ellipse2D.Double(12.5, 12.5, 7, 7));
            g.fill(new Ellipse2D.Double(14.8, 14.8, 2.4, 2.4));
            if (audio) {
                g.setColor(new Color(235, 75, 120));
                g.fill(new Ellipse2D.Double(20, 20, 9, 9));
                g.setColor(Color.WHITE);
                g.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g.draw(new Line2D.Double(24.5, 22, 24.5, 26));
                g.fill(new Ellipse2D.Double(22.3, 25.3, 2.6, 2));
            }
        }

        private static void diskImage(Graphics2D g) {
            page(g, null);
            g.setColor(new Color(150, 156, 166));
            g.fill(new RoundRectangle2D.Double(9, 14, 15, 11, 2.5, 2.5));
            g.setColor(new Color(105, 110, 120));
            g.setStroke(new BasicStroke(0.8f));
            g.draw(new RoundRectangle2D.Double(9, 14, 15, 11, 2.5, 2.5));
            g.setColor(new Color(90, 220, 110));
            g.fill(new Ellipse2D.Double(20, 21, 2, 2));
        }

        // ------------------------------------------------------------ toolbar

        private void tool(Graphics2D g) {
            g.setColor(glyph());
            g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            GeneralPath p = new GeneralPath();
            switch (name) {
                case "back":
                    p.moveTo(19, 7);
                    p.lineTo(10, 16);
                    p.lineTo(19, 25);
                    g.draw(p);
                    break;
                case "forward":
                    p.moveTo(13, 7);
                    p.lineTo(22, 16);
                    p.lineTo(13, 25);
                    g.draw(p);
                    break;
                case "up":
                    p.moveTo(8, 18);
                    p.lineTo(16, 10);
                    p.lineTo(24, 18);
                    g.draw(p);
                    g.draw(new Line2D.Double(16, 10, 16, 25));
                    break;
                case "open":
                    p.moveTo(4, 25);
                    p.lineTo(4, 8);
                    p.lineTo(11, 8);
                    p.lineTo(13.5, 10.5);
                    p.lineTo(24, 10.5);
                    p.lineTo(24, 14);
                    g.draw(p);
                    GeneralPath q = new GeneralPath();
                    q.moveTo(4, 25);
                    q.lineTo(9, 15);
                    q.lineTo(29, 15);
                    q.lineTo(24, 25);
                    q.closePath();
                    g.draw(q);
                    break;
                case "extract":
                    g.draw(new Line2D.Double(16, 4, 16, 18));
                    p.moveTo(10, 12.5);
                    p.lineTo(16, 18.5);
                    p.lineTo(22, 12.5);
                    g.draw(p);
                    GeneralPath t = new GeneralPath();
                    t.moveTo(5, 19);
                    t.lineTo(5, 27);
                    t.lineTo(27, 27);
                    t.lineTo(27, 19);
                    g.draw(t);
                    break;
                case "extractall":
                    for (int k = 0; k < 2; k++) {
                        double dx = k * 7 - 3.5;
                        g.draw(new Line2D.Double(16 + dx, 4, 16 + dx, 17));
                        GeneralPath a = new GeneralPath();
                        a.moveTo(12 + dx, 13);
                        a.lineTo(16 + dx, 17.5);
                        a.lineTo(20 + dx, 13);
                        g.draw(a);
                    }
                    GeneralPath t2 = new GeneralPath();
                    t2.moveTo(5, 19);
                    t2.lineTo(5, 27);
                    t2.lineTo(27, 27);
                    t2.lineTo(27, 19);
                    g.draw(t2);
                    break;
                case "search":
                    g.draw(new Ellipse2D.Double(6, 6, 14, 14));
                    g.draw(new Line2D.Double(18, 18, 26, 26));
                    break;
                case "add":
                    g.draw(new Line2D.Double(16, 7, 16, 25));
                    g.draw(new Line2D.Double(7, 16, 25, 16));
                    break;
                case "newfolder":
                    p.moveTo(4, 25);
                    p.lineTo(4, 8);
                    p.lineTo(11, 8);
                    p.lineTo(13.5, 10.5);
                    p.lineTo(28, 10.5);
                    p.lineTo(28, 25);
                    p.closePath();
                    g.draw(p);
                    g.draw(new Line2D.Double(16, 14, 16, 22));
                    g.draw(new Line2D.Double(12, 18, 20, 18));
                    break;
                case "rename":
                    p.moveTo(7, 25);
                    p.lineTo(8, 20);
                    p.lineTo(21, 7);
                    p.lineTo(25, 11);
                    p.lineTo(12, 24);
                    p.closePath();
                    g.draw(p);
                    g.draw(new Line2D.Double(18, 10, 22, 14));
                    break;
                case "delete":
                    g.draw(new Line2D.Double(6, 9, 26, 9));
                    p.moveTo(9, 9);
                    p.lineTo(10.5, 27);
                    p.lineTo(21.5, 27);
                    p.lineTo(23, 9);
                    g.draw(p);
                    GeneralPath h = new GeneralPath();
                    h.moveTo(12.5, 9);
                    h.lineTo(13.5, 5);
                    h.lineTo(18.5, 5);
                    h.lineTo(19.5, 9);
                    g.draw(h);
                    g.draw(new Line2D.Double(14, 13, 14.5, 23));
                    g.draw(new Line2D.Double(18, 13, 17.5, 23));
                    break;
                case "save":
                    p.moveTo(6, 5);
                    p.lineTo(22, 5);
                    p.lineTo(27, 10);
                    p.lineTo(27, 27);
                    p.lineTo(6, 27);
                    p.closePath();
                    g.draw(p);
                    g.draw(new java.awt.geom.Rectangle2D.Double(10, 5, 10, 7));
                    g.draw(new java.awt.geom.Rectangle2D.Double(10, 17, 13, 10));
                    break;
                case "preview":
                    p.moveTo(3, 16);
                    p.quadTo(16, 4, 29, 16);
                    p.quadTo(16, 28, 3, 16);
                    p.closePath();
                    g.draw(p);
                    g.fill(new Ellipse2D.Double(12, 12, 8, 8));
                    break;
                case "list":
                    for (int i = 0; i < 4; i++) {
                        g.fill(new Ellipse2D.Double(5, 7.2 + 6 * i, 2.6, 2.6));
                        g.draw(new Line2D.Double(11, 8.5 + 6 * i, 27, 8.5 + 6 * i));
                    }
                    break;
                case "grid":
                    g.setStroke(new BasicStroke(1.8f));
                    for (int i = 0; i < 2; i++)
                        for (int j = 0; j < 2; j++) g.draw(new RoundRectangle2D.Double(6 + 11 * i, 6 + 11 * j, 9, 9, 2.5, 2.5));
                    break;
                case "recover":
                    p.moveTo(6, 4);
                    p.lineTo(16, 4);
                    p.lineTo(21, 9);
                    p.lineTo(21, 13);
                    g.draw(p);
                    GeneralPath pg = new GeneralPath();
                    pg.moveTo(6, 4);
                    pg.lineTo(6, 27);
                    pg.lineTo(13, 27);
                    g.draw(pg);
                    g.draw(new Ellipse2D.Double(14, 15, 9, 9));
                    g.draw(new Line2D.Double(21.8, 22.8, 27, 28));
                    break;
                case "makeimage":
                    // a disk, an arrow, a file
                    g.draw(new RoundRectangle2D.Double(3, 5, 16, 10, 3, 3));
                    g.fill(new Ellipse2D.Double(14, 10, 2.4, 2.4));
                    g.draw(new Line2D.Double(11, 18, 11, 25));
                    p.moveTo(7.5, 21.5);
                    p.lineTo(11, 25.5);
                    p.lineTo(14.5, 21.5);
                    g.draw(p);
                    GeneralPath doc = new GeneralPath();
                    doc.moveTo(19, 18);
                    doc.lineTo(25, 18);
                    doc.lineTo(29, 22);
                    doc.lineTo(29, 28);
                    doc.lineTo(19, 28);
                    doc.closePath();
                    g.draw(doc);
                    break;
                case "mount":
                    // a disk, and an arrow going up to the computer
                    g.draw(new RoundRectangle2D.Double(4, 17, 24, 11, 4, 4));
                    g.fill(new Ellipse2D.Double(22, 21, 3, 3));
                    g.draw(new Line2D.Double(16, 13.5, 16, 4));
                    p.moveTo(11.5, 8.5);
                    p.lineTo(16, 4);
                    p.lineTo(20.5, 8.5);
                    g.draw(p);
                    break;
                case "partitions":
                    // a disk split into partitions, and a magnifier
                    g.draw(new RoundRectangle2D.Double(3, 6, 24, 11, 3, 3));
                    g.draw(new Line2D.Double(11, 6, 11, 17));
                    g.draw(new Line2D.Double(20, 6, 20, 17));
                    g.draw(new Ellipse2D.Double(13, 19, 8, 8));
                    g.draw(new Line2D.Double(20, 26, 24, 29.5));
                    break;
                case "disks":
                    g.draw(new RoundRectangle2D.Double(4, 9, 24, 15, 4, 4));
                    g.draw(new Line2D.Double(8, 19.5, 16, 19.5));
                    g.fill(new Ellipse2D.Double(22, 18, 3, 3));
                    break;
                case "play":
                    p.moveTo(10, 6);
                    p.lineTo(25, 16);
                    p.lineTo(10, 26);
                    p.closePath();
                    g.fill(p);
                    break;
                case "pause":
                    g.fill(new java.awt.geom.Rectangle2D.Double(9, 7, 5, 18));
                    g.fill(new java.awt.geom.Rectangle2D.Double(18, 7, 5, 18));
                    break;
                case "external":
                    g.draw(new java.awt.geom.Rectangle2D.Double(5, 9, 18, 18));
                    g.draw(new Line2D.Double(14, 18, 27, 5));
                    p.moveTo(19, 5);
                    p.lineTo(27, 5);
                    p.lineTo(27, 13);
                    g.draw(p);
                    break;
                case "info":
                    g.draw(new Ellipse2D.Double(4, 4, 24, 24));
                    g.fill(new Ellipse2D.Double(14.6, 8.5, 2.8, 2.8));
                    g.draw(new Line2D.Double(16, 14.5, 16, 23));
                    break;
                default:
                    g.draw(new Ellipse2D.Double(8, 8, 16, 16));
            }
        }
    }
}

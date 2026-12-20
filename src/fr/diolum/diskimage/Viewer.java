package fr.diolum.diskimage;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.swing.BorderFactory;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JToggleButton;
import javax.swing.SwingConstants;
import javax.swing.SwingWorker;
import javax.swing.UIManager;

/**
 * A simple viewer with automatic content detection: images (PNG, JPEG, GIF, BMP), PDF documents, audio (WAV,
 * AIFF), text (UTF-8, UTF-16 or Latin-1) and, for the rest, a hexadecimal view.
 */
final class Viewer extends JPanel {
    private static final long serialVersionUID = 1L;
    private static final int MAX_BYTES = 256 << 20, TEXT_MAX = 4 << 20, HEX_MAX = 1 << 20;

    /** Supplies the content to show (read in the background). */
    interface Source {
        byte[] read(int max) throws IOException;

        /** Copies the whole file (videos, played from a temporary file). */
        default void copy(java.io.OutputStream out) throws IOException { throw new IOException(Lang.t("copie impossible")); }

        /** Identifier of the file, so it is extracted only once. */
        default String key() { return null; }
    }

    /** Files already extracted for playback, by identifier. */
    private static final java.util.Map<String, java.io.File> EXTRACTED = new java.util.HashMap<String, java.io.File>();
    private static java.io.File tempDir;

    private final CardLayout cards = new CardLayout();
    private final JPanel body = new JPanel(cards);
    private final Picture picture = new Picture();
    private final JTextArea text = new JTextArea(), hex = new JTextArea();
    private final JLabel message = new JLabel("", SwingConstants.CENTER);
    private final JLabel kind = new JLabel(" ");
    private final JToggleButton autoB = new JToggleButton(Lang.t("Aperçu")), textB = new JToggleButton(Lang.t("Texte")), hexB = new JToggleButton(Lang.t("Hexa"));
    private final JButton play = new JButton(Lang.t("Lecture"));
    private JPanel head;
    private final JPanel audio = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 40));
    private final boolean compact;
    private final JPanel media = new JPanel(new BorderLayout());
    private final JLabel mediaTitle = new JLabel("", SwingConstants.CENTER), mediaNote = new JLabel("", SwingConstants.CENTER);
    private final JButton mediaSystem = new JButton(Lang.t("Ouvrir avec le lecteur de l'ordinateur"));
    private final javax.swing.JProgressBar mediaProgress = new javax.swing.JProgressBar(0, 1000);
    private transient Source source;
    private String mediaKind = "";
    private final JLabel mediaIcon = new JLabel();
    private byte[] data;
    private String format = "", name = "";
    private long totalSize;
    private int mode; // 0 auto, 1 text, 2 hex
    private transient Clip clip;
    private transient SwingWorker<?, ?> job;
    private int generation;

    Viewer(boolean compact) {
        super(new BorderLayout());
        this.compact = compact;
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        text.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        hex.setEditable(false);
        hex.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        hex.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        message.setForeground(UIManager.getColor("Label.disabledForeground"));
        body.add(picture, "picture");
        body.add(new JScrollPane(text), "text");
        body.add(new JScrollPane(hex), "hex");
        body.add(message, "message");
        audio.add(play);
        body.add(audio, "audio");
        buildMedia();
        body.add(media, "media");
        for (int i = 1; i <= 2; i++) ((JScrollPane) body.getComponent(i)).setBorder(BorderFactory.createEmptyBorder());

        ButtonGroup bg = new ButtonGroup();
        JPanel modes = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        for (final JToggleButton b : new JToggleButton[] { autoB, textB, hexB }) {
            bg.add(b);
            b.setFocusable(false);
            b.putClientProperty("JButton.buttonType", "segmentedCapsule");
            b.putClientProperty("JComponent.sizeVariant", "small");
            modes.add(b);
            b.addActionListener(new ActionListener() {
                @Override public void actionPerformed(ActionEvent e) {
                    mode = b == autoB ? 0 : b == textB ? 1 : 2;
                    render();
                }
            });
        }
        autoB.putClientProperty("JButton.segmentPosition", "first");
        textB.putClientProperty("JButton.segmentPosition", "middle");
        hexB.putClientProperty("JButton.segmentPosition", "last");
        autoB.setSelected(true);
        play.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { toggleAudio(); }
        });
        kind.setFont(kind.getFont().deriveFont(compact ? 11f : 12f));
        kind.setForeground(UIManager.getColor("Label.disabledForeground"));
        head = new JPanel(new BorderLayout(8, 0));
        head.setBorder(BorderFactory.createEmptyBorder(4, 6, 4, 6));
        head.add(modes, BorderLayout.WEST);
        if (compact) {
            kind.setBorder(BorderFactory.createEmptyBorder(3, 2, 0, 0));
            JPanel line = new JPanel(new BorderLayout(6, 0));
            line.setOpaque(false);
            line.add(kind, BorderLayout.CENTER);
            head.add(line, BorderLayout.SOUTH);
        } else {
            head.add(kind, BorderLayout.EAST);
        }
        add(head, BorderLayout.NORTH);
        add(body, BorderLayout.CENTER);
        showMessage("");
    }

    /** Shows an information text (summary of a partition, a disk...). */
    void showInfo(String s) {
        stop();
        data = null;
        text.setText(s);
        text.setCaretPosition(0);
        text.setLineWrap(false);
        cards.show(body, "text");
        kind.setText(" ");
        head.setVisible(false);
    }

    void showMessage(String s) {
        stop();
        data = null;
        message.setText(s);
        cards.show(body, "message");
        kind.setText(" ");
        head.setVisible(false);
    }

    /** Loads and shows a file. */
    void show(final String fileName, final long size, final Source src) {
        stop();
        name = fileName;
        totalSize = size;
        head.setVisible(true);
        final int gen = ++generation;
        message.setText(Lang.t("Lecture..."));
        cards.show(body, "message");
        job = new SwingWorker<byte[], Void>() {
            @Override protected byte[] doInBackground() throws Exception {
                byte[] head = src.read(1 << 16);
                // Videos, sounds and PDF open in the computer's own program: their first bytes are enough here.
                if (mediaType(head, fileName) != null || starts(head, '%', 'P', 'D', 'F') || head.length >= size) return head;
                return src.read(MAX_BYTES);
            }

            @Override protected void done() {
                if (gen != generation) return;
                try {
                    data = get();
                    source = src;
                    detect();
                    render();
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    showMessage(Lang.t("Lecture impossible : ") + c.getMessage());
                }
            }
        };
        job.execute();
    }

    void stop() {
        generation++;
        if (job != null) job.cancel(true);
        if (clip != null) {
            clip.stop();
            clip.close();
            clip = null;
        }
        play.setText(Lang.t("Lecture"));
    }

    // ---------------------------------------------------------------- detection

    private static boolean starts(byte[] b, int... sig) {
        if (b.length < sig.length) return false;
        for (int i = 0; i < sig.length; i++) if (sig[i] >= 0 && (b[i] & 0xFF) != sig[i]) return false;
        return true;
    }

    /** Recognizes a video or audio file from its first bytes; null otherwise. */
    static String mediaType(byte[] b, String fileName) {
        String ext = fileName.toLowerCase(Locale.ROOT).replaceFirst("^.*\\.", "");
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, StandardCharsets.ISO_8859_1);
            if (brand.startsWith("hei") || brand.startsWith("mif") || brand.startsWith("avi") || brand.startsWith("crx")) return null;
            if (brand.startsWith("M4A") || brand.startsWith("M4B")) return Lang.t("Son MPEG-4");
            if (brand.startsWith("qt")) return Lang.t("Vidéo QuickTime");
            if (brand.startsWith("3g")) return Lang.t("Vidéo 3GP");
            return Lang.t("Vidéo MPEG-4");
        }
        if (b.length >= 8 && (starts(b, -1, -1, -1, -1, 'm', 'o', 'o', 'v') || starts(b, -1, -1, -1, -1, 'm', 'd', 'a', 't'))
                && (ext.equals("mov") || ext.equals("mp4"))) return Lang.t("Vidéo QuickTime");
        if (starts(b, 'R', 'I', 'F', 'F') && b.length > 12 && b[8] == 'A' && b[9] == 'V' && b[10] == 'I') return Lang.t("Vidéo AVI");
        if (starts(b, 0x1A, 0x45, 0xDF, 0xA3)) return ext.equals("webm") ? Lang.t("Vidéo WebM") : Lang.t("Vidéo Matroska");
        if (starts(b, 0, 0, 1, 0xBA) || starts(b, 0, 0, 1, 0xB3)) return ext.equals("vob") ? Lang.t("Vidéo DVD (VOB)") : Lang.t("Vidéo MPEG");
        if (b.length > 377 && b[0] == 0x47 && b[188] == 0x47 && b[376] == 0x47) return Lang.t("Vidéo MPEG-TS");
        if (starts(b, 'F', 'L', 'V', 1)) return Lang.t("Vidéo Flash");
        if (starts(b, 0x30, 0x26, 0xB2, 0x75, 0x8E, 0x66, 0xCF, 0x11)) return ext.equals("wma") ? Lang.t("Son Windows Media") : Lang.t("Vidéo Windows Media");
        if (starts(b, 'O', 'g', 'g', 'S')) return ext.equals("ogv") ? Lang.t("Vidéo Ogg") : Lang.t("Son Ogg");
        if (starts(b, 'f', 'L', 'a', 'C')) return Lang.t("Son FLAC");
        if (starts(b, 'I', 'D', '3') || (b.length > 2 && (b[0] & 0xFF) == 0xFF && ((b[1] & 0xE6) == 0xE2) && ext.equals("mp3"))) return Lang.t("Son MP3");
        if (starts(b, '.', 'R', 'M', 'F')) return Lang.t("Vidéo RealMedia");
        return null;
    }

    private void detect() {
        byte[] b = data;
        String m = mediaType(b, name);
        if (m != null) {
            format = "media";
            mediaKind = m;
            return;
        }
        if (starts(b, '%', 'P', 'D', 'F')) format = "pdf";
        else if (starts(b, 0x89, 'P', 'N', 'G') || starts(b, 0xFF, 0xD8, 0xFF) || starts(b, 'G', 'I', 'F', '8')
                || (starts(b, 'B', 'M') && b.length > 26) || starts(b, 'I', 'I', 42, 0) || starts(b, 'M', 'M', 0, 42)) format = "image";
        else if ((starts(b, 'R', 'I', 'F', 'F') && b.length > 12 && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E')
                || (starts(b, 'F', 'O', 'R', 'M') && b.length > 12 && b[8] == 'A' && b[9] == 'I' && b[10] == 'F')) format = "audio";
        else if (looksText(b)) format = "text";
        else format = "binary";
    }

    static boolean looksText(byte[] b) {
        int n = Math.min(b.length, 8192);
        if (n == 0) return true;
        if (starts(b, 0xFF, 0xFE) || starts(b, 0xFE, 0xFF)) return true;
        int bad = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0) return false;
            if (c < 32 && c != 9 && c != 10 && c != 13 && c != 12 && c != 27 && c != 26) bad++;
        }
        return bad * 50 < n;
    }

    static String decode(byte[] b, int max) {
        int n = Math.min(b.length, max);
        if (starts(b, 0xFF, 0xFE)) return new String(b, 2, Math.max(0, n - 2), StandardCharsets.UTF_16LE);
        if (starts(b, 0xFE, 0xFF)) return new String(b, 2, Math.max(0, n - 2), StandardCharsets.UTF_16BE);
        for (int cut = 0; cut <= 3 && cut < n; cut++) {
            try {
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b, 0, n - cut)).toString();
            } catch (CharacterCodingException e) {
                if (n < b.length || cut == 3) continue;
            }
        }
        return new String(b, 0, n, StandardCharsets.ISO_8859_1);
    }

    static String hexDump(byte[] b, int max) {
        int n = Math.min(b.length, max);
        StringBuilder s = new StringBuilder(n * 4 + 64);
        for (int o = 0; o < n; o += 16) {
            s.append(String.format("%08X  ", o));
            for (int i = 0; i < 16; i++) {
                if (o + i < n) s.append(String.format("%02X ", b[o + i] & 0xFF));
                else s.append("   ");
                if (i == 7) s.append(' ');
            }
            s.append(' ');
            for (int i = 0; i < 16 && o + i < n; i++) {
                int c = b[o + i] & 0xFF;
                s.append(c >= 32 && c < 127 ? (char) c : '.');
            }
            s.append('\n');
        }
        return s.toString();
    }

    // ---------------------------------------------------------------- display

    private void render() {
        if (data == null) return;
        String size = Bin.size(totalSize);
        if (mode == 0 && format.equals("media")) {
            renderMedia();
            return;
        }
        if (mode == 1 || (mode == 0 && format.equals("text"))) {
            text.setLineWrap(true);
            String t = decode(data, TEXT_MAX);
            if (data.length > TEXT_MAX || totalSize > data.length) t += Lang.t("\n\n[... début du fichier seulement]");
            text.setText(t);
            text.setCaretPosition(0);
            cards.show(body, "text");
            kind.setText(Lang.t("Texte, ") + size);
            return;
        }
        if (mode == 2 || format.equals("binary")) {
            String h = hexDump(data, HEX_MAX);
            if (data.length > HEX_MAX || totalSize > HEX_MAX) h += Lang.t("\n[... affichage limité au premier Mo]");
            hex.setText(h);
            hex.setCaretPosition(0);
            cards.show(body, "hex");
            kind.setText((format.equals("binary") ? Lang.t("Données binaires, ") : "") + size);
            return;
        }
        if (format.equals("image")) {
            try {
                BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
                if (img == null) throw new IOException(Lang.t("format d'image non pris en charge"));
                picture.set(img);
                cards.show(body, "picture");
                kind.setText("Image " + img.getWidth() + " x " + img.getHeight() + ", " + size);
            } catch (IOException | RuntimeException e) {
                format = "binary";
                render();
            }
            return;
        }
        if (format.equals("pdf")) {
            // PDF files open in the computer's viewer (no PDF library in the program).
            mediaKind = Lang.t("Document PDF");
            renderMedia();
            return;
        }
        if (format.equals("audio")) {
            play.setText(Lang.t("Lecture"));
            cards.show(body, "audio");
            kind.setText(Lang.t("Son, ") + size);
        }
    }

    private void toggleAudio() {
        try {
            if (clip != null && clip.isRunning()) {
                clip.stop();
                play.setText(Lang.t("Lecture"));
                return;
            }
            if (clip == null) {
                AudioInputStream in = AudioSystem.getAudioInputStream(new ByteArrayInputStream(data));
                clip = AudioSystem.getClip();
                clip.open(in);
            }
            if (clip.getFramePosition() >= clip.getFrameLength()) clip.setFramePosition(0);
            clip.start();
            play.setText("Pause");
        } catch (Exception e) {
            play.setText(Lang.t("Lecture impossible"));
        }
    }

    // ---------------------------------------------------------------- video and audio

    private void buildMedia() {
        JPanel holder = new JPanel(new java.awt.GridBagLayout());
        JPanel col = new JPanel();
        col.setLayout(new javax.swing.BoxLayout(col, javax.swing.BoxLayout.Y_AXIS));
        col.setOpaque(false);
        mediaIcon.setIcon(Icons.get("video", compact ? 64 : 96));
        mediaTitle.setFont(mediaTitle.getFont().deriveFont(Font.BOLD));
        mediaNote.setForeground(UIManager.getColor("Label.disabledForeground"));
        mediaNote.setFont(mediaNote.getFont().deriveFont(11f));
        for (JComponent c : new JComponent[] { mediaIcon, mediaTitle, mediaProgress, mediaSystem, mediaNote }) {
            c.setAlignmentX(CENTER_ALIGNMENT);
            col.add(c);
            col.add(javax.swing.Box.createVerticalStrut(8));
        }
        mediaProgress.setVisible(false);
        mediaProgress.setMaximumSize(new Dimension(220, 10));
        mediaSystem.setIcon(Icons.get("external", 14));
        holder.add(col);
        media.add(holder, BorderLayout.CENTER);
        mediaSystem.addActionListener(new ActionListener() {
            @Override public void actionPerformed(ActionEvent e) { prepare(); }
        });
    }

    /** Video or audio, from the format name ("Vidéo AVI", "AVI video"...), in the current language. */
    private static boolean isVideo(String kind) { return kind.toLowerCase(java.util.Locale.ROOT).contains("vid"); }

    private void renderMedia() {
        boolean pdf = format.equals("pdf"), video = isVideo(mediaKind);
        kind.setText(mediaKind + ", " + Bin.size(totalSize));
        mediaTitle.setText(mediaKind);
        mediaIcon.setIcon(Icons.get(pdf ? "pdf" : video ? "video" : "audio", compact ? 64 : 96));
        mediaProgress.setVisible(false);
        cards.show(body, "media");
        mediaNote.setText("<html><center>" + (pdf ? Lang.t("Les PDF s'ouvrent dans le lecteur de l'ordinateur<br>(Aperçu, Edge, Acrobat...).")
                : Lang.t("Les vidéos et les sons s'ouvrent dans le lecteur de l'ordinateur<br>(QuickTime, Films et TV, VLC...).")) + "</center></html>");
    }

    /** Extracts the file to a temporary folder (only once), then opens it with the computer's own program. */
    private void prepare() {
        final Source src = source;
        if (src == null) return;
        final int gen = generation;
        final String key = src.key();
        java.io.File done = key == null ? null : EXTRACTED.get(key);
        if (done != null && done.isFile() && done.length() == totalSize) {
            use(done);
            return;
        }
        mediaSystem.setEnabled(false);
        mediaProgress.setValue(0);
        mediaProgress.setVisible(true);
        mediaNote.setText(Lang.t("Préparation..."));
        final long total = Math.max(1, totalSize);
        new SwingWorker<java.io.File, Integer>() {
            @Override protected java.io.File doInBackground() throws Exception {
                synchronized (Viewer.class) {
                    if (tempDir == null) {
                        tempDir = java.nio.file.Files.createTempDirectory("diskimage-media-").toFile();
                        tempDir.deleteOnExit();
                    }
                }
                String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
                java.io.File f = new java.io.File(java.nio.file.Files.createTempDirectory(tempDir.toPath(), "m").toFile(), safe);
                f.getParentFile().deleteOnExit();
                f.deleteOnExit();
                final long[] written = { 0 };
                java.io.OutputStream out = new java.io.BufferedOutputStream(new java.io.FileOutputStream(f), 1 << 20) {
                    @Override public synchronized void write(byte[] b, int o, int n) throws IOException {
                        if (gen != generation) throw new IOException(Lang.t("annulé"));
                        super.write(b, o, n);
                        written[0] += n;
                        publish((int) (written[0] * 1000 / total));
                    }
                };
                try {
                    src.copy(out);
                } finally {
                    out.close();
                }
                return f;
            }

            @Override protected void process(java.util.List<Integer> v) {
                if (gen == generation) mediaProgress.setValue(v.get(v.size() - 1));
            }

            @Override protected void done() {
                mediaSystem.setEnabled(true);
                mediaProgress.setVisible(false);
                if (gen != generation) return;
                try {
                    java.io.File f = get();
                    if (key != null) EXTRACTED.put(key, f);
                    use(f);
                } catch (Exception e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    mediaNote.setText(Lang.t("Extraction impossible : ") + c.getMessage());
                }
            }
        }.execute();
    }

    /** Opens the extracted file with the computer's own program for it. */
    private void use(java.io.File f) {
        try {
            if (java.awt.Desktop.isDesktopSupported() && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.OPEN))
                java.awt.Desktop.getDesktop().open(f);
            else if (PhysicalDisks.MAC) new ProcessBuilder("open", f.getPath()).start();
            else new ProcessBuilder("xdg-open", f.getPath()).start();
            mediaNote.setText(Lang.t("Ouvert dans le lecteur de l'ordinateur."));
        } catch (IOException e) {
            mediaNote.setText(Lang.t("Aucun lecteur trouvé : ") + e.getMessage());
        }
    }

    static String clock(double s) {
        long t = Math.max(0, Math.round(s));
        return t >= 3600 ? String.format("%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60) : String.format("%d:%02d", t / 60, t % 60);
    }

    /** Image scaled to the available space, without enlarging it. */
    private static final class Picture extends JComponent {
        private static final long serialVersionUID = 1L;
        private transient BufferedImage img;

        void set(BufferedImage i) {
            img = i;
            revalidate();
            repaint();
        }

        @Override public Dimension getPreferredSize() { return new Dimension(10, 10); }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0;
            Color bg = UIManager.getColor("Panel.background");
            g.setColor(bg == null ? Color.WHITE : bg);
            g.fillRect(0, 0, getWidth(), getHeight());
            if (img == null) return;
            double s = Math.min(1.0, Math.min((getWidth() - 16) / (double) img.getWidth(), (getHeight() - 16) / (double) img.getHeight()));
            if (s <= 0) return;
            int w = (int) (img.getWidth() * s), h = (int) (img.getHeight() * s);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            int x = (getWidth() - w) / 2, y = (getHeight() - h) / 2;
            g.setColor(new Color(0, 0, 0, 40));
            g.fillRect(x + 2, y + 3, w, h);
            g.drawImage(img, x, y, w, h, null);
        }
    }

    static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
}

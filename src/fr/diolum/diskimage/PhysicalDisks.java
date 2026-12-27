package fr.diolum.diskimage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * Disks connected to the computer (internal disk, USB stick, memory card...), read sector by sector, without
 * going through the file system of macOS, Windows or Linux. Reading requires administrator rights. These disks
 * are never modified: only "Save as a new image" is possible.
 */
final class PhysicalDisks {
    private PhysicalDisks() { }

    static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    static final boolean MAC = OS.contains("mac"), WINDOWS = OS.contains("win");

    /** A disk of the computer. */
    static final class Info {
        String path, name = "", bus = "", detail = "";
        long size;
        int sector = 512;
        boolean removable, system, virtual;

        String label() {
            String n = name.isEmpty() ? new File(path).getName() : name;
            return n + " (" + Bin.size(size) + ")";
        }

        @Override public String toString() { return label(); }
    }

    /** Reading the disk was refused for lack of administrator rights. */
    static final class NeedAdmin extends IOException {
        private static final long serialVersionUID = 1L;

        NeedAdmin(String m) { super(m); }
    }

    /** Path of a disk: /dev/... on macOS and Linux, \\.\PhysicalDriveN on Windows. */
    static boolean isDevice(File f) {
        String p = f.getPath();
        if (p.startsWith("\\\\.\\") || p.startsWith("//./")) return true;
        return !WINDOWS && p.startsWith("/dev/") && !f.isDirectory();
    }

    // ---------------------------------------------------------------- disk list

    static List<Info> list() throws IOException {
        if (MAC) return listMac();
        if (WINDOWS) return listWindows();
        return listLinux();
    }

    private static List<Info> listMac() throws IOException {
        Map<String, Object> all = plist(run(20, "diskutil", "list", "-plist"));
        List<Info> out = new ArrayList<Info>();
        Object whole = all.get("WholeDisks");
        if (!(whole instanceof List)) return out;
        for (Object o : (List<?>) whole) {
            String id = String.valueOf(o);
            Map<String, Object> d;
            try {
                d = plist(run(20, "diskutil", "info", "-plist", id));
            } catch (IOException e) {
                continue;
            }
            Info i = new Info();
            i.path = "/dev/r" + id;
            i.size = num(d.get("TotalSize"), num(d.get("Size"), 0));
            i.sector = (int) num(d.get("DeviceBlockSize"), 512);
            String media = str(d.get("MediaName"));
            if (media.isEmpty()) media = str(d.get("IORegistryEntryName"));
            i.name = media.isEmpty() ? id : media;
            i.bus = str(d.get("BusProtocol"));
            i.virtual = "Virtual".equalsIgnoreCase(str(d.get("VirtualOrPhysical"))) || "Disk Image".equals(i.bus);
            i.removable = Boolean.TRUE.equals(d.get("RemovableMedia")) || Boolean.TRUE.equals(d.get("Removable"))
                    || Boolean.TRUE.equals(d.get("Ejectable")) || Boolean.FALSE.equals(d.get("Internal"));
            i.system = Boolean.TRUE.equals(d.get("SystemImage")) || id.equals("disk0");
            StringBuilder s = new StringBuilder(id);
            if (!i.bus.isEmpty()) s.append(", ").append(i.bus);
            s.append(i.removable ? Lang.t(", externe") : Lang.t(", interne"));
            String content = str(d.get("Content"));
            if (content.contains("APFS")) s.append(Lang.t(", conteneur APFS"));
            else if (content.contains("GUID")) s.append(", GPT");
            else if (content.contains("FDisk")) s.append(", MBR");
            if (i.virtual) s.append(Lang.t(", virtuel"));
            i.detail = s.toString();
            out.add(i);
        }
        return out;
    }

    private static List<Info> listWindows() throws IOException {
        List<Info> out = new ArrayList<Info>();
        String ps = "Get-Disk | ForEach-Object { '{0}|{1}|{2}|{3}|{4}|{5}|{6}' -f $_.Number,$_.Size,$_.LogicalSectorSize,"
                + "$_.FriendlyName,$_.BusType,$_.IsSystem,$_.IsBoot }";
        String text = null;
        try {
            text = run(30, "powershell", "-NoProfile", "-NonInteractive", "-Command", ps);
        } catch (IOException e) {
            // Windows 7: no Get-Disk
        }
        if (text == null || !text.contains("|")) {
            ps = "Get-WmiObject Win32_DiskDrive | ForEach-Object { '{0}|{1}|{2}|{3}|{4}|False|False' -f $_.Index,$_.Size,"
                    + "$_.BytesPerSector,$_.Model,$_.InterfaceType }";
            text = run(30, "powershell", "-NoProfile", "-NonInteractive", "-Command", ps);
        }
        for (String line : text.split("\r?\n")) {
            String[] f = line.trim().split("\\|", -1);
            if (f.length < 7 || !f[0].matches("\\d+")) continue;
            Info i = new Info();
            i.path = "\\\\.\\PhysicalDrive" + f[0];
            i.size = parse(f[1]);
            i.sector = (int) Math.max(512, parse(f[2]));
            i.name = f[3].trim();
            i.bus = f[4].trim();
            i.removable = i.bus.equalsIgnoreCase("USB") || i.bus.equalsIgnoreCase("SD") || i.bus.equalsIgnoreCase("MMC");
            i.virtual = i.bus.equalsIgnoreCase("File Backed Virtual") || i.bus.equalsIgnoreCase("Virtual");
            i.system = f[5].equalsIgnoreCase("True") || f[6].equalsIgnoreCase("True");
            i.detail = Lang.t("disque ") + f[0] + (i.bus.isEmpty() ? "" : ", " + i.bus) + (i.removable ? Lang.t(", externe") : Lang.t(", interne"))
                    + (i.system ? Lang.t(", disque de Windows") : "");
            out.add(i);
        }
        return out;
    }

    private static List<Info> listLinux() throws IOException {
        List<Info> out = new ArrayList<Info>();
        String text = run(20, "lsblk", "-b", "-d", "-n", "-P", "-o", "NAME,SIZE,MODEL,TRAN,RM,TYPE,LOG-SEC");
        for (String line : text.split("\n")) {
            Map<String, String> m = new LinkedHashMap<String, String>();
            java.util.regex.Matcher x = java.util.regex.Pattern.compile("([A-Z-]+)=\"([^\"]*)\"").matcher(line);
            while (x.find()) m.put(x.group(1), x.group(2));
            String type = m.get("TYPE");
            if (m.get("NAME") == null || !("disk".equals(type) || "rom".equals(type) || "loop".equals(type))) continue;
            Info i = new Info();
            i.path = "/dev/" + m.get("NAME");
            i.size = parse(m.get("SIZE"));
            if (i.size <= 0) continue;
            i.sector = (int) Math.max(512, parse(m.get("LOG-SEC")));
            String model = m.get("MODEL") == null ? "" : m.get("MODEL").trim();
            i.name = model.isEmpty() ? m.get("NAME") : model;
            i.bus = m.get("TRAN") == null ? "" : m.get("TRAN");
            i.removable = "1".equals(m.get("RM")) || "usb".equals(i.bus);
            i.virtual = "loop".equals(type);
            i.detail = m.get("NAME") + (i.bus.isEmpty() ? "" : ", " + i.bus) + (i.removable ? Lang.t(", externe") : Lang.t(", interne"))
                    + (i.virtual ? Lang.t(", fichier monté (loop)") : "");
            out.add(i);
        }
        return out;
    }

    // ---------------------------------------------------------------- reading

    /** Opens a disk of the computer; NeedAdmin when the rights are missing. */
    static DiskImage open(File f) throws IOException {
        Info info = null;
        try {
            for (Info i : list()) if (i.path.equalsIgnoreCase(f.getPath()) || i.path.equals("/dev/r" + f.getName())) info = i;
        } catch (IOException e) {
            // no list: read anyway
        }
        if (info == null) {
            info = new Info();
            info.path = f.getPath();
            info.size = sizeOf(f);
            info.name = f.getName();
        }
        Reader reader;
        try {
            final RandomAccessFile raf = new RandomAccessFile(info.path, "r");
            if (info.size <= 0) {
                try {
                    info.size = raf.length();
                } catch (IOException e) {
                    info.size = 0;
                }
            }
            reader = new Reader() {
                @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
                    raf.seek(pos);
                    int got = 0;
                    while (got < len) {
                        int k = raf.read(b, off + got, len - got);
                        if (k <= 0) break;
                        got += k;
                    }
                    return got;
                }

                @Override public void close() throws IOException { raf.close(); }
            };
        } catch (FileNotFoundException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            boolean denied = m.contains("denied") || m.contains("refus") || m.contains("not permitted") || m.contains("privil");
            if (!denied) throw new IOException(Lang.t("Disque introuvable : ") + info.path);
            final Helper h = Helper.running();
            if (h == null) throw new NeedAdmin(Lang.t("La lecture de ") + info.label() + Lang.t(" demande les droits d'administrateur."));
            final String path = info.path;
            reader = new Reader() {
                @Override public int read(long pos, byte[] b, int off, int len) throws IOException { return h.read(path, pos, b, off, len); }

                @Override public void close() { }
            };
        }
        if (info.size <= 0) {
            reader.close();
            throw new IOException(Lang.t("Taille du disque inconnue : ") + info.path);
        }
        Device d = new Device(reader, info);
        d.read(0, new byte[512], 0, 512);
        return d;
    }

    private static long sizeOf(File f) {
        try {
            if (!MAC && !WINDOWS) {
                String n = f.getName();
                File s = new File("/sys/class/block/" + n + "/size");
                if (s.isFile()) return Long.parseLong(new String(java.nio.file.Files.readAllBytes(s.toPath())).trim()) * 512;
            }
        } catch (IOException | NumberFormatException e) {
            // size asked of the file afterwards
        }
        return 0;
    }

    /** Raw reading of a disk: directly, or through the reader started with administrator rights. */
    interface Reader {
        int read(long pos, byte[] b, int off, int len) throws IOException;

        void close() throws IOException;
    }

    /** A disk read in blocks aligned on sectors, as macOS and Windows require. */
    static final class Device extends DiskImage {
        private static final int MAX_READ = 4 << 20;
        private final Reader raf;
        final Info info;
        private final int sector;
        /** Short of data inside the disk: an error rather than zeros. */
        boolean strict;

        Device(Reader raf, Info info) {
            this.raf = raf;
            this.info = info;
            sector = Math.max(512, info.sector);
        }

        @Override public long size() { return info.size; }

        @Override public String description() { return info.label() + Lang.t(", disque de l'ordinateur, ") + info.path; }

        String label() { return info.label(); }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            long end = Math.min(pos + len, info.size);
            if (pos < 0 || pos >= end) {
                Arrays.fill(buf, off, off + len, (byte) 0);
                return;
            }
            if (end < pos + len) Arrays.fill(buf, off + (int) (end - pos), off + len, (byte) 0);
            long p = pos;
            while (p < end) {
                long a = p / sector * sector;
                long b = Math.min((end + sector - 1) / sector * sector, a + MAX_READ);
                byte[] t = new byte[(int) (b - a)];
                int got = Math.max(0, raf.read(a, t, 0, t.length));
                int from = (int) (p - a), n = (int) Math.min(end - p, t.length - from);
                int have = Math.max(0, Math.min(n, got - from));
                if (strict && have < n) throw new IOException(Lang.t("lecture incomplète"));
                System.arraycopy(t, from, buf, off + (int) (p - pos), have);
                if (have < n) Arrays.fill(buf, off + (int) (p - pos) + have, off + (int) (p - pos) + n, (byte) 0);
                p += n;
            }
        }

        @Override public String writeRefusal() {
            return Lang.t("les disques de l'ordinateur ne sont pas modifiés ; « Enregistrer sous une nouvelle image » reste possible");
        }

        @Override public void close() throws IOException { raf.close(); }
    }

    // ---------------------------------------------------------------- administrator rights

    /** True when administrator rights are obtained through the reader (macOS, Linux) rather than by restarting the program. */
    static boolean usesHelper() { return !WINDOWS; }

    /**
     * A disk reader started with administrator rights (DiskHelper, no window). The program's window stays the
     * user's; it asks the reader for sectors through two named pipes placed in a temporary folder that only the user
     * can open.
     */
    static final class Helper {
        private static Helper instance;
        private final Process proc;
        private final java.io.DataOutputStream out;
        private final java.io.DataInputStream in;

        private Helper(Process proc, java.io.DataOutputStream out, java.io.DataInputStream in) {
            this.proc = proc;
            this.out = out;
            this.in = in;
        }

        static synchronized Helper running() { return instance; }

        /** Starts the reader; the system asks for the password. Returns null if the user cancelled. */
        static synchronized Helper start() throws IOException {
            if (instance != null) return instance;
            java.io.OutputStream[] o = new java.io.OutputStream[1];
            InputStream[] i = new InputStream[1];
            Process[] p = new Process[1];
            if (!elevate(DiskHelper.class.getName(), pipes(), Lang.t("DiskImage Explorer a besoin du mot de passe d'un administrateur pour lire les disques de l'ordinateur."), o, i, p)) return null;
            instance = new Helper(p[0], new java.io.DataOutputStream(new java.io.BufferedOutputStream(o[0])),
                    new java.io.DataInputStream(new java.io.BufferedInputStream(i[0], 1 << 16)));
            return instance;
        }

        synchronized int read(String path, long pos, byte[] b, int off, int len) throws IOException {
            try {
                out.writeUTF(path);
                out.writeLong(pos);
                out.writeInt(len);
                out.flush();
                int n = in.readInt();
                if (n < 0) throw new IOException(in.readUTF());
                in.readFully(b, off, n);
                return n;
            } catch (java.io.EOFException e) {
                synchronized (Helper.class) {
                    instance = null;
                }
                throw new IOException(Lang.t("le lecteur de disques s'est arrêté"));
            }
        }
    }

    /** Two named pipes, « req » and « resp », in a new folder that only the user can open. */
    static File pipes() throws IOException {
        File dir = java.nio.file.Files.createTempDirectory("diskimage-",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))).toFile();
        File req = new File(dir, "req"), resp = new File(dir, "resp");
        run(10, "mkfifo", "-m", "600", req.getPath(), resp.getPath());
        dir.deleteOnExit();
        req.deleteOnExit();
        resp.deleteOnExit();
        return dir;
    }

    /** elevate, for a helper whose process does not matter. */
    static boolean elevate(String mainClass, File dir, String prompt, java.io.OutputStream[] out, InputStream[] in, String... more) throws IOException {
        return elevate(mainClass, dir, prompt, out, in, new Process[1], more);
    }

    /**
     * Starts a helper of the program with administrator rights; the system asks for the password. It is reached through the
     * pipes in dir, given to it as first argument. Returns false if the user gave up.
     */
    static boolean elevate(String mainClass, File dir, String prompt, java.io.OutputStream[] out, InputStream[] in, Process[] started, String... more) throws IOException {
        final File req = new File(dir, "req"), resp = new File(dir, "resp");
        List<String> cmd = javaCommand(mainClass);
        cmd.add(1, "-Djava.awt.headless=true");
        cmd.add(dir.getPath());
        cmd.addAll(java.util.Arrays.asList(more));
        Process p;
        if (MAC) {
            StringBuilder sh = new StringBuilder();
            for (String a : cmd) sh.append(shQuote(a)).append(' ');
            sh.append("2>").append(shQuote(new File(dir, "erreurs.txt").getPath()));
            String script = "do shell script \"" + sh.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\" with prompt \"" + prompt.replace("\"", "'")
                    + "\" with administrator privileges";
            p = new ProcessBuilder("osascript", "-e", script).redirectErrorStream(true).start();
        } else {
            List<String> c = new ArrayList<String>();
            String launcher = System.getProperty("diskimage.lanceur", "pkexec");
            if (!launcher.isEmpty()) c.add(launcher);
            c.addAll(cmd);
            try {
                p = new ProcessBuilder(c).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new IOException(Lang.t("pkexec est absent : lancez le programme avec sudo"));
            }
        }
        started[0] = p;
        out[0] = connect(p, new java.util.concurrent.Callable<java.io.OutputStream>() {
            @Override public java.io.OutputStream call() throws IOException { return new java.io.FileOutputStream(req); }
        }, req, false);
        if (out[0] == null) return failed(p);
        in[0] = connect(p, new java.util.concurrent.Callable<InputStream>() {
            @Override public InputStream call() throws IOException { return new java.io.FileInputStream(resp); }
        }, resp, true);
        if (in[0] == null) {
            out[0].close();
            return failed(p);
        }
        return true;
    }

    /** false when the user gave up, an error otherwise. */
    private static boolean failed(Process p) throws IOException {
        String msg = readAll(p.getInputStream(), StandardCharsets.UTF_8).trim();
        String low = msg.toLowerCase(Locale.ROOT);
        if (low.contains("-128") || low.contains("cancel") || low.contains("annul") || low.contains("dismissed")
                || low.contains("not authorized") || p.exitValue() == 126 || p.exitValue() == 127) return false;
        throw new IOException(msg.isEmpty() ? Lang.t("le lecteur de disques n'a pas démarré (code ") + p.exitValue() + ")" : msg);
    }

    /** Opens a named pipe; if the reader stops first (password cancelled), unblocks the open and returns null. */
    private static <T> T connect(Process proc, java.util.concurrent.Callable<T> open, File fifo, boolean reading) throws IOException {
        java.util.concurrent.FutureTask<T> task = new java.util.concurrent.FutureTask<T>(open);
        Thread t = new Thread(task, Lang.t("ouverture du lecteur de disques"));
        t.setDaemon(true);
        t.start();
        long end = System.currentTimeMillis() + 5 * 60 * 1000;
        while (true) {
            try {
                return task.get(200, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                if (proc.isAlive() && System.currentTimeMillis() < end) continue;
                // Opening the other end releases the blocked thread, which closes right away.
                try {
                    java.io.Closeable c = reading ? new java.io.FileOutputStream(fifo) : new java.io.FileInputStream(fifo);
                    c.close();
                    T v = task.get(2, TimeUnit.SECONDS);
                    if (v instanceof java.io.Closeable) ((java.io.Closeable) v).close();
                } catch (Exception ignored) {
                    // already released
                }
                if (proc.isAlive()) proc.destroy();
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrompu");
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IOException(e.getCause() == null ? e.toString() : e.getCause().getMessage());
            }
        }
    }

    /** A command that runs a class of the program with the same Java and the same .jar file. */
    static List<String> javaCommand(String mainClass) throws IOException {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + (WINDOWS ? "javaw.exe" : "java");
        String cp;
        try {
            cp = new File(PhysicalDisks.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        } catch (Exception e) {
            throw new IOException(Lang.t("emplacement du programme inconnu"));
        }
        List<String> args = new ArrayList<String>();
        args.add(java);
        args.add("-cp");
        args.add(cp.toLowerCase(Locale.ROOT).endsWith(".jar") ? cp : cp + File.pathSeparator + System.getProperty("java.class.path"));
        args.add(mainClass);
        return args;
    }

    /** Restarts the program with administrator rights, on this disk. Returns false if the user refused. */
    static boolean relaunchAsAdmin(String devicePath) throws IOException {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + (WINDOWS ? "javaw.exe" : "java");
        String cp;
        try {
            cp = new File(PhysicalDisks.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        } catch (Exception e) {
            throw new IOException(Lang.t("emplacement du programme inconnu"));
        }
        boolean jar = cp.toLowerCase(Locale.ROOT).endsWith(".jar");
        List<String> args = new ArrayList<String>();
        args.add(java);
        if (MAC) args.add("-Dapple.awt.application.name=" + Main.NAME);
        if (jar) {
            args.add("-jar");
            args.add(cp);
        } else {
            args.add("-cp");
            args.add(cp + File.pathSeparator + System.getProperty("java.class.path"));
            args.add(Main.class.getName());
        }
        if (devicePath != null) args.add(devicePath);
        Process p;
        if (MAC) {
            StringBuilder sh = new StringBuilder();
            for (String a : args) sh.append(shQuote(a)).append(' ');
            sh.append("> /dev/null 2>&1 &");
            String script = "do shell script \"" + sh.toString().replace("\\", "\\\\").replace("\"", "\\\"")
                    + Lang.t("\" with prompt \"DiskImage Explorer a besoin des droits d'administrateur pour lire les disques de l'ordinateur.\"")
                    + " with administrator privileges";
            p = new ProcessBuilder("osascript", "-e", script).redirectErrorStream(true).start();
        } else if (WINDOWS) {
            StringBuilder al = new StringBuilder();
            for (int i = 1; i < args.size(); i++) {
                if (al.length() > 0) al.append(',');
                al.append(psQuote("\"" + args.get(i) + "\""));
            }
            String cmd = "Start-Process -FilePath " + psQuote(args.get(0)) + " -ArgumentList " + al + " -Verb RunAs";
            p = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command", cmd).redirectErrorStream(true).start();
        } else {
            List<String> c = new ArrayList<String>();
            c.add("pkexec");
            c.add("env");
            if (System.getenv("DISPLAY") != null) c.add("DISPLAY=" + System.getenv("DISPLAY"));
            if (System.getenv("XAUTHORITY") != null) c.add("XAUTHORITY=" + System.getenv("XAUTHORITY"));
            c.addAll(args);
            try {
                new ProcessBuilder(c).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new IOException(Lang.t("pkexec est absent : lancez le programme avec sudo"));
            }
            return true;
        }
        String out = readAll(p.getInputStream(), Charset.defaultCharset());
        try {
            p.waitFor(5, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (p.isAlive()) return true;
        if (p.exitValue() == 0) return true;
        if (out.contains("-128") || out.toLowerCase(Locale.ROOT).contains("cancel") || out.toLowerCase(Locale.ROOT).contains("annul")
                || out.toLowerCase(Locale.ROOT).contains("operation was canceled")) return false;
        throw new IOException(out.trim().isEmpty() ? Lang.t("relance impossible") : out.trim());
    }

    static String shQuote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    static String psQuote(String s) { return "'" + s.replace("'", "''") + "'"; }

    /**
     * Applies a repair with administrator rights, by starting the repair helper through the system's password
     * prompt. The plan is written to a private file; the helper reads it, writes the disk and reports each step on
     * its output, which is forwarded to the log. Throws if it fails or the user cancels.
     */
    static void repairElevated(Repair r, Repair.Log log) throws IOException {
        if (WINDOWS) throw new IOException(Lang.t("Sous Windows, relancez le programme en tant qu'administrateur (clic droit, « Exécuter en tant qu'administrateur ») pour réparer un disque."));
        File dir = java.nio.file.Files.createTempDirectory("diskimage-rep-",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))).toFile();
        dir.deleteOnExit();
        File plan = new File(dir, "plan");
        r.serialize(plan);
        plan.deleteOnExit();
        List<String> cmd = javaCommand(DiskRepairHelper.class.getName());
        cmd.add(1, "-Djava.awt.headless=true");
        cmd.add(plan.getPath());
        Process p;
        if (MAC) {
            StringBuilder sh = new StringBuilder();
            for (String a : cmd) sh.append(shQuote(a)).append(' ');
            sh.append("2>&1");
            String script = "do shell script \"" + sh.toString().replace("\\", "\\\\").replace("\"", "\\\"")
                    + Lang.t("\" with prompt \"DiskImage Explorer a besoin du mot de passe d'un administrateur pour réparer le disque.\"")
                    + " with administrator privileges";
            p = new ProcessBuilder("osascript", "-e", script).redirectErrorStream(true).start();
        } else {
            List<String> c = new ArrayList<String>();
            String launcher = System.getProperty("diskimage.lanceur", "pkexec");
            if (!launcher.isEmpty()) c.add(launcher);
            c.addAll(cmd);
            try {
                p = new ProcessBuilder(c).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new IOException(Lang.t("pkexec est absent : lancez le programme avec sudo"));
            }
        }
        String out = readAll(p.getInputStream(), StandardCharsets.UTF_8);
        try {
            p.waitFor(30, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String error = null;
        for (String line : out.split("\r?\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.equals("OK")) continue;
            if (t.startsWith("ERREUR:")) error = t.substring(7).trim();
            else log.step(line);
        }
        if (error != null) throw new IOException(error);
        if (p.isAlive() || p.exitValue() != 0) {
            String low = out.toLowerCase(Locale.ROOT);
            if (low.contains("-128") || low.contains("cancel") || low.contains("annul") || low.contains("dismissed") || low.contains("not authorized"))
                throw new IOException(Lang.t("réparation annulée"));
            if (!out.trim().isEmpty()) throw new IOException(out.trim());
            throw new IOException(Lang.t("la réparation a échoué (code ") + (p.isAlive() ? "?" : p.exitValue()) + ")");
        }
    }

    // ---------------------------------------------------------------- tools

    static String run(int seconds, String... cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = readAll(p.getInputStream(), WINDOWS ? Charset.defaultCharset() : StandardCharsets.UTF_8);
        try {
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                p.destroy();
                throw new IOException(cmd[0] + Lang.t(" ne répond pas"));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrompu");
        }
        if (p.exitValue() != 0) throw new IOException(cmd[0] + Lang.t(" : ") + out.trim());
        return out;
    }

    private static String readAll(InputStream in, Charset cs) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] t = new byte[8192];
        int n;
        while ((n = in.read(t)) > 0) b.write(t, 0, n);
        return new String(b.toByteArray(), cs);
    }

    private static long parse(String s) {
        try {
            return s == null ? 0 : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static long num(Object o, long def) { return o instanceof Number ? ((Number) o).longValue() : def; }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

    /** Reads a macOS XML plist: dictionaries, arrays, strings, numbers and booleans. */
    static Map<String, Object> plist(String xml) throws IOException {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setValidating(false);
            f.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            f.setExpandEntityReferences(false);
            Element root = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
            for (Node n = root.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element) {
                    Object v = value((Element) n);
                    if (v instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> m = (Map<String, Object>) v;
                        return m;
                    }
                }
            }
        } catch (Exception e) {
            throw new IOException(Lang.t("réponse de diskutil illisible"));
        }
        return new LinkedHashMap<String, Object>();
    }

    private static Object value(Element e) {
        String t = e.getTagName();
        if (t.equals("dict")) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            String key = null;
            for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!(n instanceof Element)) continue;
                Element c = (Element) n;
                if (c.getTagName().equals("key")) key = c.getTextContent();
                else if (key != null) {
                    m.put(key, value(c));
                    key = null;
                }
            }
            return m;
        }
        if (t.equals("array")) {
            List<Object> l = new ArrayList<Object>();
            for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) if (n instanceof Element) l.add(value((Element) n));
            return l;
        }
        if (t.equals("integer")) return parse(e.getTextContent());
        if (t.equals("true")) return Boolean.TRUE;
        if (t.equals("false")) return Boolean.FALSE;
        return e.getTextContent();
    }
}

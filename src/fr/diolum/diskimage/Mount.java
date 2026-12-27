package fr.diolum.diskimage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes the open disk appear in the Finder or in the Explorer as if it were mounted, read only, whatever its file
 * systems. The program runs a small file server that only this computer can reach, and asks the system to connect to it
 * with the tools it already has: the NFS client of macOS, the WebDAV client of Windows. The disk stays mounted as long as
 * the program is open.
 */
final class Mount implements Closeable {
    /** Windows does not open files larger than this by WebDAV, unless a setting is changed (4 GB at most). */
    static final long WINDOWS_LIMIT = 50000000, WINDOWS_MOST = 0xFFFFFFFFL;
    private static final String PARAMETERS = "HKLM\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters";

    /** Windows needs its WebClient service, which is stopped or disabled: an administrator can start it. */
    static final class NeedService extends IOException {
        private static final long serialVersionUID = 1L;

        NeedService(String m) { super(m); }
    }

    final Disk disk;
    /** Name of the mounted disk. */
    final String name;
    private final List<Volume> volumes;
    private MountTree tree;
    private final String word = word();
    private NfsServer nfs;
    private DavServer dav;
    /** What to open to see the files: a folder, a drive, or an address (Linux). */
    private String place;
    /** Folder made to receive the disk (macOS). */
    private File point;
    private final Runnable gone;
    private boolean closed, closing;
    private Thread atExit;

    /**
     * Mounts these volumes of the disk. gone is called, from another thread, if the disk is ejected from the Finder.
     */
    Mount(Disk disk, List<Volume> volumes, Runnable gone) throws IOException {
        this.disk = disk;
        this.gone = gone;
        this.volumes = volumes;
        if (volumes.isEmpty()) throw new IOException(Lang.t("Aucune partition lisible à monter."));
        name = name(disk, volumes);
        tree = new MountTree(disk, volumes, !PhysicalDisks.MAC);
        boolean ok = false;
        try {
            if (PhysicalDisks.MAC) mac();
            else if (PhysicalDisks.WINDOWS) windows();
            else {
                dav = new DavServer(tree, word, name);
                place = "dav:" + dav.address();
            }
            ok = true;
        } finally {
            if (!ok) close();
        }
        // The system must never be left with a disk whose server is gone.
        atExit = new Thread("démontage") {
            @Override public void run() { close(); }
        };
        Runtime.getRuntime().addShutdownHook(atExit);
    }

    /** Where the files are: a folder (macOS), a drive (Windows), or an address to type in the file manager (Linux). */
    String place() { return place; }

    /** The name of the image without its extension, and the partition when there is only one. */
    static String name(Disk disk, List<Volume> volumes) {
        String s = disk.displayName();
        int dot = s.lastIndexOf('.');
        if (!disk.isDevice() && dot > 0 && s.length() - dot <= 13) s = s.substring(0, dot);
        if (volumes.size() == 1 && MountTree.mountable(disk).size() > 1) s += " " + volumes.get(0).name;
        s = Extractor.portable(s, new HashSet<String>()).trim();
        return s.length() > 60 ? s.substring(0, 60).trim() : s;
    }

    private static String word() {
        SecureRandom r = new SecureRandom();
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 20; i++) s.append("abcdefghijkmnpqrstuvwxyz23456789".charAt(r.nextInt(32)));
        return s.toString();
    }

    // ---------------------------------------------------------------- macOS

    private void mac() throws IOException {
        nfs = new NfsServer(tree, word, new Runnable() {
            @Override public void run() { ejected(); }
        });
        File home = new File(System.getProperty("user.home"), Main.NAME);
        point = new File(home, name);
        for (int n = 2; point.exists() && !(point.isDirectory() && point.delete()); n++) point = new File(home, name + " " + n);
        if (!point.mkdirs()) throw new IOException(Lang.t("Impossible de créer le dossier ") + point);
        try {
            PhysicalDisks.run(60, macCommand(nfs.port(), "/" + word + "/" + ascii(name), point.getPath()));
            place = point.getPath();
        } catch (IOException e) {
            // Second way, slower with large files: WebDAV, that the Finder mounts itself in /Volumes.
            removePoint();
            nfs.close();
            nfs = null;
            tree.close();
            tree = new MountTree(disk, volumes, true);
            dav = new DavServer(tree, word, name);
            try {
                PhysicalDisks.run(60, "/usr/bin/osascript", "-e", "mount volume \"http:" + dav.address() + "\"");
                place = mountedFrom(PhysicalDisks.run(20, "/sbin/mount"), ":" + dav.port() + "/");
            } catch (IOException x) {
                throw new IOException(Lang.t("macOS a refusé de monter le disque.") + "\n" + e.getMessage() + "\n" + x.getMessage());
            }
            if (place == null) throw new IOException(Lang.t("macOS a refusé de monter le disque.") + "\n" + e.getMessage());
        }
    }

    /**
     * The mount command. No administrator is needed: the folder belongs to the user. If the program ever stopped without
     * unmounting, macOS lets go of the disk by itself after two minutes (deadtimeout) rather than wait for ever.
     */
    static String[] macCommand(int port, String path, String folder) {
        return new String[] { "/sbin/mount", "-t", "nfs", "-o", "rdonly,nosuid,nodev,vers=3,tcp,port=" + port + ",mountport=" + port
                + ",soft,intr,locallocks,rdirplus,rsize=65536,readahead=16,timeo=300,retrans=3,deadtimeout=120", "127.0.0.1:" + path, folder };
    }

    /** The folder on which this address is mounted, in the list given by the mount command: « address on folder (options) ». */
    static String mountedFrom(String list, String address) {
        for (String l : list.split("\n")) {
            int i = l.indexOf(address), on = l.indexOf(" on ", Math.max(i, 0)), end = l.lastIndexOf(" (");
            if (i >= 0 && on > 0 && end > on) return l.substring(on + 4, end);
        }
        return null;
    }

    /** The name without its accents: the way they are written would depend on the program that passes them on. */
    private static String ascii(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "").replaceAll("[^ -~]|/", "_");
    }

    private void removePoint() {
        if (point == null) return;
        // Both only go when empty.
        point.delete();
        point.getParentFile().delete();
    }

    /** The disk was ejected without the program: there is nothing left to serve. */
    private void ejected() {
        synchronized (this) {
            if (closing || closed) return;
        }
        Thread t = new Thread("éjection") {
            @Override public void run() {
                try {
                    Thread.sleep(1000);     // time for the system to finish with it
                } catch (InterruptedException e) {
                    return;
                }
                close();
                if (gone != null) gone.run();
            }
        };
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- Windows

    private void windows() throws IOException {
        dav = new DavServer(tree, word, name);
        String share = "\\\\127.0.0.1@" + dav.port() + "\\" + word + "\\" + name;
        int state = serviceState();
        if (state == 0) throw new IOException(Lang.t("Le service WebClient de Windows (client WebDAV) est absent : ce Windows ne sait pas monter le disque."));
        boolean admin = administrator();
        if (state != RUNNING && admin) quiet("net", "start", "WebClient");
        // Started as administrator, a drive letter would not be seen by the user's Explorer: the network name is used.
        if (admin) {
            if (serviceState() != RUNNING) throw new NeedService(needService());
            place = share;
            return;
        }
        String letter = freeLetter(), error = connect(letter, share);
        if (error != null && serviceState() != RUNNING) {
            // The service starts by itself when the Explorer is asked for such an address.
            new ProcessBuilder("explorer.exe", share).start();
            for (int i = 0; i < 20 && serviceState() != RUNNING; i++) pause(500);
            if (serviceState() != RUNNING) throw new NeedService(needService());
            error = connect(letter, share);
        }
        if (error != null) throw new IOException(Lang.t("Windows a refusé de monter le disque.") + "\n" + error);
        place = letter + "\\";
        // A readable name in the Explorer instead of the address.
        quiet("powershell", "-NoProfile", "-NonInteractive", "-Command",
                "(New-Object -ComObject Shell.Application).NameSpace('" + letter + "\\').Self.Name = '" + name.replace("'", "''") + "'");
    }

    private static String needService() {
        return Lang.t("Windows a besoin de son service WebClient pour monter le disque, et ce service est arrêté.");
    }

    private static final int RUNNING = 4;

    /** State of the WebClient service: 4 running, 1 stopped, 0 when Windows does not have it. */
    private static int serviceState() {
        try {
            return serviceState(PhysicalDisks.run(20, "sc", "query", "WebClient"));
        } catch (IOException e) {
            return 0;
        }
    }

    /** The label is translated by Windows, the number and the word after it are not. */
    static int serviceState(String text) {
        Matcher m = Pattern.compile(":\\s+(\\d)\\s+(RUNNING|STOPPED|START_PENDING|STOP_PENDING|PAUSED)").matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static boolean administrator() {
        try {
            PhysicalDisks.run(20, "net", "session");
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String freeLetter() throws IOException {
        List<String> used = new ArrayList<String>();
        for (File f : File.listRoots()) used.add(f.getPath().substring(0, 1).toUpperCase(java.util.Locale.ROOT));
        for (char c = 'Z'; c >= 'E'; c--) if (!used.contains(String.valueOf(c))) return c + ":";
        throw new IOException(Lang.t("Toutes les lettres de lecteur sont prises."));
    }

    /** Null if it worked, otherwise what Windows says. */
    private static String connect(String letter, String share) {
        try {
            // With nothing to read on its input, « net use » cannot stop to ask for a password.
            Process p = new ProcessBuilder("net", "use", letter, share, "/persistent:no").redirectErrorStream(true).start();
            p.getOutputStream().close();
            byte[] b = new byte[4096];
            int n = 0, k;
            while (n < b.length && (k = p.getInputStream().read(b, n, b.length - n)) > 0) n += k;
            if (!p.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroy();
                return "net use" + Lang.t(" ne répond pas");
            }
            return p.exitValue() == 0 ? null : new String(b, 0, n, java.nio.charset.Charset.defaultCharset()).trim();
        } catch (IOException e) {
            return String.valueOf(e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return String.valueOf(e.getMessage());
        }
    }

    /** Size above which Windows refuses to open a file of the mounted disk. */
    static long windowsLimit() {
        try {
            return limit(PhysicalDisks.run(20, "reg", "query", PARAMETERS, "/v", "FileSizeLimitInBytes"));
        } catch (IOException e) {
            return WINDOWS_LIMIT;
        }
    }

    static long limit(String text) {
        Matcher m = Pattern.compile("REG_DWORD\\s+0x([0-9a-fA-F]+)").matcher(text);
        return m.find() ? Long.parseLong(m.group(1), 16) : WINDOWS_LIMIT;
    }

    /**
     * Raises the limits of Windows' WebDAV client to their maximum and starts its service; Windows asks for an
     * administrator. Returns false if that was refused.
     */
    static boolean prepareWindows() throws IOException {
        String all = "/c sc config WebClient start= demand & reg add " + PARAMETERS + " /v FileSizeLimitInBytes /t REG_DWORD /d " + WINDOWS_MOST
                + " /f & reg add " + PARAMETERS + " /v FileAttributesLimitInBytes /t REG_DWORD /d 20000000 /f & net stop WebClient & net start WebClient";
        try {
            PhysicalDisks.run(120, "powershell", "-NoProfile", "-NonInteractive", "-Command",
                    "Start-Process -FilePath cmd.exe -ArgumentList '" + all + "' -Verb RunAs -WindowStyle Hidden -Wait");
        } catch (IOException e) {
            return false;
        }
        return serviceState() == RUNNING;
    }

    // ---------------------------------------------------------------- both

    private static void pause(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean quiet(String... command) {
        try {
            PhysicalDisks.run(30, command);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Shows the files in the Finder or in the Explorer. */
    void show() throws IOException {
        if (PhysicalDisks.MAC) new ProcessBuilder("open", place).start();
        else if (PhysicalDisks.WINDOWS) new ProcessBuilder("explorer.exe", place).start();
    }

    /** Unmounts, then stops the server. */
    @Override public void close() {
        synchronized (this) {
            if (closing) return;
            closing = true;
        }
        try {
            if (place != null && PhysicalDisks.MAC) {
                if (!quiet("/sbin/umount", place)) quiet("/usr/sbin/diskutil", "unmount", "force", place);
            } else if (place != null && PhysicalDisks.WINDOWS && place.length() == 3) {
                quiet("net", "use", place.substring(0, 2), "/delete", "/y");
            }
        } finally {
            if (nfs != null) nfs.close();
            if (dav != null) dav.close();
            tree.close();
            removePoint();
            closed = true;
        }
        if (atExit != null && Thread.currentThread() != atExit) {
            try {
                Runtime.getRuntime().removeShutdownHook(atExit);
            } catch (IllegalStateException e) {
                // the program is ending
            }
        }
    }

}

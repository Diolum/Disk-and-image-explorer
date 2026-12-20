package fr.diolum.diskimage;

/** An item in a directory: folder, file, symbolic link or special file. */
public final class Entry {
    public final FileSystem fs;
    /** Name in the parent directory (empty for the root). */
    public final String name;
    /** Absolute path in the partition, "/" for the root. */
    public final String path;
    /** d folder, - file, l link, c and b devices, p named pipe, s socket, ? unknown. */
    public final char type;
    public final long size;
    /** Modification time in Unix seconds, 0 if unknown. */
    public final long mtime;
    /** Unix permissions, 12 bits, -1 when the file system has none. */
    public final int mode;
    public final long uid, gid;
    public final int nlink;
    /** Inode number (or first cluster on FAT). */
    public final long id;
    /** Target of a symbolic link, otherwise null. */
    public final String link;
    /** Device number (major * 256 + minor), otherwise -1. */
    public final int rdev;
    final Object handle;

    Entry(FileSystem fs, String name, String path, char type, long size, long mtime, int mode, long uid, long gid,
            int nlink, long id, String link, int rdev, Object handle) {
        this.fs = fs;
        this.name = name;
        this.path = path;
        this.type = type;
        this.size = size;
        this.mtime = mtime;
        this.mode = mode;
        this.uid = uid;
        this.gid = gid;
        this.nlink = nlink;
        this.id = id;
        this.link = link;
        this.rdev = rdev;
        this.handle = handle;
    }

    public boolean isDir() { return type == 'd'; }

    public boolean isFile() { return type == '-'; }

    public boolean isLink() { return type == 'l'; }

    public String childPath(String child) { return path.equals("/") ? "/" + child : path + "/" + child; }

    public String parentPath() {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    public String typeLabel() {
        switch (type) {
            case 'd': return Lang.t("Dossier");
            case '-': return Lang.t("Fichier");
            case 'l': return Lang.t("Lien");
            case 'c': return Lang.t("Périphérique caractère");
            case 'b': return Lang.t("Périphérique bloc");
            case 'p': return Lang.t("Tube nommé");
            case 's': return "Socket";
            default: return Lang.t("Inconnu");
        }
    }

    /** Permissions in the ls command's format, for example drwxr-xr-x. */
    public String modeString() {
        if (mode < 0) return "";
        char[] c = new char[10];
        c[0] = type;
        String rwx = "rwxrwxrwx";
        for (int i = 0; i < 9; i++) c[i + 1] = (mode & (0400 >> i)) != 0 ? rwx.charAt(i) : '-';
        if ((mode & 04000) != 0) c[3] = c[3] == 'x' ? 's' : 'S';
        if ((mode & 02000) != 0) c[6] = c[6] == 'x' ? 's' : 'S';
        if ((mode & 01000) != 0) c[9] = c[9] == 'x' ? 't' : 'T';
        return new String(c);
    }

    @Override public String toString() { return name; }
}

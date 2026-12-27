package fr.diolum.diskimage;

/** A partition of the disk: a SCO division (boot, root, u...) or an ordinary partition (p1, p2...). */
public final class Volume {
    /** SCO division number, or -1 for an ordinary partition. */
    public final int index;
    public final long startByte, sizeBytes;
    /** Short name: boot, root, u for SCO, p1, p2... for an ordinary partition. */
    public String name;
    /** Mount point under Unix (/, /stand, /home...), null if unknown. */
    public String mount;
    /** The operating system installed on this partition, null if none was recognized. */
    public String system;
    /** HTFS, EAFS, NTFS, exFAT, FAT32, ext4, swap... */
    public String kind;
    /** Volume label or GPT partition name, null if none. */
    public String label;
    /** File system, null when the partition is not readable (swap, raw area, unknown format). */
    public FileSystem fs;
    /**
     * Image of the volume alone when it is not a continuous area of the disk (LVM logical volume) or when
     * destroyed sectors in it are replaced by their backup copy; null in the ordinary case.
     */
    public DiskImage own;
    /** An encrypted volume that the user, or a key left in clear, unlocked during this session. */
    public boolean unlocked;
    /** For an unlocked volume: what is known of its encryption (method...), or null. */
    public String encryption;

    Volume(int index, long startByte, long sizeBytes, FileSystem fs, String kind, String name) {
        this.index = index;
        this.startByte = startByte;
        this.sizeBytes = sizeBytes;
        this.fs = fs;
        this.kind = kind;
        this.name = name;
        if (fs != null) label = fs.label();
    }

    public boolean readable() { return fs != null; }

    /** The contents of a folder; safe from several threads at once, whatever the file system. */
    java.util.List<Entry> list(Entry dir) throws java.io.IOException {
        if (fs.parallel()) return fs.list(dir);
        synchronized (fs) {
            return fs.list(dir);
        }
    }

    /** n bytes of a file from position pos, under the same conditions. */
    byte[] read(Entry file, long pos, int n) throws java.io.IOException {
        if (fs.parallel()) return fs.read(file, pos, n);
        synchronized (fs) {
            return fs.read(file, pos, n);
        }
    }

    /** Name of the folder created on extraction, for example 2_root or p1_NTFS. */
    public String folderName() {
        if (index >= 0) return index + "_" + name;
        return name + "_" + kind.replaceAll("[^A-Za-z0-9.-]+", "_");
    }

    /** Mount point or label, for display. */
    public String where() {
        if (mount != null) return mount;
        return label == null || label.isEmpty() ? "" : Lang.t("« ") + label + Lang.t(" »");
    }

    public String label() {
        StringBuilder s = new StringBuilder(name).append("  (").append(kind).append(", ").append(Bin.size(sizeBytes));
        if (!where().isEmpty()) s.append(", ").append(where());
        return s.append(')').toString();
    }

    @Override public String toString() { return label(); }
}

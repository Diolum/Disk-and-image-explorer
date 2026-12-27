package fr.diolum.diskimage;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Writes repairs back to a computer disk, once the user is happy with what the program shows. This is the only
 * place that writes to a real disk, and it is reached only through the "Repair" action, never through ordinary
 * editing, which keeps refusing to touch the computer's disks. Every repair is one of two kinds:
 *
 * - a sector write: a backup copy the program already uses (boot sector, superblock, GPT table) is written back
 *   over the destroyed original, or a fresh partition table is built from the partitions the program found;
 * - a file-system check: the system's own tool (e2fsck, fsck.fat, fsck.exfat...) is run on a partition.
 *
 * Writing to a disk is irreversible and can destroy data. Three safeguards always apply: the disk's partitions
 * must be unmounted first, a backup image of every sector that will be overwritten is saved beforehand (and can
 * be written back with restore()), and the user confirms by typing the disk's name.
 */
final class Repair {

    /** Progress and cancellation for a repair. */
    interface Log {
        void step(String message);

        boolean cancelled();
    }

    static final Log SILENT = new Log() {
        @Override public void step(String message) { }

        @Override public boolean cancelled() { return false; }
    };

    /** One repair: either a sector write (data != null) or a file-system check (node != null). */
    static final class Op {
        final String title, detail;
        boolean selected = true;
        // Sector write:
        final long target;
        final byte[] data;
        /** What is there now, kept for the backup image so the write can be undone. */
        final byte[] before;
        // File-system check:
        final String node, fsType;
        final List<String> command;
        final boolean reversible;

        private Op(String title, String detail, long target, byte[] data, byte[] before, String node, String fsType, List<String> command,
                boolean reversible) {
            this.title = title;
            this.detail = detail;
            this.target = target;
            this.data = data;
            this.before = before;
            this.node = node;
            this.fsType = fsType;
            this.command = command;
            this.reversible = reversible;
        }

        static Op write(String title, String detail, long target, byte[] data, byte[] before) {
            return new Op(title, detail, target, data, before, null, null, null, true);
        }

        static Op fsck(String title, String detail, String node, String fsType, List<String> command) {
            return new Op(title, detail, -1, null, null, node, fsType, command, false);
        }

        boolean isWrite() { return data != null; }
    }

    /** The disk device path, or (for an image) the image file path. See toDevice. */
    final String devicePath;
    final long diskSize;
    final int sector;
    final List<Op> ops = new ArrayList<Op>();
    /** True for a disk of the computer (writes go to the raw device); false for an image file (writes go to the file). */
    final boolean toDevice;
    private DiskImage img;
    private Disk disk;

    private Repair(String devicePath, long diskSize, int sector, boolean toDevice) {
        this.devicePath = devicePath;
        this.diskSize = diskSize;
        this.sector = sector;
        this.toDevice = toDevice;
    }

    /** Adds a sector write, reading what is there now (for the backup image). */
    private void addWrite(String title, String detail, long target, byte[] data) throws IOException {
        byte[] before = img != null && target >= 0 && target + data.length <= diskSize ? img.read(target, data.length) : new byte[data.length];
        ops.add(Op.write(title, detail, target, data, before));
    }

    // ---------------------------------------------------------------- building the plan

    /** Builds the list of repairs that apply to this disk or image, or null when there is nothing to do. */
    static Repair plan(Disk disk) throws IOException {
        if (disk.isOptical()) return null; // CD and DVD images are read-only
        boolean toDevice = disk.devicePath() != null;
        String path = toDevice ? disk.devicePath() : disk.file.getPath();
        DiskImage img = disk.image;
        long size = img.size();
        int sector = detectSector(disk, img);
        Repair r = new Repair(path, size, sector, toDevice);
        r.img = img;
        r.disk = disk;
        r.backupCopies(disk, img);
        r.gptRestore(img);
        r.tableRewrite(disk, img);
        if (toDevice) r.filesystemChecks(disk); // native fsck needs a partition device node, only on a real disk
        return r.ops.isEmpty() ? null : r;
    }

    /** True when at least one repair writes sectors (so a backup image is needed). */
    boolean writesSectors() {
        for (Op o : ops) if (o.selected && o.isWrite()) return true;
        return false;
    }

    /** True when at least one repair cannot be undone from the backup image (a file-system check). */
    boolean hasIrreversible() {
        for (Op o : ops) if (o.selected && !o.reversible) return true;
        return false;
    }

    private static int detectSector(Disk disk, DiskImage img) throws IOException {
        long size = img.size();
        for (int s : new int[] { 512, 4096 }) {
            if (3L * s > size) continue;
            if (Bin.latin1(img.read(s, 8), 0, 8).equals("EFI PART")) return s;
            long last = size / s - 1;
            if (last > 1 && Bin.latin1(img.read(last * s, 8), 0, 8).equals("EFI PART")) return s;
        }
        return disk.deviceSector();
    }

    /** Backup copies the program already uses (boot sector, superblock, HFS+ header...) written back to the original. */
    private void backupCopies(Disk disk, DiskImage img) throws IOException {
        for (Volume v : disk.volumes) {
            if (!(v.own instanceof Schemes.Mapped)) continue;
            for (long[] w : ((Schemes.Mapped) v.own).redirects()) {
                long target = w[0], source = w[1];
                int len = (int) w[2];
                if (target < 0 || source < 0 || len <= 0 || target + len > diskSize || source + len > diskSize) continue;
                byte[] data = img.read(source, len);
                addWrite(Lang.t("Réécrire l'amorce de ") + v.name + Lang.t(" depuis sa copie de secours"),
                        Lang.t("copie de ") + len + Lang.t(" octets (secteur ") + source / sector + Lang.t(") vers le secteur ") + target / sector
                                + Lang.t(" ; répare le secteur d'amorce ou le superbloc détruit de ") + shown(v.kind), target, data);
            }
        }
    }

    /** Restores the primary GPT from its backup copy at the end of the disk, or the backup from the primary. */
    private void gptRestore(DiskImage img) throws IOException {
        if (3L * sector > diskSize) return;
        long last = diskSize / sector - 1;
        byte[] h1 = img.read(sector, 512), h2 = img.read(last * sector, 512);
        boolean p1 = gptHeaderOk(h1), p2 = gptHeaderOk(h2);
        // A disk moved from GPT to MBR often keeps an old GPT copy at its end: its MBR is the table in use.
        if (!p1 && !p2 || ordinaryMbr(img)) return;
        if (needsProtectiveMbr(img)) addWrite(Lang.t("Réécrire le MBR de protection (secteur 0)"),
                Lang.t("secteur 0 effacé : MBR de protection standard d'un disque GPT"), 0, protectiveMbr());
        if (p1 && p2) return; // nothing to copy from one to the other
        byte[] good = p1 ? h1 : h2;
        long table = Bin.u64(good, 72);
        int count = (int) Bin.u32(good, 80), esz = (int) Bin.u32(good, 84);
        if (count <= 0 || count > 1024 || esz < 128 || esz > 4096 || table <= 0 || table * sector + (long) count * esz > diskSize) return;
        byte[] entries = img.read(table * sector, count * esz);
        long entrySectors = ((long) count * esz + sector - 1) / sector;
        if (p2 && !p1) {
            byte[] ph = Arrays.copyOf(h2, 512);
            Bin.p64(ph, 24, 1);
            Bin.p64(ph, 32, last);
            Bin.p64(ph, 72, 2);
            gptHeaderCrc(ph);
            addWrite(Lang.t("Réécrire l'en-tête GPT principal (secteur 1)"),
                    Lang.t("recopié depuis la copie de secours de la fin du disque"), sector, ph);
            addWrite(Lang.t("Réécrire la table GPT principale (secteur 2)"),
                    count + Lang.t(" entrées recopiées depuis la copie de secours"), 2L * sector, entries);
        } else {
            long be = last - entrySectors;
            // In an image shorter than its disk, a partition reaches the end: the copy would overwrite its contents.
            for (int i = 0; i < count; i++)
                if (Bin.u64(entries, i * esz) != 0 && Bin.u64(entries, i * esz + 40) >= be) return;
            byte[] bh = Arrays.copyOf(h1, 512);
            Bin.p64(bh, 24, last);
            Bin.p64(bh, 32, 1);
            Bin.p64(bh, 72, be);
            gptHeaderCrc(bh);
            addWrite(Lang.t("Réécrire la table GPT de secours (fin du disque)"),
                    count + Lang.t(" entrées recopiées depuis la table principale"), be * sector, entries);
            addWrite(Lang.t("Réécrire l'en-tête GPT de secours (dernier secteur)"),
                    Lang.t("recopié depuis l'en-tête principal"), last * sector, bh);
        }
    }

    /** When the disk has no usable partition table but partitions were found, builds a fresh table from them. */
    private void tableRewrite(Disk disk, DiskImage img) throws IOException {
        if (hasPartitionTable(img)) return;
        List<Volume> parts = new ArrayList<Volume>();
        for (Volume v : disk.volumes) {
            if (v.index < 0 && (v.fs == null || v.startByte == 0 && v.sizeBytes == diskSize)) continue;
            if (v.fs instanceof CarvedFs) continue;
            if (v.startByte <= 0 || v.sizeBytes <= 0 || v.startByte + v.sizeBytes > diskSize) continue;
            parts.add(v);
        }
        if (parts.isEmpty()) return;
        java.util.Collections.sort(parts, new java.util.Comparator<Volume>() {
            @Override public int compare(Volume a, Volume b) { return Long.compare(a.startByte, b.startByte); }
        });
        boolean mbrOk = parts.size() <= 4 && sector == 512;
        for (Volume v : parts) if ((v.startByte + v.sizeBytes) / 512 > 0xFFFFFFFFL) mbrOk = false;
        if (mbrOk) {
            byte[] mbr = Arrays.copyOf(img.read(0, 512), 512);
            for (int i = 0; i < 4; i++) Arrays.fill(mbr, 446 + 16 * i, 446 + 16 * (i + 1), (byte) 0);
            for (int i = 0; i < parts.size(); i++) {
                Volume v = parts.get(i);
                int o = 446 + 16 * i;
                mbr[o + 1] = (byte) 0xFE;
                mbr[o + 2] = (byte) 0xFF;
                mbr[o + 3] = (byte) 0xFF;
                mbr[o + 4] = mbrType(v.kind);
                mbr[o + 5] = (byte) 0xFE;
                mbr[o + 6] = (byte) 0xFF;
                mbr[o + 7] = (byte) 0xFF;
                Bin.p32(mbr, o + 8, v.startByte / 512);
                Bin.p32(mbr, o + 12, v.sizeBytes / 512);
            }
            mbr[510] = 0x55;
            mbr[511] = (byte) 0xAA;
            addWrite(Lang.t("Reconstruire la table de partitions MBR"),
                    parts.size() + Lang.t(" partition(s) retrouvée(s) écrites dans une nouvelle table MBR au secteur 0"), 0, mbr);
        } else {
            addGptRewrite(parts);
        }
    }

    private void addGptRewrite(List<Volume> parts) throws IOException {
        int entrySize = 128, count = 128;
        long entrySectors = ((long) count * entrySize + sector - 1) / sector;
        long last = diskSize / sector - 1;
        long firstUsable = 2 + entrySectors;
        boolean roomAtEnd = true;
        for (Volume v : parts) {
            if (v.startByte < firstUsable * sector) return; // the table would overwrite the start of this partition
            if (v.startByte + v.sizeBytes > (last - entrySectors) * sector) roomAtEnd = false;
        }
        long lastUsable = roomAtEnd ? last - 1 - entrySectors : last;
        byte[] entries = new byte[count * entrySize];
        for (int i = 0; i < parts.size() && i < count; i++) {
            Volume v = parts.get(i);
            int o = i * entrySize;
            System.arraycopy(guidBytes(gptType(v.kind)), 0, entries, o, 16);
            System.arraycopy(guidBytes(UUID.randomUUID().toString()), 0, entries, o + 16, 16);
            Bin.p64(entries, o + 32, v.startByte / sector);
            Bin.p64(entries, o + 40, (v.startByte + v.sizeBytes) / sector - 1);
            String name = v.label != null && !v.label.isEmpty() ? v.label : v.name;
            byte[] u = name.getBytes(StandardCharsets.UTF_16LE);
            System.arraycopy(u, 0, entries, o + 56, Math.min(u.length, 72));
        }
        long entryCrc = crc32(entries, 0, entries.length);
        byte[] diskGuid = guidBytes(UUID.randomUUID().toString());
        byte[] ph = gptHeader(1, last, 2, firstUsable, lastUsable, count, entrySize, entryCrc, diskGuid);
        byte[] bh = gptHeader(last, 1, last - entrySectors, firstUsable, lastUsable, count, entrySize, entryCrc, diskGuid);
        addWrite(Lang.t("Réécrire le MBR de protection (secteur 0)"), Lang.t("MBR de protection standard d'un disque GPT"), 0, protectiveMbr());
        addWrite(Lang.t("Reconstruire la table de partitions GPT"),
                parts.size() + Lang.t(" partition(s) retrouvée(s) écrites dans une nouvelle table GPT"), sector, ph);
        addWrite(Lang.t("Écrire la table GPT principale (secteur 2)"), count + Lang.t(" entrées"), 2L * sector, entries);
        if (!roomAtEnd) return; // the last partition reaches the end of the disk: no backup copy over its contents
        addWrite(Lang.t("Écrire la table GPT de secours (fin du disque)"), count + Lang.t(" entrées"), (last - entrySectors) * sector, entries);
        addWrite(Lang.t("Écrire l'en-tête GPT de secours (dernier secteur)"), "", last * sector, bh);
    }

    private byte[] gptHeader(long myLba, long altLba, long entryLba, long firstUsable, long lastUsable, int count, int entrySize, long entryCrc,
            byte[] diskGuid) {
        byte[] h = new byte[512];
        System.arraycopy("EFI PART".getBytes(StandardCharsets.US_ASCII), 0, h, 0, 8);
        Bin.p32(h, 8, 0x00010000L);
        Bin.p32(h, 12, 92);
        Bin.p64(h, 24, myLba);
        Bin.p64(h, 32, altLba);
        Bin.p64(h, 40, firstUsable);
        Bin.p64(h, 48, lastUsable);
        System.arraycopy(diskGuid, 0, h, 56, 16);
        Bin.p64(h, 72, entryLba);
        Bin.p32(h, 80, count);
        Bin.p32(h, 84, entrySize);
        Bin.p32(h, 88, entryCrc);
        gptHeaderCrc(h);
        return h;
    }

    // ---------------------------------------------------------------- file-system checks

    private void filesystemChecks(Disk disk) throws IOException {
        if (PhysicalDisks.WINDOWS) return; // chkdsk needs a mounted drive letter: left to the user
        for (Volume v : disk.volumes) {
            if (v.fs == null) continue;
            int slot = v.index >= 1 ? v.index : slotOf(v.startByte);
            if (slot < 1) continue;
            String node = partitionNode(devicePath, slot);
            if (node == null) continue;
            List<String> cmd = fsckCommand(v.kind, node);
            if (cmd == null) continue;
            ops.add(Op.fsck(Lang.t("Vérifier et réparer le système de fichiers de ") + v.name + " (" + shown(v.kind) + ")",
                    Lang.t("exécute ") + cmd.get(0) + " (" + node + ")" + Lang.t(" ; corrige la table d'allocation, les dossiers et les compteurs"),
                    node, v.kind, cmd));
        }
    }

    /** The partition type as shown in a repair's title, without the "RAW" remark the program adds when it opens one. */
    private static String shown(String kind) {
        for (String suffix : new String[] { Lang.t(" (RAW : amorce de secours)"), Lang.t(" (en-tête de secours)") })
            if (kind.endsWith(suffix)) return kind.substring(0, kind.length() - suffix.length());
        return kind;
    }

    /** The partition-table slot (1-based) whose partition starts at startByte, or -1 when the table does not list it. */
    private int slotOf(long startByte) throws IOException {
        byte[] mbr = img.read(0, 512);
        if (Bin.u16(mbr, 510) == 0xAA55) {
            for (int i = 0; i < 4; i++)
                if (Bin.u8(mbr, 446 + 16 * i + 4) != 0 && Bin.u32(mbr, 446 + 16 * i + 8) * 512 == startByte) return i + 1;
        }
        if (3L * sector <= diskSize && Bin.latin1(img.read(sector, 8), 0, 8).equals("EFI PART")) {
            byte[] h = img.read(sector, 512);
            long table = Bin.u64(h, 72);
            int count = (int) Math.min(Bin.u32(h, 80), 1024), esz = (int) Bin.u32(h, 84);
            if (esz >= 128 && esz <= 4096 && table > 0 && table * sector + (long) count * esz <= diskSize) {
                byte[] t = img.read(table * sector, count * esz);
                for (int i = 0; i < count; i++) if (Bin.u64(t, i * esz + 32) * sector == startByte) return i + 1;
            }
        }
        return -1;
    }

    private static List<String> fsckCommand(String kind, String node) {
        String k = kind.toLowerCase(Locale.ROOT);
        if (PhysicalDisks.MAC) {
            if (k.startsWith("ext")) return null;
            if (k.contains("exfat")) return tool(node, "fsck_exfat", "-y");
            if (k.startsWith("fat")) return tool(node, "fsck_msdos", "-y");
            if (k.startsWith("hfs")) return tool(node, "fsck_hfs", "-y");
            if (k.contains("ntfs")) return null;
            return null;
        }
        if (k.startsWith("ext")) return tool(node, "e2fsck", "-f", "-y");
        if (k.contains("exfat")) return tool(node, "fsck.exfat", "-y");
        if (k.startsWith("fat")) return tool(node, "fsck.fat", "-a", "-w");
        if (k.contains("ntfs")) return tool(node, "ntfsfix");
        if (k.startsWith("hfs")) return tool(node, "fsck.hfsplus", "-f", "-y");
        return null;
    }

    private static List<String> tool(String node, String name, String... flags) {
        String exe = onPath(name);
        if (exe == null) return null;
        List<String> c = new ArrayList<String>();
        c.add(exe);
        c.addAll(Arrays.asList(flags));
        c.add(node);
        return c;
    }

    /** The device node of partition number index of a disk, or null when it cannot be named. */
    static String partitionNode(String dev, int index) {
        if (dev.startsWith("\\\\.\\") || dev.startsWith("//./")) return null;
        if (PhysicalDisks.MAC) return dev + "s" + index;
        char c = dev.charAt(dev.length() - 1);
        return dev + (Character.isDigit(c) ? "p" : "") + index;
    }

    // ---------------------------------------------------------------- the three safeguards and the write

    /** The path used for writing: the buffered node on macOS (/dev/diskN rather than /dev/rdiskN). */
    String writePath() { return PhysicalDisks.MAC && devicePath.startsWith("/dev/r") ? "/dev/" + devicePath.substring(6) : devicePath; }

    /** Saves a backup image of every sector that will be overwritten, so the repair can be undone with restore(). */
    void backup(File file, Log log) throws IOException {
        DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(file)));
        try {
            out.writeUTF("DiskImageExplorer-backup-1");
            out.writeUTF(devicePath);
            int n = 0;
            for (Op o : ops) if (o.selected && o.isWrite()) n++;
            out.writeInt(n);
            for (Op o : ops) {
                if (!o.selected || !o.isWrite()) continue;
                out.writeLong(o.target);
                out.writeInt(o.before.length);
                out.write(o.before);
                log.step(Lang.t("Sauvegarde du secteur ") + o.target / sector);
            }
        } finally {
            out.close();
        }
    }

    /**
     * Saves the backup image then applies the repairs: directly when this process has the rights, otherwise through
     * a helper started with administrator rights. The backup image is always written first, in this process.
     */
    void apply(File backupImage, Log log) throws IOException {
        if (backupImage != null && writesSectors()) {
            log.step(Lang.t("Enregistrement de l'image de secours..."));
            backup(backupImage, log);
        }
        if (canWriteDirect()) {
            applyDirect(log);
        } else {
            PhysicalDisks.repairElevated(this, log);
        }
    }

    /** null when the repaired image can be written back into its own file, otherwise the reason (save to a new image instead). */
    String imageSaveRefusal() { return disk == null ? Lang.t("image non disponible") : disk.saveRefusal(); }

    /**
     * Applies the repairs to an image file: the backup image is saved first, the corrected sectors are written into
     * the disk image, then the result is written back to the file (saveAs != null: to a new image instead, leaving
     * the original untouched). No administrator rights, no unmounting: an image is an ordinary file.
     */
    void applyToImage(File backupImage, File saveAs, final Log log) throws IOException {
        if (backupImage != null && saveAs == null && writesSectors()) {
            log.step(Lang.t("Enregistrement de l'image de secours..."));
            backup(backupImage, log);
        }
        for (Op o : ops) {
            if (!o.selected || !o.isWrite()) continue;
            if (log.cancelled()) throw new IOException(Lang.t("réparation interrompue"));
            log.step(o.title);
            disk.image.write(o.target, o.data, 0, o.data.length);
        }
        log.step(saveAs != null ? Lang.t("Enregistrement de la nouvelle image...") : Lang.t("Enregistrement dans l'image..."));
        Extractor.Monitor m = new Extractor.Monitor() {
            @Override public void progress(long files, long bytes, String current) { }

            @Override public boolean cancelled() { return log.cancelled(); }

            @Override public void message(String text) { }
        };
        if (saveAs != null) disk.saveAs(saveAs, m);
        else disk.save(m);
    }

    /** Writes a backup image (made by backup()) back to its disk. Undoes a sector repair. */
    static void restore(File file, Log log) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(file)));
        String magic, path;
        int n;
        List<long[]> where = new ArrayList<long[]>();
        List<byte[]> what = new ArrayList<byte[]>();
        try {
            magic = in.readUTF();
            if (!magic.equals("DiskImageExplorer-backup-1")) throw new IOException(Lang.t("ce fichier n'est pas une image de secours du programme"));
            path = in.readUTF();
            n = in.readInt();
            for (int i = 0; i < n; i++) {
                long target = in.readLong();
                byte[] data = new byte[in.readInt()];
                in.readFully(data);
                where.add(new long[] { target });
                what.add(data);
            }
        } finally {
            in.close();
        }
        if (!PhysicalDisks.isDevice(new File(path))) {
            // Image file: write the saved bytes back through its format (works for raw and sparse images alike).
            Disk d = new Disk(new File(path));
            try {
                if (d.saveRefusal() != null) throw new IOException(Lang.t("cette image ne peut pas être modifiée sur place : ") + d.saveRefusal());
                for (int i = 0; i < where.size(); i++) {
                    d.image.write(where.get(i)[0], what.get(i), 0, what.get(i).length);
                    log.step(Lang.t("Restauration de la position ") + where.get(i)[0]);
                }
                d.save(null);
            } finally {
                d.close();
            }
            return;
        }
        String writePath = PhysicalDisks.MAC && path.startsWith("/dev/r") ? "/dev/" + path.substring(6) : path;
        unmount(path, log);
        RandomAccessFile raf = new RandomAccessFile(writePath, "rw");
        try {
            for (int i = 0; i < where.size(); i++) {
                raf.seek(where.get(i)[0]);
                raf.write(what.get(i));
                log.step(Lang.t("Restauration de la position ") + where.get(i)[0]);
            }
            raf.getFD().sync();
        } finally {
            raf.close();
        }
        reread(path);
    }

    /** True when the current process can open the disk for writing directly (already an administrator). */
    boolean canWriteDirect() {
        try {
            new RandomAccessFile(writePath(), "rw").close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Applies the selected repairs directly (the process must have the rights). Unmounts, writes, flushes, rereads, checks. */
    void applyDirect(Log log) throws IOException {
        List<String> umounted = unmount(devicePath, log);
        if (writesSectors()) {
            RandomAccessFile raf = new RandomAccessFile(writePath(), "rw");
            try {
                for (Op o : ops) {
                    if (!o.selected || !o.isWrite()) continue;
                    if (log.cancelled()) throw new IOException(Lang.t("réparation interrompue"));
                    raf.seek(o.target);
                    raf.write(o.data);
                    log.step(o.title);
                }
                raf.getFD().sync();
            } finally {
                raf.close();
            }
            reread(devicePath);
        }
        boolean checks = false;
        for (Op o : ops) if (o.selected && !o.isWrite()) checks = true;
        if (checks) {
            if (!writesSectors()) reread(devicePath); // make the partition nodes available even without a write
            for (Op o : ops) {
                if (!o.selected || o.isWrite()) continue;
                if (log.cancelled()) break;
                log.step(o.title);
                runCheck(o, log);
            }
        }
        if (!umounted.isEmpty()) log.step(Lang.t("Partitions démontées : ") + umounted.size() + Lang.t(" (à remonter si besoin)"));
    }

    private void runCheck(Op o, Log log) {
        try {
            Process p = new ProcessBuilder(o.command).redirectErrorStream(true).start();
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) log.step("  " + line);
            p.waitFor();
        } catch (IOException e) {
            log.step(Lang.t("  vérification impossible : ") + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------- unmount / reread (per system)

    /** Unmounts every mounted partition of the disk. Returns the mount points that were unmounted. */
    static List<String> unmount(String dev, Log log) throws IOException {
        List<String> done = new ArrayList<String>();
        if (dev.startsWith("\\\\.\\") || dev.startsWith("//./")) return done; // Windows: handled by the OS lock
        if (PhysicalDisks.MAC) {
            String diskN = dev.startsWith("/dev/r") ? "/dev/" + dev.substring(6) : dev;
            try {
                new ProcessBuilder("diskutil", "unmountDisk", "force", diskN).redirectErrorStream(true).start().waitFor();
                done.add(diskN);
                log.step(Lang.t("Disque démonté : ") + diskN);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return done;
        }
        byte[] mounts;
        try {
            mounts = java.nio.file.Files.readAllBytes(new File("/proc/mounts").toPath());
        } catch (IOException e) {
            return done;
        }
        for (String line : new String(mounts, StandardCharsets.UTF_8).split("\n")) {
            String src = line.split(" ", 2)[0];
            if (!isPartitionOf(dev, src)) continue;
            try {
                int code = new ProcessBuilder("umount", src).redirectErrorStream(true).start().waitFor();
                if (code != 0) throw new IOException(Lang.t("impossible de démonter ") + src + Lang.t(" : fermez ce qui l'utilise puis réessayez"));
                done.add(src);
                log.step(Lang.t("Partition démontée : ") + src);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return done;
    }

    private static boolean isPartitionOf(String dev, String src) {
        if (src.equals(dev)) return true;
        if (!src.startsWith(dev)) return false;
        String rest = src.substring(dev.length());
        return rest.matches("p?\\d+");
    }

    private static void reread(String dev) {
        if (dev.startsWith("\\\\.\\") || PhysicalDisks.MAC) return;
        for (String[] c : new String[][] { { "partprobe", dev }, { "blockdev", "--rereadpt", dev } }) {
            try {
                if (new ProcessBuilder(c).redirectErrorStream(true).start().waitFor() == 0) return;
            } catch (IOException e) {
                // tool missing: try the next
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // ---------------------------------------------------------------- serialization (for the privileged helper)

    void serialize(File file) throws IOException {
        DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new FileOutputStream(file)));
        try {
            out.writeUTF(devicePath);
            out.writeLong(diskSize);
            out.writeInt(sector);
            int n = 0;
            for (Op o : ops) if (o.selected) n++;
            out.writeInt(n);
            for (Op o : ops) {
                if (!o.selected) continue;
                if (o.isWrite()) {
                    out.writeByte('W');
                    out.writeLong(o.target);
                    out.writeInt(o.data.length);
                    out.write(o.data);
                } else {
                    out.writeByte('F');
                    out.writeInt(o.command.size());
                    for (String a : o.command) out.writeUTF(a);
                }
            }
        } finally {
            out.close();
        }
    }

    static Repair deserialize(File file) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(file)));
        try {
            String path = in.readUTF();
            long size = in.readLong();
            int sector = in.readInt();
            Repair r = new Repair(path, size, sector, true);
            int n = in.readInt();
            for (int i = 0; i < n; i++) {
                int k = in.readByte();
                if (k == 'W') {
                    long target = in.readLong();
                    byte[] data = new byte[in.readInt()];
                    in.readFully(data);
                    r.ops.add(Op.write("", "", target, data, null));
                } else {
                    int m = in.readInt();
                    List<String> cmd = new ArrayList<String>();
                    for (int j = 0; j < m; j++) cmd.add(in.readUTF());
                    r.ops.add(Op.fsck("", "", cmd.get(cmd.size() - 1), "", cmd));
                }
            }
            return r;
        } finally {
            in.close();
        }
    }

    // ---------------------------------------------------------------- bytes helpers

    static long crc32(byte[] b, int off, int len) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(b, off, len);
        return c.getValue();
    }

    static boolean gptHeaderOk(byte[] h) {
        if (!Bin.latin1(h, 0, 8).equals("EFI PART")) return false;
        int len = (int) Bin.u32(h, 12);
        if (len < 92 || len > 512) return false;
        byte[] c = Arrays.copyOf(h, len);
        Arrays.fill(c, 16, 20, (byte) 0);
        return crc32(c, 0, len) == Bin.u32(h, 16);
    }

    static void gptHeaderCrc(byte[] h) {
        int len = (int) Bin.u32(h, 12);
        if (len < 92 || len > h.length) len = 92;
        byte[] c = Arrays.copyOf(h, len);
        Arrays.fill(c, 16, 20, (byte) 0);
        Bin.p32(h, 16, crc32(c, 0, len));
    }

    private boolean hasPartitionTable(DiskImage img) throws IOException {
        byte[] mbr = img.read(0, 512);
        if (Bin.u16(mbr, 510) == 0xAA55) {
            for (int i = 0; i < 4; i++)
                if (Bin.u8(mbr, 446 + 16 * i + 4) != 0 && Bin.u32(mbr, 446 + 16 * i + 12) != 0) return true;
        }
        if (3L * sector <= diskSize && gptHeaderOk(img.read(sector, 512))) return true;
        long last = diskSize / sector - 1;
        return last > 1 && gptHeaderOk(img.read(last * sector, 512));
    }

    /** True if sector 0 holds partitions of its own, with no GPT protection entry. */
    private static boolean ordinaryMbr(DiskImage img) throws IOException {
        byte[] mbr = img.read(0, 512);
        if (Bin.u16(mbr, 510) != 0xAA55) return false;
        boolean used = false;
        for (int i = 0; i < 4; i++) {
            int type = Bin.u8(mbr, 446 + 16 * i + 4);
            if (type == 0xEE) return false;
            if (type != 0 && Bin.u32(mbr, 446 + 16 * i + 12) != 0) used = true;
        }
        return used;
    }

    private boolean needsProtectiveMbr(DiskImage img) throws IOException {
        byte[] mbr = img.read(0, 512);
        if (Bin.u16(mbr, 510) != 0xAA55) return true;
        for (int i = 0; i < 4; i++) if (Bin.u8(mbr, 446 + 16 * i + 4) == 0xEE) return false;
        return true;
    }

    private byte[] protectiveMbr() {
        byte[] m = new byte[512];
        int o = 446;
        m[o + 1] = 0x00;
        m[o + 2] = 0x02;
        m[o + 3] = 0x00;
        m[o + 4] = (byte) 0xEE;
        m[o + 5] = (byte) 0xFF;
        m[o + 6] = (byte) 0xFF;
        m[o + 7] = (byte) 0xFF;
        Bin.p32(m, o + 8, 1);
        Bin.p32(m, o + 12, Math.min(diskSize / sector - 1, 0xFFFFFFFFL));
        m[510] = 0x55;
        m[511] = (byte) 0xAA;
        return m;
    }

    private static byte mbrType(String kind) {
        String k = kind.toLowerCase(Locale.ROOT);
        if (k.contains("ntfs")) return 0x07;
        if (k.contains("exfat")) return 0x07;
        if (k.contains("fat32")) return 0x0C;
        if (k.startsWith("fat")) return 0x0E;
        if (k.startsWith("ext") || k.contains("linux")) return (byte) 0x83;
        if (k.contains("swap")) return (byte) 0x82;
        if (k.contains("hfs") || k.contains("apfs")) return (byte) 0xAF;
        if (k.contains("sco") || k.contains("htfs") || k.contains("eafs")) return 0x63;
        return (byte) 0x83;
    }

    private static String gptType(String kind) {
        String k = kind.toLowerCase(Locale.ROOT);
        if (k.contains("ntfs") || k.contains("exfat") || k.startsWith("fat")) return "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7";
        if (k.contains("swap")) return "0657FD6D-A4AB-43C4-84E5-0933C84B4F4F";
        if (k.contains("hfs")) return "48465300-0000-11AA-AA11-00306543ECAC";
        if (k.contains("apfs")) return "7C3457EF-0000-11AA-AA11-00306543ECAC";
        return "0FC63DAF-8483-4772-8E79-3D69D8477DE4"; // Linux filesystem data
    }

    /** 16 bytes of a GUID: the first three groups little-endian, the last two big-endian (GPT / Microsoft layout). */
    private static byte[] guidBytes(String guid) {
        String h = guid.replace("-", "");
        byte[] raw = new byte[16];
        for (int i = 0; i < 16; i++) raw[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        byte[] b = new byte[16];
        b[0] = raw[3];
        b[1] = raw[2];
        b[2] = raw[1];
        b[3] = raw[0];
        b[4] = raw[5];
        b[5] = raw[4];
        b[6] = raw[7];
        b[7] = raw[6];
        System.arraycopy(raw, 8, b, 8, 8);
        return b;
    }

    static String onPath(String name) {
        List<String> dirs = new ArrayList<String>();
        String path = System.getenv("PATH");
        if (path != null) for (String d : path.split(File.pathSeparator)) dirs.add(d);
        // The system folders, in case the program was started without them in PATH (double-click on a Mac).
        for (String d : new String[] { "/sbin", "/usr/sbin", "/usr/local/sbin", "/bin", "/usr/bin", "/usr/local/bin" }) dirs.add(d);
        for (String d : dirs) {
            File f = new File(d, name);
            if (f.canExecute()) return f.getPath();
        }
        return null;
    }
}

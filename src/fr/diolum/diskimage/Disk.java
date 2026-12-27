package fr.diolum.diskimage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A disk: an MBR or GPT partition table, a SCO Unix partition (type 0x63) split into divisions by the "divvy"
 * table, and ordinary partitions (NTFS, exFAT, FAT, ext2/3/4).
 */
public final class Disk implements Closeable {
    /** Signature of the division table. */
    private static final int DIVVY_MAGIC = 0x1234;
    /** Sector of the division table in the partition: after boot0 (2 sectors) and boot1 (40 sectors). */
    private static final int DIVVY_SECTOR = 42;
    /** Number of divisions in the table. */
    static final int DIVISIONS = 8;

    public final File file;
    /** The image the file systems see: the original content plus the pending changes. */
    public final DiskImage image;
    private final DiskImage.Overlay edits;
    /** The original image, under the cache, where the changes are written when they are saved. */
    private final DiskImage original;
    private final boolean optical;
    public final List<Volume> volumes = new ArrayList<Volume>();
    /** Remarks on what was found, for display. */
    public final List<String> notes = new ArrayList<String>();
    /** The Unix root partition (the one that holds /etc and /dev), null if it was not found. */
    public Volume rootVolume;

    /** Result of resolving a path: the partition and the item reached. */
    public static final class Target {
        public final Volume vol;
        public final Entry entry;

        Target(Volume vol, Entry entry) {
            this.vol = vol;
            this.entry = entry;
        }
    }

    /** Name to display: the image file's, or the computer disk's. */
    public String displayName() {
        return original instanceof PhysicalDisks.Device ? ((PhysicalDisks.Device) original).label() : file.getName();
    }

    /** The folder of the image on the computer; for an image found inside another one, that of the outermost. */
    File home() {
        File f = file;
        while (f instanceof Inner) f = ((Inner) f).disk.file;
        File up = isDevice() ? null : f.getAbsoluteFile().getParentFile();
        return up != null ? up : new File(System.getProperty("user.home"));
    }

    /** True for a CD or DVD image. */
    public boolean isOptical() { return optical; }

    /** True for a disk of the computer (not an image file). */
    public boolean isDevice() { return original instanceof PhysicalDisks.Device; }

    /** Raw path of the computer disk (/dev/... or \\.\PhysicalDriveN), null for an image file. */
    public String devicePath() { return original instanceof PhysicalDisks.Device ? ((PhysicalDisks.Device) original).info.path : null; }

    /** Logical sector size of the computer disk, 512 by default. */
    public int deviceSector() { return original instanceof PhysicalDisks.Device ? Math.max(512, ((PhysicalDisks.Device) original).info.sector) : 512; }

    public Disk(File f) throws IOException { this(f, (List<File>) null); }

    /** The disks opened along with this one, because their volumes are spread over them. */
    public final List<File> companions = new ArrayList<File>();
    /** The sets of disks that this one belongs to and that could not be put back together: some of their disks are missing. */
    public final List<String> incomplete = new ArrayList<String>();
    private final List<DiskImage> others = new ArrayList<DiskImage>();

    /** more: the other disks of a RAID or of a volume spread over several disks; null to look for them next to the first. */
    public Disk(File f, List<File> more) throws IOException {
        file = f;
        OpticalDisc disc = PhysicalDisks.isDevice(f) ? null : OpticalDisc.open(f);
        original = disc != null ? disc.image : DiskImage.open(f);
        optical = disc != null;
        edits = new DiskImage.Overlay(new DiskImage.Cached(original));
        image = edits;
        boolean ok = false;
        try {
            notes.add(Lang.t("Image : ") + image.description());
            if (disc != null) {
                optical(disc);
            } else {
                Groups.Found g = Groups.gather(image, f, more);
                others.addAll(g.disks);
                companions.addAll(g.files);
                incomplete.addAll(g.incomplete);
                scan();
                notes.addAll(g.notes);
                arrays(g);
                dynamic();
                for (String s : g.incomplete) notes.add(s + Lang.t(". Pour lire ses volumes, ouvrir aussi les images de ses autres disques (menu Outils, Assembler plusieurs disques)."));
                rescueRaw();
                identify();
                cutShort();
                Systems.identify(this);
            }
            ok = true;
        } finally {
            if (!ok) close();
        }
    }

    /** The contents of an array, or of another image made here: scanned like a disk of its own. */
    private Disk(File f, DiskImage img) throws IOException {
        file = f;
        original = img;
        optical = false;
        edits = new DiskImage.Overlay(new DiskImage.Cached(img));
        image = edits;
        image.pool = img.pool;
        scan();
        rescueRaw();
    }

    /** Adds the volumes of the arrays that were put back together. */
    private void arrays(Groups.Found g) {
        for (int i = 0; i < g.arrays.size(); i++) {
            Raid.Member m = g.first.get(i);
            // A mirror is read from one of its disks, already in the list.
            if (m.level == 1) continue;
            for (Volume v : volumes) if (m.img == image && v.startByte == m.base && v.own == null && v.fs == null) v.kind = Lang.t("membre de ") + Raid.level(m.level) + Lang.t(" Linux");
            DiskImage a = g.arrays.get(i);
            List<DiskImage> all = new ArrayList<DiskImage>();
            all.add(a);
            all.add(image);
            all.addAll(g.disks);
            for (DiskImage o : g.arrays) if (o != a) all.add(o);
            a.pool = new Joined(all);
            String base = m.name.substring(m.name.lastIndexOf(':') + 1).replaceAll("[^A-Za-z0-9_-]+", "_");
            if (base.isEmpty() || base.matches("\\d+")) base = "md" + base;
            whole(a, base, Raid.level(m.level));
        }
    }

    private final Set<String> pools = new HashSet<String>();

    /** The file systems and the volumes of a ZFS pool; false when there is none here. */
    private boolean zfs(String part, DiskImage img, long start, long bytes, List<Volume> volumes, List<String> notes) {
        try {
            String[] pool = ZfsFs.group(img, start, bytes);
            if (pool == null) return false;
            // Several partitions of this disk may belong to the same pool: it is shown once.
            if (pools.contains(pool[0])) {
                volumes.add(new Volume(-1, start, bytes, null, Lang.t("membre de ") + Lang.t("réserve ZFS ") + pool[1], part));
                return true;
            }
            pools.add(pool[0]);
        } catch (IOException e) {
            return false;
        }
        Map<String, Object> all = ZfsFs.read(img, start, bytes, notes);
        if (all == null || all.isEmpty()) return false;
        String refusal = Lang.t("une réserve ZFS est en lecture seule");
        for (Map.Entry<String, Object> e : all.entrySet()) {
            String name = e.getKey().replaceAll("[/: ]+", "_");
            if (e.getValue() instanceof FileSystem) {
                Volume v = new Volume(-1, start, bytes, (FileSystem) e.getValue(), "ZFS", name);
                v.own = new Lvm.ReadOnly(new Schemes.Mapped(img, Collections.singletonList(new long[] { 0, start, bytes }), name), refusal);
                volumes.add(v);
            } else {
                List<Volume> kept = new ArrayList<Volume>(this.volumes);
                whole((DiskImage) e.getValue(), name, Lang.t("volume ZFS"));
                if (volumes != this.volumes) {
                    // Asked for another list: what was just added goes there.
                    List<Volume> added = new ArrayList<Volume>(this.volumes);
                    added.removeAll(kept);
                    this.volumes.removeAll(added);
                    volumes.addAll(added);
                }
            }
        }
        return true;
    }

    /** The volumes of the dynamic disks of Windows. */
    private void dynamic() {
        try {
            for (Map.Entry<String, DiskImage> v : Ldm.volumes(image).entrySet()) {
                if (v.getValue() != null) whole(v.getValue(), v.getKey(), Lang.t("disque dynamique"));
                else {
                    volumes.add(new Volume(-1, 0, 0, null, Lang.t("volume réparti sur plusieurs disques, dont un manque"), v.getKey()));
                    notes.add("Volume " + v.getKey() + Lang.t(" : il manque un de ses disques"));
                }
            }
        } catch (IOException | RuntimeException e) {
            notes.add(Lang.t("Disque dynamique Windows : ") + e.getMessage());
        }
    }

    /** Adds everything that an image made here holds, under this name. */
    private void whole(DiskImage a, String base, String what) {
        try {
            Disk in = new Disk(file, a);
            for (Volume x : in.volumes) {
                String name = in.volumes.size() == 1 && !x.name.contains("-") ? base : x.name.contains("-") ? x.name : base + "_" + x.name;
                boolean known = false;
                for (Volume v : volumes) known |= v.name.equals(name) && v.sizeBytes == x.sizeBytes && v.fs != null;
                if (known) continue;
                Volume k = new Volume(-1, 0, x.sizeBytes, x.fs, x.kind + " (" + what + ")", name);
                if (k.label == null) k.label = x.label;
                DiskImage part = x.own;
                if (part == null) part = new Schemes.Mapped(a, Collections.singletonList(new long[] { 0, x.startByte, x.sizeBytes }), name);
                k.own = new Lvm.ReadOnly(part, a.writeRefusal());
                volumes.add(k);
            }
            sortVolumes();
        } catch (IOException | RuntimeException e) {
            notes.add(what + Lang.t(" : ") + e.getMessage());
        }
    }

    @Override public void close() throws IOException {
        for (DiskImage d : others) Groups.close(d);
        image.close();
    }

    /** true when changes have not been saved yet. */
    public boolean modified() { return edits.modified(); }

    public long pendingBytes() { return edits.pendingBytes(); }

    /** null when the partitions of this image can be modified, otherwise the reason. */
    public String editRefusal() { return optical ? Lang.t("les images de CD et de DVD sont en lecture seule") : null; }

    /** null when this partition can be modified, otherwise the reason: its format, or an image that is read-only (unlocked, thin...). */
    public String editRefusal(Volume v) {
        if (editRefusal() != null) return editRefusal();
        if (v.fs == null) return Lang.t("cette partition n'est pas lisible");
        if (v.fs.editRefusal() != null) return v.fs.editRefusal();
        return v.own == null ? null : v.own.writeRefusal();
    }

    /** null when saving into the original file is possible, otherwise the reason ("Save as" remains). */
    public String saveRefusal() { return optical ? editRefusal() : original.writeRefusal(); }

    /** Writes the pending changes into the image file. The disk must then be reopened. */
    public void save(Extractor.Monitor m) throws IOException { edits.commit(original, m); }

    /** Saves the whole disk, changes included, to a new file (.img or .vmdk). */
    public void saveAs(File out, Extractor.Monitor m) throws IOException {
        if (out.getCanonicalFile().equals(file.getCanonicalFile())) throw new IOException(Lang.t("choisissez un autre fichier que l'image ouverte"));
        Export.save(image, out, m);
    }

    /** Discards the pending changes. The disk must then be reopened. */
    public void discard() throws IOException { edits.discard(); }

    public Volume volume(String nameOrIndex) {
        Volume found = named(nameOrIndex);
        // The names the program gives (piste1, perdue2, disque) are also written in the other language.
        String lower = nameOrIndex.toLowerCase(java.util.Locale.ROOT);
        for (String[] n : new String[][] { { Lang.t("piste"), "track" }, { "perdue", "lost" }, { Lang.t("disque"), "disk" } }) {
            for (int k = 0; k < 2 && found == null; k++)
                if (lower.startsWith(n[k])) found = named(n[1 - k] + nameOrIndex.substring(n[k].length()));
        }
        return found;
    }

    private Volume named(String nameOrIndex) {
        for (Volume v : volumes) {
            if (v.name.equalsIgnoreCase(nameOrIndex) || v.folderName().equalsIgnoreCase(nameOrIndex)) return v;
            if (v.index >= 0 && String.valueOf(v.index).equals(nameOrIndex)) return v;
        }
        for (Volume v : volumes) if (v.label != null && v.label.equalsIgnoreCase(nameOrIndex)) return v;
        return null;
    }

    /** The remarks made about a damaged GPT table, which the diagnostic looks for. */
    static String gptErased() { return Lang.t("Secteur 0 (MBR de protection) effacé ou endommagé : la table GPT a été lue quand même"); }

    static String gptRescued() { return Lang.t("Table GPT du début du disque endommagée : la copie de secours (fin du disque) a été utilisée"); }

    static String gptDoubtful() { return Lang.t("Table GPT endommagée (sommes de contrôle fausses) : contenu à vérifier"); }

    /** Bytes the partition table announces past the end of the image: 0 when the image is complete. */
    long missing;

    // ---------------------------------------------------------------- partition search

    private void scan() throws IOException {
        byte[] mbr = image.read(0, 512);
        // An image of a single file system (no partition table): its boot sector carries
        // the 0xAA55 signature too, so it must be recognized before reading the MBR.
        FileSystem bare = Bitlocker.probe(image, 0, image.size());
        if (bare == null) bare = probeBootSector(0, image.size());
        if (bare != null) {
            Volume whole = new Volume(-1, 0, image.size(), bare, bare.typeName(), "volume");
            volumes.add(whole);
            notes.add(Lang.t("Image d'un volume seul (") + bare.typeName() + Lang.t("), sans table de partitions"));
            if (bare instanceof LockedFs) {
                LockedFs.Opened o = ((LockedFs) bare).unlockFree();
                if (o != null) opened(whole, o, volumes, notes);
            }
        } else if (scheme(Lang.t("Table de partitions Apple (APM)"), Schemes.apm(image, 0, image.size()))
                || scheme(Lang.t("Étiquette de disque Sun"), Schemes.sun(image, 0, image.size()))
                || scheme(Lang.t("En-tête de volume SGI"), Schemes.sgi(image, 0, image.size()))) {
            // table found
        } else if (Bin.u16(mbr, 510) == 0xAA55) {
            boolean protective = false, empty = true;
            for (int i = 0; i < 4; i++) {
                int type = Bin.u8(mbr, 446 + 16 * i + 4);
                if (type == 0xEE) protective = true;
                if (type != 0 && Bin.u32(mbr, 446 + 16 * i + 12) != 0) empty = false;
            }
            // An MBR with no entry at all may hide a GPT table whose protective sector has been zeroed.
            if (!((protective || empty) && gpt())) {
                for (int i = 0; i < 4; i++) {
                    int o = 446 + 16 * i, type = Bin.u8(mbr, o + 4);
                    long lba = Bin.u32(mbr, o + 8), num = Bin.u32(mbr, o + 12);
                    if (type == 0 || num == 0 || lba == 0) continue;
                    if (lba * 512 >= image.size()) {
                        beyond("p" + (i + 1), lba, num);
                        continue;
                    }
                    if (type == 0x63 && scoPartition(lba, num, Bin.u8(mbr, o + 5) + 1, Bin.u8(mbr, o + 6) & 63)) continue;
                    if (type == 0x05 || type == 0x0F || type == 0x85) {
                        extended(lba);
                        // Old tools rounded it up to a whole cylinder, a little past the end of the disk.
                        if ((lba + num) * 512 > image.size() + (8 << 20)) outsideEnd = Math.max(outsideEnd, (lba + num) * 512);
                    }
                    else partition(i + 1, lba, num, mbrType(type));
                }
            }
        } else if (gpt()) {
            notes.add(gptErased());
        }
        if (volumes.isEmpty()) {
            if (!scheme(Lang.t("Étiquette de disque BSD"), Schemes.bsd(image, 0, image.size(), ""))
                    && !scheme(Lang.t("Table de partitions Amiga (RDB)"), Schemes.amiga(image, 0, image.size()))
                    && !scheme(Lang.t("Table de partitions Atari (AHDI)"), Schemes.atari(image, 0, image.size()))) {
                List<Schemes.Part> lv = Schemes.lvm(image, 0, image.size(), notes);
                if (lv != null) scheme(Lang.t("Volume physique LVM2"), lv);
                Schemes.Part m = lv == null ? Schemes.md(image, 0, image.size(), "md") : null;
                if (m != null) {
                    if (m.start > 0 || m.type.startsWith(Raid.level(1) + " ")) notes.add(Lang.t("Disque membre de ") + m.type);
                    addPart(m.name, m.start, m.bytes, m.type, image, 1, m.label);
                }
            }
        }
        if (volumes.isEmpty() && ApfsFs.container(image, 0, image.size(), new ArrayList<String>()) != null)
            addPart("volume", 0, image.size(), "APFS", image, 3, null);
        if (volumes.isEmpty()) scoPartition(0, image.size() / 512, 0, 0);
        if (volumes.isEmpty()) {
            FileSystem fs = probe(0, image.size());
            if (fs instanceof ScoFs) volumes.add(new Volume(0, 0, image.size(), fs, fs.typeName(), "division"));
            else if (fs != null) volumes.add(new Volume(-1, 0, image.size(), fs, fs.typeName(), "volume"));
            else zfs(Lang.t("disque"), image, 0, image.size(), volumes, notes);
        }
        if (volumes.isEmpty() && image.size() >= 34 * 2048) {
            // a CD or DVD image stored in another container (DMG, VMDK...)
            FileSystem fs = UdfFs.probe(image, 0);
            if (fs == null) fs = IsoFs.probe(image, 0);
            if (fs != null) {
                volumes.add(new Volume(-1, 0, image.size(), fs, fs.typeName(), "volume"));
                notes.add(Lang.t("Image de CD ou de DVD (") + fs.typeName() + ")");
            }
        }
        if (volumes.isEmpty()) {
            // Nothing recognized (an erased disk, raw data): the whole disk is kept, useful for the deleted-file search.
            if (image.size() <= 0) throw new IOException(Lang.t("Image vide."));
            String kind = unreadable(0, "");
            volumes.add(new Volume(-1, 0, image.size(), null, kind.isEmpty() || kind.startsWith(" (") ? Lang.t("données non reconnues") : kind, Lang.t("disque")));
            notes.add(Lang.t("Aucune partition ni aucun système de fichiers reconnu : essayer la recherche des partitions perdues")
                    + Lang.t(" ou celle des fichiers effacés (bouton Récupérer)"));
        }
        sortVolumes();
    }

    /** Partitions of the table that start after the end of the image: their name, and where the last one ends. */
    private final List<String> outside = new ArrayList<String>();
    private long outsideEnd;

    private void beyond(String name, long lba, long sectors) {
        outside.add(name);
        outsideEnd = Math.max(outsideEnd, (lba + sectors) * 512);
    }

    /** Tells what an image shorter than its disk has lost, from the partition table or from the file system itself. */
    private void cutShort() {
        // Random data can look like a table: a partition out of reach only counts when another one is there.
        boolean real = false;
        for (Volume v : volumes) if (v.fs != null && v.startByte > 0) real = true;
        if (real && outsideEnd > 0) {
            missing = Math.max(missing, outsideEnd - image.size());
            for (String n : outside) notes.add("Partition " + n + Lang.t(" : absente, l'image est plus courte que le disque d'origine"));
        }
        for (Volume v : volumes) {
            if (v.fs == null || v.own != null) continue;
            long lack = v.startByte + v.fs.length() - image.size();
            if (v.fs.length() <= 0 || lack <= 512 || lack <= missing) continue;
            missing = lack;
            notes.add(Lang.t("Il manque ") + Bin.size(lack) + Lang.t(" à la fin de l'image, d'après la taille du système de fichiers"));
        }
    }

    private void sortVolumes() {
        Collections.sort(volumes, new Comparator<Volume>() {
            @Override public int compare(Volume a, Volume b) {
                int x = a.fs instanceof CarvedFs ? 200 : a.index < 0 ? 100 : a.index;
                int y = b.fs instanceof CarvedFs ? 200 : b.index < 0 ? 100 : b.index;
                return x != y ? x - y : Long.compare(a.startByte, b.startByte);
            }
        });
    }

    // ---------------------------------------------------------------- encrypted volumes

    /** True if this volume is encrypted and waiting for its password or key. */
    public static boolean locked(Volume v) { return v != null && v.fs instanceof LockedFs; }

    /** What must be entered to unlock this volume. */
    public static String unlockPrompt(Volume v) { return locked(v) ? ((LockedFs) v.fs).prompt() : null; }

    /** Password hint or identifier of the expected key, or null. */
    public static String passwordHint(Volume v) { return locked(v) ? ((LockedFs) v.fs).hint() : null; }

    /** The reason a locked volume cannot be unlocked here, or null. */
    public static String unlockRefusal(Volume v) { return locked(v) ? ((LockedFs) v.fs).refusal() : null; }

    /** True if a key file (BitLocker .BEK) can unlock this volume. */
    public static boolean acceptsKeyFile(Volume v) { return locked(v) && ((LockedFs) v.fs).acceptsKeyFile(); }

    /** True if a key file (BitLocker .BEK) can be offered for this volume. */
    public static boolean offersKeyFile(Volume v) { return locked(v) && ((LockedFs) v.fs).offersKeyFile(); }

    /**
     * Unlocks an encrypted volume with its password or key: its contents become readable. Nothing is written,
     * and the password is not kept. Throws an IOException if it is rejected. Returns the volume to show: v itself, or
     * the first of those it contained (an encrypted Linux disk usually holds several logical volumes).
     */
    public Volume unlock(Volume v, char[] password) throws IOException {
        if (!locked(v)) throw new IOException(Lang.t("ce volume n'est pas verrouillé"));
        Volume o = opened(v, ((LockedFs) v.fs).unlock(password), volumes, notes);
        Systems.identify(this);
        return o;
    }

    /** Unlocks an encrypted volume with a key file. */
    public Volume unlock(Volume v, File keyFile) throws IOException {
        if (!locked(v)) throw new IOException(Lang.t("ce volume n'est pas verrouillé"));
        Volume o = opened(v, ((LockedFs) v.fs).unlock(keyFile), volumes, notes);
        Systems.identify(this);
        return o;
    }

    /**
     * What the image of an encrypted volume copied on its own will hold, to state before creating it: decrypted when
     * the unlocked volume reads through its own image (BitLocker), still encrypted otherwise. null: an ordinary volume.
     */
    static String imageRemark(Volume v) {
        if (v == null) return null;
        if (locked(v)) return Lang.t("verrouillée : copiée telle quelle, encore chiffrée");
        if (!v.unlocked) return null;
        return v.own != null ? Lang.t("déverrouillée : copiée déchiffrée") : Lang.t("déverrouillée, mais copiée telle quelle, encore chiffrée");
    }

    private Volume opened(Volume v, LockedFs.Opened o, List<Volume> volumes, List<String> notes) {
        if (o.fs == null && o.own != null) {
            List<Volume> inside = inside(v, o);
            if (!inside.isEmpty()) {
                int at = volumes.indexOf(v);
                if (at >= 0) volumes.remove(at);
                volumes.addAll(at >= 0 ? at : volumes.size(), inside);
                v.fs = null;
                v.unlocked = true;
                Volume show = inside.get(0);
                for (Volume k : inside) if (show.fs == null && k.fs != null) show = k;
                notes.add("Volume " + v.name + Lang.t(" déverrouillé : ") + inside.size() + (inside.size() > 1 ? " volumes" : " volume")
                        + (o.note == null ? "" : ", " + o.note));
                return show;
            }
        }
        v.fs = o.fs;
        v.kind = o.kind;
        v.unlocked = true;
        v.encryption = o.note;
        if (o.own != null) v.own = o.own;
        if (o.fs != null && o.fs.label() != null) v.label = o.fs.label();
        notes.add("Volume " + v.name + (v.label == null ? "" : Lang.t(" « ") + v.label + Lang.t(" »")) + Lang.t(" déverrouillé : ") + o.kind
                + (o.note == null ? "" : ", " + o.note));
        return v;
    }

    /** What an unlocked volume holds when it is not a file system: logical volumes (LVM), a RAID 1 member, a table. */
    private List<Volume> inside(Volume v, LockedFs.Opened o) {
        List<Volume> found = new ArrayList<Volume>(), out = new ArrayList<Volume>();
        List<String> said = new ArrayList<String>();
        try {
            addPart(v.name, 0, o.own.size(), "", o.own, 1, null, found, said);
        } catch (IOException | RuntimeException e) {
            return out;
        }
        if (found.size() == 1 && found.get(0).fs == null) return out;
        for (Volume x : found) {
            Volume k = new Volume(-1, v.startByte, x.sizeBytes, x.fs, x.kind, x.name);
            if (k.label == null) k.label = x.label;
            k.own = x.own;
            if (k.own == null) {
                List<long[]> run = new ArrayList<long[]>();
                run.add(new long[] { 0, x.startByte, x.sizeBytes });
                k.own = new Schemes.Mapped(o.own, run, x.name);
            }
            k.unlocked = true;
            k.encryption = o.note;
            out.add(k);
        }
        return out;
    }

    // ---------------------------------------------------------------- lost partitions

    /**
     * Tries to read a partition at this spot of img, without adding anything to the disk: returns the volumes it
     * would give (several for an APFS container, an LVM volume or a BSD label).
     */
    List<Volume> tryPartition(String name, long start, long bytes, String typeName, DiskImage img) {
        List<Volume> found = new ArrayList<Volume>();
        try {
            addPart(name, start, bytes, typeName, img, 0, null, found, new ArrayList<String>());
        } catch (IOException | RuntimeException e) {
            found.clear();
        }
        return found;
    }

    /** Adds to the disk's list volumes found by the lost-partition search. */
    public void adopt(List<Volume> found, String note) {
        List<Volume> all = new ArrayList<Volume>();
        // A partition found replaces the unreadable entry it explains: an unrecognized disk, a partition at the same start.
        for (Volume v : volumes) {
            boolean replaced = false;
            for (Volume f : found)
                if (v.fs == null && (v.kind.equals(Lang.t("données non reconnues")) || v.startByte == f.startByte)) replaced = true;
            if (!replaced) all.add(v);
        }
        all.addAll(found);
        volumes.clear();
        volumes.addAll(all);
        if (note != null) notes.add(note);
        sortVolumes();
    }

    /**
     * CD or DVD: one entry per track. A data track is read as UDF when it holds one (DVD), otherwise as
     * ISO 9660; an audio track is presented as a WAV file.
     */
    private void optical(OpticalDisc disc) throws IOException {
        int sessions = 0;
        for (OpticalDisc.Track t : disc.tracks) sessions = Math.max(sessions, t.session);
        notes.add(disc.tracks.size() + (disc.tracks.size() > 1 ? Lang.t(" pistes") : Lang.t(" piste"))
                + (sessions > 1 ? ", " + sessions + " sessions" : ""));
        for (OpticalDisc.Track t : disc.tracks) {
            String name = Lang.t("piste") + t.number;
            FileSystem fs;
            long bytes;
            if (t.audio) {
                fs = new AudioFs(disc, t);
                bytes = t.sectors * 2352;
            } else {
                fs = UdfFs.probe(image, t.startLba);
                if (fs == null) fs = IsoFs.probe(image, t.startLba);
                bytes = t.sectors * OpticalDisc.SECTOR;
            }
            String kind = fs != null ? fs.typeName() : Lang.t("piste de données non reconnue");
            volumes.add(new Volume(-1, t.startLba * OpticalDisc.SECTOR, bytes, fs, kind, name));
            notes.add(Lang.t("Piste ") + t.number + (sessions > 1 ? " (session " + t.session + ")" : "") + ", " + t.describe()
                    + Lang.t(", secteur ") + t.startLba + Lang.t(" : ") + kind);
        }
        // Mac hybrid CD: an Apple partition table or an HFS volume alongside the ISO 9660
        try {
            List<Schemes.Part> apm = Schemes.apm(image, 0, image.size());
            if (apm != null) {
                for (Schemes.Part p : apm) {
                    FileSystem fs = HfsFs.probe(image, p.start, p.bytes);
                    if (fs == null) continue;
                    Volume v = new Volume(-1, p.start, p.bytes, fs, fs.typeName(), "mac" + p.name.substring(1));
                    volumes.add(v);
                    notes.add(Lang.t("Partition Apple ") + p.name + Lang.t(" (CD hybride) : ") + fs.typeName());
                }
            } else {
                FileSystem fs = HfsFs.probe(image, 0, image.size());
                if (fs != null) {
                    volumes.add(new Volume(-1, 0, image.size(), fs, fs.typeName(), "mac"));
                    notes.add("Volume " + fs.typeName() + Lang.t(" (CD hybride)"));
                }
            }
        } catch (IOException e) {
            notes.add(Lang.t("Partie Mac du CD illisible : ") + e.getMessage());
        }
        if (volumes.isEmpty()) throw new IOException(Lang.t("Aucune piste lisible dans cette image de disque."));
    }

    /** Logical partitions of an extended partition, numbered from 5 as under Linux. */
    private void extended(long extStart) throws IOException {
        long ebr = extStart;
        for (int n = 0; n < 128; n++) {
            if (ebr * 512 >= image.size()) break;
            byte[] s = image.read(ebr * 512, 512);
            if (Bin.u16(s, 510) != 0xAA55) break;
            int t0 = Bin.u8(s, 450);
            long s0 = Bin.u32(s, 454), n0 = Bin.u32(s, 458);
            if (t0 != 0 && n0 != 0) partition(5 + n, ebr + s0, n0, mbrType(t0));
            int t1 = Bin.u8(s, 466);
            long s1 = Bin.u32(s, 470);
            if ((t1 == 0x05 || t1 == 0x0F || t1 == 0x85) && s1 != 0) ebr = extStart + s1;
            else break;
        }
    }

    /**
     * A GPT partition table: an "EFI PART" header at sector 1, then a table of 128-byte entries (type,
     * identifier, first and last sector, attributes, name in UTF-16).
     */
    private boolean gpt() throws IOException {
        for (int sector : new int[] { 512, 4096 }) {
            if (3L * sector > image.size()) continue;
            byte[] h = image.read(sector, 512);
            boolean signed = Bin.latin1(h, 0, 8).equals("EFI PART");
            if (signed && gptHeaderOk(h) && gptTable(h, sector, true, null)) return true;
            // Header or start table damaged: the backup copy takes up the disk's last sectors.
            long last = image.size() / sector - 1, alt = signed ? Bin.u64(h, 32) : -1;
            for (long lba : new long[] { last, alt }) {
                if (lba <= 1 || lba > last || (lba == alt && alt == last)) continue;
                byte[] k = image.read(lba * sector, 512);
                if (Bin.latin1(k, 0, 8).equals("EFI PART") && gptHeaderOk(k)
                        && gptTable(k, sector, true, gptRescued()))
                    return true;
            }
            // No intact copy: read anyway what the start header names.
            if (signed && gptTable(h, sector, false, gptDoubtful())) return true;
        }
        return false;
    }

    private static long crc32(byte[] b, int off, int len) {
        java.util.zip.CRC32 c = new java.util.zip.CRC32();
        c.update(b, off, len);
        return c.getValue();
    }

    /** Checksum of the GPT header (computed with its own field at zero). */
    private static boolean gptHeaderOk(byte[] h) {
        int len = (int) Bin.u32(h, 12);
        if (len < 92 || len > 512) return false;
        byte[] c = java.util.Arrays.copyOf(h, len);
        java.util.Arrays.fill(c, 16, 20, (byte) 0);
        return crc32(c, 0, len) == Bin.u32(h, 16);
    }

    /** Reads the table named by header h. strict: rejects a table whose checksum is wrong. */
    private boolean gptTable(byte[] h, int sector, boolean strict, String remark) throws IOException {
        long table = Bin.u64(h, 72);
        int count = (int) Math.min(Bin.u32(h, 80), 1024), size = (int) Bin.u32(h, 84);
        if (size < 128 || size > 4096 || count <= 0 || table <= 0 || table * sector + (long) count * size > image.size()) return false;
        byte[] t = image.read(table * sector, count * size);
        if (strict && Bin.u32(h, 80) == count && crc32(t, 0, t.length) != Bin.u32(h, 88)) return false;
        int found = 0, note = notes.size();
        for (int i = 0; i < count; i++) {
            int o = i * size;
            String type = guid(t, o);
            if (type.equals("00000000-0000-0000-0000-000000000000")) continue;
            long first = Bin.u64(t, o + 32), last = Bin.u64(t, o + 40);
            if (last < first) continue;
            if (first * sector >= image.size()) {
                beyond("p" + (i + 1), first * (sector / 512), (last - first + 1) * (sector / 512));
                continue;
            }
            String name = new String(t, o + 56, 72, java.nio.charset.StandardCharsets.UTF_16LE);
            int z = name.indexOf('\0');
            if (z >= 0) name = name.substring(0, z);
            Volume v = partition(i + 1, first * (sector / 512), (last - first + 1) * (sector / 512), gptType(type));
            if (v != null && v.label == null && !name.trim().isEmpty()) v.label = name.trim();
            found++;
        }
        if (!strict && found == 0) return false;
        notes.add(note, Lang.t("Table de partitions GPT, ") + found + " partitions");
        if (remark != null) notes.add(note + 1, remark);
        return true;
    }

    private static String guid(byte[] b, int o) {
        return String.format("%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X", Bin.u32(b, o), Bin.u16(b, o + 4),
                Bin.u16(b, o + 6), b[o + 8], b[o + 9], b[o + 10], b[o + 11], b[o + 12], b[o + 13], b[o + 14], b[o + 15]);
    }

    private static final String[][] GPT = {
            { "C12A7328-F81F-11D2-BA4B-00A0C93EC93B", Lang.t("partition système EFI") },
            { "024DEE41-33E7-11D3-9D69-0008C781F39F", Lang.t("table MBR") },
            { "21686148-6449-6E6F-744E-656564454649", Lang.t("amorçage BIOS") },
            { "E3C9E316-0B5C-4DB8-817D-F92DF00215AE", Lang.t("réservée Microsoft") },
            { "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7", Lang.t("données Microsoft") },
            { "DE94BBA4-06D1-4D40-A16A-BFD50179D6AC", Lang.t("récupération Windows") },
            { "5808C8AA-7E8F-42E0-85D2-E1E90434CFB3", Lang.t("métadonnées de disque dynamique Windows (LDM)") },
            { "AF9B60A0-1431-4F62-BC68-3311714A69AD", Lang.t("données de disque dynamique Windows (LDM)") },
            { "E75CAF8F-F680-4CEE-AFA3-B001E56EFC2D", Lang.t("espaces de stockage Windows") },
            { "0FC63DAF-8483-4772-8E79-3D69D8477DE4", Lang.t("données Linux") },
            { "4F68BCE3-E8CD-4DB1-96E7-FBCAF984B709", Lang.t("racine Linux (x86-64)") },
            { "44479540-F297-41B2-9AF7-D131D5F0458A", Lang.t("racine Linux (x86)") },
            { "B921B045-1DF0-41C3-AF44-4C6F280D3FAE", Lang.t("racine Linux (ARM64)") },
            { "933AC7E1-2EB4-4F13-B844-0E14E2AEF915", Lang.t("/home Linux") },
            { "3B8F8425-20E0-4F3B-907F-1A25A76F98E8", Lang.t("/srv Linux") },
            { "BC13C2FF-59E6-4262-A352-B275FD6F7172", Lang.t("/boot Linux") },
            { "0657FD6D-A4AB-43C4-84E5-0933C84B4F4F", "swap Linux" },
            { "E6D6D379-F507-44C2-A23C-238F2A3DF928", "LVM" },
            { "A19D880F-05FC-4D3B-A006-743F0F84911E", Lang.t("RAID Linux") },
            { "CA7D7CCB-63ED-4C53-861C-1742536059CC", Lang.t("LUKS (chiffré)") },
            { "48465300-0000-11AA-AA11-00306543ECAC", "HFS+" },
            { "7C3457EF-0000-11AA-AA11-00306543ECAC", "APFS" },
            { "426F6F74-0000-11AA-AA11-00306543ECAC", Lang.t("amorçage Apple") },
            { "52637672-7900-11AA-AA11-00306543ECAC", Lang.t("récupération Apple") },
            { "55465300-0000-11AA-AA11-00306543ECAC", Lang.t("UFS Apple") },
            { "516E7CB4-6ECF-11D6-8FF8-00022D09712B", "FreeBSD (disklabel)" },
            { "83BD6B9D-7F41-11DC-BE0B-001560B84F0F", Lang.t("amorçage FreeBSD") },
            { "516E7CB5-6ECF-11D6-8FF8-00022D09712B", "swap FreeBSD" },
            { "516E7CB6-6ECF-11D6-8FF8-00022D09712B", Lang.t("UFS FreeBSD") },
            { "516E7CBA-6ECF-11D6-8FF8-00022D09712B", Lang.t("ZFS FreeBSD") },
            { "6A898CC3-1DD2-11B2-99A6-080020736631", "ZFS (Solaris, macOS)" },
            { "6A945A3B-1DD2-11B2-99A6-080020736631", Lang.t("réservée (Solaris, ZFS)") },
            { "6A85CF4D-1DD2-11B2-99A6-080020736631", Lang.t("racine Solaris") },
            { "824CC7A0-36A8-11E3-890A-952519AD3F61", Lang.t("données OpenBSD") },
            { "49F48D5A-B10E-11DC-B99B-0019D1879648", Lang.t("FFS NetBSD") },
            { "9D087404-1CA5-11DC-8817-01301BB8A9F5", "DragonFly (disklabel32)" },
            { "3D48CE54-1D16-11DC-8696-01301BB8A9F5", "DragonFly (disklabel64)" },
            { "AA31E02A-400F-11DB-9590-000C2911D1B8", "VMFS (VMware ESXi)" },
            { "9198EFFC-31C0-11DB-8F78-000C2911D1B8", Lang.t("réservée VMware") },
            { "FE3A2A5D-4F32-41A7-B725-ACCC3285A309", Lang.t("noyau ChromeOS") },
            { "3CB8E202-3B7E-47DD-8A3C-7FF2A13CFCEC", Lang.t("racine ChromeOS") },
            { "42465331-3BA3-10F1-802A-4861696B7521", "BFS (Haiku)" } };

    private static String gptType(String g) {
        for (String[] t : GPT) if (t[0].equals(g)) return t[1];
        return "type " + g;
    }

    private static String mbrType(int t) {
        switch (t) {
            case 0x01: case 0x04: case 0x06: case 0x0B: case 0x0C: case 0x0E: return "FAT";
            case 0x11: case 0x14: case 0x16: case 0x1B: case 0x1C: case 0x1E: return Lang.t("FAT cachée");
            case 0x07: return Lang.t("NTFS ou exFAT");
            case 0x17: return Lang.t("NTFS caché");
            case 0x12: return Lang.t("diagnostic constructeur");
            case 0x27: return Lang.t("récupération Windows");
            case 0x42: return Lang.t("disque dynamique Windows (LDM)");
            case 0x39: return "Plan 9";
            case 0x4D: case 0x4E: case 0x4F: return "QNX";
            case 0x52: return "CP/M";
            case 0x63: return Lang.t("Unix SCO");
            case 0x64: case 0x65: return "NetWare";
            case 0x80: case 0x81: return "Minix";
            case 0x82: return Lang.t("swap Linux ou Solaris");
            case 0x83: return "Linux";
            case 0x85: return Lang.t("partition étendue Linux");
            case 0x88: return Lang.t("Linux (texte)");
            case 0x8E: return "LVM";
            case 0x93: return "Amoeba";
            case 0xA0: return "hibernation";
            case 0xA5: return "FreeBSD";
            case 0xA6: return "OpenBSD";
            case 0xA7: return "NeXTSTEP";
            case 0xA8: return Lang.t("UFS Apple");
            case 0xA9: return "NetBSD";
            case 0xAB: return Lang.t("amorçage Apple");
            case 0xAF: return "HFS+";
            case 0xB7: return "BSDI";
            case 0xBE: return Lang.t("amorçage Solaris");
            case 0xBF: return "Solaris";
            case 0xDA: return Lang.t("données brutes");
            case 0xDE: return Lang.t("utilitaires Dell");
            case 0xEE: return Lang.t("protection GPT");
            case 0xEF: return Lang.t("partition système EFI");
            case 0xFB: return "VMFS (VMware)";
            case 0xFC: return "swap VMware";
            case 0xFD: return Lang.t("RAID Linux");
            default: return String.format("type 0x%02X", t);
        }
    }

    /** Adds an ordinary partition and looks for the file system it holds. */
    private Volume partition(int number, long lba, long num, String typeName) throws IOException {
        long start = lba * 512, bytes = Math.min(num * 512, image.size() - start);
        // One sector of tolerance: some tables count the disk a little too large.
        if (start < image.size() && num * 512 > image.size() - start + 512) {
            missing = Math.max(missing, start + num * 512 - image.size());
            notes.add("Partition p" + number + Lang.t(" : il lui manque ") + Bin.size(start + num * 512 - image.size())
                    + Lang.t(" à la fin, l'image est plus courte que le disque d'origine"));
        }
        return addPart("p" + number, start, bytes, typeName, image, 0, null);
    }

    /** Adds the partitions of a secondary table (APM, Sun, SGI, BSD, Amiga, Atari, LVM). */
    private boolean scheme(String what, List<Schemes.Part> parts) throws IOException {
        if (parts == null) return false;
        notes.add(what + ", " + parts.size() + (parts.size() > 1 ? " partitions" : " partition"));
        for (Schemes.Part p : parts) {
            if (p.image != null) {
                FileSystem fs = probe(p.image, 0, p.image.size());
                String kind = fs != null ? fs.typeName() : unreadable(p.image, 0, p.type);
                Volume v = new Volume(-1, p.start, p.bytes, fs, kind, p.name);
                if (v.label == null) v.label = p.label;
                v.own = p.image;
                volumes.add(v);
                notes.add("Volume " + p.name + Lang.t(" : ") + kind);
            } else {
                addPart(p.name, p.start, Math.min(p.bytes, image.size() - p.start), p.type, image, 1, p.label);
            }
        }
        return true;
    }

    /**
     * Adds a partition: if it itself holds a table (BSD, Solaris, LVM, RAID), its sub-partitions are added in
     * its place; otherwise a file system is looked for in it.
     */
    private Volume addPart(String name, long start, long bytes, String typeName, DiskImage img, int depth, String label) throws IOException {
        return addPart(name, start, bytes, typeName, img, depth, label, volumes, notes);
    }

    private Volume addPart(String name, long start, long bytes, String typeName, DiskImage img, int depth, String label,
            List<Volume> volumes, List<String> notes) throws IOException {
        if (bytes <= 0 || start < 0 || start >= img.size()) return null;
        if (depth < 3) {
            List<Schemes.Part> sub = Schemes.bsd(img, start, bytes, name);
            if (sub == null) sub = Schemes.solarisX86(img, start, bytes);
            if (sub != null) {
                notes.add("Partition " + name + Lang.t(" : étiquette ") + (typeName.startsWith("Solaris") ? "Solaris" : "BSD") + ", "
                        + sub.size() + " partitions");
                for (Schemes.Part p : sub)
                    addPart(p.name, p.start, Math.min(p.bytes, img.size() - p.start), p.type, img, depth + 1, p.label, volumes, notes);
                return null;
            }
            List<Schemes.Part> lv = Schemes.lvm(img, start, bytes, notes);
            if (lv != null) {
                notes.add("Partition " + name + Lang.t(" : volume physique LVM2, ") + lv.size() + Lang.t(" volumes logiques"));
                for (Schemes.Part p : lv) {
                    FileSystem fs = p.image == null ? null : probe(p.image, 0, p.image.size());
                    String kind = fs != null ? fs.typeName() : p.image == null ? p.type : unreadable(p.image, 0, p.type);
                    Volume v = new Volume(-1, p.start, p.bytes, fs, kind, p.name);
                    v.own = p.image;
                    volumes.add(v);
                    notes.add(Lang.t("Volume logique ") + p.name + Lang.t(" : ") + kind);
                }
                return null;
            }
            Schemes.Part m = Schemes.md(img, start, bytes, name);
            if (m != null) {
                notes.add("Partition " + name + Lang.t(" : membre de ") + m.type);
                if (m.type.equals(Raid.level(1) + Lang.t(" Linux"))) return addPart(name, m.start, m.bytes, m.type, img, depth + 1, m.label, volumes, notes);
                Volume v = new Volume(-1, start, bytes, null, Lang.t("membre de ") + m.type, name);
                volumes.add(v);
                return v;
            }
        }
        List<FileSystem> apfs = ApfsFs.container(img, start, bytes, notes);
        if (apfs != null && !apfs.isEmpty()) {
            notes.add("Partition " + name + Lang.t(" : conteneur APFS, ") + apfs.size() + (apfs.size() > 1 ? " volumes" : " volume"));
            Volume first = null;
            for (int i = 0; i < apfs.size(); i++) {
                FileSystem f = apfs.get(i);
                Volume v = new Volume(-1, start, bytes, f, f.typeName(), apfs.size() > 1 ? name + "_" + (i + 1) : name);
                volumes.add(v);
                if (first == null) first = v;
            }
            return first;
        }
        FileSystem fs = probe(img, start, bytes);
        // After the others: the marks of a pool stay behind when its disk is formatted for something else.
        if (fs == null && zfs(name, img, start, bytes, volumes, notes)) return null;
        String kind = fs != null ? fs.typeName() : unreadable(img, start, typeName);
        Volume v = new Volume(-1, start, bytes, fs, kind, name);
        if (v.label == null) v.label = label;
        volumes.add(v);
        notes.add("Partition " + v.name + Lang.t(" au secteur ") + (start / 512) + Lang.t(" : ") + kind);
        if (fs instanceof LockedFs) {
            // Protection suspended or volume already decrypted: no password is needed.
            LockedFs.Opened o = ((LockedFs) fs).unlockFree();
            if (o != null) return opened(v, o, volumes, notes);
        }
        return v;
    }

    // ---------------------------------------------------------------- partitions shown as "RAW" by Windows

    /**
     * A partition listed in the table whose file system is not recognized is what Windows shows as "RAW": its boot
     * sector is usually destroyed. NTFS, exFAT and FAT32 keep a backup copy of it. When that copy is intact, the
     * partition is read through it (nothing is written), and "Repair the disk" can put the copy back in place.
     */
    private void rescueRaw() {
        for (int i = 0; i < volumes.size(); i++) {
            Volume v = volumes.get(i);
            if (v.fs != null || v.own != null || v.index >= 0 || v.startByte <= 0 || v.sizeBytes < 64 * 1024) continue;
            try {
                Object[] found = backupBoot(v.startByte, v.sizeBytes);
                if (found == null) continue;
                DiskImage overlay = (DiskImage) found[0];
                FileSystem fs = probe(overlay, 0, overlay.size());
                if (fs == null || fs instanceof LockedFs) continue;
                fs.list(fs.root());
                boolean header = Boolean.TRUE.equals(found[2]);
                Volume k = new Volume(v.index, v.startByte, v.sizeBytes, fs,
                        fs.typeName() + (header ? Lang.t(" (en-tête de secours)") : Lang.t(" (RAW : amorce de secours)")), v.name);
                if (k.label == null) k.label = v.label;
                k.own = overlay;
                volumes.set(i, k);
                notes.add("Partition " + v.name + " (" + found[1] + ")"
                        + (header ? Lang.t(" : en-tête de volume détruit (le volume ne se monte plus sur un Mac, Windows l'affiche en RAW).")
                                : Lang.t(" : secteur d'amorce détruit (Windows affiche la partition en RAW)."))
                        + Lang.t(" Sa copie de secours est lue à la place ; « Réparer le disque » peut la remettre en place."));
            } catch (IOException | RuntimeException e) {
                // backup copy unusable: the partition stays unrecognized
            }
        }
    }

    /** The backup boot sector (NTFS, exFAT, FAT32) or volume header (HFS+, HFSX) of a partition, as {image of the partition read through it, type, header?}, or null. */
    private Object[] backupBoot(long start, long bytes) throws IOException {
        // NTFS: a copy of the boot sector in the partition's last sector.
        for (int bps : new int[] { 512, 4096 }) {
            if (bytes < 4L * bps) continue;
            long x = start + bytes - bps;
            byte[] b = image.read(x, 512);
            if (Bin.u16(b, 510) != 0xAA55 || !Bin.latin1(b, 3, 8).equals("NTFS    ") || Bin.u16(b, 11) != bps) continue;
            long total = Bin.u64(b, 0x28);
            if (total <= 0 || (total + 1) * bps > bytes) continue;
            return new Object[] { mapped(x, bps, start, (total + 1) * bps, "NTFS"), "NTFS", Boolean.FALSE };
        }
        // exFAT: the twelve boot sectors are copied again just after the first twelve.
        for (int shift = 9; shift <= 12; shift++) {
            long region = 12L << shift, x = start + region;
            if (bytes < 2 * region + 4096) continue;
            byte[] b = image.read(x, 512);
            if (Bin.u16(b, 510) != 0xAA55 || !Bin.latin1(b, 3, 8).equals("EXFAT   ") || Bin.u8(b, 108) != shift) continue;
            long len = Bin.u64(b, 72) << shift, fat = Bin.u32(b, 80) << shift;
            if (len <= 0 || len > bytes || fat <= 0 || fat + 8 > bytes) continue;
            byte[] f = image.read(start + fat, 8);
            if (Bin.u32(f, 0) != 0xFFFFFFF8L || Bin.u32(f, 4) != 0xFFFFFFFFL) continue;
            return new Object[] { mapped(x, (int) region, start, len, "exFAT"), "exFAT", Boolean.FALSE };
        }
        // FAT32: the first three sectors are copied again from the sixth.
        for (int bps : new int[] { 512, 4096 }) {
            long x = start + 6L * bps;
            if (bytes < 16L * bps) continue;
            byte[] b = image.read(x, 512);
            if (Bin.u16(b, 510) != 0xAA55 || !Bin.latin1(b, 82, 8).equals("FAT32   ") || Bin.u16(b, 11) != bps || Bin.u16(b, 50) != 6) continue;
            int reserved = Bin.u16(b, 14), fats = Bin.u8(b, 16), media = Bin.u8(b, 21);
            long total = Bin.u32(b, 32);
            if (reserved < 7 || fats < 1 || fats > 2 || media < 0xF0 || total <= 0 || total * bps > bytes) continue;
            byte[] f = image.read(start + (long) reserved * bps, 2);
            if (Bin.u8(f, 0) != media || Bin.u8(f, 1) != 0xFF) continue;
            return new Object[] { mapped(x, 3 * bps, start, total * bps, "FAT32"), "FAT32", Boolean.FALSE };
        }
        // HFS+ and HFSX (Mac OS extended, journaled or not): a copy of the volume header 1 KB before the end.
        if (bytes > 64 * 1024) {
            long h = start + bytes - 1024;
            byte[] b = image.read(h, 512);
            int sig = Bin.u16be(b, 0), ver = Bin.u16be(b, 2);
            long blockSize = Bin.be32(b, 40), blocks = Bin.be32(b, 44), vb = blockSize * blocks;
            if (((sig == 0x482B && ver == 4) || (sig == 0x4858 && ver == 5)) && blockSize >= 512 && (blockSize & (blockSize - 1)) == 0
                    && vb > 4096 && vb <= bytes && bytes - vb < 2 * blockSize + 1024) {
                List<long[]> runs = new ArrayList<long[]>();
                runs.add(new long[] { 1024, h, 512 });
                runs.add(new long[] { 0, start, bytes });
                String type = sig == 0x4858 ? "HFSX" : "HFS+";
                return new Object[] { new Schemes.Mapped(image, runs, type + Lang.t(" (en-tête de secours)")), type, Boolean.TRUE };
            }
        }
        return null;
    }

    /** The partition at start, of the given size, with its first copyLen bytes read from the backup copy at copyAt. */
    private DiskImage mapped(long copyAt, int copyLen, long start, long bytes, String type) {
        List<long[]> runs = new ArrayList<long[]>();
        runs.add(new long[] { 0, copyAt, copyLen });
        runs.add(new long[] { 0, start, bytes });
        return new Schemes.Mapped(image, runs, type + Lang.t(" (amorce de secours)"));
    }

    /** Names what could not be read: encryption, swap, LVM, or the type the table announces. */
    private String unreadable(long start, String typeName) throws IOException { return unreadable(image, start, typeName); }

    private String unreadable(DiskImage image, long start, String typeName) throws IOException {
        byte[] b = image.read(start, 4096);
        if (Bin.latin1(b, 3, 8).equals("-FVE-FS-")) return Lang.t("BitLocker (chiffré, informations de clés illisibles)");
        if (Bin.latin1(b, 0, 6).equals("LUKS\u00ba\u00be")) return Lang.t("LUKS (chiffré, en-tête illisible)");
        if (Bin.latin1(b, 4086, 10).equals("SWAPSPACE2")) return "swap Linux";
        if (Bin.latin1(b, 512, 8).equals("LABELONE")) return Lang.t("LVM (non pris en charge)");
        int[] refs = RefsFs.version(b);
        if (refs != null) {
            List<String> why = new ArrayList<String>();
            RefsFs.probe(image, start, image.size() - start, why);
            return why.isEmpty() ? "ReFS " + refs[0] + "." + refs[1] + Lang.t(" (non pris en charge)") : why.get(0);
        }
        if (Bin.u32(b, 1024) == 0xE0F5E1E2L) return Lang.t("EROFS (non pris en charge)");
        if (Bin.u16(b, 1024 + 6) == 0x3434) return Lang.t("NILFS2 (non pris en charge)");
        if (Bin.u32(b, 1024) == 0xF2F52010L) return Lang.t("F2FS (endommagé)");
        if (Bin.u16(b, 1024 + 16) == 0x137F || Bin.u16(b, 1024 + 16) == 0x138F || Bin.u16(b, 1024 + 16) == 0x2468
                || Bin.u16(b, 1024 + 16) == 0x2478 || Bin.u16(b, 1024 + 24) == 0x4D5A) return Lang.t("Minix (endommagé)");
        if (image.size() > start + 70000) {
            byte[] c = image.read(start + 32768, 4096);
            if (Bin.latin1(c, 0, 4).equals("JFS1")) return Lang.t("JFS (endommagé)");
            byte[] r = image.read(start + 65536, 128);
            if (Bin.latin1(r, 52, 6).equals("ReIsEr")) return Lang.t("ReiserFS (endommagé)");
            if (ZfsFs.group(image, start, image.size() - start) != null) return Lang.t("ZFS (illisible avec les disques ouverts)");
            String vm = VmfsFs.refusal(image, start);
            if (vm != null) return Lang.t("VMFS : ") + vm;
        }
        return typeName.startsWith("swap") || typeName.contains("(LDM)") ? typeName : typeName + Lang.t(" (non reconnu)");
    }

    /** File systems recognized by their boot sector: NTFS, exFAT, FAT. */
    private FileSystem probeBootSector(long start, long bytes) { return probeBootSector(image, start, bytes); }

    private static FileSystem probeBootSector(DiskImage image, long start, long bytes) {
        FileSystem fs = NtfsFs.probe(image, start, bytes);
        if (fs == null) fs = ExFatFs.probe(image, start, bytes);
        if (fs == null) fs = FatFs.probe(image, start, bytes);
        return fs;
    }

    /** Looks for a known file system at the start of the given area. */
    private FileSystem probe(long start, long bytes) { return probe(image, start, bytes); }

    /** Looks for a known file system at the start of the given area of img. */
    static FileSystem probe(DiskImage image, long start, long bytes) {
        // BitLocker first: a "BitLocker To Go" key carries a boot sector that looks like a FAT32 one.
        FileSystem fs = Bitlocker.probe(image, start, bytes);
        if (fs == null) fs = probeBootSector(image, start, bytes);
        if (fs == null) fs = ExtFs.probe(image, start, bytes);
        if (fs == null) fs = ScoFs.probe(image, start, bytes);
        if (fs == null) fs = MoreFs.probe(image, start, bytes);
        if (fs == null) fs = Luks.probe(image, start, bytes);
        return fs;
    }

    /**
     * SCO Unix partition. Sector 42 holds the division table: the 0x1234 signature then (start, size) pairs on
     * 4 bytes each, in 1 KB blocks. The starts are counted from the end of the reserved area at the start of the
     * partition (boot code, tables, replacement tracks).
     */
    private boolean scoPartition(long lba, long num, int heads, int spt) throws IOException {
        if ((lba + DIVVY_SECTOR + 1) * 512 > image.size()) return false;
        byte[] t = image.read((lba + DIVVY_SECTOR) * 512, 512);
        if (Bin.u16(t, 0) != DIVVY_MAGIC) return false;
        // The table has eight divisions (0 to 7, the last usually covering the whole partition); the rest of the
        // sector is not part of it and may hold anything.
        long[] off = new long[DIVISIONS], siz = new long[DIVISIONS];
        long extent = 0;
        for (int d = 0; d < DIVISIONS; d++) {
            off[d] = Bin.u32(t, 2 + 8 * d);
            siz[d] = Bin.u32(t, 6 + 8 * d);
            if ((off[d] + siz[d]) * 2 > num) siz[d] = 0;                       // an entry that runs past the partition: ignored
            if (siz[d] > 0 && !(off[d] == 0 && siz[d] * 2 >= num - 2 * 1024)) extent = Math.max(extent, off[d] + siz[d]);
        }
        // Reserved area at the start of the partition (boot code, tables, replacement tracks): the divisions usually
        // start on a cylinder boundary, after one or more reserved cylinders depending on the disk size. It
        // cannot exceed what the divisions leave free. Failing that, it is searched for sector by sector.
        long origin = -1, room = num - extent * 2;
        if (heads > 0 && spt > 0) {
            long cyl = (long) heads * spt, rel = lba % cyl;
            for (long guess = rel == 0 ? cyl : cyl - rel; origin < 0 && guess <= room + 2; guess += cyl)
                if (score(lba, num, guess, off, siz) > 0) origin = guess;
        }
        for (long guess = room + 1; origin < 0 && guess >= room - 2 && guess > DIVVY_SECTOR + 1; guess--)
            if (score(lba, num, guess, off, siz) > 0) origin = guess;
        for (long o = DIVVY_SECTOR + 2; origin < 0 && o < (1L << 20) && o <= room + 2; o++)
            if (score(lba, num, o, off, siz) > 0) origin = o;
        notes.add(Lang.t("Partition SCO au secteur ") + lba + " (" + Bin.size(num * 512) + ")"
                + (origin < 0 ? Lang.t(", aucun système de fichiers reconnu dans ses divisions")
                        : Lang.t(", zone réservée de ") + origin + Lang.t(" secteurs")));
        for (int d = 0; d < DIVISIONS; d++) {
            if (siz[d] == 0) continue;
            if (origin >= 0 && off[d] == 0 && origin + siz[d] * 2 > num) continue;   // a "whole disk" division
            if (origin < 0 && off[d] == 0 && siz[d] * 2 >= num - 1) continue;
            long start = (lba + Math.max(origin, 0)) * 512 + off[d] * 1024, bytes = siz[d] * 1024;
            ScoFs fs = origin < 0 ? null : ScoFs.probe(image, start, bytes);
            volumes.add(new Volume(d, start, bytes, fs, fs != null ? fs.typeName() : Lang.t("sans système de fichiers"),
                    "division"));
        }
        return true;
    }

    /** Number of divisions that carry a valid superblock if the reserved area is origin sectors. */
    private int score(long lba, long num, long origin, long[] off, long[] siz) {
        int n = 0;
        for (int d = 0; d < DIVISIONS; d++) {
            if (siz[d] == 0 || (off[d] == 0 && origin + siz[d] * 2 > num)) continue;
            if (origin + (off[d] + siz[d]) * 2 > num) continue;
            if (ScoFs.probe(image, (lba + origin) * 512 + off[d] * 1024, siz[d] * 1024) != null) n++;
        }
        return n;
    }

    // ---------------------------------------------------------------- names and mount points

    /**
     * Finds each division's name (boot, swap, root, u...) from the /dev device files of the root partition, and
     * the mount points from /etc/default/filesys.
     */
    private void identify() {
        for (Volume v : volumes) {
            if (!(v.fs instanceof ScoFs)) continue;
            try {
                Entry r = v.fs.root(), dev = v.fs.child(r, "dev"), etc = v.fs.child(r, "etc");
                if (dev != null && dev.isDir() && etc != null && etc.isDir()) {
                    rootVolume = v;
                    break;
                }
            } catch (IOException e) {
                // unreadable partition: carry on with the others
            }
        }
        if (rootVolume == null) return;
        rootVolume.mount = "/";
        Map<String, Volume> byDevice = new HashMap<String, Volume>();
        try {
            Entry dev = rootVolume.fs.child(rootVolume.fs.root(), "dev");
            for (Entry e : rootVolume.fs.list(dev)) {
                // Disk 0, active partition: minor = 40 + division number.
                if (e.type != 'b' || (e.rdev >> 8) != 1) continue;
                int minor = e.rdev & 0xFF;
                if ((minor >> 6) != 0 || ((minor >> 3) & 7) != 5) continue;
                for (Volume v : volumes) {
                    if (v.index != (minor & 7)) continue;
                    byDevice.put(e.name, v);
                    boolean generic = e.name.matches("hd\\d.*");
                    if (v.name.equals("division") || (v.name.matches("hd\\d.*") && !generic)) v.name = e.name;
                }
            }
        } catch (IOException e) {
            notes.add(Lang.t("Lecture de /dev impossible : ") + e.getMessage());
        }
        try {
            Target t = resolve(rootVolume, "/", "/etc/default/filesys", 0);
            if (t != null && t.entry.isFile()) {
                String text = Bin.latin1(t.vol.fs.head(t.entry, 1 << 16), 0, (int) Math.min(t.entry.size, 1 << 16));
                Pattern bdev = Pattern.compile("\\bbdev=(\\S+)"), dir = Pattern.compile("\\bmountdir=(\\S+)");
                for (String line : text.replace("\\\r\n", " ").replace("\\\n", " ").split("\\r?\\n")) {
                    if (line.trim().startsWith("#")) continue;
                    Matcher b = bdev.matcher(line), m = dir.matcher(line);
                    if (!b.find() || !m.find()) continue;
                    String device = b.group(1), mount = m.group(1);
                    Volume v = device.startsWith("/dev/") ? byDevice.get(device.substring(5)) : null;
                    if (v == null && line.contains("fstyp=DOS")) {
                        for (Volume w : volumes) if (w.index < 0 && w.mount == null && w.fs instanceof FatFs) {
                            v = w;
                            break;
                        }
                    }
                    if (v != null && v.mount == null && mount.startsWith("/")) v.mount = mount;
                }
            }
        } catch (IOException e) {
            notes.add(Lang.t("Lecture de /etc/default/filesys impossible : ") + e.getMessage());
        }
        for (Volume v : volumes) {
            if (v.index >= 0 && v.name.equals("swap")) {
                v.fs = null;
                v.kind = "swap";
                v.mount = null;
            }
        }
    }

    // ---------------------------------------------------------------- paths and symbolic links

    private static String normalize(String path) {
        List<String> out = new ArrayList<String>();
        for (String c : path.split("/")) {
            if (c.isEmpty() || c.equals(".")) continue;
            if (c.equals("..")) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
            } else {
                out.add(c);
            }
        }
        StringBuilder s = new StringBuilder();
        for (String c : out) s.append('/').append(c);
        return s.length() == 0 ? "/" : s.toString();
    }

    private static String join(String dir, String rest) { return dir.endsWith("/") ? dir + rest : dir + "/" + rest; }

    /**
     * Follows a path (or the target of a symbolic link) from folder dirPath of partition v. Absolute paths are
     * read as under Unix: / is the root partition, /stand and /home are the partitions mounted at those spots.
     * Returns null if the path leads nowhere.
     */
    public Target resolve(Volume v, String dirPath, String target, int depth) throws IOException {
        if (depth > 24 || target == null || target.isEmpty()) return null;
        if (v.mount == null) {
            return walk(v, normalize(target.startsWith("/") ? target : join(dirPath, target)), depth, true);
        }
        String ns = normalize(target.startsWith("/") ? target : join(join(v.mount, dirPath), target));
        Volume best = null;
        for (Volume w : volumes) {
            if (w.fs == null || w.mount == null) continue;
            boolean under = w.mount.equals("/") || ns.equals(w.mount) || ns.startsWith(w.mount + "/");
            if (under && (best == null || w.mount.length() > best.mount.length())) best = w;
        }
        if (best == null) return null;
        String rest = best.mount.equals("/") ? ns : ns.substring(best.mount.length());
        return walk(best, rest.isEmpty() ? "/" : rest, depth, true);
    }

    /**
     * Follows a path counted from the root of partition v. Symbolic links met on the way are followed. If
     * followLast is false and the last item is a link, the link itself is returned.
     */
    public Target locate(Volume v, String pathInVolume, boolean followLast) throws IOException {
        return walk(v, normalize(pathInVolume), 0, followLast);
    }

    private Target walk(Volume v, String path, int depth, boolean followLast) throws IOException {
        if (v.fs == null) return null;
        Entry cur = v.fs.root();
        String[] comps = path.split("/");
        for (int i = 0; i < comps.length; i++) {
            if (comps[i].isEmpty()) continue;
            if (!cur.isDir()) return null;
            Entry next = v.fs.child(cur, comps[i]);
            if (next == null) return null;
            boolean last = true;
            for (int k = i + 1; k < comps.length; k++) if (!comps[k].isEmpty()) last = false;
            if (next.isLink() && (followLast || !last)) {
                StringBuilder t = new StringBuilder(next.link == null ? "" : next.link);
                for (int k = i + 1; k < comps.length; k++) if (!comps[k].isEmpty()) t.append('/').append(comps[k]);
                return resolve(v, cur.path, t.toString(), depth + 1);
            }
            cur = next;
        }
        return new Target(v, cur);
    }
}

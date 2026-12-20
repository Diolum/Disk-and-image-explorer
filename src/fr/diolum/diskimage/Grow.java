package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.List;

/**
 * Enlarges a disk image (VDI, VMDK, VHD or raw image). A new image of the requested size is written and the
 * original stays as it is; the added space is empty and takes no room in the dynamic formats. On a GPT disk the
 * backup table moves to the new end of the disk. The partition at the end of the disk can be enlarged up to the new
 * end, and its file system with it for ext2/3/4 (ExtGrow) and NTFS (NtfsGrow), on a temporary copy of the partition,
 * never on the original. For other file systems the guest system finishes the job.
 */
final class Grow {
    private Grow() { }

    /** What can be done with the open image. */
    static final class Plan {
        long oldSize;
        int sector = 512;
        boolean gpt, mbr;
        /** Why the image cannot be enlarged at all, or null. */
        String blocking;
        /** The partition at the end of the disk, or null. */
        Volume last;
        /** Its table slot (1-based), 0 for an image holding a single file system and no table, -1 when unknown. */
        int slot = -1;
        long partStart, partBytes;
        /** "ext", "ntfs" or null. */
        String family;
        /** True when the file system is enlarged with the partition. */
        boolean growFs;
        /** Why the last partition cannot be enlarged, or null. */
        String refusal;
        /** What happens to the file system when the partition is enlarged. */
        String note;

        boolean canGrowPartition() { return blocking == null && refusal == null && last != null; }
    }

    /** The smallest new size accepted: the current size plus 1 MB, rounded to whole MB. */
    static long minimum(Plan p) { return (p.oldSize / (1 << 20) + 1) << 20; }

    static Plan plan(Disk d) throws IOException {
        Plan p = new Plan();
        DiskImage img = d.image;
        p.oldSize = img.size();
        if (d.isDevice()) {
            p.blocking = Lang.t("un disque de l'ordinateur ne s'agrandit pas : faites-en d'abord une image");
            return p;
        }
        if (d.isOptical()) {
            p.blocking = Lang.t("une image de CD ou de DVD ne s'agrandit pas");
            return p;
        }
        for (int s : new int[] { 512, 4096 }) {
            if (3L * s <= p.oldSize && Bin.latin1(img.read(s, 8), 0, 8).equals("EFI PART")) {
                p.sector = s;
                p.gpt = true;
                break;
            }
        }
        byte[] mbr = img.read(0, 512);
        if (p.gpt) {
            byte[] h = img.read(p.sector, 512);
            if (!Repair.gptHeaderOk(h)) {
                p.blocking = Lang.t("la table GPT du début du disque est abîmée : réparez d'abord le disque");
                return p;
            }
            long table = Bin.u64(h, 72);
            int count = (int) Bin.u32(h, 80), esz = (int) Bin.u32(h, 84);
            byte[] t = img.read(table * p.sector, count * esz);
            long bestEnd = -1;
            for (int i = 0; i < count; i++) {
                int o = i * esz;
                boolean used = false;
                for (int k = 0; k < 16; k++) if (t[o + k] != 0) used = true;
                if (!used) continue;
                long first = Bin.u64(t, o + 32), lastLba = Bin.u64(t, o + 40);
                if (lastLba > bestEnd) {
                    bestEnd = lastLba;
                    p.slot = i + 1;
                    p.partStart = first * p.sector;
                    p.partBytes = (lastLba - first + 1) * p.sector;
                }
            }
        } else if (Bin.u16(mbr, 510) == 0xAA55 && hasMbrEntries(mbr)) {
            p.mbr = true;
            long bestEnd = -1;
            int bestType = 0;
            for (int i = 0; i < 4; i++) {
                int o = 446 + 16 * i, type = Bin.u8(mbr, o + 4);
                long lba = Bin.u32(mbr, o + 8), num = Bin.u32(mbr, o + 12);
                if (type == 0 || num == 0) continue;
                if (lba + num > bestEnd) {
                    bestEnd = lba + num;
                    bestType = type;
                    p.slot = i + 1;
                    p.partStart = lba * 512;
                    p.partBytes = num * 512;
                }
            }
            if (bestType == 0x05 || bestType == 0x0F || bestType == 0x85) {
                p.refusal = Lang.t("la dernière partition est une partition étendue (partitions logiques) : non pris en charge");
                return p;
            }
        } else if (d.volumes.size() == 1 && d.volumes.get(0).startByte == 0 && d.volumes.get(0).fs != null) {
            p.slot = 0;
            p.partStart = 0;
            p.partBytes = p.oldSize;
        } else {
            p.refusal = Lang.t("ce type de table de partitions ne s'agrandit pas ici : seul le disque est agrandi");
            return p;
        }
        if (p.slot < 0) {
            p.refusal = Lang.t("aucune partition à agrandir");
            return p;
        }
        for (Volume v : d.volumes) if (v.startByte == p.partStart && (p.last == null || v.fs != null)) p.last = v;
        Volume v = p.last;
        if (v == null || v.fs == null) {
            p.refusal = Lang.t("la dernière partition n'a pas de système de fichiers lisible : seul le disque est agrandi");
            return p;
        }
        if (Disk.locked(v) || v.unlocked) {
            p.refusal = Lang.t("la dernière partition est chiffrée : seul le disque est agrandi");
            return p;
        }
        if (v.own != null) {
            p.refusal = Lang.t("la dernière partition est lue par une copie de secours : réparez d'abord le disque");
            return p;
        }
        if (v.fs instanceof ExtFs) p.family = "ext";
        else if (v.fs instanceof NtfsFs) p.family = "ntfs";
        String where = p.slot == 0 ? Lang.t("du volume") : Lang.t("de la partition ") + v.name;
        if ("ext".equals(p.family)) {
            String no = ExtGrow.refusal(img, p.partStart);
            if (no == null) {
                p.growFs = true;
                p.note = Lang.t("Le système de fichiers ext ") + where + Lang.t(" est agrandi lui aussi.");
            } else if (p.slot == 0) {
                p.refusal = no;
            } else {
                p.note = Lang.t("La partition est agrandie, pas son système de fichiers ext (") + no + Lang.t(") ; il s'agrandit ensuite sous Linux : ")
                        + Lang.t("sudo resize2fs suivi du nom de la partition (possible pendant que le système fonctionne).");
            }
        } else if ("ntfs".equals(p.family)) {
            String no = ntfsRefusal((NtfsFs) v.fs);
            if (no != null) {
                p.refusal = no + Lang.t(". Ou laissez l'espace libre : dans Windows, Gestion des disques, clic droit sur la partition, ")
                        + Lang.t("« Étendre le volume » agrandit la partition et NTFS ensemble.");
            } else {
                p.growFs = true;
                p.note = Lang.t("Le système de fichiers NTFS ") + where + Lang.t(" est agrandi lui aussi. ")
                        + Lang.t("Windows fera une vérification rapide au premier démarrage.");
            }
        } else {
            p.refusal = Lang.t("le système de fichiers ") + v.kind + Lang.t(" ne s'agrandit pas ici : l'espace ajouté reste libre ")
                    + Lang.t("(une nouvelle partition peut y être créée)");
        }
        return p;
    }

    /** Why this NTFS volume must not be enlarged now, or null: Windows did not close it, or it is hibernated. */
    private static String ntfsRefusal(NtfsFs fs) {
        if (fs.dirty()) return Lang.t("le volume NTFS est marqué à vérifier (Windows ne l'a pas fermé proprement) : démarrer Windows une fois avant de l'agrandir");
        try {
            Entry h = fs.child(fs.root(), "hiberfil.sys");
            if (h != null && h.isFile()) {
                byte[] head = fs.head(h, 4);
                String magic = head.length == 4 ? Bin.latin1(head, 0, 4).toLowerCase(java.util.Locale.ROOT) : "";
                if (magic.equals("hibr"))
                    return Lang.t("Windows est en veille prolongée ou s'est arrêté avec le démarrage rapide (hiberfil.sys) : l'arrêter complètement (Maj enfoncée en cliquant sur Arrêter) avant d'agrandir");
            }
        } catch (IOException e) {
            // No readable hiberfil.sys: nothing to fear from it.
        }
        return null;
    }

    private static boolean hasMbrEntries(byte[] mbr) {
        for (int i = 0; i < 4; i++) if (Bin.u8(mbr, 446 + 16 * i + 4) != 0 && Bin.u32(mbr, 446 + 16 * i + 12) != 0) return true;
        return false;
    }

    /**
     * Writes the enlarged image to out. growPartition: enlarges the partition at the end of the disk (and its file
     * system when the plan allows it). The original image is only read. notes receives what to tell the user.
     */
    static Imager.Result apply(Disk d, Plan p, long newSize, boolean growPartition, String format, File out, Extractor.Monitor m,
            List<String> notes) throws IOException {
        if (p.blocking != null) throw new IOException(p.blocking);
        newSize = (newSize + (1 << 20) - 1) / (1 << 20) * (1 << 20);
        if (newSize < minimum(p)) throw new IOException(Lang.t("la nouvelle taille doit dépasser la taille actuelle (") + Bin.size(p.oldSize) + ")");
        String no = Imager.refusal(format, newSize);
        if (no != null) throw new IOException(no);
        if (growPartition && !p.canGrowPartition()) throw new IOException(p.refusal != null ? p.refusal : Lang.t("aucune partition à agrandir"));
        if (p.mbr && growPartition && newSize / 512 > 0xFFFFFFFFL)
            throw new IOException(Lang.t("une table MBR est limitée à 2 To : choisissez une taille plus petite"));
        DiskImage base = new Padded(d.image, newSize);
        int s = p.sector;
        long newLast = newSize / s - 1;
        byte[] h1 = null, entries = null;
        long entrySectors = 0, newLastUsable = 0;
        if (p.gpt) {
            h1 = d.image.read(s, 512);
            int count = (int) Bin.u32(h1, 80), esz = (int) Bin.u32(h1, 84);
            entries = d.image.read(Bin.u64(h1, 72) * s, count * esz);
            entrySectors = ((long) count * esz + s - 1) / s;
            newLastUsable = newLast - entrySectors - 1;
        }
        long newPartBytes = !growPartition ? p.partBytes
                : p.gpt ? (newLastUsable + 1) * s - p.partStart : newSize - p.partStart;

        File tmpFile = null;
        RandomAccessFile tmp = null;
        try {
            DiskImage src = base;
            if (growPartition && p.growFs) {
                File dir = out.getAbsoluteFile().getParentFile();
                tmpFile = File.createTempFile("agrandir-", ".tmp", dir);
                tmpFile.deleteOnExit();
                copyOut(d.image, p.partStart, p.partBytes, tmpFile, newPartBytes, m);
                resizeFs(p, tmpFile, notes, m);
                tmp = new RandomAccessFile(tmpFile, "r");
                src = new Spliced(base, p.partStart, newPartBytes, tmp);
            }
            DiskImage.Overlay ov = new DiskImage.Overlay(src);
            if (p.gpt) {
                long oldLast = p.oldSize / s - 1;
                byte[] oldBackup = d.image.read(oldLast * s, 512);
                if (growPartition) Bin.p64(entries, (p.slot - 1) * (int) Bin.u32(h1, 84) + 40, newLastUsable);
                long entryCrc = Repair.crc32(entries, 0, entries.length);
                byte[] ph = Arrays.copyOf(h1, 512);
                Bin.p64(ph, 32, newLast);
                Bin.p64(ph, 48, newLastUsable);
                Bin.p32(ph, 88, entryCrc);
                Repair.gptHeaderCrc(ph);
                byte[] bh = Arrays.copyOf(ph, 512);
                Bin.p64(bh, 24, newLast);
                Bin.p64(bh, 32, 1);
                Bin.p64(bh, 72, newLast - entrySectors);
                Repair.gptHeaderCrc(bh);
                // The old backup copy, now in the middle of the disk, is erased (unless the enlarged file system already uses that place).
                if (tmp == null && Bin.latin1(oldBackup, 0, 8).equals("EFI PART"))
                    ov.write((oldLast - entrySectors) * s, new byte[(int) ((entrySectors + 1) * s)], 0, (int) ((entrySectors + 1) * s));
                ov.write(s, ph, 0, 512);
                ov.write(Bin.u64(ph, 72) * s, entries, 0, entries.length);
                ov.write((newLast - entrySectors) * s, entries, 0, entries.length);
                ov.write(newLast * s, bh, 0, 512);
                byte[] mbr = ov.read(0, 512);
                for (int i = 0; i < 4; i++) {
                    int o = 446 + 16 * i;
                    if (Bin.u8(mbr, o + 4) == 0xEE) Bin.p32(mbr, o + 12, Math.min(newLast, 0xFFFFFFFFL));
                }
                ov.write(0, mbr, 0, 512);
                notes.add(Lang.t("Table GPT : copie de secours déplacée à la nouvelle fin du disque"));
            } else if (p.mbr && growPartition) {
                byte[] mbr = ov.read(0, 512);
                int o = 446 + 16 * (p.slot - 1);
                Bin.p32(mbr, o + 12, newPartBytes / 512);
                mbr[o + 5] = (byte) 0xFE;
                mbr[o + 6] = (byte) 0xFF;
                mbr[o + 7] = (byte) 0xFF;
                ov.write(0, mbr, 0, 512);
            }
            if (growPartition) {
                notes.add((p.slot == 0 ? Lang.t("Volume agrandi à ") : Lang.t("Partition ") + p.last.name + Lang.t(" agrandie à ")) + Bin.size(newPartBytes));
                if (!p.growFs && p.note != null) notes.add(p.note);
            } else {
                notes.add(Lang.t("Espace ajouté laissé libre : ") + Bin.size(newSize - p.oldSize));
            }
            Imager.Result r = Imager.create(ov, 0, newSize, null, format, true, out, m);
            ov.close();
            return r;
        } finally {
            if (tmp != null) tmp.close();
            if (tmpFile != null) tmpFile.delete();
        }
    }

    /** Copies the partition into a temporary file of the new size, without writing the empty areas (sparse file). */
    private static void copyOut(DiskImage img, long start, long bytes, File f, long newBytes, Extractor.Monitor m) throws IOException {
        RandomAccessFile w = new RandomAccessFile(f, "rw");
        try {
            byte[] b = new byte[1 << 20];
            for (long p = 0; p < bytes; p += b.length) {
                int n = (int) Math.min(b.length, bytes - p);
                img.read(start + p, b, 0, n);
                boolean empty = true;
                for (int i = 0; i < n && empty; i++) if (b[i] != 0) empty = false;
                if (!empty) {
                    w.seek(p);
                    w.write(b, 0, n);
                }
                if (m != null) {
                    if (m.cancelled()) throw new Extractor.Cancelled();
                    m.progress(0, p + n, Lang.t("Copie temporaire de la partition"));
                }
            }
            w.setLength(newBytes);
        } finally {
            w.close();
        }
    }

    /** Enlarges the file system held by the temporary file to the file's size. */
    private static void resizeFs(Plan p, File f, List<String> notes, Extractor.Monitor m) throws IOException {
        if (m != null) m.progress(0, 0, Lang.t("Agrandissement du système de fichiers..."));
        long target = f.length();
        if ("ext".equals(p.family)) {
            long bytes = ExtGrow.grow(f, p.partBytes);
            notes.add(Lang.t("Système de fichiers ext agrandi à ") + Bin.size(bytes));
            if (bytes < target - (target >> 6))
                notes.add(Lang.t("Le système de fichiers ext ne peut pas aller plus loin sans déplacer de données (place prévue à sa création pour la table des groupes épuisée) : le reste de la partition reste libre"));
        } else {
            long bytes = NtfsGrow.grow(f);
            notes.add(Lang.t("Système de fichiers NTFS agrandi à ") + Bin.size(bytes) + Lang.t(" ; Windows le vérifiera au premier démarrage"));
        }
    }

    /** The image's content followed by zeros up to a larger size. */
    static final class Padded extends DiskImage {
        private final DiskImage src;
        private final long size;

        Padded(DiskImage src, long size) {
            this.src = src;
            this.size = size;
        }

        @Override public long size() { return size; }

        @Override public String description() { return src.description(); }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            long have = src.size();
            int n = pos >= have ? 0 : (int) Math.min(len, have - pos);
            if (n > 0) src.read(pos, buf, off, n);
            if (n < len) Arrays.fill(buf, off + n, off + len, (byte) 0);
        }

        @Override public void close() { }
    }

    /** An image where one area is read from a file instead (the enlarged partition). */
    static final class Spliced extends DiskImage {
        private final DiskImage base;
        private final long start, length;
        private final RandomAccessFile part;

        Spliced(DiskImage base, long start, long length, RandomAccessFile part) {
            this.base = base;
            this.start = start;
            this.length = length;
            this.part = part;
        }

        @Override public long size() { return base.size(); }

        @Override public String description() { return base.description(); }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int n;
                if (pos < start) {
                    n = (int) Math.min(len, start - pos);
                    base.read(pos, buf, off, n);
                } else if (pos < start + length) {
                    n = (int) Math.min(len, start + length - pos);
                    long rel = pos - start, have = part.length();
                    int k = rel >= have ? 0 : (int) Math.min(n, have - rel);
                    if (k > 0) {
                        part.seek(rel);
                        part.readFully(buf, off, k);
                    }
                    if (k < n) Arrays.fill(buf, off + k, off + n, (byte) 0);
                } else {
                    n = len;
                    base.read(pos, buf, off, n);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void close() { }
    }

    /** Parses a size: 40G, 40960M, 1.5T, or a number of bytes. */
    static long parseSize(String s) throws IOException {
        String t = s.trim().toUpperCase(java.util.Locale.ROOT).replace(',', '.').replace("O", "").replace("B", "");
        long mult = 1;
        if (t.endsWith("K")) mult = 1L << 10;
        else if (t.endsWith("M")) mult = 1L << 20;
        else if (t.endsWith("G")) mult = 1L << 30;
        else if (t.endsWith("T")) mult = 1L << 40;
        if (mult > 1) t = t.substring(0, t.length() - 1);
        try {
            return (long) (Double.parseDouble(t.trim()) * mult);
        } catch (NumberFormatException e) {
            throw new IOException(Lang.t("taille illisible : ") + s);
        }
    }
}

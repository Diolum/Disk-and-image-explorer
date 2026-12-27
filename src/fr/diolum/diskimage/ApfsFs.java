package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * APFS (macOS 10.13 and later): a container groups one or more volumes. Each volume has its own file tree
 * (inodes, directory entries, extents, attributes), whose nodes are located through the object map (omap). An
 * encrypted volume is unlocked with its password (see ApfsCrypto); snapshots are not read; compressed files are.
 */
final class ApfsFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final int bs;
    private final long volOmapTree, rootTree;
    private final String volName;
    private final boolean caseInsensitive;
    private final long files, dirs, symlinks, blocksUsed, modTime;
    private final String role;
    /** Decryption of the blocks of an unlocked encrypted volume, null for a plaintext volume. */
    private final VolumeCipher cipher;

    // ---------------------------------------------------------------- container

    private static long fletcher(byte[] b) {
        long s1 = 0, s2 = 0;
        for (int i = 8; i + 4 <= b.length; i += 4) {
            s1 = (s1 + Bin.u32(b, i)) % 0xFFFFFFFFL;
            s2 = (s2 + s1) % 0xFFFFFFFFL;
        }
        long c1 = 0xFFFFFFFFL - ((s1 + s2) % 0xFFFFFFFFL), c2 = 0xFFFFFFFFL - ((s1 + c1) % 0xFFFFFFFFL);
        return (c2 << 32) | c1;
    }

    private static boolean valid(byte[] b) { return fletcher(b) == Bin.u64(b, 0); }

    /** Volumes of an APFS container, or null if the area holds none. */
    static List<FileSystem> container(DiskImage img, long start, long bytes, List<String> notes) {
        try {
            if (bytes < 65536) return null;
            byte[] sb = img.read(start, 4096);
            if (!Bin.latin1(sb, 32, 4).equals("NXSB")) return null;
            int bs = (int) Bin.u32(sb, 36);
            if (bs < 4096 || bs > 65536) return null;
            if (bs != 4096) sb = img.read(start, bs);
            // last valid checkpoint
            long descBase = Bin.u64(sb, 112), descBlocks = Bin.u32(sb, 104) & 0x7FFFFFFFL;
            byte[] best = valid(sb) ? sb : null;
            if ((Bin.u32(sb, 104) & 0x80000000L) == 0) {
                for (long i = 0; i < descBlocks && i < 4096; i++) {
                    byte[] b = img.read(start + (descBase + i) * bs, bs);
                    if (Bin.latin1(b, 32, 4).equals("NXSB") && (Bin.u32(b, 24) & 0xFFFF) == 1 && valid(b)
                            && (best == null || Bin.u64(b, 16) > Bin.u64(best, 16))) best = b;
                }
            }
            if (best == null) return null;
            sb = best;
            long omap = Bin.u64(sb, 160);
            byte[] om = img.read(start + omap * bs, bs);
            long omapTree = Bin.u64(om, 48);
            int max = (int) Math.min(Bin.u32(sb, 180), 100);
            List<FileSystem> out = new ArrayList<FileSystem>();
            for (int i = 0; i < max; i++) {
                long oid = Bin.u64(sb, 184 + 8 * i);
                if (oid == 0) continue;
                long paddr = omapLookup(img, start, bs, omapTree, oid);
                if (paddr <= 0) continue;
                byte[] v = img.read(start + paddr * bs, bs);
                if (!Bin.latin1(v, 32, 4).equals("APSB")) continue;
                String name = Schemes.cstr(v, 704, 256);
                if ((Bin.u64(v, 264) & 1) == 0) {
                    notes.add(Lang.t("Volume APFS « ") + name + Lang.t(" » chiffré : mot de passe nécessaire"));
                    out.add(new Locked(name, img, start, bs, v, sb));
                    continue;
                }
                out.add(new ApfsFs(img, start, bs, v, name, null));
            }
            return out;
        } catch (IOException | RuntimeException e) {
            notes.add(Lang.t("Conteneur APFS illisible : ") + e.getMessage());
            return null;
        }
    }

    /** Encrypted APFS volume: shown with no contents until its password has been given. */
    static final class Locked extends LockedFs {
        final String name;
        private final DiskImage img;
        private final long base, keyAddr, keyCount, fsFlags;
        private final int bs;
        private final byte[] volume, containerUuid, volumeUuid;
        private final boolean software;

        /** v: the volume superblock; sb: the container superblock. */
        Locked(String name, DiskImage img, long base, int bs, byte[] v, byte[] sb) {
            this.name = name;
            this.img = img;
            this.base = base;
            this.bs = bs;
            volume = v;
            containerUuid = Arrays.copyOfRange(sb, 72, 88);
            volumeUuid = Arrays.copyOfRange(v, 240, 256);
            fsFlags = Bin.u64(v, 264);
            software = (Bin.u64(sb, 1264) & 4) != 0;
            keyAddr = Bin.u64(sb, 1296);
            keyCount = Bin.u64(sb, 1304);
        }

        @Override String refusal() {
            if ((fsFlags & 8) == 0) return Lang.t("ce volume chiffre chaque fichier avec sa propre clé (iPhone, iPad) : non pris en charge");
            if (keyAddr == 0 || keyCount == 0) return Lang.t("le conteneur ne contient pas de trousseau de clés");
            return null;
        }

        @Override String prompt() { return Lang.t("Entrez le mot de passe d'un de ses utilisateurs, ou sa clé de secours."); }

        @Override String hint() {
            String h = refusal() != null ? null : ApfsCrypto.hint(img, base, bs, containerUuid, keyAddr, keyCount, volumeUuid);
            return h == null ? null : Lang.t("Indice enregistré avec le volume : ") + h;
        }

        /** Opens the volume with the password of one of its users or its recovery key. */
        @Override Opened unlock(char[] password) throws IOException {
            String no = refusal();
            if (no != null) throw new IOException(Lang.t("Déverrouillage impossible : ") + no + ".");
            byte[] key = ApfsCrypto.volumeKey(img, base, bs, containerUuid, keyAddr, keyCount, volumeUuid, password);
            if (key == null)
                throw new IOException(Lang.t("Mot de passe incorrect.") + (software ? "" : Lang.t(" Si ce disque est le disque interne d'un Mac à puce T2 ou ")
                        + Lang.t("Apple Silicon, ses clés sont gardées par la puce du Mac : il ne se déverrouille que sur ce Mac.")));
            try {
                ApfsFs fs = new ApfsFs(img, base, bs, volume, name, VolumeCipher.xts(key, 512));
                fs.list(fs.root());
                return new Opened(fs, null, fs.typeName(), null);
            } catch (IOException | RuntimeException e) {
                throw new IOException(Lang.t("Mot de passe accepté, mais le contenu du volume ne se lit pas (") + e.getMessage() + ").");
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }

    @Override boolean parallel() { return true; }

        @Override public String typeName() { return Lang.t("APFS chiffré"); }

        @Override public List<String[]> info() {
            List<String[]> l = new ArrayList<String[]>();
            l.add(new String[] { Lang.t("Système de fichiers"), Lang.t("APFS chiffré (verrouillé)") });
            l.add(new String[] { Lang.t("Nom du volume"), name });
            String h = hint();
            if (h != null) l.add(new String[] { Lang.t("Mot de passe"), h });
            String no = refusal();
            if (no != null) l.add(new String[] { Lang.t("Déverrouillage"), Lang.t("impossible : ") + no });
            return l;
        }

        @Override public String label() { return name; }
    }

    private ApfsFs(DiskImage img, long base, int bs, byte[] v, String name, VolumeCipher cipher) throws IOException {
        this.cipher = cipher;
        this.img = img;
        this.base = base;
        this.bs = bs;
        volName = name;
        caseInsensitive = (Bin.u64(v, 56) & 1) != 0;
        byte[] om = block(Bin.u64(v, 128));
        volOmapTree = Bin.u64(om, 48);
        long rootVirt = Bin.u64(v, 136);
        rootTree = omapLookup(img, base, bs, volOmapTree, rootVirt);
        if (rootTree <= 0) throw new IOException(Lang.t("arbre des fichiers APFS introuvable"));
        files = Bin.u64(v, 184);
        dirs = Bin.u64(v, 192);
        symlinks = Bin.u64(v, 200);
        blocksUsed = Bin.u64(v, 88);
        modTime = Bin.u64(v, 256) / 1000000000L;
        int r = Bin.u16(v, 964);
        role = r == 1 ? Lang.t("système") : r == 2 ? Lang.t("utilisateurs") : r == 4 ? Lang.t("récupération") : r == 8 ? Lang.t("mémoire virtuelle") : r == 16 ? "Preboot"
                : r == 64 ? Lang.t("données") : r == 192 ? Lang.t("données") : "";
    }

    private byte[] block(long n) throws IOException { return img.read(base + n * bs, bs); }

    /** A node of the file tree. On an encrypted volume it is encrypted too, unless it already carries a valid checksum. */
    private byte[] node(long n) throws IOException {
        byte[] b = block(n);
        if (cipher != null && !valid(b)) cipher.decrypt(b, 0, b.length, n * (bs / 512));
        return b;
    }

    // ---------------------------------------------------------------- B-trees

    private static int[] toc(byte[] n, int i, boolean fixed) {
        int tocOff = 56 + Bin.u16(n, 40);
        if (fixed) {
            int e = tocOff + 4 * i;
            return new int[] { Bin.u16(n, e), 16, Bin.u16(n, e + 2), 16 };
        }
        int e = tocOff + 8 * i;
        return new int[] { Bin.u16(n, e), Bin.u16(n, e + 2), Bin.u16(n, e + 4), Bin.u16(n, e + 6) };
    }

    private static int keyStart(byte[] n) { return 56 + Bin.u16(n, 40) + Bin.u16(n, 42); }

    private static int valEnd(byte[] n) { return (Bin.u16(n, 32) & 1) != 0 ? n.length - 40 : n.length; }

    /** Physical address of the virtual object oid (latest version). */
    private static long omapLookup(DiskImage img, long base, int bs, long tree, long oid) throws IOException {
        long node = tree;
        for (int depth = 0; depth < 16; depth++) {
            byte[] n = img.read(base + node * bs, bs);
            int flags = Bin.u16(n, 32), count = (int) Bin.u32(n, 36);
            boolean leaf = (flags & 2) != 0, fixed = (flags & 4) != 0;
            int ks = keyStart(n), ve = valEnd(n);
            int pick = -1;
            for (int i = 0; i < count; i++) {
                int[] t = toc(n, i, fixed);
                long k = Bin.u64(n, ks + t[0]);
                if (k <= oid) pick = i;
                else break;
            }
            if (pick < 0) return -1;
            int[] t = toc(n, pick, fixed);
            if (leaf) {
                if (Bin.u64(n, ks + t[0]) != oid) return -1;
                return Bin.u64(n, ve - t[2] + 8);
            }
            node = Bin.u64(n, ve - t[2]);
        }
        return -1;
    }

    /** A record's key: object identifier and type. */
    private static long objId(long k) { return k & 0x0FFFFFFFFFFFFFFFL; }

    private static int objType(long k) { return (int) (k >>> 60); }

    /** A record: a copy of the key and the value. */
    private static final class Rec {
        byte[] key, val;
    }

    /** Every record (id, type) of the file tree. */
    private List<Rec> records(long id, int type) throws IOException {
        List<Rec> out = new ArrayList<Rec>();
        scan(rootTree, true, id, type, out, 0);
        return out;
    }

    private int cmp(long k, long id, int type) {
        int c = Long.compare(objId(k), id);
        return c != 0 ? c : Integer.compare(objType(k), type);
    }

    private void scan(long addr, boolean physical, long id, int type, List<Rec> out, int depth) throws IOException {
        if (depth > 16) throw new IOException(Lang.t("arbre APFS trop profond"));
        byte[] n = node(addr);
        int flags = Bin.u16(n, 32), count = (int) Bin.u32(n, 36);
        boolean leaf = (flags & 2) != 0, fixed = (flags & 4) != 0;
        int ks = keyStart(n), ve = valEnd(n);
        if (leaf) {
            for (int i = 0; i < count; i++) {
                int[] t = toc(n, i, fixed);
                long k = Bin.u64(n, ks + t[0]);
                int c = cmp(k, id, type);
                if (c > 0) break;
                if (c < 0) continue;
                Rec r = new Rec();
                r.key = Arrays.copyOfRange(n, ks + t[0], ks + t[0] + t[1]);
                r.val = Arrays.copyOfRange(n, ve - t[2], ve - t[2] + t[3]);
                out.add(r);
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            int[] t = toc(n, i, fixed);
            long k = Bin.u64(n, ks + t[0]);
            if (cmp(k, id, type) > 0) break;
            boolean nextOk = true;
            if (i + 1 < count) {
                long k2 = Bin.u64(n, ks + toc(n, i + 1, fixed)[0]);
                nextOk = cmp(k2, id, type) >= 0;
            }
            if (!nextOk) continue;
            long child = Bin.u64(n, ve - t[2]);
            long paddr = omapLookup(img, base, bs, volOmapTree, child);
            if (paddr > 0) scan(paddr, true, id, type, out, depth + 1);
        }
    }

    // ---------------------------------------------------------------- inodes

    private static final class Ino {
        long id, dstream, size, mtime, uid, gid;
        int mode, nlink;
        long bsdFlags;
        boolean compressed;
    }

    private Ino inode(long id) throws IOException {
        List<Rec> l = records(id, 3);
        if (l.isEmpty()) return null;
        byte[] v = l.get(0).val;
        Ino i = new Ino();
        i.id = id;
        i.dstream = Bin.u64(v, 8);
        i.mtime = Bin.u64(v, 24) / 1000000000L;
        i.nlink = Bin.i32(v, 56);
        i.bsdFlags = Bin.u32(v, 68);
        i.uid = Bin.u32(v, 72);
        i.gid = Bin.u32(v, 76);
        i.mode = Bin.u16(v, 80);
        i.compressed = (i.bsdFlags & 0x20) != 0;
        long uncompressed = Bin.u64(v, 84);
        // extended fields: size of the data stream
        if (v.length > 92) {
            int n = Bin.u16(v, 92);
            int data = 96 + 4 * n;
            for (int k = 0; k < n; k++) {
                int type = Bin.u8(v, 96 + 4 * k), size = Bin.u16(v, 98 + 4 * k);
                if (type == 8 && data + 8 <= v.length) i.size = Bin.u64(v, data);
                data += (size + 7) & ~7;
            }
        }
        if (i.compressed) {
            byte[] x = xattr(id, "com.apple.decmpfs");
            i.size = Decmpfs.valid(x) ? Decmpfs.size(x) : uncompressed;
        }
        return i;
    }

    /** Extended attribute: inline contents, or a data stream read in full (bounded). */
    private byte[] xattr(long id, String name) throws IOException {
        for (Rec r : records(id, 4)) {
            int nl = Bin.u16(r.key, 8);
            String n = new String(r.key, 10, Math.max(0, nl - 1), StandardCharsets.UTF_8);
            if (!n.equals(name)) continue;
            int flags = Bin.u16(r.val, 0), len = Bin.u16(r.val, 2);
            if ((flags & 2) != 0) return Arrays.copyOfRange(r.val, 4, 4 + len);
            long stream = Bin.u64(r.val, 4), size = Bin.u64(r.val, 12);
            byte[] out = new byte[(int) Math.min(size, 64 << 20)];
            readStream(stream, 0, out, 0, out.length);
            return out;
        }
        return null;
    }

    /** Data stream (contents of a file, or a streamed attribute): physical extents. */
    private final class Stream {
        final long[] logical, phys, len, crypto;

        Stream(long id) throws IOException {
            List<Rec> l = records(id, 8);
            logical = new long[l.size()];
            phys = new long[l.size()];
            len = new long[l.size()];
            crypto = new long[l.size()];
            for (int i = 0; i < l.size(); i++) {
                logical[i] = Bin.u64(l.get(i).key, 8);
                len[i] = Bin.u64(l.get(i).val, 0) & 0x00FFFFFFFFFFFFFFL;
                phys[i] = Bin.u64(l.get(i).val, 8);
                crypto[i] = l.get(i).val.length >= 24 ? Bin.u64(l.get(i).val, 16) : 0;
            }
        }

        /**
         * Reads k bytes of extent e starting at rel, decrypting them. Each 512-byte sector has its number, counted
         * from the one the extent announces: the read is therefore widened to whole sectors.
         */
        private void decrypted(int e, long rel, byte[] out, int off, int k) throws IOException {
            while (k > 0) {
                long first = rel & ~511L;
                int span = (int) Math.min(1 << 20, ((rel + k + 511) & ~511L) - first);
                byte[] t = img.read(base + phys[e] * bs + first, span);
                cipher.decrypt(t, 0, span, crypto[e] * (bs / 512) + first / 512);
                int n = (int) Math.min(k, first + span - rel);
                System.arraycopy(t, (int) (rel - first), out, off, n);
                rel += n;
                off += n;
                k -= n;
            }
        }

        void read(long pos, byte[] out, int off, int n) throws IOException {
            while (n > 0) {
                int e = -1;
                for (int i = 0; i < logical.length; i++) if (pos >= logical[i] && pos < logical[i] + len[i]) { e = i; break; }
                int k;
                if (e < 0) {
                    k = n;
                    for (long l : logical) if (l > pos) k = (int) Math.min(k, l - pos);
                    Arrays.fill(out, off, off + k, (byte) 0);
                } else {
                    k = (int) Math.min(n, logical[e] + len[e] - pos);
                    if (phys[e] == 0) Arrays.fill(out, off, off + k, (byte) 0);
                    else if (cipher != null) decrypted(e, pos - logical[e], out, off, k);
                    else img.read(base + phys[e] * bs + (pos - logical[e]), out, off, k);
                }
                pos += k;
                off += k;
                n -= k;
            }
        }
    }

    private void readStream(long id, long pos, byte[] out, int off, int n) throws IOException { new Stream(id).read(pos, out, off, n); }

    // ---------------------------------------------------------------- FileSystem

    @Override public String typeName() { return "APFS"; }

    @Override public Entry root() throws IOException {
        Ino i = inode(2);
        if (i == null) throw new IOException(Lang.t("dossier racine APFS introuvable"));
        return new Entry(this, "", "/", 'd', 0, i.mtime, i.mode & 07777, i.uid, i.gid, 1, 2, null, -1, i);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        long id = ((Ino) dir.handle).id;
        List<Entry> out = new ArrayList<Entry>();
        for (Rec r : records(id, 9)) {
            String name;
            if (r.key.length >= 12 && 12 + (Bin.i32(r.key, 8) & 0x3FF) == r.key.length) {
                int nl = Bin.i32(r.key, 8) & 0x3FF;
                name = new String(r.key, 12, Math.max(0, nl - 1), StandardCharsets.UTF_8);
            } else {
                int nl = Bin.u16(r.key, 8);
                name = new String(r.key, 10, Math.max(0, nl - 1), StandardCharsets.UTF_8);
            }
            name = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC);
            long fid = Bin.u64(r.val, 0);
            int dt = Bin.u16(r.val, 16) & 0xF;
            Ino i = inode(fid);
            if (i == null) continue;
            int kind = i.mode & 0xF000;
            char t = kind == 0x4000 ? 'd' : kind == 0xA000 ? 'l' : kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p'
                    : kind == 0xC000 ? 's' : dt == 4 ? 'd' : '-';
            String link = null;
            if (t == 'l') {
                byte[] x = xattr(fid, "com.apple.fs.symlink");
                if (x != null) {
                    int z = 0;
                    while (z < x.length && x[z] != 0) z++;
                    link = new String(x, 0, z, StandardCharsets.UTF_8);
                }
            }
            out.add(new Entry(this, name, dir.childPath(name), t, t == '-' ? i.size : t == 'l' && link != null ? link.length() : 0, i.mtime,
                    i.mode & 07777, i.uid, i.gid, t == 'd' ? 1 : Math.max(1, i.nlink), fid, link, -1, i));
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        final Ino i = (Ino) file.handle;
        if (i.compressed) {
            byte[] x = xattr(i.id, "com.apple.decmpfs");
            if (Decmpfs.valid(x)) {
                final Stream rs = rsrcStream(i.id);
                Decmpfs.copy(x, rs == null ? null : new Decmpfs.Rsrc() {
                    @Override public byte[] read(long pos, int len) throws IOException {
                        byte[] b = new byte[len];
                        rs.read(pos, b, 0, len);
                        return b;
                    }
                }, out, max);
                return;
            }
        }
        Stream s = new Stream(i.dstream);
        long left = Math.min(i.size, max), pos = 0;
        byte[] buf = buffer(left);
        while (left > 0) {
            int k = (int) Math.min(buf.length, left);
            if (!before(out, k)) {
                s.read(pos, buf, 0, k);
                out.write(buf, 0, k);
            }
            pos += k;
            left -= k;
        }
    }

    /** Resource fork of a compressed file, stored in the com.apple.ResourceFork attribute. */
    private Stream rsrcStream(long id) throws IOException {
        for (Rec r : records(id, 4)) {
            int nl = Bin.u16(r.key, 8);
            String n = new String(r.key, 10, Math.max(0, nl - 1), StandardCharsets.UTF_8);
            if (!n.equals("com.apple.ResourceFork")) continue;
            if ((Bin.u16(r.val, 0) & 1) == 0) return null;
            return new Stream(Bin.u64(r.val, 4));
        }
        return null;
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "APFS" + (caseInsensitive ? "" : Lang.t(" (sensible à la casse)"))
                + (cipher != null ? Lang.t(", chiffré, déverrouillé") : "") });
        l.add(new String[] { Lang.t("Nom du volume"), volName });
        if (!role.isEmpty()) l.add(new String[] { Lang.t("Rôle"), role });
        l.add(new String[] { Lang.t("Taille de bloc"), bs + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(blocksUsed * bs) });
        l.add(new String[] { Lang.t("Fichiers, dossiers, liens"), files + ", " + dirs + ", " + symlinks });
        if (modTime > 0) l.add(new String[] { Lang.t("Dernière modification"), Bin.date(modTime) });
        return l;
    }

    @Override public long usedBytes() { return blocksUsed * bs; }

    @Override public String label() { return volName; }
}

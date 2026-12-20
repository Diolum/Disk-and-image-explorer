#!/usr/bin/env python3
"""Fabrique une petite image de disque SCO de démonstration (contenu fictif) pour tester l'outil.

Disque : MBR, partition 0x63 au secteur 63 (géométrie 16 têtes x 63 secteurs), table divvy au secteur 42,
divisions boot (EAFS), swap, root (HTFS), u (HTFS), recover, disque entier.
"""
import struct, sys, time

BS = 1024
FS_OKAY = 0x7C269D38
T0 = 999993600  # 2001-09-09


class Fs:
    def __init__(self, nblocks, ninodes, ht, long_head_first=True):
        self.ht, self.n, self.head_first = ht, nblocks, long_head_first
        self.isz = 128 if ht else 64
        self.iblocks = (ninodes * self.isz + BS - 1) // BS
        self.img = bytearray(nblocks * BS)
        self.next_ino = 2
        # blocs réservés après la table d'inodes : résumé des groupes, bitmaps
        self.sumbn = 2 + self.iblocks
        self.next_blk = self.sumbn + 4
        self.isize = self.sumbn + 1
        self.ninodes = ninodes
        self.root = self.mkdir(None)

    # -- blocs
    def alloc(self):
        b = self.next_blk
        self.next_blk += 1
        assert b < self.n, 'image trop petite'
        return b

    def put(self, blk, data):
        self.img[blk * BS:blk * BS + len(data)] = data

    def store(self, data, holes=()):
        """Écrit data, retourne les 13 adresses. holes : indices de blocs logiques laissés vides."""
        nb = (len(data) + BS - 1) // BS
        phys = []
        for i in range(nb):
            if i in holes:
                phys.append(0)
            else:
                b = self.alloc()
                self.put(b, data[i * BS:(i + 1) * BS])
                phys.append(b)
        addr = phys[:10] + [0] * (10 - len(phys[:10]))
        rest = phys[10:]
        nind = BS // 4
        def table(entries):
            b = self.alloc()
            self.put(b, struct.pack('<%dI' % len(entries), *entries))
            return b
        ind1 = table(rest[:nind]) if rest else 0
        rest = rest[nind:]
        ind2 = 0
        if rest:
            l1 = [table(rest[i:i + nind]) for i in range(0, len(rest), nind)]
            assert len(l1) <= nind
            ind2 = table(l1)
        return addr + [ind1, ind2, 0]

    # -- inodes
    def inode(self, ino, mode, size, addr, nlink=1, uid=0, gid=3, mtime=T0, inline=None):
        o = 2 * BS + (ino - 1) * self.isz
        if self.ht:
            d = struct.pack('<HhIIII', mode, nlink, uid, gid, size, 0)
            d += inline.ljust(52, b'\0') if inline is not None else struct.pack('<13I', *addr)
            d += struct.pack('<IIIIII', 0, mtime, mtime, mtime, mtime, 0)
            d = d.ljust(128, b'\0')
        else:
            d = struct.pack('<HhHHI', mode, nlink, uid, gid, size)
            d += b''.join(struct.pack('<I', a)[:3] for a in addr) + b'\0'
            d += struct.pack('<III', mtime, mtime, mtime)
        self.img[o:o + self.isz] = d

    def new_ino(self):
        i = self.next_ino
        self.next_ino += 1
        assert i <= self.ninodes
        return i

    def mkdir(self, parent, mode=0o755, mtime=T0):
        ino = self.new_ino()
        self.dirs = getattr(self, 'dirs', {})
        self.dirs[ino] = {'parent': parent or ino, 'ents': [], 'mode': mode, 'mtime': mtime}
        return ino

    def add(self, d, name, ino):
        self.dirs[d]['ents'].append((name.encode('latin1'), ino))

    def dir(self, d, name, **kw):
        ino = self.mkdir(d, **kw)
        self.add(d, name, ino)
        return ino

    def file(self, d, name, data, mode=0o644, holes=(), **kw):
        if isinstance(data, str):
            data = data.encode('latin1')
        ino = self.new_ino()
        self.inode(ino, 0x8000 | mode, len(data), self.store(data, holes), **kw)
        self.add(d, name, ino)
        return ino

    def link(self, d, name, target, **kw):
        t = target.encode('latin1')
        ino = self.new_ino()
        if self.ht and len(t) <= 52:
            self.inode(ino, 0xA1FF, len(t), None, inline=t, **kw)
        else:
            self.inode(ino, 0xA1FF, len(t), self.store(t), **kw)
        self.add(d, name, ino)

    def dev(self, d, name, kind, major, minor, mode=0o640):
        ino = self.new_ino()
        self.inode(ino, (0x6000 if kind == 'b' else 0x2000) | mode, 0, [major << 8 | minor] + [0] * 12)
        self.add(d, name, ino)

    def fifo(self, d, name):
        ino = self.new_ino()
        self.inode(ino, 0x1000 | 0o600, 0, [0] * 13)
        self.add(d, name, ino)

    # -- écriture finale
    def finish(self, clean=True):
        for ino, info in self.dirs.items():
            ents = [(b'.', ino), (b'..', info['parent'])] + info['ents']
            if self.ht:
                out, cur = bytearray(), bytearray()
                for k, (nm, i) in enumerate(ents):
                    rl = (9 + len(nm) + 3) & ~3
                    if len(cur) + rl > 512:
                        # la dernière entrée de la tranche est allongée jusqu'au bout
                        pad = 512 - len(cur)
                        struct.pack_into('<H', cur, last + 6, struct.unpack_from('<H', cur, last + 6)[0] + pad)
                        out += cur.ljust(512, b'\0')
                        cur = bytearray()
                    last = len(cur)
                    cur += struct.pack('<IHHB', i, 0, rl, len(nm)) + nm.ljust(rl - 9, b'\0')
                pad = 512 - len(cur)
                struct.pack_into('<H', cur, last + 6, struct.unpack_from('<H', cur, last + 6)[0] + pad)
                out += cur.ljust(512, b'\0')
                data = bytes(out)
            else:
                out = bytearray()
                for nm, i in ents:
                    chunks = [nm[k:k + 14] for k in range(0, len(nm), 14)] or [b'']
                    for k, c in enumerate(chunks):
                        real = (k == 0) if self.head_first else (k == len(chunks) - 1)
                        out += struct.pack('<H', i if real else 0xFFFF) + c.ljust(14, b'\0')
                data = bytes(out)
            nsub = sum(1 for nm, i in info['ents'] if i in self.dirs)
            self.inode(ino, 0x4000 | info['mode'], len(data), self.store(data), nlink=2 + nsub, mtime=info['mtime'])
        sb = bytearray(512)
        t = T0 + 86400 * 3000
        if self.ht:
            struct.pack_into('<II', sb, 0, self.isize, self.n)
            struct.pack_into('<I', sb, 0xD4, 1)
            struct.pack_into('<I', sb, 0xDC, self.iblocks)
            struct.pack_into('<I', sb, 0xF4, self.sumbn)
            struct.pack_into('<I', sb, 0x1D8, self.ninodes - self.next_ino + 1)
            self.put(self.sumbn, struct.pack('<8i', self.ninodes - self.next_ino + 1, 2, self.iblocks, 1, 0, 0, 0, 0))
            magic = 0xA060492A
        else:
            struct.pack_into('<HxxI', sb, 0, self.isize, self.n)
            struct.pack_into('<H', sb, 0x1B4, self.ninodes - self.next_ino + 1)
            magic = 0xFD187E21
        struct.pack_into('<h', sb, 8, -1)
        struct.pack_into('<I', sb, 0x1A4, t)
        struct.pack_into('<I', sb, 0x1B0, self.n - self.next_blk)
        struct.pack_into('<III', sb, 0x1F4, (FS_OKAY - t) & 0xFFFFFFFF if clean else 0x5E72D81A, magic, 2)
        self.img[512:1024] = sb
        return bytes(self.img)


def texte(titre, n):
    return ''.join('%s, ligne %d : contenu de démonstration.\n' % (titre, i + 1) for i in range(n))


def build_disk(cylinders=1, filler=False):
    # boot (EAFS)
    boot = Fs(2000, 128, ht=False, long_head_first=True)
    boot.file(boot.root, 'boot', bytes(range(256)) * 290, mode=0o644)
    boot.file(boot.root, 'unix', (b'\x4c\x01' + bytes(range(254))) * 1100, mode=0o440, uid=2, gid=20)
    e = boot.dir(boot.root, 'etc', mode=0o775)
    boot.file(e, 'un_nom_de_fichier_long_en_eafs.txt', 'nom long EAFS\n')
    boot.file(e, 'exactement_14c', 'quatorze\n')
    boot.file(e, 'vingt_huit_caracteres_pile__', 'vingt-huit\n')
    boot.dir(boot.root, 'lost+found', mode=0o777)

    # root (HTFS)
    r = Fs(8000, 1024, ht=True)
    etc = r.dir(r.root, 'etc', mode=0o775)
    de = r.dir(etc, 'default')
    r.link(de, 'filesys', '/var/opt/K/SCO/Unix/5.0.6Ga/etc/default/filesys')
    r.file(etc, 'motd', 'Bienvenue sur le système de démonstration.\n')
    r.file(etc, 'TIMEZONE', 'TZ=MET-1MEST\nexport TZ\n')
    r.link(etc, 'termcap', '/usr/lib/terminfo/termcap')
    var = r.dir(r.root, 'var')
    p = var
    for c in ('opt', 'K', 'SCO', 'Unix', '5.0.6Ga', 'etc', 'default'):
        p = r.dir(p, c)
    r.file(p, 'filesys',
           'bdev=/dev/boot cdev=/dev/rboot \\\n\tmountdir=/stand mount=no fstyp=EAFS \\\n\tfsck=no\n'
           'bdev=/dev/root cdev=/dev/rroot \\\n\tmountdir=/ mount=no fstyp=HTFS \\\n\tfsck=no\n'
           'bdev=/dev/u cdev=/dev/ru \\\n\tmountdir=/home mount=yes fstyp=HTFS \\\n\tfsck=dirty\n')
    dev = r.dir(r.root, 'dev')
    for i, nm in enumerate(('boot', 'swap', 'root', 'u')):
        r.dev(dev, nm, 'b', 1, 40 + i)
    r.dev(dev, 'recover', 'b', 1, 46)
    r.dev(dev, 'hd0a', 'b', 1, 47)
    r.dev(dev, 'hd00', 'b', 1, 0)
    r.dev(dev, 'tty01', 'c', 0, 0, mode=0o622)
    r.dev(dev, 'null', 'c', 4, 2, mode=0o666)
    r.fifo(dev, 'tube')
    r.dir(r.root, 'stand', mode=0o775)
    r.dir(r.root, 'home')
    r.dir(r.root, 'tmp', mode=0o1777)
    r.link(r.root, 'unix', '/stand/unix')
    b = r.dir(r.root, 'bin')
    r.file(b, 'sh', b'\x4c\x01\x03\x00' + bytes(4000), mode=0o711)
    r.link(b, 'ksh', 'sh')
    r.file(b, 'passwd', b'\x4c\x01' + bytes(700), mode=0o4711)
    usr = r.dir(r.root, 'usr')
    lib = r.dir(usr, 'lib')
    ti = r.dir(lib, 'terminfo')
    for c in 'aAvV':
        dd = r.dir(ti, c)
        r.file(dd, c + 't100', b'\x1a\x01' + bytes(60))
    r.file(ti, 'termcap', texte('termcap', 40))
    man = r.dir(usr, 'man')
    r.file(man, 'Net::FTP.3', texte('Net::FTP', 5))
    r.file(man, 'aux', 'nom réservé sous Windows\n')
    r.file(man, 'Makefile', 'tout:\n')
    r.file(man, 'makefile', 'autre:\n')
    r.file(man, 'point_final.', 'x\n')
    r.file(man, 'accentué.txt', 'éèà\n')
    r.link(man, 'vers_un_dossier', '../lib')
    r.link(man, 'lien_casse', '/nulle/part')
    r.link(man, 'un_lien_dont_la_cible_depasse_cinquante_deux_octets',
           '/usr/man/../man/../../usr/lib/terminfo/../terminfo/termcap')
    data = r.dir(r.root, 'donnees')
    big = b''.join(struct.pack('<I', i) for i in range(90000))          # 360 Ko : indirection simple et double
    r.file(data, 'gros_fichier.bin', big)
    sparse = b'DEBUT' + bytes(BS * 30 - 5) + b'FIN'                    # trous au milieu
    r.file(data, 'fichier_a_trous.bin', sparse, holes=set(range(1, 30)))
    r.file(data, 'vide', b'')
    r.file(data, 'notes.txt', texte('Notes', 200))
    many = r.dir(data, 'beaucoup')
    for i in range(300):
        r.file(many, 'fichier_%03d.dat' % i, 'numéro %d\n' % i)

    # u (HTFS), montée sur /home, laissée « active »
    u = Fs(6000, 512, ht=True)
    d = u.dir(u.root, 'dis')
    u.file(d, 'lisezmoi.txt', 'Partition des données, contenu de démonstration.\n')
    u.link(d, 'config', '/etc/TIMEZONE')
    docs = u.dir(u.root, 'documents')
    for i in range(12):
        u.file(docs, 'document_%02d.rtf' % i, '{\\rtf1 Document %d}\n' % i)
    u.dir(u.root, 'lost+found', mode=0o777)

    parts = [(0, boot.finish()), (2, r.finish()), (3, u.finish(clean=False))]
    sizes = {0: 2000, 1: 1000, 2: 8000, 3: 6000, 6: 10}
    heads, spt, lba = 16, 63, 63
    # Zone réservée : le reste du premier cylindre (945 secteurs), ou plusieurs cylindres comme sur un grand disque.
    origin = cylinders * heads * spt - lba % (heads * spt)
    off, table = 0, {}
    for dnum in (0, 1, 2, 3, 6):
        table[dnum] = (off, sizes[dnum])
        off += sizes[dnum]
    total_sectors = origin + off * 2 + 50
    table[7] = (0, total_sectors // 2)
    part = bytearray(total_sectors * 512)
    part[0:16] = b'\xfa\xea\x06\x00\xc0\x07' + b'boot0 demo'
    part[510:512] = b'\x55\xaa'
    t = bytearray(512)
    struct.pack_into('<H', t, 0, 0x1234)
    for dnum, (o, s) in table.items():
        struct.pack_into('<II', t, 2 + 8 * dnum, o, s)
    if filler:      # la table n'a que huit entrées : la suite du secteur garde le motif d'essai du disque
        t[2 + 64:] = (b'\x05\x05\xaa\xaa' * 128)[:512 - 66]
    part[42 * 512:43 * 512] = t
    for dnum, img in parts:
        o = origin * 512 + table[dnum][0] * 1024
        part[o:o + len(img)] = img
    disk = bytearray(lba * 512) + part
    e = struct.pack('<BBBBBBBBII', 0x80, 1, 1, 0, 0x63, heads - 1, spt, 100, lba, total_sectors)
    disk[446 + 48:446 + 64] = e
    disk[510:512] = b'\x55\xaa'
    return bytes(disk), bytes(part), boot


if __name__ == '__main__':
    out = sys.argv[1]
    disk, part, _ = build_disk()
    open(out + '/demo_sco.img', 'wb').write(disk)
    open(out + '/demo_partition.img', 'wb').write(part)
    # même disque avec une zone réservée de cinq cylindres et du remplissage après la table des divisions
    open(out + '/demo_sco_grande_reserve.img', 'wb').write(build_disk(5, True)[0])
    # système de fichiers EAFS seul, noms longs avec le vrai inode en dernier
    f = Fs(400, 64, ht=False, long_head_first=False)
    f.file(f.root, 'un_autre_nom_long_range_a_l_envers.txt', 'inode en dernier\n')
    f.file(f.root, 'court', 'court\n')
    f.file(f.root, 'encore_un_nom_vraiment_long_de_plus_de_28', 'x\n')
    open(out + '/demo_eafs_seul.img', 'wb').write(f.finish())
    print('images écrites dans', out)

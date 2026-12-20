#!/usr/bin/env python3
"""Liste de référence d'un volume, produite par le lecteur indépendant dissect.

Sortie, une ligne par élément : type<TAB>taille<TAB>md5<TAB>chemin (type d, -, l).
Usage : ref_dissect.py ntfs|exfat|fat|ext|apfs|btrfs|xfs|squashfs|ffs image [décalage_octets] [numéro du volume APFS]
        [mot de passe du volume APFS chiffré]   (pip install pycryptodome asn1crypto dissect.fve pour le chiffrement)
"""
import hashlib, sys
from dissect.util.stream import RangeStream

kind, path = sys.argv[1], sys.argv[2]
off = int(sys.argv[3]) if len(sys.argv) > 3 else 0
fh = open(path, 'rb')
if off:
    import os
    fh = RangeStream(fh, off, os.path.getsize(path) - off)
out = []


def md5(data):
    return hashlib.md5(data).hexdigest()


if kind == 'ntfs':
    from dissect.ntfs import NTFS
    fs = NTFS(fh)

    def walk(rec, prefix):
        seen = set()
        for e in rec.iterdir(ignore_dos=True):
            name = e.attribute.file_name
            ref = e.attribute.record.segment if hasattr(e.attribute, 'record') and e.attribute.record else None
            child = e.dereference()
            if rec.segment == 5 and child.segment < 16:
                continue
            key = (child.segment, name)
            if key in seen:
                continue
            seen.add(key)
            p = prefix + '/' + name
            if child.is_symlink() or child.is_mount_point():
                out.append(('l', 0, '', p))
            elif child.is_dir():
                out.append(('d', 0, '', p))
                walk(child, p)
            else:
                data = child.open().read()
                out.append(('-', len(data), md5(data), p))
    walk(fs.mft.get(5), '')
elif kind == 'apfs':
    from dissect.apfs import APFS
    vol = APFS(fh).volumes[int(sys.argv[4]) if len(sys.argv) > 4 else 0]
    if len(sys.argv) > 5:
        vol.unlock(sys.argv[5])

    def walk(node, prefix):
        for de in node.iterdir():
            child = de.inode if hasattr(de, 'inode') else vol.inode(de.file_id)
            p = prefix + '/' + de.name
            if child.is_symlink():
                out.append(('l', 0, '', p))
            elif child.is_dir():
                out.append(('d', 0, '', p))
                walk(child, p)
            else:
                data = child.open().read()
                out.append(('-', len(data), md5(data), p))
    walk(vol.get('/'), '')
elif kind in ('btrfs', 'xfs', 'squashfs', 'ffs'):
    if kind == 'btrfs':
        from dissect.btrfs import Btrfs
        root = Btrfs(fh).get('/')
    elif kind == 'xfs':
        from dissect.xfs import XFS
        root = XFS(fh).get('/')
    elif kind == 'squashfs':
        from dissect.squashfs import SquashFS
        root = SquashFS(fh).get('/')
    else:
        from dissect.ffs import FFS
        root = FFS(fh).get('/')

    def walk(node, prefix):
        items = list(node.iterdir())
        if items and not isinstance(items[0], tuple):
            items = [(c.name, c) for c in items]
        for name, child in sorted(items, key=lambda x: x[0]):
            if name in ('.', '..'):
                continue
            p = prefix + '/' + name
            if child.is_symlink():
                out.append(('l', 0, '', p))
            elif child.is_dir():
                out.append(('d', 0, '', p))
                walk(child, p)
            elif child.is_file():
                data = child.open().read()
                out.append(('-', len(data), md5(data), p))
    walk(root, '')
elif kind == 'exfat':
    from dissect.fat import ExFAT
    fs = ExFAT(fh)

    def read(entry):
        st = entry.stream
        size, valid = st.data_length, st.valid_data_length
        if size == 0:
            return b''
        cs = fs.cluster_size
        n = -(-valid // cs)
        chain = list(range(st.location, st.location + n)) if st.flags.not_fragmented else fs.get_cluster_chain(st.location)
        buf = bytearray()
        for c in chain[:n]:
            fh.seek(fs.cluster_to_sector(c) * fs.sector_size)
            buf += fh.read(cs)
        return bytes(buf[:valid]) + b'\0' * (size - valid)

    def walk(d, prefix):
        for name, (entry, sub) in d.items():
            p = prefix + '/' + name
            if entry.metadata.attributes.directory:
                out.append(('d', 0, '', p))
                walk(sub or {}, p)
            else:
                data = read(entry)
                out.append(('-', len(data), md5(data), p))
    walk(fs.files['/'][1], '')
elif kind == 'fat':
    from dissect.fat import FATFS
    fs = FATFS(fh)

    def walk(d, prefix):
        for e in d.iterdir():
            if e.name in ('.', '..') or e.is_volume_id():
                continue
            p = prefix + '/' + e.name
            if e.is_directory():
                out.append(('d', 0, '', p))
                walk(e, p)
            else:
                data = e.open().read()
                out.append(('-', len(data), md5(data), p))
    walk(fs.root, '')
elif kind == 'ext':
    from dissect.extfs import ExtFS
    fs = ExtFS(fh)

    def walk(ino, prefix):
        for c in ino.iterdir():
            name = c.filename
            if name in ('.', '..'):
                continue
            p = prefix + '/' + name
            t = c.filetype
            if t == 0o040000:
                out.append(('d', 0, '', p))
                walk(c, p)
            elif t == 0o120000:
                out.append(('l', 0, c.link, p))
            elif t == 0o100000:
                data = c.open().read()
                out.append(('-', len(data), md5(data), p))
    walk(fs.get('/'), '')

for t, s, h, p in sorted(out, key=lambda x: x[3]):
    print('%s\t%d\t%s\t%s' % (t, s, h, p))

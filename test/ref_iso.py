#!/usr/bin/env python3
"""Liste de référence d'une image ISO produite par pycdlib (lecteur indépendant).

Usage : ref_iso.py rr|joliet|iso|udf image.iso
Sortie : type<TAB>taille<TAB>md5<TAB>chemin (type d, -, l).
"""
import hashlib, io, sys
import pycdlib

mode, path = sys.argv[1], sys.argv[2]
iso = pycdlib.PyCdlib()
iso.open(path)
key = {'rr': 'rr_path', 'joliet': 'joliet_path', 'iso': 'iso_path', 'udf': 'udf_path'}[mode]
out = []


def clean(name):
    if mode == 'iso':
        if ';' in name:
            name = name.rsplit(';', 1)[0]
        if name.endswith('.') and len(name) > 1:
            name = name[:-1]
    return name


for dirpath, dirnames, filenames in iso.walk(**{key: '/'}):
    base = '' if dirpath == '/' else dirpath
    for d in dirnames:
        out.append(('d', 0, '', clean(base + '/' + d)))
    for f in filenames:
        full = base + '/' + f
        rec = iso.get_record(**{key: full})
        if mode == 'rr' and rec.rock_ridge is not None and rec.rock_ridge.is_symlink():
            out.append(('l', 0, rec.rock_ridge.symlink_path(), full))
            continue
        if mode == 'udf' and rec.icb_tag.file_type == 12:
            out.append(('l', 0, '', full))
            continue
        if mode == 'rr' and rec.rock_ridge is not None and rec.rock_ridge.dr_entries.px_record is not None:
            m = rec.rock_ridge.dr_entries.px_record.posix_file_mode & 0xF000
            if m not in (0x8000, 0):
                continue
        b = io.BytesIO()
        iso.get_file_from_iso_fp(b, **{key: full})
        data = b.getvalue()
        out.append(('-', len(data), hashlib.md5(data).hexdigest(), clean(full)))
for t, s, h, p in sorted(out, key=lambda x: x[3]):
    print('%s\t%d\t%s\t%s' % (t, s, h, p))

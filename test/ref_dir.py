#!/usr/bin/env python3
"""Liste de référence d'un dossier de l'ordinateur, au format de ref_dissect.py (type, taille, md5, chemin)."""
import hashlib, os, sys
root = sys.argv[1]
for d, dirs, files in os.walk(root):
    dirs.sort()
    for n in sorted(dirs + files):
        p = os.path.join(d, n)
        rel = '/' + os.path.relpath(p, root)
        if os.path.islink(p):
            print('l\t0\t\t' + rel)
        elif os.path.isdir(p):
            print('d\t0\t\t' + rel)
        else:
            data = open(p, 'rb').read()
            print('-\t%d\t%s\t%s' % (len(data), hashlib.md5(data).hexdigest(), rel))

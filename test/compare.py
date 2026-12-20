#!/usr/bin/env python3
"""Compare la liste de référence (ref_dissect.py) avec ce que lit DiskImage Explorer.

Usage : compare.py ref.txt liste.csv md5.txt
liste.csv : sortie de « liste image partition fichier.csv », md5.txt : sortie de « verifier image partition --md5 ».
"""
import csv, sys, unicodedata


def nfc(p):
    return unicodedata.normalize('NFC', p)

ref = {}
for line in open(sys.argv[1], encoding='utf-8'):
    t, s, h, p = line.rstrip('\n').split('\t', 3)
    ref[nfc(p)] = (t, int(s), h)

typ = {'Dossier': 'd', 'Fichier': '-', 'Lien': 'l'}
mine = {}
with open(sys.argv[2], encoding='utf-8-sig', newline='') as f:
    r = csv.reader(f, delimiter=';')
    next(r)
    for row in r:
        mine[nfc(row[0])] = [typ.get(row[1], 's'), int(row[2]), '']
for line in open(sys.argv[3], encoding='utf-8'):
    h, p = line.rstrip('\n').split('  ', 1)
    p = nfc(p)
    if p in mine:
        mine[p][2] = h

missing = sorted(set(ref) - set(mine))
extra = sorted(set(mine) - set(ref))
diff = []
for p in sorted(set(ref) & set(mine)):
    t, s, h = ref[p]
    m = mine[p]
    if m[0] == 's' and t == '-' and s == 0:
        continue  # fichier spécial (périphérique, tube) : la référence le compte comme fichier vide
    if t != m[0] or (t == '-' and (s != m[1] or h != m[2])):
        diff.append((p, ref[p], tuple(m)))
files = sum(1 for v in ref.values() if v[0] == '-')
print('référence : %d éléments dont %d fichiers ; manquants %d, en trop %d, différents %d'
      % (len(ref), files, len(missing), len(extra), len(diff)))
for p in missing[:8]:
    print('  manquant', p, ref[p])
for p in extra[:8]:
    print('  en trop ', p, mine[p])
for d in diff[:8]:
    print('  diffère ', d)
sys.exit(1 if missing or extra or diff else 0)

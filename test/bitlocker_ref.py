#!/usr/bin/env python3
"""Compare un volume BitLocker déchiffré par DiskImage Explorer avec le lecteur indépendant dissect.fve.

Usage : bitlocker_ref.py volume.bin pw|rec|bek|clear|none secret lu.img
  pw : mot de passe ; rec : clé de récupération ; bek : fichier .BEK ; clear : protection suspendue (clé en clair) ;
  none : volume déjà déchiffré (secret vide dans ces deux derniers cas).
  lu.img : le volume écrit par « image volume.bin lu.img --partition volume --sans-verification ».
Affiche une ligne de résultat ; code de retour 0 si tout est identique.
(pip install dissect.fve pycryptodome)"""
import sys
from dissect.fve.bde import bde

path, mode, secret, mine_path = sys.argv[1:5]
b = bde.BDE(open(path, 'rb'))
if mode == 'pw':
    b.unlock_with_passphrase(secret)
elif mode == 'rec':
    b.unlock_with_recovery_password(secret)
elif mode == 'bek':
    b.unlock_with_bek(open(secret, 'rb'))
elif mode == 'clear':
    b.unlock_with_clear_key()
s = b.open()
ss = b.sector_size
mine = open(mine_path, 'rb')
mine.seek(0, 2)
if mine.tell() != s.size:
    print('%s : taille %d au lieu de %d' % (path, mine.tell(), s.size))
    sys.exit(1)

# Plages à lire. Pendant un chiffrement « à la volée » (EOW), dissect.fve compte les blocs du bitmap à partir du
# début de chaque lecture : ses lectures ne sont exactes que si elles commencent sur une limite de bloc.
spans = []
if b.eow_information is not None:
    step = b.eow_information.chunk_size
    first = min(bm.region_offset for bm in b.eow_information.bitmaps)
    spans.append((0, first))
    for bm in b.eow_information.bitmaps:
        pos = bm.region_offset
        while pos < min(bm.region_offset + bm.region_size, s.size):
            n = min(step, bm.region_offset + bm.region_size - pos, s.size - pos)
            spans.append((pos, n))
            pos += n
else:
    step = 1 << 20
    spans = [(pos, min(step, s.size - pos)) for pos in range(0, s.size, step)]

seen = bad = 0
first_bad = None
for pos, n in spans:
    if n <= 0:
        continue
    s.seek(pos)
    a = s.read(n)
    mine.seek(pos)
    m = mine.read(n)
    seen += n
    if a != m:
        for i in range(0, n, ss):
            if a[i:i + ss] != m[i:i + ss]:
                bad += 1
                if first_bad is None:
                    first_bad = (pos + i) // ss
state = '%s, %s' % (b.information.current_state.name, b._fvek_type.name if b._fvek_type else 'sans clé')
if bad or seen != s.size:
    print('%s (%s) : DIFFERENT, %d secteurs sur %d, premier %s, %d octets comparés sur %d'
          % (path, state, bad, s.size // ss, first_bad, seen, s.size))
    sys.exit(1)
print('%s (%s) : identique à dissect.fve, %d octets' % (path, state, s.size))

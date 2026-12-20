#!/usr/bin/env python3
"""Fabrique un volume BitLocker complet à partir d'une image d'essai de dissect.fve :
ses informations BitLocker sont gardées, et son contenu est remplacé par un volume NTFS chiffré avec la même clé.
Les images d'essai de dissect.fve sont des volumes tronqués, sans système de fichiers lisible : ce volume fabriqué
sert à vérifier la lecture des fichiers une fois le volume déverrouillé.

Usage : bitlocker_build.py image_dissect.bin mot_de_passe ntfs_en_clair.img sortie.img attendu.img
  ntfs_en_clair.img : un volume NTFS de la même taille que l'image, sans donnée dans les zones réservées de BitLocker
  attendu.img reçoit ce qu'un lecteur doit rendre : le NTFS, zones réservées à zéro.
(pip install dissect.fve pycryptodome)"""
import sys
from dissect.fve.bde import bde
from dissect.fve.bde.c_bde import CIPHER_MAP
from dissect.fve.crypto import create_cipher

src, password, plain, out, expected = sys.argv[1:6]
b = bde.BDE(open(src, 'rb'))
b.unlock_with_passphrase(password)
B = bytearray(open(src, 'rb').read())
P = bytearray(open(plain, 'rb').read())
assert len(P) == len(B), (len(P), len(B))
ss = b.sector_size
reserved = b.reserved_regions()
virt, voff = b.information.virtualized_sectors, b.information.virtualized_block_offset // ss
used = [s for a, n in reserved for s in range(a, min(a + n, len(P) // ss)) if any(P[s * ss:(s + 1) * ss])]
print('secteurs réservés de BitLocker occupés par le volume en clair :', len(used), used[:6])
cipher = create_cipher(CIPHER_MAP[b._fvek_type], b._fvek, sector_size=ss, iv_sector_size=ss)
res = set(s for a, n in reserved for s in range(a, a + n))
O = bytearray(B)
for s in range(len(P) // ss):
    if s < virt:
        O[(voff + s) * ss:(voff + s + 1) * ss] = cipher.encrypt(bytes(P[s * ss:(s + 1) * ss]), voff + s)
    elif s not in res:
        O[s * ss:(s + 1) * ss] = cipher.encrypt(bytes(P[s * ss:(s + 1) * ss]), s)
open(out, 'wb').write(O)
E = bytearray(P)
for a, n in reserved:
    E[a * ss:(a + n) * ss] = bytes(len(E[a * ss:(a + n) * ss]))
open(expected, 'wb').write(E)

#!/usr/bin/env python3
"""Fabrique un petit volume BitLocker (quelques Mo) à partir d'une image d'essai de dissect.fve.

Les images d'essai de dissect.fve font une cinquantaine de Mo et n'ont pas de fichiers lisibles. Ce script reprend
leurs informations BitLocker (protections et clés), les déplace dans un volume plus petit et y chiffre un volume
en clair avec la même clé. Le résultat s'ouvre avec le mot de passe, la clé de récupération ou le fichier .BEK de
l'image d'origine. C'est un volume fabriqué pour l'essai : Windows n'en crée pas d'aussi petits.

Usage : bitlocker_petit.py image_dissect.bin pw|rec|bek|clear secret volume_en_clair.img sortie.img [attendu.img]
  volume_en_clair.img : volume NTFS (ou FAT) de la taille voulue, multiple de 4096 octets
  attendu.img         : reçoit ce qu'un lecteur doit rendre (le volume en clair, zones réservées à zéro)
(pip install dissect.fve pycryptodome ; ntfscat du paquet ntfs-3g pour un volume NTFS)"""
import hashlib, struct, subprocess, sys
from binascii import crc32
from Crypto.Cipher import AES
from dissect.fve.bde import bde
from dissect.fve.bde.c_bde import CIPHER_MAP
from dissect.fve.crypto import create_cipher

src, mode, secret, plain_path, out = sys.argv[1:6]
expected = sys.argv[6] if len(sys.argv) > 6 else None
b = bde.BDE(open(src, 'rb'))
seen = {}
unlock = b.unlock
def keep(key):                      # garde la clé maîtresse du volume (VMK) au passage
    seen['vmk'] = key
    return unlock(key)
b.unlock = keep
if mode == 'pw':
    b.unlock_with_passphrase(secret)
elif mode == 'rec':
    b.unlock_with_recovery_password(secret)
elif mode == 'bek':
    b.unlock_with_bek(open(secret, 'rb'))
else:
    b.unlock_with_clear_key()
vmk = seen['vmk']
vmk = vmk if isinstance(vmk, (bytes, bytearray)) else vmk.data
B = open(src, 'rb').read()
P = bytearray(open(plain_path, 'rb').read())
ss, size, virt = b.sector_size, len(P), b.information.virtualized_sectors
assert b.version >= 2 and size % 4096 == 0 and b.eow_information is None

# Clusters libres du volume en clair : les blocs d'informations (64 Ko chacun) et les premiers secteurs déplacés
# vont dans son espace libre, comme BitLocker le fait.
BLOCK = 65536
if P[3:7] == b'NTFS':
    cluster = P[13] * ss
    bitmap = subprocess.run(['ntfscat', plain_path, '$Bitmap'], capture_output=True, check=True).stdout
    free = [not (bitmap[c >> 3] >> (c & 7)) & 1 for c in range(size // cluster)]
else:                               # autre volume : un cluster entièrement à zéro est tenu pour libre
    cluster = 4096
    free = [not any(P[c * cluster:(c + 1) * cluster]) for c in range(size // cluster)]

def room(first, count):             # premier groupe de count clusters libres à partir du cluster first
    c = first
    while c + count <= len(free):
        if all(free[c:c + count]):
            for k in range(c, c + count):
                free[k] = False
            return c * cluster
        c += 1
    raise SystemExit("pas assez d'espace libre dans le volume en clair")

per = BLOCK // cluster
n = len(free)
o1 = room(n // 3, per + -(-virt * ss // cluster))
voff = o1 + BLOCK
offsets = [o1, room(n // 2, per), room(n - per - 16, per) if all(free[n - per - 16:n - 16]) else room(n * 2 // 3, per)]

# Bloc d'informations : nouvelle taille du volume, nouveaux emplacements, puis les deux contrôles (CRC32, et
# empreinte SHA-256 scellée par la clé maîtresse).
info = b.information
old = bytearray(B[info.offset:info.offset + BLOCK])
new = bytearray(old)
struct.pack_into('<Q', new, 16, size)
struct.pack_into('<3Q', new, 32, *offsets)
struct.pack_into('<Q', new, 56, voff)
n_info = info.size
struct.pack_into('<I', new, n_info + 4, crc32(bytes(new[:n_info])) & 0xFFFFFFFF)
d = n_info + 8                                  # élément AES-CCM : en-tête 8, date et compteur 12, sceau 16, données
d_size, d_role, d_type = struct.unpack_from('<HHH', new, d)
assert d_type == 5, 'contrôle d\'intégrité inattendu'
nonce, body = bytes(new[d + 8:d + 20]), bytes(new[d + 36:d + d_size])
inner = bytearray(AES.new(vmk, AES.MODE_CCM, nonce=nonce, mac_len=16).decrypt(body))
at = inner.find(hashlib.sha256(bytes(old[:n_info])).digest())
assert at >= 0, 'empreinte du bloc introuvable'
inner[at:at + 32] = hashlib.sha256(bytes(new[:n_info])).digest()
box = AES.new(vmk, AES.MODE_CCM, nonce=nonce, mac_len=16)
sealed, mac = box.encrypt_and_digest(bytes(inner))
new[d + 20:d + 36] = mac
new[d + 36:d + d_size] = sealed

# Secteur d'amorce BitLocker : celui de l'image d'origine, avec les nouveaux emplacements.
boot = bytearray(B[:ss])
g = boot.find(bytes.fromhex('3bd66749292ed84a8399f6a339e3d001'))
assert g >= 0
struct.pack_into('<3Q', boot, g + 16, *offsets)

reserved = [(o // ss, BLOCK // ss) for o in offsets] + [(voff // ss, virt)]
inside = set(s for a, c in reserved for s in range(a, a + c))
cipher = create_cipher(CIPHER_MAP[b._fvek_type], b._fvek, sector_size=ss, iv_sector_size=ss)
O = bytearray(size)
for s in range(size // ss):
    if s < virt:
        O[voff + s * ss:voff + (s + 1) * ss] = cipher.encrypt(bytes(P[s * ss:(s + 1) * ss]), voff // ss + s)
    elif s not in inside:
        O[s * ss:(s + 1) * ss] = cipher.encrypt(bytes(P[s * ss:(s + 1) * ss]), s)
O[:ss] = boot
O[ss:virt * ss] = B[ss:virt * ss]              # suite de l'amorce BitLocker
for o in offsets:
    O[o:o + BLOCK] = new
open(out, 'wb').write(O)
if expected:
    E = bytearray(P)
    for a, c in reserved:
        E[a * ss:(a + c) * ss] = bytes(c * ss)
    open(expected, 'wb').write(E)
print('%s : %d octets, informations en %s, secteurs déplacés en %d' % (out, size, offsets, voff))

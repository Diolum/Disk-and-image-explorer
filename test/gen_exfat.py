#!/usr/bin/env python3
"""Fabrique une image exFAT de test : fichiers fragmentés (chaîne FAT), contigus, longueur valide partielle,
dossier de 200 fichiers sur plusieurs clusters fragmentés, noms longs accentués. Contenu fictif."""
import os, struct, sys, random

SECTOR, SPC_SHIFT = 512, 3
CLUSTER = SECTOR << SPC_SHIFT
NCLUSTERS = 2000
FAT_OFF, FAT_LEN = 24, 16           # en secteurs
HEAP_OFF = 64
random.seed(7)
img = bytearray((HEAP_OFF + NCLUSTERS * (1 << SPC_SHIFT)) * SECTOR)
fat = [0] * (NCLUSTERS + 2)
fat[0], fat[1] = 0xFFFFFFF8, 0xFFFFFFFF
used = set()
nxt = [2]


def alloc(n, contiguous=False, spread=0):
    """Réserve n clusters ; spread > 0 laisse des trous pour fragmenter."""
    out = []
    c = nxt[0]
    while len(out) < n:
        if c not in used:
            out.append(c)
            used.add(c)
            c += 1 + (spread if not contiguous else 0)
        else:
            c += 1
    nxt[0] = max(nxt[0], c) if contiguous else nxt[0]
    return out


def chain(cl):
    for a, b in zip(cl, cl[1:]):
        fat[a] = b
    fat[cl[-1]] = 0xFFFFFFFF


def write(cl, data):
    for i, c in enumerate(cl):
        part = data[i * CLUSTER:(i + 1) * CLUSTER]
        o = (HEAP_OFF << 0) * SECTOR + (c - 2) * CLUSTER
        img[o:o + len(part)] = part


def ts(y, mo, d, h, mi, s):
    return ((y - 1980) << 25) | (mo << 21) | (d << 16) | (h << 11) | (mi << 5) | (s // 2)


def entry_set(name, attrs, first, size, valid, contiguous, t=ts(2019, 7, 14, 10, 30, 0), utc=0x80 | 4):
    u = name.encode('utf-16le')
    chunks = [u[i:i + 30] for i in range(0, len(u), 30)]
    sec = 1 + len(chunks)
    f = bytearray(32)
    f[0] = 0x85
    f[1] = sec
    struct.pack_into('<HHIII', f, 4, attrs, 0, t, t, t)
    f[22] = f[23] = f[24] = utc
    s = bytearray(32)
    s[0] = 0xC0
    s[1] = 1 | (2 if contiguous else 0)
    s[3] = len(name)
    struct.pack_into('<Q', s, 8, valid)
    struct.pack_into('<IQ', s, 20, first, size)
    ents = [f, s]
    for c in chunks:
        n = bytearray(32)
        n[0] = 0xC1
        n[2:2 + len(c)] = c
        ents.append(n)
    # somme de contrôle du groupe d'entrées
    data = b''.join(ents)
    ck = 0
    for i, b in enumerate(data):
        if i in (2, 3):
            continue
        ck = (((ck << 15) | (ck >> 1)) + b) & 0xFFFF
    struct.pack_into('<H', ents[0], 2, ck)
    return b''.join(ents)


def store(data, contiguous, spread=0):
    if not data:
        return 0
    n = (len(data) + CLUSTER - 1) // CLUSTER
    cl = alloc(n, contiguous, spread)
    if not contiguous:
        chain(cl)
    write(cl, data)
    return cl[0]


def store_dir(entries, spread=1):
    data = b''.join(entries)
    n = max(1, (len(data) + CLUSTER - 1) // CLUSTER)
    data = data.ljust(n * CLUSTER, b'\0')
    cl = alloc(n, False, spread)
    chain(cl)
    write(cl, data)
    return cl[0], len(data)


# bitmap et table de conversion des majuscules
bitmap_cl = alloc(1, True)
chain(bitmap_cl)
upcase = b''.join(struct.pack('<H', ord(chr(i).upper()) if i < 128 else i) for i in range(128))
up_cl = alloc(1, True)
chain(up_cl)
write(up_cl, upcase)
root_cl = alloc(2, True)          # le dossier racine utilise toujours la chaîne FAT
chain(root_cl)

files = {}
root = []
lab = bytearray(32)
lab[0] = 0x83
name = 'TEST EXFAT'
lab[1] = len(name)
lab[2:2 + 2 * len(name)] = name.encode('utf-16le')
root.append(bytes(lab))
bm = bytearray(32)
bm[0] = 0x81
struct.pack_into('<IQ', bm, 20, bitmap_cl[0], (NCLUSTERS + 7) // 8)
root.append(bytes(bm))
uc = bytearray(32)
uc[0] = 0x82
struct.pack_into('<IQ', uc, 20, up_cl[0], len(upcase))
root.append(bytes(uc))

frag = os.urandom(100000)
root.append(entry_set('fragmenté.bin', 0x20, store(frag, False, spread=2), len(frag), len(frag), False))
cont = os.urandom(50000)
root.append(entry_set('contigu.bin', 0x20, store(cont, True), len(cont), len(cont), True))
part = os.urandom(5000)
first = store(part.ljust(20000, b'\xAA'), False, spread=1)   # au-delà de la longueur valide : à lire comme des zéros
root.append(entry_set('valide_partiel.bin', 0x20, first, 20000, 5000, False))
root.append(entry_set('vide.txt', 0x20, 0, 0, 0, False))
sub = []
for i in range(200):
    d = ('fichier numéro %d\n' % i).encode('utf-8') * (i % 7 + 1)
    sub.append(entry_set('fichier_%03d_é.txt' % i, 0x20, store(d, i % 2 == 0, spread=1), len(d), len(d), i % 2 == 0))
sub_first, sub_len = store_dir(sub, spread=3)
root.append(entry_set('Dossier avec un nom très long pour tester plusieurs entrées', 0x10, sub_first, sub_len, sub_len, False))
rd = b''.join(root).ljust(2 * CLUSTER, b'\0')
write(root_cl, rd)

# table FAT, bitmap d'allocation, secteur d'amorce
for i, v in enumerate(fat):
    struct.pack_into('<I', img, FAT_OFF * SECTOR + 4 * i, v)
bits = bytearray((NCLUSTERS + 7) // 8)
for c in used:
    bits[(c - 2) // 8] |= 1 << ((c - 2) % 8)
write(bitmap_cl, bytes(bits))
b = bytearray(512)
b[0:3] = b'\xEB\x76\x90'
b[3:11] = b'EXFAT   '
struct.pack_into('<QQIIIIIIHHBBBB', b, 64, 0, len(img) // SECTOR, FAT_OFF, FAT_LEN, HEAP_OFF, NCLUSTERS, root_cl[0],
                 0x12345678, 0x0100, 0, 9, SPC_SHIFT, 1, 0x80)
b[510:512] = b'\x55\xAA'
img[0:512] = b
open(sys.argv[1], 'wb').write(img)
print('image exFAT écrite :', sys.argv[1], len(img), 'octets')

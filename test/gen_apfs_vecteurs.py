#!/usr/bin/env python3
"""Vecteurs de référence pour ApfsCryptoTest.java : ouverture de clés (RFC 3394), PBKDF2 et AES-XTS,
calculés avec pycryptodome et hashlib. Usage : gen_apfs_vecteurs.py vecteurs.txt   (pip install pycryptodome)
"""
import hashlib, os, struct, sys
from Crypto.Cipher import AES


def wrap(kek, key):
    n = len(key) // 8
    r = [None] + [key[i * 8:i * 8 + 8] for i in range(n)]
    a = 0xA6A6A6A6A6A6A6A6
    enc = AES.new(kek, AES.MODE_ECB).encrypt
    for j in range(6):
        for i in range(1, n + 1):
            b = enc(struct.pack('>Q', a) + r[i])
            a = struct.unpack('>Q', b[:8])[0] ^ (n * j + i)
            r[i] = b[8:]
    return struct.pack('>Q', a) + b''.join(r[1:])


def xts_dec(key, data, sector):
    e2, d1, out = AES.new(key[16:], AES.MODE_ECB), AES.new(key[:16], AES.MODE_ECB), b''
    for s in range(len(data) // 512):
        t = int.from_bytes(e2.encrypt((sector + s).to_bytes(16, 'little')), 'little')
        for b in range(32):
            blk = int.from_bytes(data[s * 512 + b * 16:s * 512 + b * 16 + 16], 'little')
            out += (int.from_bytes(d1.decrypt((blk ^ t).to_bytes(16, 'little')), 'little') ^ t).to_bytes(16, 'little')
            t <<= 1
            if t >> 128:
                t = (t & ((1 << 128) - 1)) ^ 0x87
    return out


out = []
for klen, plen in ((32, 32), (16, 16), (32, 16)):
    kek, key = os.urandom(klen), os.urandom(plen)
    out.append('unwrap %s %s %s' % (kek.hex(), wrap(kek, key).hex(), key.hex()))
for it in (1, 1000, 123457):
    pw, salt = os.urandom(11), os.urandom(16)
    out.append('pbkdf2 %s %s %d %s' % (pw.hex(), salt.hex(), it, hashlib.pbkdf2_hmac('sha256', pw, salt, it, 32).hex()))
for sector, size in ((0, 512), (8, 4096), (123456789012, 8192), (2 ** 40 + 5, 1024), (2 ** 32 - 1, 1024), (2 ** 63 - 9, 4096)):
    key, data = os.urandom(32), os.urandom(size)
    out.append('xts %s %d %s %s' % (key.hex(), sector, data.hex(), xts_dec(key, data, sector).hex()))
open(sys.argv[1], 'w').write('\n'.join(out) + '\n')

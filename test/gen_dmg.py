#!/usr/bin/env python3
"""Fabrique une image DMG (UDIF) à partir d'une image brute, pour tester la lecture.
usage : gen_dmg.py brut.img sortie.dmg {raw,zlib,bzip2,adc,lzfse,lzma} [secteurs_par_morceau]"""
import sys, struct, zlib, bz2, lzma, base64

def adc(data):
    out = bytearray(); lit = bytearray(); i = 0; n = len(data); table = {}
    def flush():
        nonlocal lit
        while lit:
            k = min(128, len(lit)); out.append(0x80 | (k - 1)); out.extend(lit[:k]); lit = lit[k:]
    while i < n:
        key = bytes(data[i:i + 3]); j = table.get(key); table[key] = i
        if j is not None and i - j <= 65536 and len(key) == 3:
            l = 3
            while i + l < n and l < 67 and data[j + l] == data[i + l]: l += 1
            d = i - j
            if l >= 4 or d <= 1024:
                flush()
                if l <= 18 and d <= 1024:
                    out.append(((l - 3) << 2) | ((d - 1) >> 8)); out.append((d - 1) & 0xFF)
                else:
                    l = max(l, 4); out.append(0x40 | (l - 4)); out.append((d - 1) >> 8); out.append((d - 1) & 0xFF)
                i += l; continue
        lit.append(data[i]); i += 1
    flush(); return bytes(out)

def comp(kind, b):
    if kind == 'zlib': return 0x80000005, zlib.compress(b, 9)
    if kind == 'bzip2': return 0x80000006, bz2.compress(b, 9)
    if kind == 'adc': return 0x80000004, adc(b)
    if kind == 'lzfse':
        import liblzfse; return 0x80000007, liblzfse.compress(b)
    if kind == 'lzma': return 0x80000008, lzma.compress(b, format=lzma.FORMAT_XZ)
    return 1, b

src, dst, kind = sys.argv[1], sys.argv[2], sys.argv[3]
per = int(sys.argv[4]) if len(sys.argv) > 4 else 2048
raw = open(src, 'rb').read()
if len(raw) % 512: raw += bytes(512 - len(raw) % 512)
sectors = len(raw) // 512
data = bytearray(); chunks = []
for s in range(0, sectors, per):
    c = min(per, sectors - s); b = raw[s * 512:(s + c) * 512]
    if b.count(0) == len(b):
        chunks.append((2, s, c, len(data), 0)); continue
    t, z = comp(kind, b)
    chunks.append((t, s, c, len(data), len(z))); data += z
chunks.append((0xFFFFFFFF, sectors, 0, len(data), 0))
mish = bytearray(b'mish' + struct.pack('>IQQQII', 1, 0, sectors, 0, 0x208, 0) + bytes(24) + struct.pack('>II', 2, 32) + bytes(128))
mish += struct.pack('>I', len(chunks))
for t, s, c, o, l in chunks: mish += struct.pack('>IIQQQQ', t, 0, s, c, o, l)
b64 = base64.encodebytes(bytes(mish)).decode()
xml = ('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" '
       '"http://www.apple.com/DTDs/PropertyList-1.0.dtd">\n<plist version="1.0">\n<dict>\n\t<key>resource-fork</key>\n\t<dict>\n'
       '\t\t<key>blkx</key>\n\t\t<array>\n\t\t\t<dict>\n\t\t\t\t<key>Attributes</key>\n\t\t\t\t<string>0x0050</string>\n'
       '\t\t\t\t<key>CFName</key>\n\t\t\t\t<string>whole disk (Apple_HFS : 0)</string>\n\t\t\t\t<key>Data</key>\n\t\t\t\t<data>\n'
       + b64 + '\t\t\t\t</data>\n\t\t\t\t<key>ID</key>\n\t\t\t\t<string>-1</string>\n\t\t\t\t<key>Name</key>\n'
       '\t\t\t\t<string>whole disk (Apple_HFS : 0)</string>\n\t\t\t</dict>\n\t\t</array>\n\t</dict>\n</dict>\n</plist>\n').encode()
koly = bytearray(512)
struct.pack_into('>4sIII', koly, 0, b'koly', 4, 512, 1)
struct.pack_into('>QQQQQ', koly, 16, 0, 0, len(data), 0, 0)
struct.pack_into('>II', koly, 56, 1, 1)
struct.pack_into('>QQ', koly, 216, len(data), len(xml))
struct.pack_into('>IQ', koly, 488, 1, sectors)
open(dst, 'wb').write(bytes(data) + xml + bytes(koly))

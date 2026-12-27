#!/usr/bin/env python3
"""Fabrique des volumes HPFS (vide), BeFS, QNX4 et QNX6 dans un dossier : anciens_systemes.py dossier

Linux sait les lire (modules hpfs, befs, qnx4 et qnx6), et sait remplir le volume HPFS : ses lectures servent de référence
pour celles du programme. Dans le noyau Linux 6.8, le module qnx4 ne liste pas un dossier racine dont la première entrée
s'appelle « / » : elle est donc marquée comme inutilisée.
"""
import os
import random
import struct
import sys

random.seed(5)
R = random.Random(7)


def content(n, k):
    r = random.Random(k)
    return r.randbytes(n)


# ---- HPFS (empty, then filled by the kernel)
def hpfs(path, N=131072):
    d = bytearray(N * 512)

    def p32(o, v):
        struct.pack_into('<I', d, o, v)

    root, dn, band, nb = 100, 128, 128, 4096
    s = 16 * 512
    struct.pack_into('<IIBBHIIIIII', d, s, 0xF995E849, 0xFA53E9C5, 2, 2, 0, root, N, 0, 20, 0, 0)
    struct.pack_into('<IIII', d, s + 48, nb, band, band + nb - 1, 64)
    s = 17 * 512
    struct.pack_into('<IIIIIIIIII', d, s, 0xF9911849, 0xFA5229C5, 0, 24, 0, 100, 0, 0, 28, 1)
    bands = (N + 16383) // 16384
    for i in range(bands):
        p32(20 * 512 + 4 * i, 32 + 4 * i)
    struct.pack_into('<IIII', d, 28 * 512, 0x494521F7, 1, 0, 0)
    struct.pack_into('<HHIIHH', d, 28 * 512 + 16, 0, 850, 0, 29, 0, 0)
    struct.pack_into('<IIIIIHHH', d, 29 * 512, 0x894521F7, 1, 0, 0, 0, 26, 0, 0)
    struct.pack_into('<HHH', d, 29 * 512 + 26, 0, 850, 0)
    m = bytes(range(128, 256)).decode('cp850').upper()
    for i in range(128):
        try:
            c = m[i].encode('cp850')[0] if len(m[i : i + 1]) == 1 else 128 + i
        except Exception:
            c = 128 + i
        d[29 * 512 + 32 + i] = c
    for i in range(N):
        if i >= band + nb or 104 <= i < 128:
            d[(32 + 4 * (i // 16384)) * 512 + (i % 16384 >> 3)] |= 1 << (i & 7)
    for i in range(1, nb // 4):
        d[64 * 512 + (i >> 3)] |= 1 << (i & 7)
    f = root * 512
    struct.pack_into('<I', d, f, 0xF7E40AAE)
    p32(f + 28, root)
    d[f + 55] = 1
    d[f + 60] = 7
    d[f + 61] = 1
    struct.pack_into('<H', d, f + 62, 20)
    struct.pack_into('<III', d, f + 64, 0, 0, dn)
    struct.pack_into('<H', d, f + 184, 196)
    n = dn * 512
    struct.pack_into('<IIIII', d, n, 0x77E40AAE, 88, 1, root, dn)
    struct.pack_into('<HBBI', d, n + 20, 36, 1, 0x10, root)
    d[n + 20 + 30] = 2
    d[n + 20 + 31 : n + 20 + 33] = b'\1\1'
    struct.pack_into('<HBB', d, n + 56, 32, 8, 0)
    d[n + 56 + 30] = 1
    d[n + 56 + 31] = 255
    open(path, 'wb').write(d)


# ---- a tree of files for the others
def tree(long):
    t = {
        'court': b'bonjour\n',
        'vide': b'',
        'f1': content(3000, 1),
        'f2': content(200000, 2),
        'gros': content(9000000, 3),
        'lien': 'f1',
        'lien_long': '0123456789' * 30,
        'sous dossier': {'x%04d' % i: b'contenu %d\n' % i for i in range(1200)},
        'd2': {'d3': {'d4': {'profond': content(70000, 4)}}},
        'éà': b'accents\n',
    }
    t['un_nom_de_quarante_caracteres_exactement'] = content(1500, 5)
    if long:
        t['l' * 200] = content(1234, 6)
        t['d2']['un nom de dossier plus long que vingt-sept'] = {'z': b'zz'}
    return t


class Alloc:
    def __init__(s, first, unit, frag):
        s.p = first
        s.unit = unit
        s.frag = frag
        s.d = {}

    def take(s, n, frag=None):
        "n blocks, as runs (start,len)"
        out = []
        frag = s.frag if frag is None else frag
        while n > 0:
            k = n if not frag else min(n, R.randint(1, frag))
            out.append((s.p, k))
            s.p += k
            n -= k
            if frag and R.random() < 0.7:
                s.p += R.randint(1, 3)
        return out

    def put(s, runs, data):
        o = 0
        for a, n in runs:
            for i in range(n):
                s.d[a + i] = data[o : o + s.unit].ljust(s.unit, b'\0')
                o += s.unit

    def file(s, data, frag=None):
        r = s.take((len(data) + s.unit - 1) // s.unit, frag)
        s.put(r, data)
        return r

    def write(s, path, total, extra):
        with open(path, 'wb') as f:
            f.truncate(total)
            for k, v in s.d.items():
                f.seek(k * s.unit + s.base)
                f.write(v)
            for o, v in extra:
                f.seek(o)
                f.write(v)


# ---- BeFS
def befs(path, big, frag):
    E = '>' if big else '<'
    B = 1024
    ag = 13
    total = 40000
    bm = (total + 8 * B - 1) // (8 * B)
    a = Alloc(1 + bm + 512, B, frag)
    a.base = 0
    run = lambda r: struct.pack(E + 'IHH', r[0] >> ag, r[0] & (1 << ag) - 1, r[1])

    def cut(rs):
        out = []
        for s, n in rs:
            while n:
                k = min(n, (1 << ag) - (s & (1 << ag) - 1), 0xFFFF)
                out.append((s, k))
                s += k
                n -= k
        return out

    def btree(items):
        items = sorted(items.items())
        S = 1024
        nodes = []

        def node(left, right, over, ks, vs):
            keys = b''.join(ks)
            ends = []
            e = 0
            for k in ks:
                e += len(k)
                ends.append(e)
            b = struct.pack(E + 'QQQHH', left & (1 << 64) - 1, right & (1 << 64) - 1, over & (1 << 64) - 1, len(ks), len(keys)) + keys
            b = (
                b.ljust((len(b) + 7) // 8 * 8, b'\0')
                + b''.join(struct.pack(E + 'H', x) for x in ends)
                + b''.join(struct.pack(E + 'Q', v) for v in vs)
            )
            assert len(b) <= S, len(b)
            return b.ljust(S, b'\0')

        level = []
        cur = []
        size = 28
        for k, v in items:
            k = k.encode()
            if size + len(k) + 10 + 8 > S - 40:
                level.append(cur)
                cur = []
                size = 28
            cur.append((k, v))
            size += len(k) + 10
        level.append(cur)
        base = S
        pages = []
        off = []
        for i, c in enumerate(level):
            o = S * (1 + i)
            off.append(o)
            pages.append(node(o - S if i else -1, o + S if i + 1 < len(level) else -1, -1, [k for k, _ in c], [v for _, v in c]))
        last = [c[-1][0] if c else b'' for c in level]
        depth = 1
        while len(off) > 1:
            noff = []
            nlast = []
            i = 0
            while i < len(off):
                j = min(len(off), i + 25)
                if len(off) - j == 1:
                    j -= 1
                o = S * (1 + len(pages))
                pages.append(node(-1, -1, off[j - 1], last[i : j - 1], off[i : j - 1]))
                noff.append(o)
                nlast.append(last[j - 1])
                i = j
            off, last = noff, nlast
            depth += 1
        return struct.pack(E + 'IIIIQQQ', 0x69F6C2E8, S, depth, 0, off[0], 0xFFFFFFFFFFFFFFFF, S * (1 + len(pages))).ljust(
            S, b'\0'
        ) + b''.join(pages)

    def make(x, parent):
        ino = a.take(1, 0)[0][0]
        mode = 0o100644
        inline = b''
        runs = []
        size = 0
        flags = 1
        if isinstance(x, dict):
            mode = 0o40755
            it = {'.': ino, '..': parent or ino}
            for k, v in x.items():
                it[k] = make(v, ino)
            data = btree(it)
            runs = cut(a.file(data))
            size = len(data)
        elif isinstance(x, str):
            mode = 0o120777
            x = x.encode()
            if len(x) < 144:
                inline = x
            else:
                runs = cut(a.file(x))
                size = len(x)
                flags |= 0x40
        else:
            runs = cut(a.file(x))
            size = len(x)
        ind = (0, 0)
        dbl = (0, 0)
        m1 = m2 = m3 = 0
        blk = lambda rs: sum(r[1] for r in rs) * B
        if not inline:
            m1 = blk(runs[:12])
            if len(runs) > 12:
                per = 4 * B // 8
                i1 = runs[12 : 12 + per]
                ind = a.file(b''.join(map(run, i1)).ljust(4 * B, b'\0'), 0)[0]
                m2 = m1 + blk(i1)
                rest = runs[12 + per :]
                if rest:
                    # double: runs of 4 blocks of pointers, data runs of 4 blocks each for the kernel
                    raise SystemExit('trop de morceaux')
        b = (
            struct.pack(E + 'I', 0x3BBE0AD9)
            + run((ino, 1))
            + struct.pack(E + 'IIIIQQ', 1000, 100, mode, flags, 1700000000 << 16, 1700000500 << 16)
            + run((parent or ino, 1))
            + run((0, 0))
            + struct.pack(E + 'III', 0, B, 0)
        )
        assert len(b) == 72
        d = (
            inline.ljust(144, b'\0')
            if inline
            else b''.join(map(run, runs[:12])).ljust(96, b'\0')
            + struct.pack(E + 'Q', m1)
            + run(ind)
            + struct.pack(E + 'Q', m2)
            + run(dbl)
            + struct.pack(E + 'Q', m3)
            + struct.pack(E + 'Q', size)
        )
        assert len(d) == 144
        a.d[ino] = (b + d).ljust(B, b'\0')
        return ino

    t = tree(True)
    t['double'] = None
    t.pop('double')
    root = make(t, None)
    idx = make({}, None)
    used = bytearray(bm * B)
    for k in list(a.d) + list(range(1 + bm + 512)):
        used[k >> 3] |= 1 << (k & 7)
    for i in range(bm):
        a.d[1 + i] = bytes(used[i * B : i * B + B])
    sb = (
        b'BeFS essai'.ljust(32, b'\0')
        + struct.pack(
            E + 'IIIIQQIIIIII',
            0x42465331,
            0x42494745,
            B,
            10,
            total,
            len(a.d),
            B,
            0xDD121031,
            1 << ag >> 13,
            ag,
            (total + (1 << ag) - 1) >> ag,
            0x434C454E,
        )
        + run((1 + bm, 512))
        + struct.pack(E + 'QQI', 0, 0, 0x15B6830E)
        + run((root, 1))
        + run((idx, 1))
    )
    a.write(path, total * B, [(0 if big else 512, sb)])


# ---- QNX4
def qnx4(path, frag):
    a = Alloc(1200, 512, frag)
    a.base = -512
    total = 60000

    def ent(name, x, parent=None, at=None):
        "returns the 64 bytes of a file"
        links = 1
        if isinstance(x, dict):
            mode = 0o40755
            data = folder(x)
            links = 2
        elif isinstance(x, str):
            mode = 0o120777
            data = x.encode()
        else:
            mode = 0o100644
            data = x
        return raw(name, data, mode, links, at)

    def raw(name, data, mode, links, at=None, typ=0, status=0x11):
        runs = a.file(data) if at is None else at
        xb = 0
        if len(runs) > 1:
            rest = runs[1:]
            n = (len(rest) + 59) // 60
            bl = [a.take(1, 0)[0][0] for _ in range(n)]
            xb = bl[0]
            for i in range(n):
                c = rest[60 * i : 60 * i + 60]
                a.d[bl[i]] = (
                    struct.pack('<IIB3xI', bl[i + 1] if i + 1 < n else 0, bl[i - 1] if i else 0, len(c), sum(q[1] for q in c))
                    + b''.join(struct.pack('<II', *q) for q in c).ljust(480, b'\0')
                    + b'IamXblk\0'
                    + struct.pack('<II', *runs[0])
                )
        f = runs[0] if runs else (0, 0)
        return struct.pack(
            '<16sIIIIIIIIHHHHH4xBB',
            name.encode(),
            len(data),
            f[0],
            f[1],
            xb,
            1700000000,
            1700000500,
            1700000000,
            1700000000,
            len(runs),
            mode,
            0,
            0,
            links,
            typ,
            status,
        )

    ino = []  # entries of /.inodes
    inodes_at = (10, 1000)

    def folder(x, first=()):
        out = list(first)
        for k, v in x.items():
            n = k.encode()
            if len(n) <= 16:
                out.append(ent(k, v))
            else:
                e = ent(k[:0], v)
                i = len(ino)
                ino.append(e)
                out.append(struct.pack('<48sIB10xB', n[:48], inodes_at[0] + i // 8, i % 8, 0x08 | 0x10))
        return b''.join(out)

    t = tree(False)

    bitmap_blocks = (total + 4095) // 4096
    head_dummy = [b'\0' * 64] * 4
    body = folder(t)
    bm_at = (1100, bitmap_blocks)
    bm_entry = raw('.bitmap', b'', 0o100400, 1, [bm_at])
    bm_entry = bm_entry[:16] + struct.pack('<I', bitmap_blocks * 512) + bm_entry[20:]
    data = b'\0' * 256 + bm_entry + body
    data = data.ljust((len(data) + 511) // 512 * 512, b'\0')
    runs = [(2, 1)] + a.file(data[512:], 0)
    rootent = raw('/', b'', 0o40755, 3, runs)
    rootent = rootent[:16] + struct.pack('<I', len(data)) + rootent[20:63] + b'\0'
    ib = b''.join(ino).ljust(inodes_at[1] * 512, b'\0')
    ie = raw('.inodes', b'', 0o100400, 1, [inodes_at])
    ie = ie[:16] + struct.pack('<I', len(ib)) + ie[20:]
    boot = raw('.boot', b'', 0o100400, 1, [])
    alt = raw('.altboot', b'', 0o100400, 1, [])
    first = rootent + ie + boot + alt + data[256:512]
    a.d[2] = first
    for i in range(inodes_at[1]):
        a.d[inodes_at[0] + i] = ib[i * 512 : i * 512 + 512]
    bm = bytearray(bitmap_blocks * 512)
    for k in list(a.d) + list(range(1, 1110)):
        bm[k - 1 >> 3] |= 1 << (k - 1 & 7)
    for i in range(bitmap_blocks):
        a.d[1100 + i] = bytes(bm[i * 512 : i * 512 + 512])
    a.write(path, total * 512, [])


# ---- QNX6
def crcbe(b):
    c = 0
    for x in b:
        c ^= x << 24
        for _ in range(8):
            c = ((c << 1) ^ 0x04C11DB7 if c & 0x80000000 else c << 1) & 0xFFFFFFFF
    return c


def qnx6(path, big, frag, B=1024):
    E = '>' if big else '<'
    total = 40000
    a = Alloc(1, B, frag)
    a.base = 12288
    ino = [None]
    longs = []

    def ptrs(runs):
        l = [r[0] + i for r in runs for i in range(r[1])]
        lev = 0
        while len(l) > 16:
            n = B // 4
            nl = []
            for i in range(0, len(l), n):
                p = a.take(1, 0)[0][0]
                a.d[p] = b''.join(struct.pack(E + 'I', q) for q in l[i : i + n]).ljust(B, b'\xff')
                nl.append(p)
            l = nl
            lev += 1
        return b''.join(struct.pack(E + 'I', q) for q in l).ljust(64, b'\xff'), lev

    def make(x, parent):
        i = len(ino)
        ino.append(None)
        if isinstance(x, dict):
            mode = 0o40755
            out = [struct.pack(E + 'IB27s', i, 1, b'.'), struct.pack(E + 'IB27s', parent or i, 2, b'..')]
            for k, v in x.items():
                c = make(v, i)
                n = k.encode()
                if len(n) <= 27:
                    out.append(struct.pack(E + 'IB27s', c, len(n), n))
                else:
                    longs.append(struct.pack(E + 'H', len(n)) + n)
                    s = sum(0 for _ in n)
                    ck = 0
                    for ch in n:
                        ck = ((ck >> 1) + ch) ^ (0x80000000 if ck & 1 else 0)
                    out.append(struct.pack(E + 'IB3xII16x', c, 255, len(longs) - 1, ck))
            data = b''.join(out)
            data = data.ljust((len(data) + B - 1) // B * B, b'\0')
        elif isinstance(x, str):
            mode = 0o120777
            data = x.encode()
        else:
            mode = 0o100644
            data = x
        p, lev = ptrs(a.file(data))
        ino[i] = (
            struct.pack(E + 'QIIIIIIHH', len(data), 1000, 100, 1700000000, 1700000500, 1700000000, 1700000000, mode, 0)
            + p
            + struct.pack('BB26x', lev, 1)
        )
        return i

    make(tree(True), None)

    def rn(data):
        p, lev = ptrs(a.file(data))
        return struct.pack(E + 'Q', len(data)) + p + struct.pack('BB6x', lev, 0)

    table = b''.join(ino[1:])
    table = table.ljust((len(table) + 8 * B - 1) // (8 * B) * 8 * B, b'\0')
    inode = rn(table)
    lf = rn(b''.join(l.ljust(B, b'\0') for l in longs))
    bmr = a.take((total // 8 + B - 1) // B)
    bmp, bl = ptrs(bmr)
    bm = bytearray((total // 8 + B - 1) // B * B)
    for k in list(a.d) + [r[0] + i for r in bmr for i in range(r[1])] + [0]:
        bm[k >> 3] |= 1 << (k & 7)
    a.put(bmr, bytes(bm))
    bitmap = struct.pack(E + 'Q', total // 8) + bmp + struct.pack('BB6x', bl, 0)

    def sb(serial, good=True):
        b = (
            struct.pack(
                E + 'QIIIHH16sIIIIII',
                serial,
                1700000000,
                1700000000,
                0,
                3,
                4,
                b'v' * 16,
                B,
                len(table) // 128,
                len(table) // 128 - len(ino) + 1,
                total,
                total - len(a.d),
                1000,
            )
            + inode
            + bitmap
            + lf
            + b'\0' * 80
        )
        b = b.ljust(504, b'\0')
        assert len(b) == 504
        return struct.pack(E + 'II', 0x68191122, crcbe(b)) + b

    a.write(path, 12288 + total * B + 4096, [(8192, sb(7)), (12288 + total * B, sb(8))])


os.chdir(sys.argv[1])
hpfs('hpfs.img')
befs('befs_le.img', False, 300)
befs('befs_be.img', True, 0)
qnx4('qnx4.img', 90)
qnx4('qnx4_b.img', 0)
qnx6('qnx6_le.img', False, 200)
qnx6('qnx6_be.img', True, 0, 4096)

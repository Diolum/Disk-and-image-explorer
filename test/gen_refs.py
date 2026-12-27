#!/usr/bin/env python3
"""Fabrique de petits volumes ReFS 3.4 et 3.14, avec l'empreinte de leurs fichiers : gen_refs.py dossier

Ils sont écrits d'après les mêmes descriptions du format que RefsFs.java : ils vérifient que le programme fait ce qui est
décrit, pas que la description est juste. Un vrai volume, créé par Windows, reste à essayer.
Le fichier « comprimé » est dans une zone compressée par ReFS : le programme doit refuser de le lire, et lire tous les autres.
"""
import hashlib
import random
import struct
import sys

R = random.Random(3)
T = []
for i in range(256):
    a = i
    for _ in range(8):
        a = a >> 1 ^ 0x9A6C9329AC4BC9B5 if a & 1 else a >> 1
    T.append(a)


def crc64(b):
    c = 2**64 - 1
    for x in b:
        c = c >> 8 ^ T[(c ^ x) & 255]
    return c ^ (2**64 - 1)


assert crc64(b'123456789') == 0xAE8B14860A799888
T2 = []
for i in range(256):
    a = i
    for _ in range(8):
        a = a >> 1 ^ 0x82F63B78 if a & 1 else a >> 1
    T2.append(a)


def crc32c(b):
    c = 2**32 - 1
    for x in b:
        c = c >> 8 ^ T2[(c ^ x) & 255]
    return c ^ (2**32 - 1)


FT = lambda t: (t + 11644473600) * 10**7


def build(path, CL, old, refs, sha=False):
    P = 4 if CL == 4096 else 1
    CPC = 16384 if CL == 4096 else 1024
    shift = CPC.bit_length()
    phys = {2: 3, 3: 1, 4: 2, 5: 0, 6: 4}  # container -> index of its real place
    total = CPC * 5
    disk = {}

    def real(v):
        return phys[v >> shift] * CPC + (v & CPC - 1)

    nextv = {'v': (3 << shift) + 5}
    realnext = [100]

    def alloc(n):
        v = nextv['v']
        if (v & CPC - 1) + n > CPC:
            v = ((v >> shift) + 1) << shift
        nextv['v'] = v + n
        return v

    def put(lcn, b):
        for i in range(0, len(b), CL):
            disk[lcn + i // CL] = b[i : i + CL].ljust(CL, b'\0')

    PG = P * CL

    def row(k, v, flags=0):
        ko = 16
        vo = 16 + (len(k) + 7) // 8 * 8
        b = struct.pack('<IHHHHI', 0, ko, len(k), flags, vo, len(v)) + k
        b = b.ljust(vo, b'\0') + v
        b = b.ljust((len(b) + 7) // 8 * 8, b'\0')
        return struct.pack('<I', len(b)) + b[4:]

    def node(rows, level, flags, room=None):
        body = b''
        off = []
        order = list(range(len(rows)))
        R.shuffle(order)
        pos = {}
        for i in order:
            pos[i] = 40 + len(body)
            body += rows[i]
        idx = b''.join(struct.pack('<HH', pos[i], 0xFFFF) for i in range(len(rows)))
        end = 40 + len(body)
        size = room or end + len(idx)
        start = size - len(idx)
        return (struct.pack('<IIIBBHIIQII', 40, end, start - end, level, flags, 0, start, len(rows), 0, size, 0) + body).ljust(
            start, b'\0'
        ) + idx

    def page(rows, level, oid, root, isreal):
        n = 0
        first = realnext[0] if isreal else alloc(P)
        if isreal:
            realnext[0] += P
        lc = [first + i if i < P else 0 for i in range(4)]
        head = b'MSB+' + struct.pack('<IIIQQ', 2, 0, 0x1234, 7, 7) + struct.pack('<4Q', *lc) + struct.pack('<QQ', 0, oid)
        d = struct.pack('<IHHIIIHHQQ', 40, 40, 0, 0, 0x100, 0x100, 2, 0, 0, len(rows)) if root else struct.pack('<I', 8).ljust(8, b'\0')
        b = head + d + node(rows, level, 2 if root else 0, PG - 80 - len(d))
        assert len(b) == PG, (len(b), PG)
        for i in range(P):
            put(lc[i] if isreal else real(lc[i]), b[i * CL : i * CL + CL])
        if sha:
            return struct.pack('<4Q', *lc) + struct.pack('<HBBI', 0, 4, 8, 32) + hashlib.sha256(b).digest()
        return struct.pack('<4Q', *lc) + struct.pack('<HBBI', 0, 2, 8, 8) + struct.pack('<Q', crc64(b))

    def tree(items, oid, isreal=False):
        items = sorted(items)
        level = 0
        rows = [row(*x) for x in items]
        keys = [x[0] for x in items]
        while True:
            groups = []
            cur = []
            size = 0
            for k, r in zip(keys, rows):
                if size + len(r) + 4 > PG - 400 and cur:
                    groups.append(cur)
                    cur = []
                    size = 0
                cur.append((k, r))
                size += len(r) + 4
            groups.append(cur)
            if len(groups) == 1:
                return page([r for _, r in cur], level, oid, True, isreal)
            rf = [(g[-1][0], page([r for _, r in g], level, oid, False, isreal)) for g in groups]
            rows = [row(k, v) for k, v in rf]
            keys = [k for k, _ in rf]
            level += 1

    def versions():
        """A file changed after each of its two snapshots: its contents, then { version: places }. Each version only lists what it wrote."""
        new = lambda: R.randbytes(CL)
        first = [new() for _ in range(12)]
        second = {3: new(), 4: new(), 9: new()}
        third = {4: new(), 5: new(), 12: new()}
        blocks = first + [b'\0' * CL] * 3
        for m in (second, third):
            for k, b in m.items():
                blocks[k] = b
        # Emptied, then reserved without being written, since the last snapshot; the end belongs to no version.
        blocks[7] = blocks[9] = b'\0' * CL
        places = {}
        for name, m in ((0x1001, dict(enumerate(first))), (0x1002, second), (0x1000, third)):
            l = []
            for k in sorted(m):
                v = alloc(1)
                put(real(v), m[k])
                if l and l[-1][0] + l[-1][3] == v and l[-1][2] + l[-1][3] == k:
                    l[-1] = l[-1][:3] + (l[-1][3] + 1,)
                else:
                    l.append((v, 0x50, k, 1))
            places[name] = l
        stale = alloc(1)
        put(real(stale), b'\xee' * CL)
        places[0x1000] += [(0, 0x60, 7, 1), (stale, 0x40, 9, 1)]
        places[0x1000].sort(key=lambda x: x[2])
        return b''.join(blocks)[: 14 * CL + 77], places

    def exts(data, pieces, hole=False):
        n = (len(data) + CL - 1) // CL
        out = []
        vcn = 0
        cuts = sorted(set([0, n] + [R.randrange(1, n) for _ in range(pieces - 1)])) if n > 1 else [0, n]
        for a, b in zip(cuts, cuts[1:]):
            v = alloc(b - a)
            alloc(R.randint(1, 3))
            put(real(v), data[a * CL : b * CL])
            out.append((v, 0x50, a, b - a))
        if hole:
            out = [(v, f, a + 10, k) for v, f, a, k in out] + [(0, 0x60, 0, 10), (alloc(4), 0x40, n + 10, 4)]
        return out

    def extnode(ex):
        rows = [struct.pack('<QHHQI', v, f, 24, a, n) for v, f, a, n in ex]
        if len(rows) <= 60:
            return node(rows, 0, 2)
        rf = []
        for i in range(0, len(rows), 50):
            g = rows[i : i + 50]
            b = page(g, 0, 0, False, False)
            rf.append(row(struct.pack('<Q', ex[i][2]), b))
        return node(rf, 1, 3)

    def record(kind, data, ordinal, links=1, target=None, pieces=1, hole=False, places=None, wrong=0, packed=False):
        attr = 0x20
        n = len(data)
        if target:
            attr |= 0x400
        si = struct.pack(
            '<QQQQIIQQQQQ', FT(1700000000), FT(1700000500), FT(1700000500), FT(1700000500), attr, 0, 0, n, (n + CL - 1) // CL * CL, 0, 0
        ) + struct.pack('<IIQQQI', 0, 0xA000001D if target else 0, ordinal, 0, 0, links)
        si = si + (b'' if old else b'\0' * 8)
        at = []
        if kind == 'in':
            v = struct.pack('<IIIIQQQQQHH', 0, 0x30 + n, 12, 0x30, 0, (n + 7) // 8 * 8, n, n, 0, 2, 0) + data
            at.append((struct.pack('<QIHH', len(v), 0x80000001, 0x80, 0), v))
        elif places:
            for name in sorted(places):
                size = n if name == 0x1000 else 12 * CL
                v = bytearray(0x88)
                struct.pack_into('<I', v, 0, 0x88)
                struct.pack_into('<QQ', v, 0x38, size, size)
                v = bytes(v) + extnode(places[name])
                at.append((struct.pack('<QIHHQ8xQ', len(v), 0x80000002, 0x80, 0xE, name, 0), v))
            # What the versions have in common, which is not one of them.
            at.append((struct.pack('<QIHHQ8xQ', 0x90, 0x80000002, 0x80, 0xE, 8, 0), struct.pack('<QQ', 0x88, 0x1003).ljust(0x90, b'\0')))
        else:
            ex = [((6 << shift) + 3, 0x50, 0, (n + CL - 1) // CL)] if packed else exts(data, pieces, hole)
            size = n + (10 * CL if hole else 0)
            v = bytearray(0x88)
            struct.pack_into('<I', v, 0, 0x88)
            q = 0x3C if old else 0x38
            struct.pack_into('<QQ', v, q, size, size)
            v = bytes(v) + extnode(ex)
            k = struct.pack('<QIH', len(v), 0x80, 0) if old else struct.pack('<QIHHQ8xQ', len(v), 0x80000002, 0x80, 0xE, 0x1000, 0)
            at.append((k, v))
        if target:
            t = target.encode()
            v = struct.pack('<IIIIHHI', 0, 0, 12, 0xA000001D, len(t) + 4, 0, 2) + t
            at.append((struct.pack('<QIHH', len(v), 0x80000001, 0xC0, 0), v))
        nd = node([row(*x) for x in sorted(at)], 0, 2)
        nodeat = (0x28 + len(si) + 7) // 8 * 8
        size = n + (10 * CL if hole else 0)
        b = struct.pack('<IHHIIIHHQQ', nodeat, 40, 0, 0, 0x1E0, 0x1E0, 2, 0, 0, len(at)) + si
        b = bytearray(b.ljust(nodeat, b'\0') + nd)
        # Next to a name, the size is only a copy, which may be an old one.
        struct.pack_into('<Q', b, 0x58, size + wrong)
        return bytes(b)

    objs = {}
    oid = [0x701]

    def index(ordinal, home, size, attr):
        return struct.pack(
            '<QQQQQQQQII', ordinal, home, FT(1700000000), FT(1700000500), FT(1700000500), FT(1700000500), size, size, attr, 0
        )

    def folder(d, me):
        rows = []
        o = 1
        for name, x in d.items():
            nm = name.encode('utf-16le')
            o += 1
            if isinstance(x, dict):
                c = oid[0]
                oid[0] += 1
                folder(x, c)
                rows.append((struct.pack('<HH', 0x30, 2) + nm, index(0, c, 0, 0x10000000)))
            else:
                kind, data, kw = x
                split = kw.pop('split', False)
                rec = record(kind, data, o, **kw)
                size = struct.unpack_from('<Q', rec, 0x58)[0]
                if split:
                    rows.append((struct.pack('<IIQQ', 0x80000040, 0, o, 0), rec))
                    rows.append((struct.pack('<HH', 0x30, 2) + nm, index(o, me, size, 0x20)))
                else:
                    rows.append((struct.pack('<HH', 0x30, 1) + nm, rec))
        objs[me] = tree(rows, me)

    small = 'ex' if old else 'in'
    B = lambda n: R.randbytes(n)
    root = {
        'petit.txt': (small, b'bonjour\n', {}),
        'f1': ('ex', B(5000), {}),
        'gros': ('ex', B(3000000 if P == 4 else 9000000), {'pieces': 8}),
        'morceaux': ('ex', B(CL * 400), {'pieces': 250}),
        'trou': ('ex', B(CL * 3 + 17), {'hole': True}),
        'lien': (small, b'', {'target': 'f1'}),
        'dur': ('ex', B(70001), {'split': True}),
        'vide': (small, b'', {}),
        'été': (small, b'accents', {}),
        'comprimé': ('ex', B(3 * CL), {'packed': True}),
        'taille1': ('ex', B(20001), {'wrong': 5000}),
        'taille2': ('ex', B(20002), {'wrong': -7000, 'split': True}),
        'dossier': {'sous': {'%04d' % i: (small, b'fichier %d' % i, {}) for i in range(700)}, 'x': ('ex', B(12345), {'pieces': 2})},
    }
    if not old:
        data, places = versions()
        root['versions'] = ('ex', data, {'places': places})
    folder(root, 0x600)
    objs[0x500] = tree([(struct.pack('<Q', 0x510), 'Essai ReFS'.encode('utf-16le'))], 0x500)
    rows = [(struct.pack('<QQ', 0, k), (struct.pack('<IIIIIIII', 2, 0, 0x18, 0x30, 80, 0, 0, 0) + v)) for k, v in objs.items()]
    ot = tree(rows, 2)
    used = set(disk)
    crow = [
        (
            struct.pack('<QQ', i, 1 << 32),
            struct.pack('<QQIIII', i, 1 << 32, 1, 0x2 if i == 6 else 0, CPC, 0).ljust(0x4C, b'\0')
            + struct.pack('<I', 1)
            + b'\0' * (64 if P == 4 and not sha else 128)
            + struct.pack('<QQ', p * CPC, CPC),
        )
        for i, p in phys.items()
    ]
    ct = tree(crow, 0xB, True)
    bm = []
    for s in range(0, total, CPC):
        m = bytearray(CPC // 8)
        for k in range(s, s + CPC):
            if k in disk or k < 200 or k >= total - 4:
                m[k - s >> 3] |= 1 << (k & 7)
        bm.append((struct.pack('<QQ', s, CPC), struct.pack('<QQHHBBH', s, CPC, 1, 1, 0x18, 2, 0) + bytes(m)))
    al = tree(bm, 0x21)
    # the pages of the allocator itself are not marked: enough for a trial
    rs = 104 if old else 80 if sha else 48

    def selfsum(b, o, n, lcn):
        b = bytearray(b)
        b[o : o + n] = b'\0' * n
        t, c, l = (1, struct.pack('<I', crc32c(b)), 4) if CL == 4096 else (2, struct.pack('<Q', crc64(b)), 8)
        b[o : o + 48] = (struct.pack('<4QHBBI', lcn, 0, 0, 0, 0, t, 8, l) + c).ljust(48, b'\0')
        return bytes(b)

    def chk(lcn, clock, roots):
        b = bytearray(CL)
        b[:4] = b'CHKP'
        struct.pack_into('<QQ', b, 0x20, lcn, 0)
        struct.pack_into('<HH', b, 0x54, 3, 4 if old else 14)
        so = 0xD0 if old else 0xE0
        struct.pack_into('<IIQQ', b, 0x58, so, rs, clock, clock)
        struct.pack_into('<II', b, 0x90, 13, 0)
        at = so + rs
        offs = [at + rs * i for i in range(13)]
        if old:
            struct.pack_into('<13I', b, 0x94, *offs)
        else:
            struct.pack_into('<I', b, 0x78, 0x282)
            struct.pack_into('<II', b, 0x94, 0xA8, 0x38)
            struct.pack_into('<13I', b, 0xA8, *offs)
        for o, r in zip(offs, roots):
            b[o : o + len(r)] = r
        return selfsum(b, so, rs, lcn)

    z = b'\0' * 48
    roots = [ot, al, z, z, z, ot, z, ct, ct, z, z, z, z]
    put(60, chk(60, 41, roots))
    put(61, chk(61, 40, [z] * 13))
    for l, g in ((0x1E, 1), (total - 2, 1), (total - 3, 2)):
        b = bytearray(CL)
        b[:4] = b'SUPB'
        struct.pack_into('<Q', b, 0x20, l)
        struct.pack_into('<QIIII', b, 0x68, g, 0xC0, 2, 0xD0, rs)
        struct.pack_into('<QQ', b, 0xC0, 60, 61)
        put(l, selfsum(b, 0xD0, rs, l))
    v = bytearray(512)
    v[3:7] = b'ReFS'
    v[16:20] = b'FSRS'
    struct.pack_into('<QII', v, 24, total * CL // 512, 512, CL // 512)
    v[40] = 3
    v[41] = 4 if old else 14
    struct.pack_into('<Q', v, 64, CPC * CL)
    put(0, bytes(v))
    with open(path, 'wb') as f:
        f.truncate(total * CL)
        for k, b in disk.items():
            f.seek(k * CL)
            f.write(b)

    def walk(d, p):
        for n, x in d.items():
            if isinstance(x, dict):
                walk(x, p + n + '/')
            elif n not in ('lien', 'comprimé'):
                data = x[1]
                if n == 'trou':
                    data = b'\0' * (10 * CL) + data
                refs.append((hashlib.md5(data).hexdigest(), p + n))

    walk(root, '/')


for n, c, o, h in (
    ('refs4k', 4096, False, False),
    ('refs64k', 65536, False, False),
    ('refs34', 4096, True, False),
    ('refssha', 4096, False, True),
    ('refssha64k', 65536, False, True),
):
    r = []
    build('%s/%s.img' % (sys.argv[1], n), c, o, r, h)
    open('%s/%s.md5' % (sys.argv[1], n), 'w').write(''.join('%s  %s\n' % x for x in sorted(r, key=lambda x: x[1])))

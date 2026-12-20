#!/usr/bin/env python3
"""Fabrique des images de CD de test : BIN/CUE (mode 1, mode 2, cuit) et Nero NRG (versions 1 et 2, écriture
en une fois ou piste par piste, deux sessions), avec des pistes audio. Contenu fictif.

Usage : gen_cd.py dossier session1.iso [session2.iso]
"""
import os, struct, sys

out, iso1 = sys.argv[1], sys.argv[2]
iso2 = sys.argv[3] if len(sys.argv) > 3 else None
SYNC = b'\x00' + b'\xff' * 10 + b'\x00'
data1 = open(iso1, 'rb').read()
nsec = len(data1) // 2048
os.makedirs(out, exist_ok=True)
audio = [os.urandom(2352 * 300), os.urandom(2352 * 225)]     # 4 s et 3 s


def bcd(v):
    return (v // 10) << 4 | (v % 10)


def msf(lba):
    a = lba + 150
    return bytes([bcd(a // 4500), bcd(a // 75 % 60), bcd(a % 75)])


def raw(data, lba0, mode):
    o = bytearray()
    for i in range(len(data) // 2048):
        d = data[i * 2048:(i + 1) * 2048]
        if mode == 1:
            o += SYNC + msf(lba0 + i) + b'\x01' + d + bytes(288)
        else:
            o += SYNC + msf(lba0 + i) + b'\x02' + b'\x00\x00\x08\x00' * 2 + d + bytes(280)
    return bytes(o)


def mmssff(f):
    return '%02d:%02d:%02d' % (f // 4500, f // 75 % 60, f % 75)


# ---------------------------------------------------------------- BIN/CUE
def cue(name, mode, ss):
    track = raw(data1, 0, 1 if 'MODE1' in mode else 2) if ss == 2352 else data1
    with open(os.path.join(out, name + '.bin'), 'wb') as f:
        f.write(track)
        pos = len(track) // ss
        lines = ['FILE "%s.bin" BINARY' % name, '  TRACK 01 %s' % mode, '    INDEX 01 00:00:00']
        for i, a in enumerate(audio):
            lines += ['  TRACK %02d AUDIO' % (i + 2), '    INDEX 00 ' + mmssff(pos), '    INDEX 01 ' + mmssff(pos + 150)]
            f.write(bytes(2352 * 150) + a)
            pos += 150 + len(a) // 2352
    open(os.path.join(out, name + '.cue'), 'w').write('\r\n'.join(lines) + '\r\n')


cue('cd_mode1', 'MODE1/2352', 2352)
cue('cd_mode2', 'MODE2/2352', 2352)
cue('cd_cuit', 'MODE1/2048', 2048)


# ---------------------------------------------------------------- NRG
def chunk(cid, body):
    return cid.encode() + struct.pack('>I', len(body)) + body


def nrg(name, version, sessions, tao=False):
    """sessions : liste de listes de pistes (données, mode, taille de secteur, LBA de INDEX 01, prégap en secteurs)."""
    f = bytearray()
    chunks = b''
    tno = 1
    for tracks in sessions:
        entries, cues = [], []
        first = tno
        for data, mode, ss, lba, pregap in tracks:
            i0 = len(f)
            f += bytes(ss * pregap)
            i1 = len(f)
            f += data
            end = len(f)
            entries.append((data, mode, ss, lba, pregap, i0, i1, end, tno))
            cues.append((tno, 0, lba - pregap, mode))
            cues.append((tno, 1, lba, mode))
            tno += 1
        lead = entries[-1][3] + len(entries[-1][0]) // entries[-1][2]
        if tao:
            body = b''
            for data, mode, ss, lba, pregap, i0, i1, end, t in entries:
                m = {2048: 0, 2352: 7 if mode == 'audio' else 6}[ss]
                if version == 2:
                    body += struct.pack('>QQIIQ', i1, end - i1, m, lba, 0)
                else:
                    body += struct.pack('>IIIII', i1, end - i1, m, lba, 0)
            chunks += chunk('ETN2' if version == 2 else 'ETNF', body)
        else:
            c = b''
            allc = [(0, 0, -150 if first == 1 else entries[0][3] - entries[0][4] - 150, 'data')] + cues + [(0xAA, 1, lead, 'data')]
            for t, idx, lba, mode in allc:
                ctl = 0x01 if mode == 'audio' else 0x41
                tb = 0xAA if t == 0xAA else bcd(t)
                if version == 2:
                    c += struct.pack('>BBBBi', ctl, tb, bcd(idx), 0, lba)
                else:
                    a = lba + 150
                    c += struct.pack('>BBBBBBBB', ctl, tb, bcd(idx), 0, 0, a // 4500, a // 75 % 60, a % 75)
            chunks += chunk('CUEX' if version == 2 else 'CUES', c)
            body = struct.pack('>I', 0) + bytes(13) + b'\x00' + struct.pack('>H', 0) + bytes([first, tno - 1])
            for data, mode, ss, lba, pregap, i0, i1, end, t in entries:
                m = 0x07 if mode == 'audio' else (0x00 if ss == 2048 else 0x05)
                body += bytes(12) + struct.pack('>HBBH', ss, m, 0, 0)
                body += struct.pack('>QQQ', i0, i1, end) if version == 2 else struct.pack('>III', i0, i1, end)
            body = struct.pack('>I', len(body)) + body[4:]
            chunks += chunk('DAOX' if version == 2 else 'DAOI', body)
        chunks += chunk('SINF', struct.pack('>I', len(tracks)))
    chunks += chunk('MTYP', struct.pack('>I', 1)) + chunk('END!', b'')
    off = len(f)
    f += chunks
    f += b'NER5' + struct.pack('>Q', off) if version == 2 else b'NERO' + struct.pack('>I', off)
    open(os.path.join(out, name + '.nrg'), 'wb').write(f)


end1 = nsec
a1, a2 = end1 + 150, end1 + 150 + len(audio[0]) // 2352 + 150
s1 = [(data1, 'data', 2048, 0, 150), (audio[0], 'audio', 2352, a1, 150), (audio[1], 'audio', 2352, a2, 150)]
nrg('nero_v2_dao', 2, [s1])
nrg('nero_v1_dao', 1, [s1])
nrg('nero_v2_brut', 2, [[(raw(data1, 0, 1), 'data', 2352, 0, 150)] + s1[1:]])
nrg('nero_v2_tao', 2, [s1], tao=True)
nrg('nero_v1_tao', 1, [s1], tao=True)
if iso2:
    data2 = open(iso2, 'rb').read()
    start2 = int(os.environ['START2'])
    # La seconde image commence elle-même au secteur start2 : on ne garde que sa partie propre.
    nrg("nero_v2_multisession", 2, [[(data1, "data", 2048, 0, 150)], [(data2, "data", 2048, start2, 150)]])
print('images écrites dans', out)

"""Liste de référence d'un VMFS lue par dissect.vmfs : ref_vmfs.py image [image2...]
Chaque ligne : chemin, type, taille, mode, uid, gid, mtime, cible, md5 (fichiers de 256 Mo au plus)."""
import gzip, hashlib, stat, sys
from dissect.vmfs import lvm, vmfs

fhs = [open(p, 'rb') for p in sys.argv[1:]]
import struct
fhs[0].seek(0x200000)
if struct.unpack('<I', fhs[0].read(4))[0] in (0x2fabf15e, 0x2fabf15f):
    vol = fhs[0]
else:
    vol = lvm.LVM(fhs).volumes[0].open()
fs = vmfs.VMFS(vol)

def walk(fd, path):
    for name, e in sorted(fd.listdir().items()):
        if name in ('.', '..'):
            continue
        c = e.fd
        p = path + '/' + name
        t = 'd' if c.is_dir() else 'l' if c.is_symlink() else 'r' if c.is_rdm() else '-'
        target, md5 = '', ''
        if t == 'l':
            target = c.link
        elif t == '-' and c.size <= 256 << 20:
            h = hashlib.md5()
            f = c.open()
            while True:
                b = f.read(1 << 20)
                if not b:
                    break
                h.update(b)
            md5 = h.hexdigest()
        print('\t'.join(map(str, [p, t, c.size, oct(c.metadata.mode & 0o7777), c.metadata.uid, c.metadata.gid, c.metadata.mtime, target, md5])))
        if t == 'd':
            walk(c, p)

walk(fs.root, '')

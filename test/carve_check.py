"""Compare les fichiers retrouvés par « recuperer » aux originaux : carve_check.py md5.txt dossier (md5.txt produit par md5sum)."""
import hashlib, os, sys
ref = {}
for l in open(sys.argv[1]):
    h, n = l.split(); ref[h] = n
got = {}
for root, _, files in os.walk(sys.argv[2]):
    for f in files:
        got[hashlib.md5(open(os.path.join(root, f), 'rb').read()).hexdigest()] = os.path.join(os.path.basename(root), f)
ok = [n for h, n in ref.items() if h in got]
print('retrouvés identiques : %d / %d' % (len(ok), len(ref)))
print('manquants :', sorted(n for h, n in ref.items() if h not in got))
print('autres fichiers trouvés :', sorted(v for h, v in got.items() if h not in ref))

#!/bin/sh
# Essais du déverrouillage BitLocker contre le lecteur indépendant dissect.fve.
# Usage : bitlocker.sh dossier_images dossier_fichiers
#   dossier_images   : les images d'essai tests/_data/bde du paquet source de dissect.fve, décompressées (gunzip),
#                      avec leurs deux fichiers .bek
#   dossier_fichiers : quelques fichiers quelconques, 4 Mo au plus en tout, rangés dans les volumes fabriqués
# Il faut : python3 avec dissect.fve et pycryptodome, ntfs-3g (mkntfs, ntfscp), sgdisk (paquet gdisk), java,
# et DiskImageExplorer.jar dans le dossier courant.
D="$1"
FILES="$2"
HERE=$(dirname "$0")
JAR="java -Ddiskimage.langue=fr -jar DiskImageExplorer.jar"
T=$(mktemp -d)
PW='password12!@'                                                   # mot de passe des images d'essai
REC=284867-596541-514998-422114-660297-261613-215424-199408         # clé de récupération de recovery_password.bin
REC_VISTA=517506-503998-044583-576191-587004-635965-501270-087802   # celle de vista.bin

# essai NOM MODE SECRET [options de DiskImage Explorer]
# Le volume déchiffré par DiskImage Explorer doit être, octet pour octet, celui que rend dissect.fve.
essai() {
    NOM="$1"; MODE="$2"; SECRET="$3"
    shift 3
    rm -f "$T/lu.img"
    $JAR image "$D/$NOM.bin" "$T/lu.img" --partition volume --sans-verification "$@" >"$T/journal.txt" 2>&1
    if [ -f "$T/lu.img" ]; then
        python3 "$HERE/bitlocker_ref.py" "$D/$NOM.bin" "$MODE" "$SECRET" "$T/lu.img"
    else
        echo "$NOM : IMAGE IMPOSSIBLE"
        tail -n 2 "$T/journal.txt"
    fi
    rm -f "$T/lu.img"
}

# refus DESCRIPTION image [options] : le volume doit rester verrouillé
refus() {
    DESC="$1"
    shift
    $JAR ls "$1" volume "$@" >"$T/journal.txt" 2>&1
    if grep -q "mot de passe ou cl" "$T/journal.txt"; then
        echo "$DESC : refusé"
    else
        echo "$DESC : ACCEPTE A TORT"
    fi
}

echo "== 1. volume déchiffré comparé à dissect.fve"
for N in aes_128 aes_256 aes_128_diffuser aes_256_diffuser aes-xts_128 aes-xts_256; do
    essai $N pw "$PW" --mot-de-passe "$PW"
done
essai recovery_password rec "$REC" --mot-de-passe "$REC"
essai vista rec "$REC_VISTA" --mot-de-passe "$REC_VISTA"
essai recovery_key bek "$D/recovery_key.bek" --cle-bek "$D/recovery_key.bek"
essai startup_key bek "$D/startup_key.bek" --cle-bek "$D/startup_key.bek"
essai suspended clear ""                          # protection suspendue : clé en clair, rien n'est demandé
essai decrypted none ""                           # volume déjà déchiffré par Windows
essai eow_partial pw "$PW" --mot-de-passe "$PW"   # chiffrement à la volée resté inachevé (Windows 10)
essai win7_partial clear ""                       # chiffrement interrompu sous Windows 7 (2,7 Go : quelques minutes)

echo "== 2. secrets refusés"
refus "mauvais mot de passe" "$D/aes_128.bin" --mot-de-passe mauvais
refus "clé de récupération d'un autre volume" "$D/recovery_password.bin" --mot-de-passe "$REC_VISTA"
refus "clé de récupération avec une faute de frappe" "$D/recovery_password.bin" --mot-de-passe "${REC%8}9"
refus "fichier .BEK d'un autre volume" "$D/startup_key.bin" --cle-bek "$D/recovery_key.bek"
refus "sans rien donner" "$D/aes_128.bin"
rm -f "$T/lu.img"
$JAR image "$D/aes_128.bin" "$T/lu.img" --partition volume --mot-de-passe mauvais >/dev/null 2>&1
[ -f "$T/lu.img" ] && echo "image avec un mauvais mot de passe : ECRITE A TORT" || echo "image avec un mauvais mot de passe : refusée"

echo "== 3. volumes NTFS complets, fabriqués avec les informations BitLocker des images d'essai"
(cd "$FILES" && md5sum -- * | cut -c1-32 | sort) >"$T/ref.txt"
for N in aes_128 aes_256 aes_128_diffuser aes_256_diffuser aes-xts_128 aes-xts_256; do
    rm -f "$T/ntfs.img" "$T/lu.img"
    truncate -s "$(stat -c %s "$D/$N.bin")" "$T/ntfs.img"
    mkntfs -F -Q -q -L Essai "$T/ntfs.img" >/dev/null 2>&1
    for F in "$FILES"/*; do ntfscp -q "$T/ntfs.img" "$F" "$(basename "$F")"; done
    python3 "$HERE/bitlocker_build.py" "$D/$N.bin" "$PW" "$T/ntfs.img" "$T/bl.img" "$T/attendu.img" >"$T/journal.txt"
    $JAR verifier "$T/bl.img" --md5 --mot-de-passe "$PW" 2>/dev/null | grep -E "^[0-9a-f]{32}  " | cut -c1-32 | sort >"$T/lu.txt"
    if cmp -s "$T/ref.txt" "$T/lu.txt"; then
        echo "$N : $(wc -l <"$T/lu.txt") fichiers identiques aux originaux"
    else
        echo "$N : FICHIERS DIFFERENTS ($(cat "$T/journal.txt"))"
    fi
    $JAR image "$T/bl.img" "$T/lu.img" --partition volume --sans-verification --mot-de-passe "$PW" >/dev/null 2>&1
    cmp -s "$T/lu.img" "$T/attendu.img" && echo "$N : volume déchiffré identique à l'attendu" || echo "$N : VOLUME DIFFERENT"
    python3 "$HERE/bitlocker_ref.py" "$T/bl.img" pw "$PW" "$T/lu.img"
done

echo "== 4. partition BitLocker dans un disque GPT, puis table de partitions effacée"
SECT=$(($(stat -c %s "$T/bl.img") / 512))
truncate -s $(((SECT + 4096) * 512)) "$T/disque.img"
sgdisk -o -n 1:2048:$((SECT + 2047)) -t 1:0700 "$T/disque.img" >/dev/null
dd if="$T/bl.img" of="$T/disque.img" bs=512 seek=2048 conv=notrunc 2>/dev/null
$JAR info "$T/disque.img" | grep -i bitlocker
$JAR verifier "$T/disque.img" --mot-de-passe "$PW" 2>&1 | tail -n 1
dd if=/dev/zero of="$T/disque.img" bs=512 count=34 conv=notrunc 2>/dev/null
dd if=/dev/zero of="$T/disque.img" bs=512 seek=$((SECT + 4096 - 33)) count=33 conv=notrunc 2>/dev/null
$JAR partitions "$T/disque.img" | grep perdue
$JAR verifier "$T/disque.img" --partitions-perdues --mot-de-passe "$PW" 2>&1 | tail -n 1

rm -rf "$T"

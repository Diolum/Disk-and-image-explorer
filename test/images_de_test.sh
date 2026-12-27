#!/bin/sh
# Fabrique le dossier images_de_test : de petits volumes pour essayer DiskImage Explorer.
# Usage : images_de_test.sh dossier_bde apfs_chiffre.bin dossier_fichiers donnees_brutes.bin dossier_de_sortie
#   dossier_bde        : images d'essai tests/_data/bde du paquet source de dissect.fve, décompressées, avec startup_key.bek
#   apfs_chiffre.bin   : volume d'essai « encrypted » de dissect.apfs, décompressé
#   dossier_fichiers   : une quinzaine de petits fichiers d'exemple (450 Ko en tout), dont ceux que la partie
#                        « fichiers effacés » supprime (photo.jpg, petit.jpg, image.png, image.bmp, anim.gif, notice.pdf,
#                        lineaire.pdf, rapport.docx, tableau.xlsx, musique.mp3, film.mp4, archive.zip)
#   donnees_brutes.bin : fichiers mis bout à bout sans système de fichiers (voir carve_check.py)
# À lancer en root sous Linux, depuis le dossier test : montages ntfs-3g et exfat par FUSE, losetup.
# Il faut aussi : python3 avec dissect.fve et pycryptodome, mtools, dosfstools, e2fsprogs, exfatprogs, gdisk, fdisk,
# qemu-utils, genisoimage.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
D=$(cd "$1" && pwd)
APFS=$(realpath "$2")
SRC=$(cd "$3" && pwd)
RAW=$(realpath "$4")
mkdir -p "$5"
OUT=$(cd "$5" && pwd)/images_de_test
T=$(mktemp -d)
PETIT="$HERE/bitlocker_petit.py"
PW='password12!@'
REC=284867-596541-514998-422114-660297-261613-215424-199408
rm -rf "$OUT"
mkdir -p "$OUT/bitlocker" "$OUT/apfs_chiffre" "$OUT/partitions_perdues" "$OUT/fichiers_effaces" "$OUT/formats" "$OUT/sco" "$T/mnt"

# Les fichiers d'exemple, rangés dans trois dossiers
A="$T/arbre"
mkdir -p "$A/documents" "$A/images" "$A/medias"
for F in "$SRC"/*; do
    case "$F" in
        *.jpg|*.png|*.bmp|*.gif) cp "$F" "$A/images/" ;;
        *.mp3|*.mp4) cp "$F" "$A/medias/" ;;
        *.zip) cp "$F" "$A/" ;;
        *) cp "$F" "$A/documents/" ;;
    esac
done
cd "$T"
ntfs() {    # taille étiquette sortie
    rm -f "$3"; truncate -s "$1" "$3"
    mkntfs -F -Q -q -L "$2" "$3" >/dev/null 2>&1
    ntfs-3g "$3" "$T/mnt"; cp -r "$A"/* "$T/mnt/"; fusermount -u "$T/mnt"; sync
}
exfat() {
    rm -f "$3"; truncate -s "$1" "$3"
    mkfs.exfat -L "$2" "$3" >/dev/null 2>&1
    L=$(losetup -f --show "$3")
    mount.exfat-fuse "$L" "$T/mnt" >/dev/null 2>&1; cp -r "$A"/* "$T/mnt/"; fusermount -u "$T/mnt"; sync; losetup -d "$L"
}
fat() {
    rm -f "$3"; truncate -s "$1" "$3"
    mkfs.fat -n "$2" "$3" >/dev/null
    mcopy -s -i "$3" "$A"/* ::
}
ext4() {
    rm -f "$3"
    mke2fs -q -t ext4 -L "$2" -d "$A" "$3" "$1" >/dev/null 2>&1
}

# ---- BitLocker : un même NTFS de 6 Mo, chiffré avec les informations de cinq images d'essai de dissect.fve
ntfs 6M "Essai BitLocker" "$T/clair.img"
B="$OUT/bitlocker"
python3 "$PETIT" "$D"/aes-xts_128.bin pw "$PW" "$T/clair.img" "$B/bitlocker_mot_de_passe.img" "$T/attendu.img"
python3 "$PETIT" "$D"/recovery_password.bin rec "$REC" "$T/clair.img" "$B/bitlocker_cle_de_recuperation.img"
python3 "$PETIT" "$D"/startup_key.bin bek "$D"/startup_key.bek "$T/clair.img" "$B/bitlocker_fichier_bek.img"
cp "$D"/startup_key.bek "$B/cle_de_demarrage.BEK"
python3 "$PETIT" "$D"/suspended.bin clear "" "$T/clair.img" "$B/bitlocker_suspendu.img"
python3 "$PETIT" "$D"/aes_256_diffuser.bin pw "$PW" "$T/clair.img" "$B/bitlocker_aes_cbc_diffuseur.img"

# ---- Disque GPT de 12 Mo : FAT12, BitLocker, ext4 ; puis le même, table de partitions effacée
fat 2M DONNEES "$T/p1.img"
ext4 2M linux "$T/p3.img"
G="$B/disque_gpt_bitlocker.img"
truncate -s 12M "$G"
sgdisk -o -n 1:2048:6143 -t 1:0700 -c 1:Donnees -n 2:6144:18431 -t 2:0700 -c 2:Chiffre -n 3:18432:22527 -t 3:8300 -c 3:Linux "$G" >/dev/null
dd if="$T/p1.img" of="$G" bs=512 seek=2048 conv=notrunc 2>/dev/null
dd if="$B/bitlocker_mot_de_passe.img" of="$G" bs=512 seek=6144 conv=notrunc 2>/dev/null
dd if="$T/p3.img" of="$G" bs=512 seek=18432 conv=notrunc 2>/dev/null
cp "$G" "$B/disque_gpt_bitlocker_table_effacee.img"
dd if=/dev/zero of="$B/disque_gpt_bitlocker_table_effacee.img" bs=512 count=34 conv=notrunc 2>/dev/null
dd if=/dev/zero of="$B/disque_gpt_bitlocker_table_effacee.img" bs=512 seek=$((24576 - 33)) count=33 conv=notrunc 2>/dev/null

# ---- APFS chiffré : volume d'essai de dissect.apfs
cp "$APFS" "$OUT/apfs_chiffre/apfs_chiffre.bin"

# ---- Partitions perdues : disque GPT de 13 Mo (FAT12, NTFS, ext4, exFAT)
P="$OUT/partitions_perdues"
ntfs 4M Windows "$T/p2.img"
exfat 3M ECHANGE "$T/p4.img"
truncate -s 13M "$P/disque.img"
sgdisk -o -n 1:2048:6143 -t 1:0700 -c 1:Donnees -n 2:6144:14335 -t 2:0700 -c 2:Windows -n 3:14336:18431 -t 3:8300 -c 3:Linux \
    -n 4:18432:24575 -t 4:0700 -c 4:Echange "$P/disque.img" >/dev/null
dd if="$T/p1.img" of="$P/disque.img" bs=512 seek=2048 conv=notrunc 2>/dev/null
dd if="$T/p2.img" of="$P/disque.img" bs=512 seek=6144 conv=notrunc 2>/dev/null
dd if="$T/p3.img" of="$P/disque.img" bs=512 seek=14336 conv=notrunc 2>/dev/null
dd if="$T/p4.img" of="$P/disque.img" bs=512 seek=18432 conv=notrunc 2>/dev/null
cp "$P/disque.img" "$P/table_effacee.img"
dd if=/dev/zero of="$P/table_effacee.img" bs=512 count=34 conv=notrunc 2>/dev/null
dd if=/dev/zero of="$P/table_effacee.img" bs=512 seek=$((26624 - 33)) count=33 conv=notrunc 2>/dev/null
cp "$P/table_effacee.img" "$P/amorces_detruites.img"
for S in 6144 18432; do             # début des partitions NTFS et exFAT : 4 secteurs effacés
    dd if=/dev/zero of="$P/amorces_detruites.img" bs=512 seek=$S count=4 conv=notrunc 2>/dev/null
done

# ---- Fichiers effacés : FAT16 de 8 Mo, douze fichiers supprimés ; et des données sans système de fichiers
F="$OUT/fichiers_effaces"
truncate -s 4M "$F/fat_fichiers_effaces.img"
mkfs.fat -n EFFACES "$F/fat_fichiers_effaces.img" >/dev/null
mcopy -i "$F/fat_fichiers_effaces.img" "$SRC"/* ::
for N in photo.jpg petit.jpg image.png image.bmp anim.gif notice.pdf lineaire.pdf rapport.docx tableau.xlsx musique.mp3 film.mp4 archive.zip; do
    mdel -i "$F/fat_fichiers_effaces.img" "::$N"
done
cp "$RAW" "$F/donnees_brutes.bin"

# ---- Formats : un disque MBR de 5 Mo (FAT12 et ext4) en disque virtuel, et un CD
X="$OUT/formats"
truncate -s 5M "$T/mbr.img"
printf '2048,4096,1\n6144,4096,83\n' | sfdisk -q "$T/mbr.img" >/dev/null
dd if="$T/p1.img" of="$T/mbr.img" bs=512 seek=2048 conv=notrunc 2>/dev/null
dd if="$T/p3.img" of="$T/mbr.img" bs=512 seek=6144 conv=notrunc 2>/dev/null
qemu-img convert -O vmdk "$T/mbr.img" "$X/disque.vmdk"
qemu-img convert -O vdi "$T/mbr.img" "$X/disque.vdi"
qemu-img convert -O vpc -o subformat=dynamic "$T/mbr.img" "$X/disque.vhd"
qemu-img convert -O vhdx -o block_size=1M "$T/mbr.img" "$X/disque.vhdx"
qemu-img convert -O qcow2 "$T/mbr.img" "$X/disque.qcow2"
genisoimage -quiet -J -R -V ESSAI -o "$X/cd.iso" "$A"

# ---- SCO : disques au contenu fictif fabriqués par gen.py
python3 "$HERE/gen.py" "$T" >/dev/null
cp "$T/demo_sco.img" "$OUT/sco/sco_disque.img"
cp "$T/demo_sco_grande_reserve.img" "$OUT/sco/sco_zone_reservee_5_cylindres.img"
cp "$T/demo_eafs_seul.img" "$OUT/sco/sco_division_eafs.img"

# ---- Les disques GPT sont compressés ; le programme les ouvre tels quels
gzip -9nf "$P/disque.img" "$P/table_effacee.img" "$P/amorces_detruites.img" "$G" "$B/disque_gpt_bitlocker_table_effacee.img"
rm -rf "$T"
du -sh "$OUT"

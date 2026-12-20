#!/bin/sh
# Fabrique les deux images d'essai de « Réparer le disque » (dossier images_de_test/reparation) :
#   disque_corrompu_test.img  disque GPT de 48 Mo, deux partitions ext4 (DATA, LINUX), dont les deux tables GPT
#                             et le secteur 0 sont effacés, et 16 secteurs de données mis à zéro dans DATA ;
#   disque_raw_test.img       disque MBR de 96 Mo, quatre partitions NTFS, exFAT, FAT32 et HFS+ (Mac OS étendu
#                             journalisé) dont le secteur d'amorce (l'en-tête du volume pour HFS+) est effacé :
#                             Windows les affiche en RAW.
# Il faut : sgdisk (gdisk), e2fsprogs, ntfs-3g, exfatprogs, dosfstools, mtools, hfsprogs. Pas besoin des droits root.
#
#   sh test/images_reparation.sh dossier_de_sortie
set -e
OUT=${1:-images_reparation}
mkdir -p "$OUT"
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
for i in 1 2 3 4 5 6; do head -c $((i * 37000)) /dev/urandom > "$T/fichier$i.bin"; done
printf 'Fichier de test de DiskImage Explorer.\n' > "$T/LISEZMOI.txt"

# ---- disque_corrompu_test.img
D="$OUT/disque_corrompu_test.img"
rm -f "$D"; truncate -s 48M "$D"
sgdisk -o -n 1:2048:43007 -c 1:DATA -t 1:8300 -n 2:43008:0 -c 2:LINUX -t 2:8300 "$D" >/dev/null
for p in 1 2; do
    S=$(sgdisk -i $p "$D" | awk '/First sector/{print $3}'); E=$(sgdisk -i $p "$D" | awk '/Last sector/{print $3}')
    truncate -s $(( (E - S + 1) * 512 )) "$T/p$p.img"
    mkfs.ext4 -q -F -L $( [ $p = 1 ] && echo DATA || echo LINUX ) "$T/p$p.img"
    for f in "$T"/fichier*.bin "$T/LISEZMOI.txt"; do debugfs -w -R "write $f $(basename "$f")" "$T/p$p.img" >/dev/null 2>&1; done
    dd if="$T/p$p.img" of="$D" bs=512 seek=$S conv=notrunc status=none
done
N=$(( $(stat -c %s "$D") / 512 ))
dd if=/dev/zero of="$D" bs=512 count=34 conv=notrunc status=none                      # MBR et GPT principale
dd if=/dev/zero of="$D" bs=512 seek=$((N - 33)) count=33 conv=notrunc status=none     # GPT de secours
dd if=/dev/zero of="$D" bs=512 seek=$((2048 + 16384)) count=16 conv=notrunc status=none   # 16 secteurs de DATA

# ---- disque_raw_test.img
R="$OUT/disque_raw_test.img"
rm -f "$R"; truncate -s 96M "$R"
# p1 NTFS 2048-43007, p2 exFAT 43008-79871, p3 FAT32 79872-153599, p4 HFS+ 153600-196607
printf 'label: dos\nstart=2048, size=40960, type=7\nstart=43008, size=36864, type=7\nstart=79872, size=73728, type=c\nstart=153600, size=43008, type=af\n' | sfdisk -q "$R"
mk() { truncate -s $(( $2 * 512 )) "$T/$1.img"; }
mk ntfs 40960;  mkntfs -q -F -f -L CLE_NTFS "$T/ntfs.img" >/dev/null
for f in "$T"/fichier*.bin "$T/LISEZMOI.txt"; do ntfscp -f "$T/ntfs.img" "$f" "$(basename "$f")" >/dev/null; done
mk exfat 36864; mkfs.exfat -L CLE_EXFAT "$T/exfat.img" >/dev/null
mk fat32 73728; mkfs.vfat -F 32 -n CLE_FAT32 "$T/fat32.img" >/dev/null
for f in "$T"/fichier*.bin "$T/LISEZMOI.txt"; do mcopy -i "$T/fat32.img" "$f" ::/ ; done
mk hfs 43008;   mkfs.hfsplus -J -v CLE_MAC "$T/hfs.img" >/dev/null
dd if="$T/ntfs.img"  of="$R" bs=512 seek=2048   conv=notrunc status=none
dd if="$T/exfat.img" of="$R" bs=512 seek=43008  conv=notrunc status=none
dd if="$T/fat32.img" of="$R" bs=512 seek=79872  conv=notrunc status=none
dd if="$T/hfs.img"   of="$R" bs=512 seek=153600 conv=notrunc status=none
# Secteurs d'amorce effacés (leurs copies de secours restent) ; pour HFS+, l'en-tête du volume (octet 1024).
for s in 2048 43008 79872; do dd if=/dev/zero of="$R" bs=512 seek=$s count=1 conv=notrunc status=none; done
dd if=/dev/zero of="$R" bs=512 seek=$((153600 + 2)) count=1 conv=notrunc status=none
echo "$D"
echo "$R"

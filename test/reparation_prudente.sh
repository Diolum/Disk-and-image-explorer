#!/bin/sh
# Vérifie que « Réparer le disque » n'écrit jamais par-dessus des données ou une table valable :
#   1. image GPT coupée avant la fin : la copie de secours de la table n'est pas écrite dans la partition coupée ;
#   2. disque MBR qui garde un vieux GPT à la fin (ancien partitionnement) : son MBR n'est pas remplacé ;
#   3. cinq partitions dont la dernière va jusqu'à la fin, table effacée : tout est relu à l'identique ;
#   4. secteur 0 effacé, GPT intact : seul ce secteur est réécrit.
# Usage : reparation_prudente.sh [chemin de DiskImageExplorer.jar]
# Il faut : java, e2fsprogs, sgdisk (paquet gdisk), python3. Aucun droit root.
JAR=${1:-DiskImageExplorer.jar}
export LC_ALL=C.UTF-8
D="java -Ddiskimage.langue=fr -jar $JAR"
T=$(mktemp -d)
BAD=0
dit() { if [ "$2" = 0 ]; then echo "  ok      $1"; else echo "  ERREUR  $1"; BAD=$((BAD + 1)); fi; }
repare() { $D reparer "$1" $2 --confirmer "$1" --sauvegarde "$T/secours.bin" >/dev/null 2>&1; rm -f "$T/secours.bin"; }

mkdir "$T/src"
for I in 1 2 3; do head -c $((I * 300000)) /dev/urandom > "$T/src/f$I.bin"; done
# cinq partitions ext4 de 8 Mo qui se suivent à partir de 1 Mo
truncate -s 1M "$T/cinq.img"
for I in 1 2 3 4 5; do
    rm -f "$T/p.img"; truncate -s 8M "$T/p.img"
    mke2fs -q -F -t ext4 -L "P$I" -d "$T/src" "$T/p.img" || exit 1
    cat "$T/p.img" >> "$T/cinq.img"
done
md5cinq() { tail -c +1048577 "$1" | head -c 41943040 | md5sum; }

cp "$T/cinq.img" "$T/gpt.img"; truncate -s 48M "$T/gpt.img"
sgdisk -a 1 -n 1:2048:+8M -n 2:0:+8M -n 3:0:+8M -n 4:0:+8M -n 5:0:+8M "$T/gpt.img" >/dev/null 2>&1

head -c 40000000 "$T/gpt.img" > "$T/coupee.img"; cp "$T/coupee.img" "$T/avant.img"
repare "$T/coupee.img"; cmp -s "$T/coupee.img" "$T/avant.img"; dit "image coupée : rien n'est écrasé" $?

cp "$T/gpt.img" "$T/mbr.img"
python3 -c '
import struct, sys
f = open(sys.argv[1], "r+b")
f.write(bytes(446) + struct.pack("<B3sB3sII", 0, bytes(3), 0x83, bytes(3), 2048, 16384) + bytes(48) + b"\x55\xaa" + bytes(33 * 512))
' "$T/mbr.img"
cp "$T/mbr.img" "$T/avant.img"
repare "$T/mbr.img"; cmp -s "$T/mbr.img" "$T/avant.img"; dit "vieux GPT à la fin d'un disque MBR : le MBR est gardé" $?

cp "$T/cinq.img" "$T/plein.img"
repare "$T/plein.img" --partitions-perdues
[ "$(md5cinq "$T/plein.img")" = "$(md5cinq "$T/cinq.img")" ]; dit "disque plein jusqu'à la fin : contenu intact" $?
[ "$($D info "$T/plein.img" 2>/dev/null | grep -c ' ext4 .* P[1-5] ')" = 5 ]; dit "disque plein jusqu'à la fin : cinq partitions dans la table" $?

cp "$T/gpt.img" "$T/zero.img"
dd if=/dev/zero of="$T/zero.img" bs=512 count=1 conv=notrunc 2>/dev/null
repare "$T/zero.img"
sgdisk -v "$T/zero.img" | grep -q "No problems found"; dit "secteur 0 effacé : table correcte" $?
cmp -s -i 512 "$T/zero.img" "$T/gpt.img"; dit "secteur 0 effacé : le reste du disque inchangé" $?
rm -rf "$T"
echo "Erreurs : $BAD"
[ $BAD = 0 ]

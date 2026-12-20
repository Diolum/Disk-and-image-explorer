#!/bin/sh
# Essai de la création d'image : copie une image dans chaque format, la reconvertit en image brute avec QEMU
# et la compare à la source, disque entier puis partition seule.
# Usage : image_formats.sh disque.img [partition]
# Il faut : qemu-img (paquet qemu-utils), java, DiskImageExplorer.jar dans le dossier courant.
set -e
SRC="$1"
PART="$2"
JAR="java -Ddiskimage.langue=fr -jar DiskImageExplorer.jar"
T=$(mktemp -d)
for F in vmdk vhd vdi img; do
    $JAR image "$SRC" "$T/disque.$F" | grep copi
    qemu-img convert -O raw "$T/disque.$F" "$T/retour.raw"
    cmp "$T/retour.raw" "$SRC" && echo "  $F : identique à la source"
    case $F in vmdk|vdi) qemu-img check "$T/disque.$F" | tail -1 ;; esac
done
if [ -n "$PART" ]; then
    $JAR image "$SRC" "$T/ref.img" --partition "$PART" | grep copi
    for F in vmdk vhd vdi; do
        $JAR image "$SRC" "$T/part.$F" --partition "$PART" | grep copi
        qemu-img convert -O raw "$T/part.$F" "$T/retour.raw"
        cmp "$T/retour.raw" "$T/ref.img" && echo "  partition en $F : identique"
    done
fi
echo "== sans l'espace libre : mêmes fichiers, mêmes empreintes"
$JAR image "$SRC" "$T/libre.vmdk" --sans-espace-libre | grep copi
$JAR verifier "$SRC" --md5 | sort > "$T/a.txt"
$JAR verifier "$T/libre.vmdk" --md5 | sort > "$T/b.txt"
cmp "$T/a.txt" "$T/b.txt" && echo "  fichiers identiques"
rm -rf "$T"

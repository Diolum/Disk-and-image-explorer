#!/bin/sh
# Essai de la recherche des partitions perdues : efface la table de partitions d'une image, puis le début de
# chaque partition, et vérifie que tout est retrouvé et relu sans erreur.
# Usage : partitions_perdues.sh disque_gpt.img   (image brute avec table GPT, partitions FAT32, NTFS, ext, exFAT)
# Il faut : sgdisk (paquet gdisk), java, DiskImageExplorer.jar dans le dossier courant.
set -e
SRC="$1"
JAR="java -Ddiskimage.langue=fr -jar DiskImageExplorer.jar"
T=$(mktemp -d)
SIZE=$(stat -c %s "$SRC")

echo "== 1. début du disque effacé : la table GPT de secours doit servir"
cp "$SRC" "$T/a.img"
dd if=/dev/zero of="$T/a.img" bs=1M count=1 conv=notrunc 2>/dev/null
$JAR info "$T/a.img" | grep -i "secours"

echo "== 2. les deux tables effacées : recherche rapide"
cp "$T/a.img" "$T/b.img"
dd if=/dev/zero of="$T/b.img" bs=512 seek=$((SIZE / 512 - 2048)) count=2048 conv=notrunc 2>/dev/null
$JAR partitions "$T/b.img"

echo "== 3. quatre premiers secteurs de chaque partition effacés (amorce, superbloc) : copies de secours"
cp "$T/b.img" "$T/c.img"
for START in $(sgdisk -p "$SRC" | awk '$1 ~ /^[0-9]+$/ { print $2 }'); do
    dd if=/dev/zero of="$T/c.img" bs=512 seek="$START" count=4 conv=notrunc 2>/dev/null
done
$JAR partitions "$T/c.img"
$JAR verifier "$T/c.img" --partitions-perdues | tail -1
echo "référence :"
$JAR verifier "$SRC" | tail -1
rm -rf "$T"

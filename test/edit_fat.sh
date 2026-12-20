#!/bin/bash
# Modifie une image FAT avec DiskImage Explorer puis la contrôle avec fsck.fat et mtools.
# À lancer depuis la racine des sources, après compilation dans build/. Fichiers à ajouter : $T/src.
# usage : edit_fat.sh bits sizeMB
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS; export LC_ALL=C.UTF-8
J="java -cp build -Dfile.encoding=UTF-8 -Ddiskimage.langue=fr fr.diolum.diskimage.Main"
b=$1; img=${T:-/tmp/et}/fat$b.img
rm -f $img; truncate -s ${2}M $img
mkfs.fat -F $b -n TEST$b $img >/dev/null
mmd -i $img ::EXIST; echo hello > ${T:-/tmp/et}/h.txt; mcopy -i $img ${T:-/tmp/et}/h.txt ::EXIST/OLD.TXT
$J ajouter $img volume / ${T:-/tmp/et}/src/* 2>&1 | tail -1
$J nouveau-dossier $img volume "/Nouveau dossier" 2>&1
$J renommer $img volume /petit.txt "Petit renommé.txt" 2>&1
$J renommer $img volume /EXIST/OLD.TXT new.txt 2>&1
$J supprimer $img volume "/Sous dossier/gros.bin" 2>&1
$J ajouter $img volume /EXIST ${T:-/tmp/et}/src/MAJ.C 2>&1 | tail -1
$J ajouter $img volume / ${T:-/tmp/et}/src/MAJ.C 2>&1 | tail -2
$J ajouter $img volume / ${T:-/tmp/et}/src/MAJ.C --remplacer 2>&1 | tail -2
echo "--- fsck"; fsck.fat -n -v $img 2>&1 | grep -iv "^checking\|^starting\|^reclaim\|cluster size\|sectors per\|logical sector\|media byte\|^ *[0-9]* bytes\|fat start\|data area\|root dir\|first data\|hidden\|volume id\|volume label\|^fsck.fat\|bytes per\|fats,\|^ *[0-9]* sectors" | head -20
rm -rf ${T:-/tmp/et}/out$b; mkdir ${T:-/tmp/et}/out$b; mcopy -s -i $img ::* ${T:-/tmp/et}/out$b/ 2>&1 | head -3
(cd ${T:-/tmp/et}/src; find . -type f | sort | while read f; do case "$f" in "./petit.txt"|"./Sous dossier/gros.bin") continue;; esac; cmp -s "$f" "${T:-/tmp/et}/out$b/$f" || echo "DIFF $f"; done)
cmp -s ${T:-/tmp/et}/src/petit.txt "${T:-/tmp/et}/out$b/Petit renommé.txt" || echo "DIFF renommé"
ls ${T:-/tmp/et}/out$b ${T:-/tmp/et}/out$b/EXIST; [ -e "${T:-/tmp/et}/out$b/Sous dossier/gros.bin" ] && echo "gros.bin pas supprimé"
mdir -i $img ::/ | head -20

#!/bin/bash
# Modifie une image ext avec DiskImage Explorer puis la contrôle avec e2fsck et debugfs.
# À lancer depuis la racine des sources, après compilation dans build/. Fichiers à ajouter : $T/src.
# usage : edit_ext.sh type sizeMB [mkfs options]
unset JAVA_TOOL_OPTIONS _JAVA_OPTIONS; export LC_ALL=C.UTF-8
J="java -cp build -Dfile.encoding=UTF-8 -Ddiskimage.langue=fr fr.diolum.diskimage.Main"
t=$1; s=$2; shift 2; img=${T:-/tmp/et}/$t.img
rm -f $img; truncate -s ${s}M $img
mkfs.$t -q -L TEST "$@" $img
mkdir -p ${T:-/tmp/et}/pre/old; echo hello > ${T:-/tmp/et}/pre/old/OLD.TXT; echo lien > ${T:-/tmp/et}/pre/cible; 
mkdir -p ${T:-/tmp/et}/pre/big; for i in $(seq 1 300); do echo $i > ${T:-/tmp/et}/pre/big/f$i; done
ln -sf cible ${T:-/tmp/et}/pre/lien; ln -f ${T:-/tmp/et}/pre/cible ${T:-/tmp/et}/pre/dur 2>/dev/null
debugfs -w -R "mkdir EXIST" $img >/dev/null 2>&1
for f in OLD.TXT; do debugfs -w -R "write ${T:-/tmp/et}/pre/old/$f EXIST/$f" $img >/dev/null 2>&1; done
debugfs -w -R "mkdir big" $img >/dev/null 2>&1
for i in $(seq 1 300); do echo "write ${T:-/tmp/et}/pre/big/f$i big/f$i"; done > ${T:-/tmp/et}/cmds; debugfs -w -f ${T:-/tmp/et}/cmds $img >/dev/null 2>&1
debugfs -w -R "symlink lien /cible" $img >/dev/null 2>&1
e2fsck -fn $img >/dev/null 2>&1 || echo "image de départ pas propre"
$J ajouter $img volume / ${T:-/tmp/et}/src/* 2>&1 | tail -1
$J nouveau-dossier $img volume "/Nouveau dossier" 2>&1
$J renommer $img volume /petit.txt "Petit renommé.txt" 2>&1
$J renommer $img volume /EXIST/OLD.TXT new.txt 2>&1
$J supprimer $img volume "/Sous dossier/gros.bin" 2>&1
$J supprimer $img volume "/lien" 2>&1
$J supprimer $img volume "/big" 2>&1
$J ajouter $img volume /EXIST ${T:-/tmp/et}/src/MAJ.C 2>&1 | tail -1
$J ajouter $img volume / ${T:-/tmp/et}/src/MAJ.C --remplacer 2>&1 | tail -1
echo "--- e2fsck"; e2fsck -fn $img 2>&1 | tail -4
rm -rf ${T:-/tmp/et}/out$t; mkdir ${T:-/tmp/et}/out$t; debugfs -R "rdump / ${T:-/tmp/et}/out$t" $img 2>&1 | grep -v "^debugfs" | head -3
(cd ${T:-/tmp/et}/src; find . -type f | sort | while read f; do case "$f" in "./petit.txt"|"./Sous dossier/gros.bin"|./.cache) continue;; esac; cmp -s "$f" "${T:-/tmp/et}/out$t/$f" || echo "DIFF $f"; done)
cmp -s ${T:-/tmp/et}/src/petit.txt "${T:-/tmp/et}/out$t/Petit renommé.txt" || echo "DIFF renommé"
ls ${T:-/tmp/et}/out$t ${T:-/tmp/et}/out$t/EXIST

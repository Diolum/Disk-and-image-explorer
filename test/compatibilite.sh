#!/bin/sh
# Essai des formats de disque virtuel anciens, des images compressées, des volumes LUKS, du diagnostic et des
# fichiers effacés rendus avec leur nom. Les fichiers relus sont comparés à ceux de l'image d'origine par leur MD5.
# Usage : compatibilite.sh [chemin de DiskImageExplorer.jar]
# Il faut : java, e2fsprogs, qemu-utils, mtools, dosfstools, gzip, bzip2, xz, zstd, zip. Aucun droit root.
JAR=${1:-DiskImageExplorer.jar}
export LC_ALL=C.UTF-8
D="java -Ddiskimage.langue=fr -jar $JAR"
T=$(mktemp -d)
BAD=0
dit() { if [ "$2" = 0 ]; then echo "  ok      $1"; else echo "  ERREUR  $1"; BAD=$((BAD + 1)); fi; }
empreintes() { $D verifier "$@" --md5 2>/dev/null | grep -E '^[0-9a-f]{32}' | sort; }

mkdir -p "$T/src/etc" "$T/src/usr" "$T/src/dossier"
echo 'PRETTY_NAME="Essai Linux 1.0"' > "$T/src/etc/os-release"
i=0
while [ $i -lt 40 ]; do
    head -c $((i * 7919 + 13)) /dev/urandom > "$T/src/dossier/fichier_$i.bin"
    i=$((i + 1))
done
truncate -s 64M "$T/a.img"
mke2fs -q -F -t ext4 -d "$T/src" "$T/a.img" || exit 1
empreintes "$T/a.img" > "$T/ref.txt"
[ "$(wc -l < "$T/ref.txt")" -ge 41 ]; dit "image d'origine : $(wc -l < "$T/ref.txt") fichiers" $?

echo "Disques virtuels"
for F in qcow qcow2 qed vhdx vmdk vdi vpc parallels; do
    qemu-img convert -O $F "$T/a.img" "$T/d.$F" 2>/dev/null || { echo "  (qemu-img n'écrit pas $F ici)"; continue; }
    empreintes "$T/d.$F" | cmp -s - "$T/ref.txt"; dit "$F" $?
done
qemu-img create -q -f qcow2 -F qcow2 -b "$T/d.qcow2" "$T/instantane.qcow2"
empreintes "$T/instantane.qcow2" | cmp -s - "$T/ref.txt"; dit "instantané qcow2" $?
qemu-img create -q -f vmdk -F vmdk -b "$T/d.vmdk" "$T/instantane.vmdk"
empreintes "$T/instantane.vmdk" | cmp -s - "$T/ref.txt"; dit "instantané vmdk" $?

echo "Images compressées"
gzip -k "$T/a.img"; bzip2 -k "$T/a.img"; xz -k -T0 "$T/a.img"; zstd -q "$T/a.img"; (cd "$T" && zip -q a.img.zip a.img)
for E in gz bz2 xz zst zip; do empreintes "$T/a.img.$E" | cmp -s - "$T/ref.txt"; dit "$E" $?; done
head -c 200000 "$T/a.img.xz" > "$T/coupe.img.xz"
$D info "$T/coupe.img.xz" >/dev/null 2>&1; [ $? != 0 ]; dit "fichier xz coupé : refusé" $?

echo "LUKS"
for M in xts:aes-256 xts:aes-128 cbc:aes-256; do
    qemu-img convert -O luks --object secret,id=s,data=essai123 -o key-secret=s,iter-time=100,cipher-mode=${M%%:*},cipher-alg=${M##*:} \
        "$T/a.img" "$T/luks.img"
    empreintes "$T/luks.img" --mot-de-passe essai123 | cmp -s - "$T/ref.txt"; dit "$M" $?
done
[ -z "$(empreintes "$T/luks.img" --mot-de-passe faux)" ]; dit "mauvais mot de passe : refusé" $?

echo "Diagnostic"
$D diagnostic "$T/a.img" | grep -q "Essai Linux 1.0"; dit "système installé reconnu" $?
head -c 40000000 "$T/a.img" > "$T/courte.img"
$D diagnostic "$T/courte.img" | grep -q "incomplète"; dit "image incomplète signalée" $?

echo "Fichiers effacés"
for B in 16 32; do
    truncate -s 80M "$T/f$B.img"
    mkfs.fat -F $B "$T/f$B.img" >/dev/null 2>&1
    mmd -i "$T/f$B.img" ::/dossier
    for N in 20 21 22 23; do mcopy -i "$T/f$B.img" "$T/src/dossier/fichier_$N.bin" "::/dossier/fichier numero $N.bin"; done
    mdel -i "$T/f$B.img" "::/dossier/fichier numero 21.bin" "::/dossier/fichier numero 22.bin"
    $D recuperer "$T/f$B.img" "$T/r$B" >/dev/null 2>&1
    for N in 21 22; do
        F=$(find "$T/r$B" -path "*dossier/fichier numero $N.bin")
        [ -n "$F" ] && cmp -s "$F" "$T/src/dossier/fichier_$N.bin"; dit "FAT$B : fichier numero $N.bin, nom, dossier et contenu" $?
    done
done
rm -rf "$T"
echo "Erreurs : $BAD"
[ $BAD = 0 ]

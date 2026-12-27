#!/bin/sh
# Essai des volumes répartis sur plusieurs disques : RAID md, LVM, Btrfs et ZFS, complets puis avec un disque absent.
# Le programme est comparé au noyau Linux, qui crée les volumes et donne l'empreinte de leurs fichiers.
#
#   1. disques_multiples.sh preparer dossier
#        crée six images de disque (creuses, 760 Mo chacune) : disque1.img à disque6.img. Il faut sfdisk.
#   2. disques_multiples.sh remplir /dev/vd > empreintes.txt
#        À LANCER DANS UNE MACHINE VIRTUELLE LINUX, jamais sur un ordinateur : les disques donnés sont effacés. Les six
#        images y sont branchées dans l'ordre et s'appellent ici /dev/vdb à /dev/vdg. Il faut root, mdadm, lvm2,
#        btrfs-progs, zfsutils-linux et e2fsprogs.
#   3. disques_multiples.sh verifier dossier empreintes.txt [chemin de DiskImageExplorer.jar]
#        relit tout avec le programme. Il faut java.
export LC_ALL=C.UTF-8

somme() { # dossier, nom : fichiers de tailles variées, puis leur empreinte commune
    i=0
    while [ $i -lt 30 ]; do
        head -c $((i * 30011 + 7)) /dev/urandom > "$1/f$i"
        i=$((i + 1))
    done
    head -c 6000000 /dev/urandom > "$1/fgros"
    sync
    echo "REF $2 $(cd "$1" && md5sum f* | sort -k2 | md5sum | cut -d' ' -f1)"
}

plusieurs() { # numéro de partition, nombre de disques
    for d in $(echo b c d e f g | cut -d' ' -f1-"$2"); do printf '%s ' "$P$d$1"; done
}

raid() { # nom, partition, nombre de disques, options de mdadm
    n=$1 k=$2 c=$3
    shift 3
    mdadm --create "/dev/$n" --run --assume-clean --raid-devices="$c" --homehost=essai --name="$n" "$@" $(plusieurs "$k" "$c") >&2
    mkfs.ext4 -q -F "/dev/$n" && mount "/dev/$n" "$M" && somme "$M" "$n" && umount "$M"
    mdadm --stop "/dev/$n" >&2
}

case $1 in
preparer)
    mkdir -p "$2" || exit 1
    for i in 1 2 3 4 5 6; do
        rm -f "$2/disque$i.img"
        truncate -s 760M "$2/disque$i.img"
        { echo "label: gpt"; for k in 1 2 3 4 5 6; do echo "size=125M"; done; } | sfdisk -q "$2/disque$i.img" || exit 1
    done
    ;;
remplir)
    P=$2
    for d in b c d e f g; do
        [ -b "$P$d" ] || { echo "$P$d n'existe pas : ce script attend six disques d'essai" >&2; exit 1; }
    done
    M=/tmp/essai_montage
    mkdir -p "$M"
    raid md101 1 4 --level=5 --chunk=64
    raid md102 2 5 --level=6 --chunk=64
    raid md103 3 4 --level=10 --layout=f2 --chunk=64
    pvcreate -ff -y $(plusieurs 4 6) >&2
    vgcreate groupe $(plusieurs 4 6) >&2
    lvcreate -y -n bandes -i3 -I64 -L 60M groupe >&2
    lvcreate -y -n r5 --type raid5 -i3 -I64 -L 60M --nosync groupe >&2
    for v in bandes r5; do
        mkfs.ext4 -q -F "/dev/mapper/groupe-$v" && mount "/dev/mapper/groupe-$v" "$M" && somme "$M" "groupe-$v" && umount "$M"
    done
    vgchange -an groupe >&2
    mkfs.btrfs -q -f -d raid1 -m raid1 $(plusieurs 5 3) >&2
    btrfs device scan >&2
    mount "${P}b5" "$M" && somme "$M" p5 && umount "$M"
    zpool create -f -o cachefile=none -O compression=lz4 -O mountpoint="$M" reserve raidz2 $(plusieurs 6 5) >&2
    somme "$M" reserve
    zpool export reserve
    ;;
verifier)
    JAR=${4:-DiskImageExplorer.jar}
    BAD=0
    relire() { # disque ouvert, volumes attendus, titre
        grep '^REF ' "$REFS" | while read -r x n h; do
            case " $2 " in *" $n "*) ;; *) continue ;; esac
            g=$(java -Ddiskimage.langue=fr -jar "$JAR" verifier "$1" "$n" --md5 2>/dev/null | grep -E '^[0-9a-f]{32}  /f[^/]*$' |
                sed 's#  /#  #' | sort -k2 | md5sum | cut -d' ' -f1)
            [ "$g" = "$h" ] && echo "  ok      $3 : $n" || echo "  ERREUR  $3 : $n"
        done
    }
    REFS=$3
    relire "$2/disque1.img" "md101 md102 md103 groupe-bandes groupe-r5 p5 reserve" "tous les disques" > "$2/bilan.txt"
    # Sans le deuxième disque, seul le volume en bandes, sans redondance, est perdu.
    mkdir -p "$2/absent"
    mv "$2/disque2.img" "$2/absent/"
    relire "$2/disque1.img" "md101 md102 md103 groupe-r5 p5 reserve" "un disque absent" >> "$2/bilan.txt"
    mv "$2/absent/disque2.img" "$2/"
    rmdir "$2/absent"
    cat "$2/bilan.txt"
    BAD=$(grep -c ERREUR "$2/bilan.txt")
    [ "$BAD" = 0 ] && echo "Tout est identique." || { echo "$BAD erreurs"; exit 1; }
    ;;
*)
    sed -n '2,15p' "$0"
    exit 1
    ;;
esac

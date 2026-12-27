# DiskImage Explorer

Explore, extrait et modifie le contenu des images de disque : disques virtuels, images brutes, images de CD et de DVD, et les disques branchés à l'ordinateur. Le programme est né pour lire les disques SCO OpenServer et lit aussi ceux de Windows, Linux, macOS, BSD et VMware ESXi.

Java 8 ou plus récent, sous Windows, macOS et Linux. Le programme tient en un seul fichier `.jar`, sans aucune bibliothèque extérieure. Interface en français ou en anglais ([English version](README.en.md)).

![Fenêtre principale](docs/capture_fr.png)

## Fonctions

- **Explorer et extraire** : partitions et dossiers à gauche, contenu à droite, aperçu des fichiers (texte, hexadécimal, images, sons ; PDF et vidéos ouverts dans le programme de l'ordinateur), extraction d'une sélection ou de tout le disque avec son arborescence.
- **Monter en lecture seule** : le disque ouvert apparaît dans le Finder ou dans l'Explorateur, quel que soit son système de fichiers, et les autres programmes ouvrent ses fichiers directement. Rien à installer : le programme sert les fichiers à l'ordinateur par NFS (macOS) ou WebDAV (Windows).
- **Formats d'image** : VMDK (Workstation et ESXi), OVA, VDI, VHD, VHDX, QCOW, QCOW2, QED, Parallels, DMG, sparseimage, sparsebundle, ASIF, E01, images Android « sparse », images brutes entières ou découpées, ISO, NRG, BIN/CUE. Les instantanés s'ouvrent avec leur disque parent, une image compressée (gz, xz, bz2, zst, zip) s'ouvre directement, et une image rangée dans le disque ouvert s'ouvre d'un double clic, sans l'extraire. Les images DMG, QCOW2 et VDI chiffrées s'ouvrent avec leur mot de passe.
- **Tables de partitions** : MBR, GPT, Apple, BSD, Sun, SGI, Amiga, Atari, LVM2, RAID logiciel Linux, disques dynamiques de Windows, conteneurs APFS, partition Unix de SCO et ses divisions.
- **Plusieurs disques à la fois** : RAID Linux 0, 1, 4, 5, 6 et 10, groupes LVM, volumes Btrfs, réserves ZFS (miroir, RAID-Z1 à Z3) et disques dynamiques de Windows. Les images des autres disques sont trouvées dans le même dossier ; un disque manquant est recalculé quand le RAID le permet.
- **Systèmes de fichiers** : HTFS et EAFS (SCO), FAT, exFAT, NTFS, ext2/3/4, HFS, HFS+ et HFSX (Mac OS étendu, journalisé ou non), APFS, UFS, XFS, Btrfs, ZFS, ReFS 3 (à confirmer sur un vrai volume), F2FS, JFS, ReiserFS, HPFS (OS/2), BeFS (BeOS, Haiku), QNX4 et QNX6, Minix, Amiga OFS et FFS, SquashFS, VMFS, ISO 9660, UDF. Les fichiers compressés par Windows (NTFS et « Compact OS ») et par macOS sont lus.
- **Disques de l'ordinateur** : lecture directe d'un disque, d'une clé USB ou d'une carte mémoire, même quand le système ne sait pas ouvrir ses partitions. En exploration, extraction et édition, un disque n'est jamais modifié ; seules y écrivent les fonctions Réparer et Écrire une image, à la demande et après confirmation. Un bouton démonte ou remonte un disque branché.
- **Volumes chiffrés** : BitLocker (mot de passe, clé de récupération de 48 chiffres, fichier `.BEK`), LUKS 1 et 2 (mot de passe ou fichier de clé, y compris avec un groupe LVM à l'intérieur) et APFS (mot de passe).
- **Diagnostic** : systèmes installés, partitions chiffrées ou abîmées, image incomplète, partitions perdues et nombre de fichiers effacés récupérables, avec un bouton vers la fonction qui convient à chaque cas.
- **Récupération** : fichiers effacés avec leur nom, leur dossier et leur date sur NTFS, FAT, exFAT, ext3 et ext4, puis recherche par contenu dans les zones libres ; recherche des partitions perdues quand la table de partitions est effacée ou endommagée ; versions précédentes gardées par Windows (points de restauration).
- **Disque en mauvais état** : copie des parties saines d'abord, puis des zones abîmées de plus en plus finement. La copie s'arrête et se reprend, avec un fichier de suivi au format de GNU ddrescue.
- **Comparer, chercher, contrôler** : fichiers ajoutés, supprimés ou modifiés entre deux disques ; recherche d'un texte ou d'octets dans les fichiers ou le disque brut ; place occupée et fichiers en double ; tri des fichiers intacts et abîmés.
- **Réparer un disque ou une image** : réécriture de la table de partitions (MBR, GPT) et des secteurs d'amorce depuis leurs copies de secours, reconstruction d'une table effacée à partir des partitions retrouvées, et vérification du système de fichiers (fsck). Une partition affichée en RAW par Windows (NTFS, exFAT, FAT32) ou un volume Mac OS étendu à l'en-tête détruit est repéré dès l'ouverture et lu par sa copie de secours. Fonctionne sur un disque de l'ordinateur comme sur une image faite d'un disque abîmé (résultat écrit dans l'image ou dans une nouvelle image). Écriture irréversible, protégée par le démontage des partitions, une image de secours et une confirmation.
- **Images** : copie d'un disque ou d'une partition dans un fichier VMDK, VHD, VDI, QCOW2, VHDX, E01, IMG, IMG.GZ ou en morceaux de 4 Go, conversion d'un format à un autre.
- **Écrire une image sur un disque** : clé USB, carte mémoire ou disque externe, avec relecture. Le disque est effacé : le programme refuse le disque du système et demande de taper le nom du disque.
- **Agrandir un disque virtuel** : un disque VDI, VMDK, VHD ou IMG trop petit est recopié en plus grand dans une nouvelle image (l'original n'est pas modifié), avec sa dernière partition agrandie jusqu'à la nouvelle fin et son système de fichiers ext2/3/4 ou NTFS agrandi par le programme lui-même, sans outil extérieur, et la copie de secours GPT déplacée.
- **Modification** : ajout, renommage et suppression de fichiers dans les partitions FAT et ext. L'image n'est touchée qu'à l'enregistrement.

Le mode d'emploi complet est dans [dist/LISEZMOI.txt](dist/LISEZMOI.txt).

## Histoire du projet

Tout est parti du BMW DIS, le logiciel de diagnostic des ateliers BMW. Il est installé sur un système SCO OpenServer (un UNIX), sur le disque dur de la station de diagnostic. J'ai fait une image de ce disque réel, mais les outils courants ne savaient pas lire son système de fichiers. Je voulais explorer ce disque, en extraire les fichiers et comprendre comment le DIS fonctionne. Le programme s'appelait alors SCO Disk Explorer et ne lisait que les systèmes de fichiers HTFS et EAFS de SCO.

Une fois ce disque lisible, j'ai ajouté la lecture d'autres formats d'image, puis la récupération des fichiers effacés et la lecture de presque tous les types de partitions et de systèmes de fichiers. Sont venues ensuite la recherche des partitions perdues et la réparation des tables de partitions, la lecture directe des disques branchés à l'ordinateur, le déverrouillage des volumes BitLocker et des volumes Mac chiffrés (FileVault), la création d'images de disque et la conversion d'un format à l'autre, et bien d'autres fonctions au fil des besoins. Le programme est devenu DiskImage Explorer.

L'outil n'est pas parfait, mais il fait des choses que des logiciels vendus quelques dizaines d'euros ne savaient pas faire. C'est pourquoi je le publie en open source, pour qui voudra s'en servir ou l'améliorer : les signalements de bugs et les propositions de modification sont les bienvenus.

## Lancer le programme

Le programme prêt à l'emploi est dans l'archive [release/DiskImageExplorer_V1.0.zip](release/DiskImageExplorer_V1.0.zip), à décompresser. Le dossier [release/DiskImageExplorer](release/DiskImageExplorer) contient les mêmes fichiers, mais sous macOS `Lancer.command` ne s'ouvre d'un double clic que s'il vient de l'archive.

Pour le lancer : `Lancer.bat` sous Windows, `Lancer.command` sous macOS, ou sur tous les systèmes :

```
java -jar DiskImageExplorer.jar
```

Si Java manque, les lanceurs donnent la commande qui l'installe. Sous Linux seulement, le programme signale au démarrage les programmes du système qui lui manquent pour lire les disques de l'ordinateur (pkexec) et pour vérifier les systèmes de fichiers dans « Réparer le disque » (outils fsck), avec la commande `apt`, `dnf`, `pacman` ou `zypper` qui les installe.

Quelques commandes sans la fenêtre :

```
java -jar DiskImageExplorer.jar info disque.vmdk
java -jar DiskImageExplorer.jar diagnostic disque.vmdk
java -jar DiskImageExplorer.jar monter disque.vmdk
java -jar DiskImageExplorer.jar ls disque.vmdk root /etc
java -jar DiskImageExplorer.jar extraire disque.vmdk dossier_de_sortie
java -jar DiskImageExplorer.jar partitions cle.img --approfondi
java -jar DiskImageExplorer.jar image /dev/rdisk2 cle.vmdk
java -jar DiskImageExplorer.jar sauver /dev/rdisk2 vieux_disque.img
java -jar DiskImageExplorer.jar info nas1.img --avec nas2.img --avec nas3.img
java -jar DiskImageExplorer.jar comparer avant.vdi apres.vdi --sortie changements.csv
java -jar DiskImageExplorer.jar verifier volume.img --mot-de-passe MOTDEPASSE
java -jar DiskImageExplorer.jar reparer /dev/rdisk2 --partitions-perdues
```

## Langue

Le programme démarre en français sur un système réglé en français, en anglais sinon. Le menu Options, Langue / Language, permet de choisir ; l'option `--langue en` ou `--langue fr` fait de même en ligne de commande. Les commandes et les options s'écrivent en français ou en anglais.

Les textes des sources sont en français. La traduction anglaise est le fichier [src/fr/diolum/diskimage/lang_en.txt](src/fr/diolum/diskimage/lang_en.txt). Un fichier `lang_xx.txt` posé à côté du `.jar` ajoute une langue ou corrige une traduction.

## Images d'essai

Le dossier [images_de_test](images_de_test) contient de petits volumes pour essayer chaque fonction sans disque réel : volumes BitLocker et APFS chiffrés avec leurs mots de passe, disques dont la table de partitions est effacée, volume aux fichiers supprimés, disques SCO au contenu fictif, un même disque dans chaque format de disque virtuel, un RAID 5 en trois disques, une réserve ZFS, une image chiffrée, des disques OS/2, BeOS et QNX, et des fichiers abîmés à contrôler. Son fichier `LISEZMOI.txt` donne les mots de passe et le résultat attendu.

## Compiler

Il faut un JDK 8 ou plus récent, et rien d'autre.

```
sh build.sh       (macOS, Linux)
build.bat         (Windows)
```

Le script compile pour Java 8 et prépare `release/DiskImageExplorer`. Le rôle de chaque fichier source est décrit dans [docs/SOURCES.txt](docs/SOURCES.txt).

## Essais

Le dossier `test` contient les scripts qui fabriquent des images et comparent ce que lit le programme à des lecteurs indépendants (dissect, pycdlib, qemu-img, fsck). Chaque script indique en tête ce qu'il lui faut.

## Organisation du dépôt

```
src/              sources Java (paquet fr.diolum.diskimage) et traduction anglaise
dist/             fichiers livrés avec le .jar : lanceurs, LISEZMOI.txt, README.txt
release/          programme compilé et son archive ZIP
images_de_test/   petits volumes pour essayer le programme
docs/             notes sur les sources, captures
test/             scripts et programmes d'essai
build.sh          compilation (build.bat sous Windows)
LICENSE           licence GNU GPL version 3
```

## Licence

DiskImage Explorer est un logiciel libre, publié sous licence GNU GPL version 3 : chacun peut l'utiliser, l'étudier, le modifier et le redistribuer, à condition que les versions modifiées restent sous la même licence, avec leurs sources. Le texte complet est dans le fichier [LICENSE](LICENSE).

Copyright (C) 2026 diolum.fr

## Composants tiers

Le programme n'inclut aucun composant tiers. Les images d'essai chiffrées viennent des jeux d'essai des projets dissect (AGPL-3.0-or-later). Voir [NOTICE.md](NOTICE.md).

Site : [diolum.fr](https://diolum.fr)

# Composants tiers / Third-party components

## Dans le programme / In the program

Le programme n'inclut aucun composant tiers : toutes ses classes sont écrites pour lui. Il est publié sous licence GNU GPL version 3 (fichier `LICENSE`).
The program includes no third-party component: all its classes were written for it. It is released under the GNU GPL version 3 (`LICENSE` file).

## Dans les images d'essai / In the test images

Les informations BitLocker des volumes du dossier `images_de_test/bitlocker`, le fichier `cle_de_demarrage.BEK` et le volume `images_de_test/apfs_chiffre/apfs_chiffre.bin` viennent des jeux d'essai des projets [dissect.fve](https://github.com/fox-it/dissect.fve) et [dissect.apfs](https://github.com/fox-it/dissect.apfs) (Fox-IT, groupe NCC), publiés sous licence AGPL-3.0-or-later. Le texte de la licence est dans `images_de_test/licences/`.

Les scripts du dossier `test` qui comparent les lectures du programme à celles de dissect, pycdlib ou qemu-img utilisent ces outils sans les inclure.

# DiskImage Explorer

Browses, extracts and edits the contents of disk images: virtual disks, raw images, CD and DVD images, and the disks connected to the computer. The program was first written to read SCO OpenServer disks and also reads Windows, Linux, macOS, BSD and VMware ESXi disks.

Java 8 or later, on Windows, macOS and Linux. The program is a single `.jar` file, with no outside library. Interface in French or in English ([version française](README.md)).

![Main window](docs/capture_en.png)

## Features

- **Browse and extract**: partitions and folders on the left, contents on the right, file preview (text, hexadecimal, images, sounds; PDF and videos open in the computer's own program), extraction of a selection or of the whole disk with its tree.
- **Mount read-only**: the open disk appears in the Finder or in File Explorer, whatever its file system, and other programs open its files directly. Nothing to install: the program serves the files to the computer over NFS (macOS) or WebDAV (Windows).
- **Image formats**: VMDK (Workstation and ESXi), OVA, VDI, VHD, VHDX, QCOW, QCOW2, QED, Parallels, DMG, sparseimage, sparsebundle, ASIF, E01, Android sparse images, raw images (whole or split), ISO, NRG, BIN/CUE. Snapshots open with their parent disk, and a compressed image (gz, xz, bz2, zst, zip) opens directly.
- **Partition tables**: MBR, GPT, Apple, BSD, Sun, SGI, Amiga, Atari, LVM2 (linear, striped, mirrored, thin), Linux RAID 1, APFS containers, the SCO Unix partition and its divisions.
- **File systems**: HTFS and EAFS (SCO), FAT, exFAT, NTFS, ext2/3/4, HFS, HFS+ and HFSX (Mac OS Extended, journaled or not), APFS, UFS, XFS, Btrfs, F2FS, JFS, ReiserFS, Minix, Amiga OFS and FFS, SquashFS, VMFS, ISO 9660, UDF. Files compressed by Windows (NTFS and "Compact OS") and by macOS are read.
- **Disks of the computer**: direct reading of a disk, USB stick or memory card, even when the system cannot open its partitions. Exploring, extracting and editing never modify a disk; only the Repair function writes to it, on request and after confirmation.
- **Encrypted volumes**: BitLocker (password, 48-digit recovery key, `.BEK` file), LUKS 1 and 2 (password or key file, with an LVM group inside or not) and APFS (password).
- **Diagnostic**: installed systems, encrypted or damaged partitions, incomplete image, lost partitions and number of deleted files that can be recovered, with a button for the function that suits each case.
- **Recovery**: deleted files with their name, folder and date on NTFS, FAT and exFAT, then search by contents in the free areas; search for lost partitions when the partition table is erased or damaged.
- **Repair a disk or an image**: rewrite the partition table (MBR, GPT) and boot sectors from their backup copies, rebuild an erased table from the partitions that were found, and check the file system (fsck). A partition shown as RAW by Windows (NTFS, exFAT, FAT32) or a Mac OS Extended volume with a destroyed header is spotted as soon as the disk is opened and read through its backup copy. Works on a disk of the computer as well as on an image made from a damaged disk (result written into the image or into a new image). Irreversible writing, protected by unmounting the partitions, a backup image and a confirmation.
- **Imaging**: copy of a disk or a partition to a VMDK, VHD, VDI or IMG file, conversion from one format to another.
- **Enlarge a virtual disk**: a VDI, VMDK, VHD or IMG disk that is too small is copied into a larger new image (the original is not changed), with its last partition enlarged up to the new end, its ext2/3/4 or NTFS file system enlarged by the program itself without any outside tool, and the GPT backup copy moved.
- **Editing**: adding, renaming and deleting files in FAT and ext partitions. The image is only touched when changes are saved.

A summary in English is in [dist/README.txt](dist/README.txt); the complete manual is [dist/LISEZMOI.txt](dist/LISEZMOI.txt) (in French).

## Project history

It all started with BMW DIS, the diagnostic software of BMW workshops. It is installed on a SCO OpenServer system (a UNIX), on the hard disk of the diagnostic station. I made an image of that real disk, but the usual tools could not read its file system. I wanted to explore that disk, extract its files and understand how DIS works. The program was then called SCO Disk Explorer and only read the SCO HTFS and EAFS file systems.

Once that disk was readable, I added other image formats, then the recovery of deleted files and the reading of nearly every kind of partition and file system. Then came the search for lost partitions and the repair of partition tables, direct reading of the disks connected to the computer, unlocking BitLocker volumes and encrypted Mac volumes (FileVault), creating disk images and converting from one format to another, and many other features as the needs arose. The program became DiskImage Explorer.

The tool is not perfect, but it does things that software sold for a few dozen euros could not do. That is why I am publishing it as open source, for anyone who wants to use it or improve it: bug reports and proposed changes are welcome.

## Running the program

The ready-to-run program is in [release/DiskImageExplorer](release/DiskImageExplorer), and its archive is [release/DiskImageExplorer_V1.0.zip](release/DiskImageExplorer_V1.0.zip): `Lancer.bat` on Windows, `Lancer.command` on macOS, or on any system:

```
java -jar DiskImageExplorer.jar
```

When Java is missing, the launchers give the command that installs it. On Linux only, the program reports at start-up the system programs it lacks to read the computer's disks (pkexec) and to check file systems in "Repair the disk" (fsck tools), with the `apt`, `dnf`, `pacman` or `zypper` command that installs them.

A few commands without the window:

```
java -jar DiskImageExplorer.jar info disk.vmdk
java -jar DiskImageExplorer.jar diagnose disk.vmdk
java -jar DiskImageExplorer.jar mount disk.vmdk
java -jar DiskImageExplorer.jar ls disk.vmdk root /etc
java -jar DiskImageExplorer.jar extract disk.vmdk output_folder
java -jar DiskImageExplorer.jar partitions stick.img --deep
java -jar DiskImageExplorer.jar image /dev/rdisk2 stick.vmdk
java -jar DiskImageExplorer.jar verify volume.img --password PASSWORD
java -jar DiskImageExplorer.jar repair /dev/rdisk2 --lost-partitions
```

## Language

The program starts in French on a system set to French and in English otherwise. The Options menu, Langue / Language, lets you choose; the `--language en` or `--language fr` option does the same on the command line. Commands and options can be written in French or in English.

The texts in the sources are in French. The English translation is the file [src/fr/diolum/diskimage/lang_en.txt](src/fr/diolum/diskimage/lang_en.txt). A `lang_xx.txt` file placed next to the `.jar` adds a language or corrects a translation.

## Test images

The [images_de_test](images_de_test) folder holds small volumes to try each feature without a real disk: BitLocker and encrypted APFS volumes with their passwords, disks whose partition table is erased, a volume with deleted files, SCO disks with made-up contents, and the same disk in each virtual disk format. Its `LISEZMOI.txt` file gives the passwords and the expected result, with a summary in English at the end.

## Building

A JDK 8 or later is all that is needed.

```
./build.sh        (macOS, Linux)
build.bat         (Windows)
```

The script compiles for Java 8 and prepares `release/DiskImageExplorer`. The role of each source file is described in [docs/SOURCES.txt](docs/SOURCES.txt) (in French).

## Tests

The `test` folder holds the scripts that build images and compare what the program reads with independent readers (dissect, pycdlib, qemu-img, fsck). Each script states what it needs at the top.

## Repository layout

```
src/              Java sources (package fr.diolum.diskimage) and English translation
dist/             files shipped with the .jar: launchers, LISEZMOI.txt, README.txt
release/          compiled program and its ZIP archive
images_de_test/   small volumes to try the program
docs/             notes on the sources, screenshots
test/             test scripts and programs
build.sh          build script (build.bat on Windows)
LICENSE           GNU GPL version 3 license
```

## License

DiskImage Explorer is free software, released under the GNU GPL version 3: anyone may use, study, modify and redistribute it, provided that modified versions stay under the same license, with their sources. The full text is in the [LICENSE](LICENSE) file.

Copyright (C) 2026 diolum.fr

## Third-party components

The program includes no third-party component. The encrypted test images come from the test sets of the dissect projects (AGPL-3.0-or-later). See [NOTICE.md](NOTICE.md).

Website: [diolum.fr](https://diolum.fr)

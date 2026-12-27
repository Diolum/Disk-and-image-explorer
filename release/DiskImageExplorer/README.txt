DiskImage Explorer 1.0 (diolum.fr)
==================================

Browses, extracts and edits the contents of disk images: virtual disks (VMware,
VirtualBox, Hyper-V, QEMU, Parallels), Apple images (DMG, sparseimage,
sparsebundle, ASIF), forensic images (EnCase E01), raw images of a disk or a partition
(compressed or not), CD and DVD images, and the disks connected to the computer (internal disk,
external disk, USB stick, memory card). It was first written to read SCO
OpenServer disks (UNIX System V) and also reads disks from Windows, Linux, macOS,
BSD, Solaris, IRIX, Amiga and Atari machines and VMware ESXi servers.

It is also a recovery tool: disk diagnostic, deleted file search (with the original
names when possible), lost partition search (deleted
partition, erased or damaged partition table), copy of a disk or a partition to an
image file, copy of a failing disk, conversion of an image from one format to
another, unlocking of BitLocker, LUKS and encrypted APFS volumes. The Tools menu
compares two disks, searches inside files, shows what takes up the space, tells
intact files from damaged ones and combines the disks of a RAID.

By default the image is opened read-only. It is only modified if you turn on the
"Edit mode" switch and then save your changes. A disk of the computer is only written
to by "Repair the disk" and "Write this image to a disk", on request and after
confirmation.

Requires Java 8 or later. Windows, macOS and Linux. The program is a single file,
DiskImageExplorer.jar, with no library to install besides.

This file is a summary. The complete manual is LISEZMOI.txt (in French).


Starting the program
--------------------
Windows:    double-click Lancer.bat
macOS:      double-click Lancer.command
Everywhere: java -jar DiskImageExplorer.jar

When Java is missing, Lancer.bat and Lancer.command show the command that
installs it: winget on Windows, Homebrew on a Mac, the package manager on Linux
(apt, dnf, pacman, zypper).


Optional elements (Linux)
-------------------------
On Linux, two functions rely on programs of the system: reading the computer's
disks needs administrator rights (pkexec), and "Repair the disk" checks file
systems with their fsck tools (e2fsprogs, ntfs-3g, exfatprogs, dosfstools,
hfsprogs). At start-up, a window reports the missing ones with the command that
installs them, for instance "sudo apt install pkexec e2fsprogs ntfs-3g
exfatprogs dosfstools hfsprogs" on Debian or Ubuntu (limited to what is missing;
dnf, pacman or zypper elsewhere). "Copy the commands" puts it on the clipboard.
The box "Do not report these elements at start-up any more" stops the notice
(it comes back if another one goes missing); Help menu, "Optional elements"
shows the full state at any time; on the command line: tools.
Nothing is needed on a Mac (macOS has its own fsck tools). On Windows these tools
do not exist: "Repair the disk" puts tables and boot sectors back without
checking the files.


Language
--------
The program is in French or in English. It starts in French on a system set to
French and in English otherwise. To choose: Options menu, "Langue / Language";
the choice is kept and applies the next time the program starts. On the command
line: --language en or --language fr (or -Ddiskimage.langue=en).

A translation is a text file, lang_en.txt, stored in the .jar. A file with the
same name placed next to the .jar completes or corrects it, and a file
lang_xx.txt adds another language: pairs of lines in double quotes, the French
text then its translation. A text without a translation stays in French.


Image formats
-------------
Format                             Extension          Edited in place
---------------------------------  -----------------  ---------------
Raw image of a disk or partition   .img .raw .bin     yes
                                   .dd .ima
Split raw image                    .001 .002 ...      no (1)
VMware (sparse, split, flat)       .vmdk              yes
VMware compressed, ESX, OVA        .vmdk .ova         no (1)
VirtualBox                         .vdi               yes
Hyper-V, Virtual PC                .vhd               yes
Hyper-V                            .vhdx .avhdx       no (1)
QEMU                               .qcow2 .qcow .qed  no (1)
Parallels                          .hds in .hdd       no (1)
Apple disk image (UDIF)            .dmg               no (1)
Apple sparse image and bundle      .sparseimage       no (1)
                                   .sparsebundle
Apple ASIF image (macOS 26)        .asif              no (1)
Android sparse image               .img .simg         no (1)
Compressed image                   .gz .xz .bz2 .zst  no (1)
                                   .zip
EnCase / EWF                       .E01 .s01          no (1)
Disk of the computer                                  no (1)
CD or DVD image                    .iso .nrg          no
                                   .cue .bin

(1) "Save as a new image" writes the modified disk to a new .vmdk or .img file.

Snapshots (differencing disks) are opened with their parent disk, which must be
in the same folder. A compressed image is first unpacked to a temporary file,
deleted when it is closed.

Encrypted images: the password is asked for when the image is opened, and is not kept.
DMG (AES 128 and 256), QCOW2 (LUKS and the older AES encryption) and VDI images
encrypted by VirtualBox are read. With the older AES encryption of QCOW2, nothing tells
whether the password is right: a wrong one gives an unrecognized disk.

Image inside the image: when the open disk itself contains disk images (the virtual
machines of a PC, a backup...), double-clicking one opens it without extracting it. The
path at the top keeps the first disk: click its name to go back. An image opened this way
is read-only. On the command line: image::partition:/path/of/the_image.


Several disks at once: RAID, LVM, Btrfs, ZFS, dynamic disks
-----------------------------------------------------------
A RAID, an LVM group, a Btrfs volume, a ZFS pool or a dynamic volume of Windows can be
spread over several disks. The program recognizes them when one of the disks is opened. If
the images of the other disks are in the same folder, it adds them by itself, in the right
order, whatever their names. Otherwise it offers to choose them; Tools menu, "Combine
several disks" does the same at any time, with images or with disks connected to the
computer. Nothing is written to them.

Supported:
- Linux software RAID (md, also used by many NAS): linear, RAID 0, 1, 4, 5, 6 and 10;
- LVM: linear, striped, mirrored, RAID 1, 5, 6 and 10 volumes;
- Btrfs: single, dup, raid0, raid1, raid1c3, raid1c4, raid10, raid5 and raid6;
- ZFS: single disk, mirror, RAID-Z1, Z2 and Z3, pools made of several groups;
- dynamic disks of Windows: simple, spanned, striped, mirrored and RAID 5 volumes.

When a disk is missing (two for RAID 6 or RAID-Z2, three for RAID-Z3), what it held is
computed from the others and the files are read normally. When too many are missing, the
disk's information says how many are needed. On the command line, the disks of the same
folder are found automatically; add --with IMAGE for each one that is elsewhere.


Partition tables and file systems
---------------------------------
Partition tables: MBR (with extended partitions), GPT (the backup copy is used
when the primary one is damaged), Apple Partition Map, BSD disklabel, Sun and
Solaris VTOC, SGI, Amiga RDB, Atari AHDI, LVM2 logical volumes (linear, striped,
mirrored, RAID, thin with their snapshots), Linux software RAID, dynamic disks of
Windows (LDM), APFS containers, VMware ESXi volume manager, and the SCO Unix partition
(type 0x63) with its "divvy" divisions (boot, swap, root, u...).

File systems, read:    HTFS, EAFS, AFS, S51K (SCO), FAT12/16/32, ext2/3/4, NTFS,
                       exFAT, HFS, HFS+, HFSX (Mac OS extended), APFS, UFS1, UFS2, XFS, Btrfs,
                       ZFS, ReFS 3 (1), F2FS, JFS, ReiserFS 3, HPFS (OS/2), BeFS
                       (BeOS, Haiku), QNX4, QNX6, Minix 1 to 3, Amiga OFS and FFS,
                       SquashFS 4, cramfs, romfs, VMFS 5 and 6, ISO 9660 (Joliet,
                       Rock Ridge), UDF 1.02 to 2.60, CD audio tracks (as WAV).
File systems, edited:  FAT12, FAT16, FAT32, ext2, ext3, ext4.
Encrypted volumes:     BitLocker, LUKS 1 and 2, APFS (password or key).
Recognized, not read:  Linux swap, ReFS 1, EROFS, NILFS2.
(1) The ReFS reader was written from the documentation of the format. It was checked on
    volumes built for the test and on a few records of a real Windows 11 volume published
    with that documentation, but not yet on a whole volume made by Windows. Every page is
    checked against its checksum: when they disagree, the volume is refused rather than
    misread. A file that has snapshots is read in its present state; the contents of the
    snapshots are not offered.
NTFS files compressed by Windows are read, including "Compact OS" ones.


Using the window
----------------
Open an image with the Open button, the File menu, or by dropping the file onto
the window. The left side lists the partitions and their folders, the right side
the contents of the folder. A click on a file shows a preview (text, hexadecimal,
images; PDF, videos and sounds open in the computer's own program with the
"Open with the computer's player" button, WAV and AIFF play in the window); the
space bar opens Quick Look.

Extract            copies the selection, the displayed folder or the whole
                   partition to a folder of the computer.
Extract all        creates one folder per partition with the whole tree, and a
                   CSV list of the contents.
Disks              opens a disk connected to the computer. Reading requires
                   administrator rights; exploring, extracting and editing never
                   modify the disk. "Unmount" removes the chosen disk from the
                   Finder or File Explorer without ejecting it, and "Mount again"
                   brings it back. The system disk cannot be unmounted.
Create image       copies the disk, the open image or a single partition to a
                   VMDK, VHD, VDI, QCOW2 or VHDX file (empty areas are not
                   stored), an E01 or IMG.GZ file (compressed), a raw IMG file, or
                   raw pieces of 4 GB for a FAT32 destination. Also the way to
                   convert an image to another format. The image is read back to
                   verify it.
Mount              makes the open disk, or one of its partitions, appear in the
                   Finder or in File Explorer, read-only. See "Mounting a
                   disk" below.
Recover            Disk diagnostic: installed systems, encrypted or damaged
                   partitions, incomplete image, lost partitions, number of
                   deleted files that can be recovered, with a button for the
                   function that suits each point. It runs by itself when an
                   image is opened, and its window opens when nothing can be
                   read.
                   Deleted files: on NTFS, FAT, exFAT, ext3 and ext4, those that
                   are still described (in the journal for ext3 and ext4) come
                   back with their name, folder and date; the
                   others are recognized by their contents in the free areas
                   (images, documents, archives, programs, disk images, audio,
                   video).
                   Lost partitions, when a partition was deleted or the
                   partition table is erased or damaged.
Edit mode          in FAT and ext partitions: add files and folders, create a
                   folder, rename, delete. Changes are kept aside until "Save
                   changes"; keep a copy of the image before saving.
Repair             writes to the disk. See "Repairing a disk" below.


Tools menu
----------
None of these commands modifies the open disk. Those that give a list open a window of
their own, which can stay open beside the disk; the list can be saved as a CSV file.

Compare with another image      files added, deleted, changed, moved or renamed between
                                the open disk and another image, for one partition or for
                                the whole disk. The chosen files can be extracted from
                                both sides at once.
Search inside files             some text (in all common encodings, and inside Office
                                documents and ZIP archives) or a series of bytes
                                (4D 5A ?? 00), in the files or on the raw disk, deleted
                                files included.
Space used and duplicate files  the space taken by each folder, the biggest files, and
                                the files with identical contents.
Check the files                 tells intact files from damaged ones, mostly useful after
                                recovering deleted files: photos are decoded, archives,
                                Office documents and PDF decompressed, checksums computed
                                again. "Extract the list, sorted" copies the files to one
                                folder per result.
Windows previous versions       adds the past states of an NTFS disk kept by Windows with
                                its restore points to the list on the left, with their
                                date.
Combine several disks           see "Several disks at once" above.
Copy a failing disk             see below.
Write this image to a disk      see below. ERASES the chosen disk.


Copying a failing disk
----------------------
A disk with unreadable sectors, or one that hangs or disconnects, may stop for good at any
time. Tools menu, "Copy a failing disk" first gets everything that reads well, skipping
further and further as soon as a read fails; then what was skipped, starting from the end;
then the edges of the damaged areas and these areas sector by sector; and finally, if asked,
extra tries on the sectors that resist. The window shows the state of each area.

The copy can be stopped and resumed later, even after a power cut or an unplugged disk: its
progress is noted in a .map file next to the image. Choose the same disk and the same image
to go on. This file follows the format of GNU ddrescue, which can continue a copy started
here, and the other way round. The disk is never modified. Look for the files in the image
afterwards, so that the disk is no longer used.


Writing an image to a disk
--------------------------
Tools menu, "Write this image to a disk" copies the open image to a USB stick, a memory
card or an external disk, to boot from it or to put a backup back in place. Every format
that can be read will do.

WARNING. Everything on the chosen disk is erased, with no way back. Only external disks are
offered (a box shows the internal ones); the system disk, the disk that holds the image and
a disk that is too small are refused; the window shows what the disk now contains and offers
to keep a compressed image of it first; the name of the disk has to be typed (disk4, sdb,
PhysicalDrive2), then confirmed once more; and the program checks that it is still the same
disk just before writing. The partitions are unmounted, the image is written, then read back
and compared. Administrator rights are required.


Mounting a disk, read-only (macOS, Windows)
-------------------------------------------
The Mount button (or File, "Mount read-only") makes the open disk appear in the
Finder or in File Explorer like a USB stick: other programs open its files directly.
It works with every file system the program reads, unlocked encrypted volumes and
recovered files included. Mount the whole disk (one folder per partition) or a single
partition. Nothing can be written to it.

Nothing is installed. The program serves the files to this computer only (127.0.0.1)
and asks the system to connect with its own tools, so the disk stays mounted as long as
the program is open. To unmount it sooner: Mount button, "Unmount", or the eject button
of the Finder on a Mac.

macOS: mounted over NFS in the "DiskImage Explorer" folder of your home folder, without
an administrator password (over WebDAV in /Volumes if macOS refuses).

Windows: a drive letter (Z:, or the first free one before it) over WebDAV, with Windows'
WebClient service. The program gets that service started, or offers to do so as
administrator. Windows refuses files larger than 47.7 MB on such a drive; the program
offers to raise that limit to 4 GB, the maximum (use Extract for larger files). Windows
copies a file entirely before opening it. When the program runs as administrator, the
disk is opened by its network address, without a letter. Microsoft no longer develops
the WebClient service: it is still in Windows 11, but may go in a future version.

Linux: the program shows a dav:// address to give to the file manager.

Symbolic links stay inside the mounted disk. On Windows, a link to a file is shown as
that file, and links to folders are left out. Editing and mounting exclude each other.
Mounting was checked with the NFS client of the Linux kernel and with WebDAV clients,
not yet on a real Mac nor on a real Windows PC.


Repairing a disk
----------------
Once the list on the left shows the partitions you expect (if needed after
"Search for lost partitions" and after unlocking encrypted volumes), the Recover
button, then "Repair the disk" (also in the File menu), writes
back to the disk what the program reconstructed:

- the MBR or GPT partition table: the backup GPT copy at the end of the disk is
  written over the damaged primary table (or the reverse), and an erased table is
  rebuilt from the partitions that were found. The backup copy is not written when a
  partition reaches the end of the disk (incomplete image), and the MBR of a disk that
  keeps the remains of an old GPT is left alone;
- boot sectors and superblocks: the backup copy a file system keeps elsewhere
  (last sector for NTFS, internal copy for FAT32 and exFAT, a group's superblock
  for ext2/3/4, end of the volume for HFS+) is written over the destroyed original;
- the file system: the system's own check tool (e2fsck, fsck.fat, fsck.exfat,
  ntfsfix on Linux; fsck_msdos, fsck_exfat, fsck_hfs on macOS) fixes the
  allocation table, the folders and the counters of the chosen partition.

Important: an erased table, or a destroyed boot sector or superblock (apart from
the RAW case below), shows up among the repairs only after "Search for lost
partitions" (Recover menu), which adds the partitions it finds to the list on the
left. So run that search first, then "Repair the disk". Two cases are repaired
without that search: a damaged GPT table whose backup copy is intact, and a
partition that Windows shows as RAW (or a Mac volume with a destroyed header). When
nothing is offered on a damaged disk, it usually means the search must be run first.

Partition shown as RAW by Windows: when Windows Disk Management shows a partition as
"RAW" (and offers to format it), the partition is still in the table but its boot
sector is damaged. For NTFS, exFAT and FAT32 the program spots this as soon as the
disk is opened: it reads the partition through the backup boot sector (last sector
of the partition for NTFS, sectors 12 to 23 for exFAT, sector 6 for FAT32) and shows
it with the remark "RAW: backup boot sector". Its files can be read and extracted
normally, and "Repair the disk" offers right away to put the copy back in place. The
same goes for a "Mac OS Extended" volume (HFS+ or HFSX, journaled or not) whose
volume header is destroyed: its copy, 1 KB before the end of the volume, is read
instead (remark "backup volume header"). Do not format the partition as Windows
suggests: formatting overwrites the backup copy.
A RAW partition whose backup copy is damaged too cannot be repaired this way; its
files can still be recovered with "Search for deleted files".

WARNING. Writing to a disk is irreversible and can destroy data. Three safeguards
always apply: the disk's partitions are unmounted first; a backup image of every
sector that will be overwritten is saved before writing (the "restore" command
writes it back to undo, except a file-system check, which cannot be undone that
way); and you confirm by typing the disk's name. If possible, keep a full image of
the disk (Create image) before repairing. Writing requires administrator rights.

The same repair also applies to an image file made from a damaged disk, for
example an image created with Create image from a failing disk. The repaired
result is written into the image, or into a new image that leaves the original
untouched. The file-system check is offered only for a disk of the computer, not
for an image.


Enlarging a virtual disk
------------------------
File, "Enlarge virtual disk" gives more room to a virtual machine whose disk is
full. It works on the open image: VDI, VMDK, VHD, raw image, or any other format
that can be read (the result is then written as VMDK).

The original image is not changed: the enlarged disk is written to a new file, in
the same format. The added space takes no room in that file while it stays empty.
A snapshot opened with its parent disk gives a complete enlarged disk, without the
snapshot.

You give the new size. The space is added at the end of the disk, so the box "Also
enlarge partition" extends the last partition up to the new end:
- ext2, ext3, ext4: the partition and its file system are enlarged together, by
  the program itself, on a temporary copy of the partition: block groups are added
  in the new space and nothing that exists moves. The file system must have been
  unmounted cleanly. The group table only grows into the room mke2fs set aside for
  it (enough for about 1000 times the size with the usual settings); past that the
  file system stops there and the rest of the partition stays free. When the file
  system cannot be enlarged here, the partition still is, and resize2fs then has
  to be run inside the Linux virtual machine (sudo resize2fs followed by the
  partition name, possible while the system is running);
- NTFS: enlarged by the program itself, the way ntfsresize does it: the boot
  sector and its backup, the cluster bitmap ($Bitmap) and the bad cluster list
  ($BadClus) get the new size, nothing else moves. The volume is marked for
  checking, so Windows runs a quick chkdsk on its first start. Windows must have
  closed the volume cleanly, without hibernation or Fast Startup; otherwise leave
  the space free: in Windows, Disk Management, right-click the partition, "Extend
  Volume" enlarges the partition and NTFS together;
- other file systems (FAT, exFAT, HFS+, APFS, SCO...) and extended partitions:
  only the disk is enlarged. The added space stays free, and the virtual machine's
  system uses it with its own tools (enlarge the partition or create a new one).
An image without a partition table (a single ext or NTFS file system) has its file
system enlarged the same way.

With a GPT table, the backup copy of the table, kept at the end of the disk, is
moved to the new end, even when only the disk is enlarged. An MBR table is limited
to 2 TB; VMDK and VHD to 2040 GB.

Cannot be enlarged: a disk of the computer (make an image of it first), a CD or DVD
image, a disk whose primary GPT table is damaged (repair it first).

Afterwards, the virtual machine must use the new disk:
- VirtualBox: machine Settings, Storage, remove the old disk and add the new .vdi
  file. It has a new identifier, so both files can stay registered in VirtualBox;
- VMware: Settings, Hard Disk, remove the old disk, then Add, Hard Disk, "Use an
  existing virtual disk" and pick the new .vmdk.
Keep the old file until the machine starts correctly from the new one.


Encrypted volumes: BitLocker, LUKS and APFS
-------------------------------------------
An encrypted volume shows a padlock. Clicking it, or File, "Unlock an encrypted
volume", opens the prompt. Nothing typed is stored, and the disk stays encrypted.

BitLocker (Windows Vista to 11) is unlocked with:
- the volume password (data disk or USB stick protected by a password);
- the 48-digit recovery key. This is the case of the system disk of a PC, whose
  usual key stays in the TPM chip: the Windows account password does not work.
  The key is in the Microsoft account (https://aka.ms/myrecoverykey), on a
  printout, or with the administrator of the PC. The window shows the identifier
  of the expected key; a typing error is reported with the group to correct;
- a .BEK key file;
- nothing at all when protection is suspended or the volume is already decrypted.

An unlocked BitLocker volume is read-only. In "Create image", an unlocked
BitLocker partition is copied decrypted; a locked partition and the whole disk
are copied as they are, still encrypted.

LUKS (Linux), versions 1 and 2: one of its passwords, or a key file. The volume may
hold a file system or an LVM group (encrypted Ubuntu, Debian or Fedora
installations): its logical volumes then appear in the list. AES-XTS and AES-CBC,
PBKDF2 and Argon2 (which often needs 1 GB of memory). Read-only once unlocked.

APFS: the password of a user of the Mac, or the recovery key. The internal disk
of a Mac with a T2 chip or Apple Silicon can only be unlocked on that Mac.

Not supported: a BitLocker volume whose only key is in the TPM chip, smart cards
and certificates, LUKS volumes encrypted with Serpent, Twofish or Camellia, encrypted
ZFS datasets.


Command line
------------
French and English names of commands and options are both accepted.

  java -jar DiskImageExplorer.jar info image
  java -jar DiskImageExplorer.jar diagnose image
  java -jar DiskImageExplorer.jar mount image [partition]
  java -jar DiskImageExplorer.jar ls image partition [path]
  java -jar DiskImageExplorer.jar cat image partition path
  java -jar DiskImageExplorer.jar list image partition [file.csv]
  java -jar DiskImageExplorer.jar extract image folder [partition [path]] [--no-links]
  java -jar DiskImageExplorer.jar verify image [partition] [--md5]
  java -jar DiskImageExplorer.jar recover image folder [partition] [--all]
  java -jar DiskImageExplorer.jar partitions image [--deep]
  java -jar DiskImageExplorer.jar image source destination [--partition name]
                    [--format vmdk|vhd|vdi|qcow2|vhdx|img|img.gz|e01|001]
                    [--no-free-space] [--no-verify]
  java -jar DiskImageExplorer.jar rescue disk copy.img [--retries 3]
  java -jar DiskImageExplorer.jar compare image1 image2 [partition1 [partition2]]
                    [--quick] [--output file.csv]
  java -jar DiskImageExplorer.jar search image text [partition [folder]] [--bytes]
                    [--match-case] [--name *.txt] [--raw]
  java -jar DiskImageExplorer.jar space image [partition [folder]] [--duplicates]
  java -jar DiskImageExplorer.jar test image [partition [folder]] [--output file.csv]
  java -jar DiskImageExplorer.jar versions image
  java -jar DiskImageExplorer.jar disks
  java -jar DiskImageExplorer.jar unmount disk
  java -jar DiskImageExplorer.jar tools
  java -jar DiskImageExplorer.jar repair disk_or_image [--lost-partitions] [--deep]
  java -jar DiskImageExplorer.jar repair disk --confirm disk [--backup file.bin]
  java -jar DiskImageExplorer.jar repair image --confirm image [--output new_image] [--backup file.bin]
  java -jar DiskImageExplorer.jar restore file.bin
  java -jar DiskImageExplorer.jar write image disk [--confirm disk_name] [--no-verify]
                    (ERASES the disk; without --confirm, only shows what would be done)
  java -jar DiskImageExplorer.jar grow image new_image --size 40G [--grow-partition]
                    [--format vmdk|vhd|vdi|qcow2|vhdx|img|img.gz|e01|001]
  java -jar DiskImageExplorer.jar add image partition folder file... [--replace]
  java -jar DiskImageExplorer.jar mkdir image partition path
  java -jar DiskImageExplorer.jar delete image partition path
  java -jar DiskImageExplorer.jar rename image partition path new_name
  java -jar DiskImageExplorer.jar save-as image new_image.img|.vmdk

Options added to any command:
  --lost-partitions            also uses the lost partitions found (quick search)
  --with IMAGE                 another disk of the same RAID or volume (repeat for each)
  --versions                   also reads the previous versions kept by Windows
  --password PASSWORD          unlocks encrypted volumes and images (password or
                               recovery key)
  --ask-password               asks for it on the keyboard, without displaying it
  --key-file FILE              BitLocker (.BEK) or LUKS key file
  --language en|fr             language of the messages

A partition is designated by its name (boot, root, u, p1, p2..., track1, lost1...),
its SCO division number or its label. Without any command, the window opens:
  java -jar DiskImageExplorer.jar image [partition:/path]


Limits
------
- Read-only file systems: everything except FAT and ext.
- BitLocker was checked against the test volumes of the dissect.fve reader and on
  volumes built with their keys, not on the disk of a real PC nor on a BitLocker
  To Go stick.
- LUKS was checked on volumes made by cryptsetup and QEMU; F2FS, JFS, ReiserFS 3.6,
  Minix, Amiga and LVM on volumes filled by the Linux 6.8 kernel; deleted files with
  their names on volumes written by Linux, not by Windows.
- RAID, LVM, Btrfs and ZFS over several disks were checked on volumes made under Linux
  (mdadm, LVM, Btrfs, OpenZFS 2.2), complete and then with one to three disks missing;
  dynamic disks on images of Windows Server 2003 and 2008. Not supported: RAID made by
  controller cards and motherboards (unless seen as one disk), a RAID being reshaped,
  dRAID, encrypted ZFS datasets, Windows Storage Spaces.
- HPFS was checked on a volume filled by the Linux kernel; BeFS, QNX4 and QNX6 on volumes
  built for the test and read by the Linux kernel; ReFS only on volumes built from the
  documentation. DTFS, the compressed file system of SCO, is not read: its format is not
  documented, and a test image would be welcome.
- Encrypted QCOW2 images were checked on images made by QEMU; encrypted DMG and VDI images
  only on images built for the test. Encrypted VMDK images and sparse bundles are not read.
- Created images were checked with QEMU and libewf, not with Hyper-V, VirtualBox or EnCase.
- Writing an image was checked in a file that stood for a disk, not on a real disk yet:
  start with a USB stick that does not matter. Copying a failing disk was checked on
  simulated failures, and unmounting not yet on a real Mac nor on a real Windows PC.
- Exploring, extracting and editing never write to a disk of the computer; only "Repair
  the disk" and "Write this image to a disk" do, on request and after confirmation.
- ext and NTFS enlargement was checked with e2fsck and ntfs-3g on file systems
  made by mkfs and mkntfs, not on the disk of a real Windows PC.

License
-------
DiskImage Explorer is free software, released under the GNU GPL version 3 (LICENSE
file, shipped with the program): anyone may use, study, modify and redistribute
it, provided that modified versions stay under the same license, with their
sources. The sources are published together with the program.

Copyright (C) 2026 diolum.fr

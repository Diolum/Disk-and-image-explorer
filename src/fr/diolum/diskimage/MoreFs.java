package fr.diolum.diskimage;

/** Detection of the file systems added after the first ones (Apple, Unix, compressed Linux...). */
final class MoreFs {
    private MoreFs() { }

    static FileSystem probe(DiskImage img, long start, long bytes) {
        FileSystem fs = HfsFs.probe(img, start, bytes);
        if (fs == null) fs = XfsFs.probe(img, start, bytes);
        if (fs == null) fs = BtrfsFs.probe(img, start, bytes);
        if (fs == null) fs = UfsFs.probe(img, start, bytes);
        if (fs == null) fs = SquashFs.probe(img, start, bytes);
        if (fs == null) fs = RomFs.probe(img, start, bytes);
        if (fs == null) fs = VmfsFs.probe(img, start, bytes);
        if (fs == null) fs = JfsFs.probe(img, start, bytes);
        if (fs == null) fs = ReiserFs.probe(img, start, bytes);
        if (fs == null) fs = F2fs.probe(img, start, bytes);
        if (fs == null) fs = AmigaFs.probe(img, start, bytes);
        if (fs == null) fs = MinixFs.probe(img, start, bytes);
        if (fs == null) fs = HpfsFs.probe(img, start, bytes);
        if (fs == null) fs = BeFs.probe(img, start, bytes);
        if (fs == null) fs = Qnx4Fs.probe(img, start, bytes);
        if (fs == null) fs = Qnx6Fs.probe(img, start, bytes);
        if (fs == null) fs = RefsFs.probe(img, start, bytes, null);
        return fs;
    }
}

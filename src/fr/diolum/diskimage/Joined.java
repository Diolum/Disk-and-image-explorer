package fr.diolum.diskimage;

import java.io.IOException;
import java.util.List;

/**
 * Several disks seen as one very long one: each starts at a multiple of STEP, the first at 0. A volume spread over several
 * disks is then described with plain positions, as if it were on a single one.
 */
final class Joined extends DiskImage {
    static final long STEP = 1L << 50;
    private final DiskImage[] disks;

    Joined(List<DiskImage> disks) { this.disks = disks.toArray(new DiskImage[0]); }

    int count() { return disks.length; }

    DiskImage disk(int i) { return disks[i]; }

    @Override public long size() { return (disks.length - 1) * STEP + disks[disks.length - 1].size(); }

    @Override public String description() { return disks[0].description(); }

    @Override public String writeRefusal() { return Lang.t("un volume réparti sur plusieurs disques est en lecture seule"); }

    @Override public void close() { }

    @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
        int i = (int) (pos / STEP);
        if (pos < 0 || i >= disks.length) java.util.Arrays.fill(buf, off, off + len, (byte) 0);
        else disks[i].read(pos % STEP, buf, off, len);
    }
}

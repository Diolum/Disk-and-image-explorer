package fr.diolum.diskimage;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * For the searches that go through a disk from start to end: while a block is being examined, the next one is read
 * on another thread. A read that was not the expected one is simply done on the spot.
 */
final class ReadAhead {
    private final ExecutorService reader = Executors.newSingleThreadExecutor(Ordered.daemons("diskimage-lecture"));
    private DiskImage aheadImg;
    private long aheadPos = -1;
    private int aheadLen;
    private byte[] spare;
    private Future<byte[]> ahead;

    /**
     * Reads len bytes at pos of img into buf. step: the distance to the block that will probably be asked next, 0 to
     * read nothing ahead; end: the position past which nothing is read ahead. Damaged sectors read as zeros: returns the
     * number of 64 KB pieces lost.
     */
    int read(DiskImage img, long pos, byte[] buf, int len, long step, long end) throws IOException {
        int bad = 0;
        byte[] ready = null;
        if (ahead != null) {
            try {
                byte[] b = ahead.get();
                if (img == aheadImg && pos == aheadPos && len <= aheadLen) ready = b;
                spare = b;
            } catch (java.util.concurrent.ExecutionException e) {
                // read again below, where the error is reported to the caller
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Extractor.Cancelled();
            }
            ahead = null;
        }
        if (ready != null) System.arraycopy(ready, 0, buf, 0, len);
        else bad = img.readTolerant(pos, buf, 0, len);
        if (step > 0 && pos + step < end) {
            final byte[] b = spare != null && spare.length >= buf.length ? spare : new byte[buf.length];
            spare = null;
            final DiskImage i = img;
            final long p = pos + step;
            aheadImg = img;
            aheadPos = p;
            aheadLen = b.length;
            ahead = reader.submit(new Callable<byte[]>() {
                @Override public byte[] call() throws IOException {
                    i.read(p, b, 0, b.length);
                    return b;
                }
            });
        }
        return bad;
    }

    void close() { reader.shutdown(); }
}

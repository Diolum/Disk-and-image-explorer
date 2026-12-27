package fr.diolum.diskimage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;

/**
 * Several read handles on the same file, so that reads asked by different threads do not wait for one another
 * (extraction, image creation and previews read at the same time). A handle has its own position; it is lent for
 * the time of one read, then put back.
 */
final class Handles implements Closeable {
    private static final int MAX = 8;
    private final File file;
    private final ArrayDeque<RandomAccessFile> idle = new ArrayDeque<RandomAccessFile>();
    private int opened;
    private boolean closed;

    Handles(File file) { this.file = file; }

    private synchronized RandomAccessFile take() throws IOException {
        while (true) {
            if (closed) throw new IOException(Lang.t("image fermée"));
            RandomAccessFile r = idle.pollLast();
            if (r != null) return r;
            if (opened < MAX) {
                r = new RandomAccessFile(file, "r");
                opened++;
                return r;
            }
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(Lang.t("lecture interrompue"));
            }
        }
    }

    private synchronized void give(RandomAccessFile r) throws IOException {
        if (closed) {
            r.close();
        } else {
            idle.addLast(r);
            notify();
        }
    }

    /** Fills buf[off, off+n) with the bytes found at position pos of the file. */
    void read(long pos, byte[] buf, int off, int n) throws IOException {
        RandomAccessFile r = take();
        try {
            r.seek(pos);
            r.readFully(buf, off, n);
        } finally {
            give(r);
        }
    }

    @Override public synchronized void close() throws IOException {
        closed = true;
        for (RandomAccessFile r : idle) r.close();
        idle.clear();
        notifyAll();
    }
}

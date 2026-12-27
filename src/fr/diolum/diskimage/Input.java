package fr.diolum.diskimage;

import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;

/**
 * A file read at any position: an ordinary one, or one that lies inside an open disk (see Inner). The readers of image
 * formats all go through here, so an image found inside another opens like any other, without being copied first.
 */
abstract class Input implements Closeable {

    abstract long length() throws IOException;

    /** At most len bytes at the current position, -1 at the end. */
    abstract int read(byte[] b, int off, int len) throws IOException;

    abstract void seek(long pos) throws IOException;

    abstract long getFilePointer() throws IOException;

    final int read(byte[] b) throws IOException { return read(b, 0, b.length); }

    final void readFully(byte[] b) throws IOException { readFully(b, 0, b.length); }

    final void readFully(byte[] b, int off, int len) throws IOException {
        for (int n = 0; n < len;) {
            int k = read(b, off + n, len - n);
            if (k < 0) throw new EOFException();
            n += k;
        }
    }

    static Input open(File f) throws IOException { return f instanceof Inner ? new Inside((Inner) f) : f instanceof Secret.Clear ? ((Secret.Clear) f).input() : new Plain(f); }

    /** The file of this name in the same place as others: dir may be a folder of an open disk. */
    static File file(File dir, String name) { return dir instanceof Inner ? ((Inner) dir).find(name) : new File(dir, name); }

    static byte[] all(File f) throws IOException {
        Input in = open(f);
        try {
            byte[] b = new byte[(int) Math.min(in.length(), 64 << 20)];
            in.readFully(b);
            return b;
        } finally {
            in.close();
        }
    }

    /** The file from start to end, as a stream. */
    static InputStream stream(final File f) throws IOException {
        final Input in = open(f);
        return new InputStream() {
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                return in.read(b, 0, 1) < 0 ? -1 : b[0] & 0xFF;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException { return len == 0 ? 0 : in.read(b, off, len); }

            @Override public void close() throws IOException { in.close(); }
        };
    }

    private static final class Plain extends Input {
        private final RandomAccessFile f;

        Plain(File file) throws IOException { f = new RandomAccessFile(file, "r"); }

        @Override long length() throws IOException { return f.length(); }

        @Override int read(byte[] b, int off, int len) throws IOException { return f.read(b, off, len); }

        @Override void seek(long pos) throws IOException { f.seek(pos); }

        @Override long getFilePointer() throws IOException { return f.getFilePointer(); }

        @Override public void close() throws IOException { f.close(); }
    }

    private static final class Inside extends Input {
        private final Inner f;
        private long pos;

        Inside(Inner f) throws IOException {
            if (!f.isFile()) throw new java.io.FileNotFoundException(f.getPath());
            this.f = f;
        }

        @Override long length() { return f.length(); }

        @Override int read(byte[] b, int off, int len) throws IOException {
            long left = f.length() - pos;
            if (left <= 0) return len == 0 ? 0 : -1;
            int n = (int) Math.min(len, left);
            f.read(pos, b, off, n);
            pos += n;
            return n;
        }

        @Override void seek(long p) { pos = p; }

        @Override long getFilePointer() { return pos; }

        @Override public void close() { }
    }
}

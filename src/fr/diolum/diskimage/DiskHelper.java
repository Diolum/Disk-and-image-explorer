package fr.diolum.diskimage;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.HashMap;
import java.util.Map;

/**
 * A disk reader started with administrator rights and no window (macOS, Linux). It reads sectors from the
 * computer's disks and hands them back through two named pipes in the given folder until the program quits.
 * It only reads disks (/dev/disk..., /dev/sd...) and never writes.
 */
public final class DiskHelper {
    private static final String DEVICES = "/dev/(r?disk\\d+(s\\d+)?|sd[a-z]+\\d*|nvme\\d+n\\d+(p\\d+)?|mmcblk\\d+(p\\d+)?|vd[a-z]+\\d*|"
            + "hd[a-z]+\\d*|xvd[a-z]+\\d*|loop\\d+(p\\d+)?|sr\\d+|md\\d+|dm-\\d+)";

    private DiskHelper() { }

    public static void main(String[] a) throws IOException {
        File dir = new File(a[0]);
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(new File(dir, "req"))));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(new File(dir, "resp")), 1 << 16));
        Map<String, RandomAccessFile> open = new HashMap<String, RandomAccessFile>();
        byte[] buf = new byte[4 << 20];
        while (true) {
            String path;
            long pos;
            int len;
            try {
                path = in.readUTF();
                pos = in.readLong();
                len = in.readInt();
            } catch (EOFException e) {
                break;
            }
            try {
                if (!path.matches(DEVICES) || len < 0 || len > buf.length || pos < 0) throw new IOException(Lang.t("demande refusée : ") + path);
                RandomAccessFile r = open.get(path);
                if (r == null) {
                    r = new RandomAccessFile(path, "r");
                    open.put(path, r);
                }
                r.seek(pos);
                int got = 0;
                while (got < len) {
                    int k = r.read(buf, got, len - got);
                    if (k <= 0) break;
                    got += k;
                }
                out.writeInt(got);
                out.write(buf, 0, got);
            } catch (IOException e) {
                out.writeInt(-1);
                out.writeUTF(String.valueOf(e.getMessage()));
            }
            out.flush();
        }
        for (RandomAccessFile r : open.values()) r.close();
    }
}

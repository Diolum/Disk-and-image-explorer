package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.security.MessageDigest;

/** Liste d'une partition au format de test/ref_vmfs.py : TreeDump image partition. Empreinte MD5 jusqu'à 256 Mo. */
public final class TreeDump {
    public static void main(String[] a) throws Exception {
        Disk d = new Disk(new File(a[0]));
        Volume v = null;
        for (Volume x : d.volumes) if (x.name.equals(a[1])) v = x;
        walk(v.fs, v.fs.root());
    }

    static void walk(FileSystem fs, Entry dir) throws Exception {
        for (Entry e : fs.list(dir)) {
            String md5 = "", target = e.link == null ? "" : e.link;
            if (e.type == '-' && e.size <= 256L << 20) {
                final MessageDigest m = MessageDigest.getInstance("MD5");
                fs.copy(e, new OutputStream() {
                    @Override public void write(int b) { m.update((byte) b); }

                    @Override public void write(byte[] b, int o, int n) { m.update(b, o, n); }
                }, Long.MAX_VALUE);
                StringBuilder s = new StringBuilder();
                for (byte b : m.digest()) s.append(String.format("%02x", b & 0xFF));
                md5 = s.toString();
            }
            char t = e.type == 'b' ? 'r' : e.type;
            System.out.println(e.path + "\t" + t + "\t" + e.size + "\t0o" + Integer.toOctalString(e.mode) + "\t" + e.uid + "\t" + e.gid + "\t"
                    + e.mtime + "\t" + target + "\t" + md5);
            if (e.type == 'd') walk(fs, e);
        }
    }
}

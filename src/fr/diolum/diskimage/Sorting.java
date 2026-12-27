package fr.diolum.diskimage;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;

/** Checks all the files of a folder, several at a time, and tells the whole ones from the damaged ones. */
final class Sorting {
    private Sorting() { }

    interface Listener {
        void checked(Volume v, Entry e, Integrity.Result r);
    }

    static void run(Volume v, Entry dir, Extractor.Monitor m, Listener to) throws IOException {
        Ordered work = new Ordered(v.fs.parallel() ? Ordered.threads() : 1);
        try {
            folder(work, v, dir, m, to, new long[2], 0);
            work.finish();
        } finally {
            work.close();
        }
    }

    private static void folder(Ordered work, final Volume v, Entry dir, final Extractor.Monitor m, final Listener to, final long[] sum, int depth) throws IOException {
        if (depth > 200) return;
        List<Entry> l;
        try {
            l = v.list(dir);
        } catch (IOException e) {
            return;
        }
        for (final Entry e : l) {
            if (m.cancelled()) throw new Extractor.Cancelled();
            if (e.isDir()) folder(work, v, e, m, to, sum, depth + 1);
            if (!e.isFile()) continue;
            work.add(new Callable<Integrity.Result>() {
                @Override public Integrity.Result call() throws IOException { return Integrity.check(v, e, m); }
            }, new Ordered.Step<Integrity.Result>() {
                @Override public void run(Integrity.Result r) {
                    to.checked(v, e, r);
                    m.progress(++sum[0], sum[1] += e.size, e.path);
                }
            });
        }
    }

    /** « 12 intacts, 3 à structure correcte, 2 abîmés, 5 non vérifiables » */
    static String summary(int[] n) {
        return n[0] + Lang.t(" intacts, ") + n[1] + Lang.t(" à structure correcte, ") + n[3] + Lang.t(" abîmés, ") + n[2] + Lang.t(" non vérifiables");
    }
}

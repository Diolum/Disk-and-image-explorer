package fr.diolum.diskimage;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

/**
 * Runs work on several threads and finishes it in the order it was given: each piece of work is followed by a step
 * (a line of a list, a date put back on a folder) that always runs on the caller's thread, one after the other.
 */
final class Ordered {

    /** What follows a piece of work, with its result (null when there was no work). */
    interface Step<T> {
        void run(T result) throws IOException;
    }

    private static final class Item<T> {
        final Future<T> work;
        final Step<T> step;

        Item(Future<T> work, Step<T> step) {
            this.work = work;
            this.step = step;
        }

        void finish() throws IOException {
            T r = null;
            if (work != null) r = Ordered.get(work);
            step.run(r);
        }
    }

    private final ExecutorService pool;
    private final int most;
    private final ArrayDeque<Item<?>> queue = new ArrayDeque<Item<?>>();

    /** threads: 1 runs everything on the caller's thread. */
    Ordered(int threads) {
        pool = threads <= 1 ? null : Executors.newFixedThreadPool(threads, daemons("diskimage-travail"));
        most = threads * 32;
    }

    /** A sensible number of threads on this computer. */
    static int threads() {
        Integer forced = Integer.getInteger("diskimage.fils");
        return forced != null ? Math.max(1, forced) : Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors()));
    }

    static ThreadFactory daemons(final String name) {
        return new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        };
    }

    /** The result of a task, its IOException passed on as is. */
    static <T> T get(Future<T> f) throws IOException {
        try {
            return f.get();
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof IOException) throw (IOException) c;
            if (c instanceof RuntimeException) throw (RuntimeException) c;
            if (c instanceof Error) throw (Error) c;
            throw new IOException(c);
        } catch (CancellationException e) {
            throw new Extractor.Cancelled();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Extractor.Cancelled();
        }
    }

    <T> void add(Callable<T> work, Step<T> step) throws IOException {
        if (pool == null) {
            T r;
            try {
                r = work.call();
            } catch (IOException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
            step.run(r);
            return;
        }
        queue.addLast(new Item<T>(pool.submit(work), step));
        settle(most);
    }

    /** A step with no work before it, still run in its turn. */
    void then(Step<Void> step) throws IOException {
        if (queue.isEmpty()) step.run(null);
        else {
            queue.addLast(new Item<Void>(null, step));
            settle(most);
        }
    }

    private void settle(int keep) throws IOException {
        while (!queue.isEmpty() && (queue.size() > keep || queue.peekFirst().work == null || queue.peekFirst().work.isDone()))
            queue.pollFirst().finish();
    }

    /** Waits for all the work and runs all the steps. */
    void finish() throws IOException { settle(0); }

    /** Stops: work not started is dropped, work in progress is left to finish. */
    void close() {
        if (pool == null) return;
        for (Item<?> i : queue) if (i.work != null) i.work.cancel(false);
        queue.clear();
        pool.shutdown();
        try {
            pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

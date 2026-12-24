package dev.gaboron.spwtrackmix;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

final class TrackMixJobs implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(TrackMixJobs.class.getName());
    private static final long NOTICE_DURATION = TimeUnit.SECONDS.toNanos(8);

    enum Kind { STANDARD, QUICK, EXPORT, MAINTENANCE }

    record Item(int id, String title, Kind kind, boolean running, boolean cancelling, OperationProgress.View progress) {}
    record Snapshot(List<Item> items, boolean currentQueued, String notice, int noticeId) {
        String noticeAfter(int openedAfter) {
            return noticeId > openedAfter ? notice : "";
        }
    }
    record Result(String message, boolean success) {}

    @FunctionalInterface
    interface Work {
        String run(PythonEngine.Task task) throws IOException, InterruptedException;
    }

    private final Executor worker;
    private final Runnable refreshStorage;
    private final LongSupplier nanoTime;
    private final ArrayDeque<Job> waiting = new ArrayDeque<>();
    private int nextId;
    private Job active;
    private String notice = "";
    private int noticeId;
    private long noticeStarted;
    private boolean closed;

    TrackMixJobs(Executor worker, Runnable refreshStorage) {
        this(worker, refreshStorage, System::nanoTime);
    }

    TrackMixJobs(Executor worker, Runnable refreshStorage, LongSupplier nanoTime) {
        this.worker = worker;
        this.refreshStorage = refreshStorage;
        this.nanoTime = nanoTime;
    }

    synchronized void separate(String title, String digest, boolean quick, Work work) {
        if (!closed && !contains(digest)) {
            queue(title, digest, quick ? Kind.QUICK : Kind.STANDARD, work, null);
        }
    }

    synchronized boolean export(String title, Work work, Consumer<Result> finished) {
        return export(title, work, finished, null);
    }

    synchronized boolean export(String title, Work work, Consumer<Result> finished, Runnable cleanup) {
        if (closed) return false;
        queue(title, null, Kind.EXPORT, work, finished, cleanup);
        return true;
    }

    synchronized void maintain(String title, Work work) {
        maintain(title, work, null);
    }

    synchronized boolean maintain(String title, Work work, Consumer<Result> finished) {
        if (closed || active != null) return false;
        queue(title, null, Kind.MAINTENANCE, work, finished, null);
        return true;
    }

    synchronized Snapshot snapshot(String digest) {
        var items = new ArrayList<Item>();
        long now = nanoTime.getAsLong();
        if (active != null) {
            items.add(active.view(true, now));
        }
        for (Job job : waiting) {
            items.add(job.view(false, now));
        }
        String visibleNotice = now - noticeStarted < NOTICE_DURATION ? notice : "";
        return new Snapshot(List.copyOf(items), digest != null && contains(digest), visibleNotice, noticeId);
    }

    private boolean contains(String digest) {
        return (active != null && digest.equals(active.digest))
                || waiting.stream().anyMatch(job -> digest.equals(job.digest));
    }

    private void queue(String title, String digest, Kind kind, Work work, Consumer<Result> finished) {
        queue(title, digest, kind, work, finished, null);
    }

    private void queue(String title, String digest, Kind kind, Work work, Consumer<Result> finished, Runnable cleanup) {
        waiting.addLast(new Job(++nextId, title, digest, kind, work, finished, cleanup, nanoTime));
        notice = "";
        if (active == null) {
            startNext();
        }
    }

    private void startNext() {
        active = waiting.pollFirst();
        if (active != null) {
            Job next = active;
            worker.execute(() -> run(next));
        }
    }

    private void run(Job job) {
        synchronized (this) {
            job.thread = Thread.currentThread();
        }
        String result = "操作失败";
        boolean success = false;
        try {
            job.task.check();
            job.task.stage("");
            result = job.work.run(job.task);
            success = true;
        } catch (CancellationException | InterruptedException cancelled) {
            result = "已取消";
        } catch (Exception error) {
            result = job.task.cancelled() ? "已取消" : message(error);
            if (!job.task.cancelled()) {
                LOG.log(System.Logger.Level.WARNING, "Track Mix operation failed", error);
            }
        } finally {
            synchronized (this) {
                job.thread = null;
            }
            Thread.interrupted();
            finish(job, new Result(result, success));
        }
    }

    private void finish(Job job, Result result) {
        try {
            refreshStorage.run();
        } finally {
            try {
                if (job.cleanup != null) job.cleanup.run();
            } finally {
                synchronized (this) {
                    notice = job.title + " · " + result.message;
                    noticeId++;
                    noticeStarted = nanoTime.getAsLong();
                    active = null;
                    if (!closed) {
                        startNext();
                    }
                }
                if (job.finished != null) job.finished.accept(result);
            }
        }
    }

    synchronized void cancel(int id) {
        if (active != null && (id == 0 || id == active.id)) {
            active.task.cancel();
            if (active.thread != null) {
                active.thread.interrupt();
            }
        } else {
            var iterator = waiting.iterator();
            while (iterator.hasNext()) {
                Job job = iterator.next();
                if (job.id == id) {
                    iterator.remove();
                    if (job.cleanup != null) job.cleanup.run();
                }
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        while (!waiting.isEmpty()) {
            Job job = waiting.pollFirst();
            if (job.cleanup != null) job.cleanup.run();
        }
        cancel(0);
        active = null;
    }

    private static String message(Exception error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private static final class Job {
        private final int id;
        private final String title;
        private final String digest;
        private final Kind kind;
        private final Work work;
        private final Consumer<Result> finished;
        private final Runnable cleanup;
        private volatile OperationProgress progress;
        private Thread thread;
        private final PythonEngine.Task task;

        Job(int id, String title, String digest, Kind kind, Work work, Consumer<Result> finished,
            Runnable cleanup, LongSupplier nanoTime) {
            this.id = id;
            this.title = title;
            this.digest = digest;
            this.kind = kind;
            this.work = work;
            this.finished = finished;
            this.cleanup = cleanup;
            task = new PythonEngine.Task(value -> progress = value, nanoTime);
            task.stage("");
        }

        Item view(boolean running, long now) {
            return new Item(id, title, kind, running, task.cancelled(), progress.view(now));
        }
    }
}

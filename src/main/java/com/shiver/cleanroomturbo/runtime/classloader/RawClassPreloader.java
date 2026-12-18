package com.shiver.cleanroomturbo.runtime.classloader;

import com.shiver.cleanroomturbo.agent.TurboConfig;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class RawClassPreloader implements AutoCloseable {
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r, "CleanroomTurbo-raw-preload");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY + 1);
        return thread;
    });

    private static final class Request {
        Future<?> task;
        boolean again;
        boolean finished;
    }

    private final ConcurrentHashMap<ArchiveResourceIndex, Request> pending = new ConcurrentHashMap<>();

    public synchronized void request(ArchiveResourceIndex index) {
        if (worker.isShutdown()) {
            return;
        }
        Request previous = pending.get(index);
        if (previous != null && !previous.task.isDone() && !previous.finished) {
            previous.again = true;
            return;
        }
        var request = new Request();
        pending.put(index, request);
        request.task = worker.schedule(() -> run(index, request), previous == null ? 0 : 200, TimeUnit.MILLISECONDS);
    }

    private void run(ArchiveResourceIndex index, Request request) {
        synchronized (this) {
            request.again = false;
        }
        try {
            index.preloadRawClasses();
        } catch (Exception e) {
            TurboConfig.warn("Raw class preload unavailable; using normal reads", e);
        }
        synchronized (this) {
            if (request.again && !worker.isShutdown()) {
                request.task = worker.schedule(() -> run(index, request), 200, TimeUnit.MILLISECONDS);
            } else {
                request.finished = true;
            }
        }
    }

    public void await(ArchiveResourceIndex index) throws Exception {
        Request request;
        synchronized (this) {
            request = pending.get(index);
        }
        if (request == null) {
            return;
        }
        while (true) {
            Future<?> task;
            synchronized (this) {
                if (request.finished) {
                    return;
                }
                task = request.task;
            }
            task.get(30, TimeUnit.SECONDS);
        }
    }

    @Override
    public void close() {
        worker.shutdown();
        try {
            worker.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pending.clear();
    }
}

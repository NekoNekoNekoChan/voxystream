package dev.lodsync.server;

import dev.lodsync.SyncConfig;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Server lifetime. Only the producer and the single writer submit analysis work.
 * Workers never wait on their own pool, the writer, the server thread or a database lock. */
final class Background implements AutoCloseable {
    final ThreadPoolExecutor plans,analysis;

    Background(SyncConfig config) {
        plans=pool("plan",config.planWorkers,new ArrayBlockingQueue<>(128));
        analysis=pool("analysis",config.analysisWorkers,new LinkedBlockingQueue<>());
    }

    private static ThreadPoolExecutor pool(String name,int workers,BlockingQueue<Runnable> queue) {
        var factory=Thread.ofPlatform().daemon().priority(Thread.MIN_PRIORITY).name("LOD "+name+" ",0).factory();
        var pool=new ThreadPoolExecutor(workers,workers,0,TimeUnit.SECONDS,queue,factory);
        pool.prestartAllCoreThreads();
        return pool;
    }

    // A barrier even on failure. No worker may still read a grid when the writer resumes.
    static <T,R> List<R> map(Executor executor,Collection<T> inputs,Function<T,R> task) {
        var jobs=new ArrayList<CompletableFuture<R>>(inputs.size());
        try {
            for (var input:inputs) jobs.add(CompletableFuture.supplyAsync(()->task.apply(input),executor));
        } finally {
            CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).join();
        }
        return jobs.stream().map(CompletableFuture::resultNow).toList();
    }

    @Override public void close() {
        plans.shutdown();
        analysis.shutdown();
        SyncMod.await(plans);
        SyncMod.await(analysis);
    }
}

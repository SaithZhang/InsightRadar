package io.insightradar.v002.analysis;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Isolated experiment. One instance per upstream. Coalesce only identical, public, idempotent
 * inputs (including as-of, phase, version and mode). Do not coalesce reports or budget writes.
 */
final class GuardedCalls<K,V> implements AutoCloseable {
    private final Map<K,Flight> inFlight = new HashMap<>();
    private final ArrayDeque<Long> starts = new ArrayDeque<>();
    private final Semaphore permits;
    private final int maxOutstanding, perSecond;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
    private boolean closed;

    GuardedCalls(int parallel, int backlog, int perSecond) {
        if (parallel<=0 || backlog<0 || perSecond<=0) throw new IllegalArgumentException();
        this.permits=new Semaphore(parallel,true);
        this.maxOutstanding=Math.addExact(parallel,backlog);
        this.perSecond=perSecond;
        timer.setRemoveOnCancelPolicy(true);
    }

    // Joining callers receive dependent futures. Cancelling one subscriber cannot cancel the owner.
    synchronized CompletableFuture<V> submit(K key, Duration timeout, Callable<V> operation) {
        Objects.requireNonNull(operation);
        Objects.requireNonNull(key);
        long budget=timeout.toNanos();
        if (budget<=0) throw new IllegalArgumentException("deadline");
        if (closed) throw new RejectedExecutionException("CLOSED");
        var prior=inFlight.get(key);
        if (prior!=null) return prior.result.copy().orTimeout(budget,TimeUnit.NANOSECONDS);
        if (inFlight.size()>=maxOutstanding) throw new RejectedExecutionException("QUEUE_FULL");
        var flight=new Flight(key,operation,System.nanoTime()+budget);
        inFlight.put(key,flight);
        try {
            flight.alarm=timer.schedule(() -> flight.abort(new TimeoutException("deadline")),
                budget,TimeUnit.NANOSECONDS);
            workers.execute(flight);
        } catch (RuntimeException e) {
            inFlight.remove(key,flight);
            if (flight.alarm!=null) flight.alarm.cancel(false);
            throw e;
        }
        return flight.result.copy();
    }

    boolean cancel(K key) {
        Flight flight;
        synchronized (this) { flight=inFlight.get(key); }
        return flight!=null && flight.abort(new CancellationException("owner cancelled"));
    }

    synchronized int outstanding() { return inFlight.size(); }

    private synchronized void rateCheck() {
        long now=System.nanoTime();
        while (!starts.isEmpty() && now-starts.peekFirst()>=1_000_000_000L) starts.removeFirst();
        if (starts.size()>=perSecond) throw new RejectedExecutionException("RATE_LIMIT");
        starts.addLast(now);
    }

    private final class Flight implements Runnable {
        final K key;
        final Callable<V> operation;
        final long deadline;
        final CompletableFuture<V> result=new CompletableFuture<>();
        ScheduledFuture<?> alarm;
        Thread owner;
        boolean terminal;
        Flight(K k,Callable<V> op,long deadline) { key=k; operation=op; this.deadline=deadline; }

        boolean abort(Exception cause) {
            synchronized (this) {
                if (terminal) return false;
                terminal=true;
                if (owner!=null) owner.interrupt();
            }
            // Dependent callbacks must not block the deadline scheduler.
            Thread.startVirtualThread(() -> result.completeExceptionally(cause));
            return true;
        }

        public void run() {
            boolean acquired=false, publish;
            V value=null;
            Throwable failure=null;
            try {
                synchronized (this) {
                    if (terminal) return;
                    owner=Thread.currentThread();
                }
                permits.acquire();
                acquired=true;
                if (System.nanoTime()-deadline>=0) throw new TimeoutException("in queue");
                if (Thread.interrupted()) throw new InterruptedException();
                // Decide under the same lock used by abort. Cancellation before this point
                // cannot dispatch. Cancellation after dispatch is cooperative.
                synchronized (this) {
                    if (terminal) return;
                    if (System.nanoTime()-deadline>=0) throw new TimeoutException("before dispatch");
                    rateCheck();
                    if (System.nanoTime()-deadline>=0) throw new TimeoutException("rate check");
                }
                value=operation.call();
                if (System.nanoTime()-deadline>=0) throw new TimeoutException("late reply");
            } catch (Throwable e) { failure=e; }
            finally {
                synchronized (this) {
                    publish=!terminal;
                    terminal=true;
                    owner=null;
                }
                alarm.cancel(false);
                // Retain capacity until the operation really exits, even if it ignored interruption.
                if (acquired) permits.release();
                synchronized (GuardedCalls.this) { inFlight.remove(key,this); }
            }
            if (publish) {
                if (failure==null) result.complete(value);
                else result.completeExceptionally(failure);
            }
        }
    }

    public void close() {
        List<Flight> copy;
        synchronized (this) {
            closed=true;
            copy=List.copyOf(inFlight.values());
        }
        for (var f:copy) f.abort(new CancellationException("shutdown"));
        timer.shutdownNow();
        workers.shutdown();
    }
}

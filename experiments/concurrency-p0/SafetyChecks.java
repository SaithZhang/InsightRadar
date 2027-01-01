package io.insightradar.v002.analysis;

import io.insightradar.v002.api.AppException;
import io.insightradar.v002.intelligence.LlmEvidenceExtractor.Mode;
import io.insightradar.v002.market.*;
import io.insightradar.v002.persistence.*;
import io.insightradar.v002.technical.TechR1;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.util.concurrent.TimeUnit.SECONDS;

/** No framework or network dependencies beyond the compiled application. Fail on the first discrepancy. */
public final class SafetyChecks {
    static final Duration LONG=Duration.ofSeconds(5);
    static void require(boolean value) { if(!value) throw new AssertionError(); }
    static void await(CountDownLatch latch) throws InterruptedException { require(latch.await(5,SECONDS)); }
    static void error(CompletableFuture<?> future,Class<?> type) throws Exception {
        try { future.get(5,SECONDS); throw new AssertionError("expected "+type); }
        catch (ExecutionException ex) { if (!type.isInstance(ex.getCause())) throw ex; }
    }
    static void idle(GuardedCalls<?,?> calls) throws Exception {
        long until=System.nanoTime()+LONG.toNanos();
        while(calls.outstanding()!=0 && System.nanoTime()-until<0) Thread.sleep(2);
        require(calls.outstanding()==0);
    }

    static void admission() throws Exception {
        var started=new CountDownLatch(2);
        var release=new CountDownLatch(1);
        var done=new CountDownLatch(10);
        var failed=new AtomicInteger();
        var repo = new SnapshotRepository(null) {
            public UUID create(String code) { return UUID.randomUUID(); }
            public void stage(UUID id,String stage) {
                started.countDown();
                try { await(release); } catch(InterruptedException ex) { Thread.currentThread().interrupt(); }
                // Stop at the stage boundary instead of contacting any provider.
                throw new IllegalStateException("end of admission probe");
            }
            public void fail(UUID id,Object error) {
                if ("QUEUE_FULL".equals(((Map<?,?>)error).get("code"))) failed.incrementAndGet();
                else done.countDown();
            }
        };
        var service=new AnalysisOrchestrator(null,null,null,repo,Replay.EMPTY,Replay.OFFLINE);
        try {
            for(int i=0;i<10;i++) service.submit("600000.SH",Mode.PRODUCTION);
            await(started);
            for(int i=0;i<10;i++) {
                try { service.submit("600000.SH",Mode.PRODUCTION); throw new AssertionError(); }
                catch(AppException ex) { require(ex.httpStatus==429 && ex.code.equals("QUEUE_FULL")); }
            }
            require(failed.get()==10);
            release.countDown();
            await(done);
        } finally { release.countDown(); service.stop(); }
        System.out.println("PASS original submit: 2 held + 8 queued, 10/20 rejected with 429 and terminal failure");
    }

    static void coalesce() throws Exception {
        try(var calls=new GuardedCalls<String,Integer>(2,0,100)) {
            var entered=new CountDownLatch(2);
            var release=new CountDownLatch(1);
            var hits=new AtomicInteger();
            Callable<Integer> io=()->{hits.incrementAndGet();entered.countDown();await(release);return 7;};
            var owner=calls.submit("a",LONG,io);
            var duplicate=calls.submit("a",LONG,io);
            require(calls.submit("a",LONG,io).cancel(true));
            var other=calls.submit("b",LONG,io);
            await(entered);
            error(calls.submit("a",Duration.ofMillis(60),io),TimeoutException.class);
            require(!owner.isDone() && calls.outstanding()==2);
            try { calls.submit("overflow",LONG,io); throw new AssertionError(); }
            catch(RejectedExecutionException e) { require("QUEUE_FULL".equals(e.getMessage())); }
            release.countDown();
            require(owner.thenCombine(other,Integer::sum).get(5,SECONDS)==14);
            require(duplicate.get(5,SECONDS)==7 && hits.get()==2);
            error(calls.submit("a",LONG,()->{throw new IllegalStateException();}), IllegalStateException.class);
            require(calls.submit("a",LONG,()->9).get(5,SECONDS)==9);
            idle(calls);
        }
        System.out.println("PASS subscriber deadline, duplicate join, subscriber isolation, distinct overlap, bounded admission, retry");
    }

    static void stopWork() throws Exception {
        try(var calls=new GuardedCalls<String,Integer>(1,1,100)) {
            var started=new CountDownLatch(1);
            var interrupted=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var owner=calls.submit("slow",LONG,()->{
                started.countDown();
                try { await(release); }
                catch(InterruptedException ignored) { interrupted.countDown(); await(release); }
                return 1;
            });
            await(started);
            var hits=new AtomicInteger();
            var queued=calls.submit("queue",Duration.ofMillis(100),hits::incrementAndGet);
            error(queued,TimeoutException.class);
            require(calls.cancel("slow"));
            error(owner,CancellationException.class);
            await(interrupted);
            require(hits.get()==0 && calls.outstanding()>=1);
            release.countDown();
            idle(calls);
            var timeoutHit=new CountDownLatch(1);
            var timeout=calls.submit("timeout",Duration.ofMillis(200),()->{
                try { Thread.sleep(5000); } catch(InterruptedException e) { timeoutHit.countDown(); throw e; }
                return 2;
            });
            error(timeout,TimeoutException.class);
            await(timeoutHit);
            idle(calls);
            require(calls.submit("again",LONG,()->42).get(5,SECONDS)==42);
        }
        try(var calls=new GuardedCalls<String,Integer>(1,0,1)) {
            require(calls.submit("first",LONG,()->1).get(5,SECONDS)==1);
            error(calls.submit("second",LONG,()->2),RejectedExecutionException.class);
        }
        System.out.println("PASS queued deadline, owner cancellation, interrupt, release after exit, rate limit");
    }

    // Parallel only after identity is confirmed. Technical failure remains visible, model failure
    // does not fabricate evidence or erase technical state. A single failed provider does not cancel peers.
    record Result(String technical,String event) {}
    static CompletableFuture<Result> assemble(GuardedCalls<String,String> calls,boolean failMarket,
                                               boolean failEvent, boolean failModel, CountDownLatch start) {
        var market=calls.submit("fixture:market",LONG,()->{
            start.countDown(); await(start);
            if(failMarket) throw new IllegalStateException("no daily bars");
            var s=new DataQualityValidator().validate(Replay.fixture("600000.SH"),new MarketWindow(Replay.CUTOFF));
            return TechR1.analyze(s.bars(),s.sessions(),s.asOfTradeDate(),s.reliable(),s.fresh()).trend();
        }).exceptionally(e->"UNKNOWN");
        var docs=calls.submit("fixture:disclosure",LONG,()->{
            start.countDown(); await(start);
            if(failEvent) throw new IllegalStateException("no pages");
            return "PAGES";
        }).exceptionally(e->"UNAVAILABLE");
        return market.thenCombine(docs,Result::new).thenCompose(input->{
            if (!"PAGES".equals(input.event())) return CompletableFuture.completedFuture(input);
            return calls.submit("fixture:model:"+input.technical(),LONG,()->{
                if (failModel) throw new IllegalStateException("model unavailable");
                return "SYNTHETIC";
            })
                .handle((r,e)->new Result(input.technical(),e==null?r:"UNAVAILABLE"));
        });
    }
    static void orchestration() throws Exception {
        try(var calls=new GuardedCalls<String,String>(2,2,100)) {
            var one=assemble(calls,false,false,false,new CountDownLatch(2)).get(5,SECONDS);
            var two=assemble(calls,false,true,false,new CountDownLatch(2)).get(5,SECONDS);
            var three=assemble(calls,true,false,false,new CountDownLatch(2)).get(5,SECONDS);
            var four=assemble(calls,false,false,true,new CountDownLatch(2)).get(5,SECONDS);
            require(four.equals(new Result("UP","UNAVAILABLE")));
            require(one.equals(new Result("UP","SYNTHETIC")));
            require(two.equals(new Result("UP","UNAVAILABLE")));
            require(three.equals(new Result("UNKNOWN","SYNTHETIC")));
        }
        var ledger=new Replay.Ledger();
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs=new ArrayList<Future<Boolean>>();
            for(int i=0;i<50;i++)
                jobs.add(pool.submit(()->ledger.reserve(UUID.randomUUID(),"x",new BigDecimal("0.20"),BigDecimal.ONE)));
            int ok=0;
            for(var job:jobs) if(job.get(5,SECONDS)) ok++;
            require(ok==5);
        }
        System.out.println("PASS fan-out + join + dependent stage, market, disclosure and model degradation, synthetic ledger 5/50");
    }

    public static void main(String[] args) throws Exception {
        admission(); coalesce(); stopWork(); orchestration();
    }
}

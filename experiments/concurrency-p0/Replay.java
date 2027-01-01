package io.insightradar.v002.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.insightradar.v002.Json;
import io.insightradar.v002.api.AppException;
import io.insightradar.v002.disclosure.DisclosureProvider;
import io.insightradar.v002.disclosure.DisclosureProvider.Bundle;
import io.insightradar.v002.intelligence.*;
import io.insightradar.v002.intelligence.LlmEvidenceExtractor.Mode;
import io.insightradar.v002.market.*;
import io.insightradar.v002.persistence.*;
import io.insightradar.v002.technical.TechR1;
import java.io.*;
import java.lang.invoke.*;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static java.lang.System.nanoTime;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Offline only. Invoke the real analysis body after the executor boundary without changing server code. */
public final class Replay {
    static final Instant CUTOFF = Instant.parse("2026-11-10T01:00:00Z");
    static final int BURST = 10;
    static final String QUOTE = "测试公司披露本期收入增长";
    static final Bundle PAGES = new Bundle(List.of(Map.of("documentId","fixture")),
        Map.of("fixture", List.of(Map.of("page",1,"text",QUOTE,"normalizedText",QUOTE))),
        Map.of("state","COMPLETE"), List.of(), Map.of());
    static final ThreadLocal<Sample> current = new ThreadLocal<>();
    static final MethodHandle RUN = findBody();

    static MethodHandle findBody() {
        try {
            var lookup = MethodHandles.privateLookupIn(AnalysisOrchestrator.class, MethodHandles.lookup());
            return lookup.findVirtual(AnalysisOrchestrator.class, "run", MethodType.methodType(
                void.class, UUID.class, String.class, Instant.class, Mode.class, PositionDecision.Capture.class));
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    // Synthetic open-session calendar with exactly 120 completed bars and a known next session.
    static JsonNode fixture(String code) {
        var src = Json.MAPPER.createObjectNode();
        src.putObject("identity").put("providerCode",code).put("canonicalCode",code).put("listStatus","LISTED");
        src.putArray("adjustmentEvents");
        var cal = src.putArray("calendar");
        var raw = src.putArray("raw");
        var qfq = src.putArray("qfq");
        var date = new MarketWindow(CUTOFF).date().minusDays(120);
        for (int i=0; i<122; i++, date=date.plusDays(1)) {
            cal.addObject().put("calendar_date", date.toString()).put("is_trading_day","1");
            if (i>=120) continue;
            int p=100+i;
            var row = raw.addObject().put("date",date.toString()).put("code",code).put("high",p+2)
                .put("low",p-2).put("close",p).put("open",p-1).put("volume",100).put("amount",1000)
                .put("tradestatus","1").put("adjustflag","3");
            qfq.add(row.deepCopy().put("adjustflag","2"));
        }
        return src;
    }

    static void sleep(int ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new CancellationException(); }
    }

    static final class Sample {
        long start, running, stage, marketWait, marketEnter, marketHold, modelWait, modelHold;
        long techStart, techAndReport, elapsed;
        boolean valid, cached;
        final int slot;
        Sample(int slot) { this.slot = slot; }
        double[] times() {
            return Arrays.stream(new long[]{elapsed, running-start, marketWait, marketHold,
                techAndReport, modelWait, modelHold}).mapToDouble(t -> t/1e6).toArray();
        }
    }

    record Profile(String name, int active, int markets, int models, boolean hot) {}
    static final List<Profile> PROFILES = List.of(
        new Profile("base",2,1,1,false), new Profile("wide",10,1,1,false),
        new Profile("market5",10,5,1,false), new Profile("model5",10,1,5,false),
        new Profile("both5",10,5,5,false), new Profile("hot",2,1,1,true));

    // In-memory substitutes never access JDBC. Market entry timestamp is the first repository call
    // inside synchronized loadMarket. Hold estimate ends at the last call before returning.
    static final class Snapshots extends SnapshotRepository {
        final ConcurrentMap<String,StoredMarket> rows = new ConcurrentHashMap<>();
        Snapshots() { super(null); }
        public void stage(UUID id, String stage) {
            var s = current.get();
            if (stage.equals("MARKET")) s.stage=nanoTime();
            if (stage.equals("DISCLOSURE")) s.techAndReport=nanoTime()-s.techStart;
        }
        public Optional<StoredMarket> dailyMarket(String code, MarketWindow w) {
            var s=current.get();
            s.marketEnter=nanoTime();
            s.marketWait=s.marketEnter-s.stage;
            s.techStart=s.marketEnter; // On hits, validation is included in the post-lookup interval.
            return Optional.ofNullable(rows.get(code));
        }
        public void security(JsonNode node) {}
        public StoredMarket market(String code, JsonNode source, DataQualityValidator.Snapshot snapshot) {
            if (!snapshot.reliable() || !snapshot.fresh()) throw new IllegalStateException(snapshot.gaps().toString());
            var stored = new StoredMarket(UUID.randomUUID(),source,"synthetic");
            rows.put(code, stored);
            var s=current.get();
            s.techStart=nanoTime();
            s.marketHold=s.techStart-s.marketEnter;
            return stored;
        }
        public void finish(UUID id, Map<String,Object> report, UUID market) {
            var s=current.get();
            var indicators=(TechR1.Indicators)report.get("indicators");
            var semantic=(Map<?,?>)report.get("semantic");
            s.cached=Boolean.TRUE.equals(semantic.get("cacheHit"));
            if (!"COMPLETED".equals(report.get("status")) || !"none".equals(report.get("trade_authority"))
                || indicators.ma55().compareTo(new BigDecimal("192"))!=0
                || indicators.ma20().compareTo(new BigDecimal("209.5"))!=0
                || ((List<?>)report.get("candles")).size()!=120 || ((List<?>)report.get("facts")).size()!=1
                || !Objects.equals(s.cached, ((Map<?,?>)report.get("provenance")).get("marketCacheHit")))
                throw new IllegalStateException("invalid report " + semantic.get("reason"));
            s.valid=true;
        }
        public void fail(UUID id,Object error) { throw new IllegalStateException("run failed: "+error); }
    }

    static final class Ledger extends LlmRequestRepository {
        final Map<UUID,String> pending = new HashMap<>();
        final Map<String,Map<String,Object>> entries = new HashMap<>();
        int count;
        Ledger() { super(null); }
        public synchronized Optional<Map<String,Object>> cached(String key) {
            return Optional.ofNullable(entries.get(key));
        }
        public synchronized boolean reserve(UUID id, String key, BigDecimal amount, BigDecimal budget) {
            if (amount.multiply(BigDecimal.valueOf(count+1)).compareTo(budget)>0) return false;
            count++;
            pending.put(id,key);
            return true;
        }
        public synchronized void saveResult(UUID id, Map<String,Object> result) {
            entries.put(pending.remove(id),new LinkedHashMap<>(result));
        }
    }

    static final class Metered extends LlmEvidenceExtractor {
        Metered(String endpoint,Path root,Ledger ledger) {
            super(endpoint,"synthetic-only","gpt-6.1-sol",root.toString(),"",BigDecimal.valueOf(1000),ledger);
        }
        public Map<String,Object> extract(Bundle b, Instant cutoff, Mode m, Map<String,Object> ctx) {
            var s=current.get();
            long start=nanoTime();
            synchronized (this) { // reenter the exact same monitor in super.extract
                long entered=nanoTime();
                s.modelWait=entered-start;
                try { return super.extract(b,cutoff,m,ctx); }
                finally { s.modelHold=nanoTime()-entered; }
            }
        }
    }

    static final class Endpoint implements AutoCloseable {
        final HttpServer server;
        final ExecutorService workers=Executors.newFixedThreadPool(8);
        final AtomicInteger hits=new AtomicInteger();
        final String url;
        Endpoint() throws IOException {
            var fact=Map.of("statement",QUOTE,"classification","DISCLOSED_FACT","impact","POSITIVE",
                "whyItMatters","测试引文核验","asOf","2026-11-09","evidence",
                List.of(Map.of("documentId","fixture","page",1,"quote",QUOTE)));
            var content=Json.write(Map.of("facts",List.of(fact),"followUps",List.of()));
            var body=Json.write(Map.of("choices",List.of(Map.of("finish_reason","stop","message",
                Map.of("content",content))))).getBytes(UTF_8);
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),32);
            server.setExecutor(workers);
            server.createContext("/chat/completions", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    hits.incrementAndGet();
                    sleep(12);
                    exchange.getResponseHeaders().add("Connection","close");
                    exchange.sendResponseHeaders(200,body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            url="http://127.0.0.1:"+server.getAddress().getPort();
        }
        public void close() { server.stop(0); workers.shutdownNow(); }
    }

    static final PositionRepository EMPTY = new PositionRepository(null) {
        public List<Position> candidates(String code) { return List.of(); }
    };
    static final TencentClosingQuote OFFLINE = new TencentClosingQuote() {
        public Optional<Quote> find(String code,MarketWindow window) { throw new AssertionError("unexpected fallback"); }
    };

    static final class Session implements AutoCloseable {
        final Snapshots store=new Snapshots();
        final Ledger ledger=new Ledger();
        final List<AnalysisOrchestrator> services=new ArrayList<>();
        final Profile profile;
        final ExecutorService executor;
        final Semaphore active;
        final Map<String,JsonNode> inputs = new HashMap<>();
        final boolean virtual;
        Session(Profile p, boolean vt, Endpoint server, Path dir) {
            profile=p;
            virtual=vt;
            active=new Semaphore(p.active(),true);
            executor=vt ? Executors.newVirtualThreadPerTaskExecutor() : Executors.newFixedThreadPool(p.active());
            var market=new MarketDataProvider() {
                public JsonNode resolve(String code) { throw new AssertionError(); }
                public JsonNode snapshot(String code, LocalDate from, LocalDate to) {
                    sleep(6);
                    return inputs.get(code);
                }
            };
            var disclosure=new DisclosureProvider(null,null,dir.toString(),1) {
                public Bundle collect(String code,String canonical,Instant cutoff) { sleep(3); return PAGES; }
            };
            var models=new ArrayList<Metered>();
            for (int i=0;i<p.models();i++) models.add(new Metered(server.url,dir.resolve("model"+i),ledger));
            var router=new LlmEvidenceExtractor("","","",dir.toString(),"",BigDecimal.ZERO,null) {
                public Map<String,Object> extract(Bundle b,Instant cutoff,Mode m,Map<String,Object> ctx) {
                    return models.get(current.get().slot%models.size()).extract(b,cutoff,m,ctx);
                }
            };
            for(int i=0;i<p.markets();i++)
                services.add(new AnalysisOrchestrator(market,disclosure,router,store,EMPTY,OFFLINE));
        }

        void execute(Sample s, String code, UUID id, PositionDecision.Capture position) {
            if (virtual) active.acquireUninterruptibly();
            try {
                s.running=nanoTime();
                current.set(s);
                if (Thread.currentThread().isVirtual()!=virtual) throw new AssertionError("wrong worker");
                RUN.invokeExact(services.get(s.slot%services.size()),id,code,CUTOFF,Mode.PRODUCTION,position);
                if (!s.valid) throw new AssertionError("missing terminal state");
                s.elapsed=nanoTime()-s.start;
            } catch (Throwable t) { throw new CompletionException(t); }
            finally { current.remove(); if (virtual) active.release(); }
        }
        // Closed batches prevent an unbounded backlog. Overload is independently checked via real submit().
        long batch(int offset, List<Sample> samples) throws Exception {
            String[] codes=new String[BURST];
            for(int i=0;i<BURST;i++) {
                codes[i]=(600000+offset+i)+".SH";
                inputs.computeIfAbsent(codes[i],Replay::fixture);
            }
            var pending=new ArrayList<CompletableFuture<Void>>();
            long begin=nanoTime();
            for(int i=0;i<BURST;i++) {
                String code=codes[i];
                var s=new Sample(i);
                samples.add(s);
                s.start=nanoTime();
                var position=PositionDecision.Capture.read(EMPTY,code,CUTOFF);
                UUID id=UUID.randomUUID();
                pending.add(CompletableFuture.runAsync(() -> execute(s,code,id,position),executor));
            }
            CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).get(30,TimeUnit.SECONDS);
            return nanoTime()-begin;
        }
        public void close() { executor.close(); services.forEach(AnalysisOrchestrator::stop); }
    }

    static void run(Profile p,boolean vt,Endpoint endpoint,Path root,int batches,PrintWriter out) throws Exception {
        try (var session=new Session(p,vt,endpoint,root.resolve(p.name()))) {
            session.batch(0,new ArrayList<>()); // prefill hot keys and warm the workers
            int before=endpoint.hits.get(), reserved=session.ledger.count;
            var samples=new ArrayList<Sample>();
            long total=0;
            for(int i=1;i<=batches;i++) total+=session.batch(p.hot()?0:i*BURST,samples);
            int expected=p.hot()?0:samples.size();
            if (endpoint.hits.get()-before!=expected || session.ledger.count-reserved!=expected ||
                !session.ledger.pending.isEmpty() || samples.stream().anyMatch(s->s.cached!=p.hot()))
                throw new AssertionError("dispatch or cache mismatch");
            for(var s:samples) {
                out.printf(Locale.ROOT,"%s,%d,%d",p.name(),total,expected);
                for(double t:s.times()) out.printf(Locale.ROOT,",%.6f",t);
                out.println();
            }
            out.flush();
            if(out.checkError()) throw new IOException("sample file");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=4 || !Set.of("pt","vt").contains(args[0])) throw new IllegalArgumentException();
        boolean vt=args[0].equals("vt");
        int batches=Integer.parseInt(args[1]), fork=Integer.parseInt(args[2]);
        Path root=Files.createTempDirectory(Path.of(args[3]).getParent(),"loop-");
        try (var endpoint=new Endpoint(); var out=new PrintWriter(Files.newBufferedWriter(Path.of(args[3])))) {
            out.println("profile,elapsed_ns,http,latency,queue,marketWait,marketHold,postMarket,modelWait,modelHold");
            try (var warm=new Session(PROFILES.get(4),vt,endpoint,root.resolve("warm"))) {
                for(int i=0;i<5;i++) warm.batch(i*BURST,new ArrayList<>());
            }
            var order=new ArrayList<>(PROFILES);
            Collections.rotate(order,fork);
            for(var p:order) run(p,vt,endpoint,root,batches,out);
        } finally {
            try(var files=Files.walk(root)) {
                for(var path:files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}

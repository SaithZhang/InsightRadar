package io.insightradar.v002.analysis;

import io.insightradar.v002.Json;
import io.insightradar.v002.disclosure.DisclosureProvider;
import io.insightradar.v002.intelligence.LlmEvidenceExtractor;
import io.insightradar.v002.market.BaoStockAdapter;
import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/**
 * Sensitivity check using the production ProcessBuilder + stdout path. Two callers only.
 * The Python child reads a synthetic JSON file and waits 6 ms. No BaoStock login.
 */
public final class BridgeCheck {
    static void run(boolean vt, Replay.Endpoint endpoint, Path dir, Path script, String python,
                    Replay.Profile profile, int batches) throws Exception {
        try(var session=new Replay.Session(profile,vt,endpoint,dir)) {
            // Replace the fixture services before any work starts. Retain Replay scheduling and metering.
            session.services.forEach(AnalysisOrchestrator::stop);
            session.services.clear();
            var models=new ArrayList<Replay.Metered>();
            for (int i=0;i<profile.models();i++)
                models.add(new Replay.Metered(endpoint.url,dir.resolve("llm"+i),session.ledger));
            var fanout=new LlmEvidenceExtractor("","","",dir.toString(),"",BigDecimal.ZERO,null) {
                public Map<String,Object> extract(DisclosureProvider.Bundle b,Instant at,Mode mode,Map<String,Object> ctx) {
                    return models.get(Replay.current.get().slot%models.size()).extract(b,at,mode,ctx);
                }
            };
            var disclosure=new DisclosureProvider(null,null,dir.toString(),1) {
                public Bundle collect(String code,String canonical,Instant at) { Replay.sleep(3); return Replay.PAGES; }
            };
            for(int i=0;i<profile.markets();i++) {
                var market=new BaoStockAdapter(python,script.toString());
                session.services.add(new AnalysisOrchestrator(market,disclosure,fanout,session.store,
                    Replay.EMPTY,Replay.OFFLINE));
            }
            session.batch(0,new ArrayList<>());
            var samples=new ArrayList<Replay.Sample>();
            int before=endpoint.hits.get();
            long elapsed=0;
            for (int b=1;b<=batches;b++) elapsed+=session.batch(b*Replay.BURST,samples);
            int n=samples.size();
            if(endpoint.hits.get()-before!=n || session.ledger.count!=n+Replay.BURST ||
               samples.stream().anyMatch(s->s.cached)) throw new AssertionError("invalid calls");
            var times=samples.stream().mapToDouble(s->s.elapsed/1e6).sorted().toArray();
            System.out.printf(Locale.ROOT,"%s,%d,%.4f,%.4f",profile.name(),n,n*1e9/elapsed,times[(int)Math.ceil(.95*n)-1]);
            for(int j:List.of(1,2,3,5,6))
                System.out.printf(Locale.ROOT,",%.4f",samples.stream().mapToDouble(s->s.times()[j]).average().orElseThrow());
            System.out.println();
        }
    }

    public static void main(String[] args) throws Exception {
        boolean vt=args[0].equals("vt");
        int fork=Integer.parseInt(args[1]), batches=Integer.parseInt(args[2]);
        Path dir=Files.createTempDirectory(Path.of(args[3]),"process-");
        try(var endpoint=new Replay.Endpoint()) {
            var script=dir.resolve("fixture.py");
            Files.writeString(script,"""
                import os, sys, time
                code = sys.argv[sys.argv.index('--code') + 1]
                time.sleep(0.006)
                with open(os.path.join(os.path.dirname(__file__),code+'.json'),'rb') as fixture:
                    sys.stdout.buffer.write(fixture.read())
                """);
            for(int i=0;i<(batches+1)*Replay.BURST;i++) {
                String code=(600000+i)+".SH";
                Files.writeString(dir.resolve(code+".json"),Json.write(Replay.fixture(code)));
            }
            var order=new ArrayList<>(List.of(new Replay.Profile("base",2,1,1,false),
                new Replay.Profile("market2",2,2,1,false), new Replay.Profile("model2",2,1,2,false)));
            Collections.rotate(order,fork);
            System.out.println("profile,n,rps,p95,queue,marketWait,marketHold,modelWait,modelHold");
            for(var p:order) run(vt,endpoint,dir.resolve(p.name()),script,args[4],p,batches);
        } finally {
            try(var paths=Files.walk(dir)) {
                for(var p:paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}

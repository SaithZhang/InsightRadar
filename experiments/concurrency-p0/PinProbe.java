package io.insightradar.v002.analysis;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

/** Separate diagnostic fork. Recording is deliberately excluded from throughput runs. */
public final class PinProbe {
    static final int N=80;
    static final String PIN="jdk.VirtualThreadPinned", ENTER="jdk.JavaMonitorEnter";

    static void probe(Path folder, String name, Callable<Integer> task) throws Exception {
        var path=folder.resolve(name+".jfr");
        long elapsed;
        int n;
        try (var r=new Recording()) {
            r.enable(PIN).withThreshold(Duration.ofMillis(1)).withStackTrace();
            r.enable(ENTER).withThreshold(Duration.ofMillis(1)).withStackTrace();
            r.start();
            long start=System.nanoTime();
            n=task.call();
            elapsed=System.nanoTime()-start;
            r.stop();
            r.dump(path);
        }
        int pins=0, market=0, model=0;
        long pinTime=0;
        try (var stream=new RecordingFile(path)) {
            while(stream.hasMoreEvents()) {
                var event=stream.readEvent();
                if (event.getEventType().getName().equals(PIN)) {
                    pins++;
                    pinTime+=event.getDuration().toNanos();
                } else if (event.getEventType().getName().equals(ENTER)) {
                    String lock=event.getClass("monitorClass").getName();
                    if (lock.endsWith(".AnalysisOrchestrator")) market++;
                    if (lock.endsWith("Replay$Metered")) model++;
                }
            }
        }
        System.out.printf(Locale.ROOT,"%s,%d,%.2f,%d,%.2f,%d,%d%n",
            name,n,elapsed/1e6,pins,pinTime/1e6,market,model);
    }

    static int lock(boolean virtual,boolean shared,boolean monitor) throws Exception {
        try(var pool=virtual?Executors.newVirtualThreadPerTaskExecutor():Executors.newFixedThreadPool(20)) {
            var locks=new ReentrantLock[shared?1:20];
            Arrays.setAll(locks,i->new ReentrantLock());
            var tasks=new ArrayList<Future<?>>();
            for(int i=0;i<N;i++) {
                var gate=locks[i%locks.length];
                tasks.add(pool.submit(()->{
                    if(monitor) {
                        synchronized(gate) { Replay.sleep(20); }
                    } else {
                        gate.lock();
                        try { Replay.sleep(20); } finally { gate.unlock(); }
                    }
                }));
            }
            for(var task:tasks) task.get(15,TimeUnit.SECONDS);
        }
        return N;
    }

    public static void main(String[] args) throws Exception {
        boolean virtual=args[0].equals("vt");
        Path root=Files.createDirectories(Path.of(args[1]));
        System.out.println("profile,n,wallMs,pins,pinMs,marketEntries,modelEntries");
        try (var endpoint=new Replay.Endpoint()) {
            // Warm up without JFR. All measured replay requests have unique codes.
            try(var session=new Replay.Session(Replay.PROFILES.get(0),virtual,endpoint,root)) {
                session.batch(0,new ArrayList<>());
            }
            for(var p:Replay.PROFILES.subList(0,2)) {
                try (var session=new Replay.Session(p,virtual,endpoint,root.resolve(p.name()))) {
                    probe(root,p.name(),()-> {
                        var all=new ArrayList<Replay.Sample>();
                        for(int i=0;i<3;i++) session.batch(10*i,all);
                        return all.size();
                    });
                }
            }
        }
        for(boolean shared:List.of(false,true)) {
            for(boolean monitor:List.of(true,false)) {
                String name=(shared?"same":"striped")+(monitor?"Monitor":"Lock");
                probe(root,name,()->lock(virtual,shared,monitor));
            }
        }
    }
}

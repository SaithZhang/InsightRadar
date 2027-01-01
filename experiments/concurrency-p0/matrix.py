"""Run serially, in balanced order. Hot and cold batches never share a ledger."""
import csv, hashlib, os, pathlib, subprocess, sys
from statistics import median, mean
from math import ceil
from collections import defaultdict

D = pathlib.Path(__file__).resolve().parent
TARGET = D / 'target'
CLASSES = TARGET / 'classes'
SERVER = D.parents[1] / 'server' / 'target'
PKG = 'io.insightradar.v002.analysis.'
FLAGS = ['-Xms512m', '-Xmx512m', '-XX:ActiveProcessorCount=4', '-XX:+UseG1GC',
         '-Djdk.virtualThreadScheduler.parallelism=4', '-Dfile.encoding=UTF-8']
TREATMENTS = ['21-pt', '21-vt', '25-pt', '25-vt']
PROFILES = ['base', 'wide', 'market5', 'model5', 'both5', 'hot']
ORDER = [[0,1,3,2], [1,2,0,3], [2,3,1,0], [3,0,2,1]]

def launch(jdk, main, *args):
    cp = os.pathsep.join([str(CLASSES), str(SERVER / 'classes'), (SERVER/'runtime.cp').read_text().strip()])
    return [os.path.join(os.environ['J'+jdk],'bin','java'), *FLAGS, '-cp', cp, PKG+main, *map(str,args)]

def digest():
    h=hashlib.sha256()
    for root in (SERVER/'classes', CLASSES):
        for file in sorted(root.rglob('*.class')):
            if root==SERVER/'classes' or file.name.startswith('Replay'):
                h.update(file.read_bytes())
    return h.hexdigest()

def measure(dest, forks, batches):
    dest.mkdir(parents=True, exist_ok=False)
    initial = digest()
    (dest/'classes.sha256').write_text(initial+'\n')
    for v in ['21','25']:
        j = launch(v,'Replay')[0]
        version = subprocess.check_output([j, '-version'], stderr=subprocess.STDOUT, text=True)
        if f'version "{v}.' not in version:
            raise ValueError(version)
        (dest/f'java{v}.txt').write_text(version)
    for i in range(forks):
        for k in ORDER[i%4]:
            if digest()!=initial:
                raise RuntimeError("bytecode changed during measurement")
            t = TREATMENTS[k]
            print(f'fork {i+1}/{forks}  {t}',flush=True)
            jdk,mode = t.split('-')
            subprocess.run(launch(jdk,'Replay',mode,batches,i,dest/f'{i}-{t}.csv'),check=True,timeout=180)
    summarize(dest,forks,batches)

def summarize(dest,forks,batches):
    rows=defaultdict(list)
    fields=['latency','queue','marketWait','marketHold','postMarket','modelWait','modelHold']
    for i in range(forks):
        for t in TREATMENTS:
            with (dest/f'{i}-{t}.csv').open() as f:
                data=list(csv.DictReader(f))
            if len(data)!=len(PROFILES)*batches*10: raise ValueError("incomplete run")
            for profile in PROFILES:
                xs=[r for r in data if r['profile']==profile]
                n=len(xs)
                if n!=batches*10 or {int(r['http']) for r in xs}!={0 if profile=='hot' else n}:
                    raise ValueError("invalid sample count or unexpected HTTP dispatches")
                duration,={int(r['elapsed_ns']) for r in xs}
                times=sorted(float(r['latency']) for r in xs)
                rows[profile,t].append([n*1e9/duration]+[times[ceil(n*q)-1] for q in (.50,.95,.99)]+
                    [mean(float(r[k]) for r in xs) for k in fields])
    with (dest/'summary.csv').open('w',newline='') as f, (dest/'forks.csv').open('w',newline='') as raw:
        a,b=csv.writer(f),csv.writer(raw)
        keys=['profile','arm','rps','p50','p95','p99']+fields
        a.writerow(keys+['minRps','maxRps'])
        b.writerow(['fork']+keys)
        for (p,t),group in rows.items():
            for i,s in enumerate(group):
                b.writerow([i,p,t,*s])
            lo,hi=min(s[0] for s in group),max(s[0] for s in group)
            a.writerow([p,t,*[round(median(c),3) for c in zip(*group)],round(lo,3),round(hi,3)])

if __name__=='__main__':
    action,folder,forks,batches=sys.argv[1:]
    {'run':measure,'summarize':summarize}[action](pathlib.Path(folder).resolve(),int(forks),int(batches))

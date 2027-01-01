"""Secondary workload. Replaces the in-process market delay with the actual Python transport."""
import csv, statistics
from matrix import launch, TREATMENTS, ORDER, pathlib, subprocess, sys

if __name__=='__main__':
    root=pathlib.Path(sys.argv[1]).resolve()
    root.mkdir(exist_ok=False,parents=True)
    data={}
    for i in range(3):
        for k in ORDER[i]:
            arm=TREATMENTS[k]
            j,m=arm.split('-')
            print('bridge',i,arm,flush=True)
            path=root/f'{i}-{arm}.csv'
            with path.open('w') as f:
                subprocess.run(launch(j,'BridgeCheck',m,i,4,root,sys.executable),stdout=f,check=True,timeout=90)
            with path.open() as f:
                rows=list(csv.DictReader(f))
                if len(rows)!=3 or any(int(r['n'])!=40 for r in rows): raise ValueError(path)
                for row in rows:
                    data.setdefault((row.pop('profile'),arm),[]).append(row)
    with (root/'summary.csv').open('w',newline='') as f:
        w=csv.writer(f)
        w.writerow(['profile','arm',*rows[0]])
        for (p,a),group in data.items():
            assert len(group)==3
            w.writerow([p,a,*[statistics.median(float(r[k]) for r in group) for k in group[0]]])

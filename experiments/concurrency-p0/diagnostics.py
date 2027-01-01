"""Run functional checks then collect JFR in separate, unscored processes."""
from matrix import launch, subprocess, pathlib, sys, TREATMENTS

if __name__=='__main__':
    root=pathlib.Path(sys.argv[1]).resolve()
    root.mkdir(exist_ok=False,parents=True)
    for j in ('21','25'):
        with (root/f'checks-{j}.txt').open('w') as log:
            subprocess.run(launch(j,'SafetyChecks'),check=True,stdout=log,timeout=60)
    for t in TREATMENTS:
        j,m=t.split('-')
        with (root/f'{t}.csv').open('w') as f:
            print('collecting',t,flush=True)
            subprocess.run(launch(j,'PinProbe',m,root/t),check=True,stdout=f,timeout=120)

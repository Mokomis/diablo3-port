"""Measure SurfaceFlinger presentation intervals for D3 Odin or the stock app."""
import argparse, collections, math, re, statistics, subprocess, time

def shell(serial, *args):
    return subprocess.check_output(['adb','-s',serial,'shell',*args], text=True, timeout=8)

def measure(serial, package, seconds):
    layers = shell(serial,'dumpsys SurfaceFlinger --list')
    pattern = r'SurfaceView\[' + re.escape(package) + r'/[^\]]+\]\(BLAST\)#\d+'
    names = re.findall(pattern,layers)
    if len(names)!=1:
        raise SystemExit('Expected one active game surface. Found '+str(names))
    layer=names[0]
    if not re.fullmatch(r'[a-zA-Z0-9./_#\[\]()]+',layer):
        raise SystemExit('Unexpected layer name')
    end=time.monotonic()+seconds
    stamps=set()
    last=None
    samples=0
    while True:
        rows=shell(serial, f"dumpsys SurfaceFlinger --latency '{layer}'").splitlines()
        if len(rows)<2: raise SystemExit('No presentation data available')
        period=int(rows[0])
        frame_times={int(line.split()[1]) for line in rows[1:] if len(line.split())==3}
        frame_times={t for t in frame_times if 0<t<2**62}
        if not frame_times: raise SystemExit('No valid timestamps')
        if last is None:
            stamps.add(max(frame_times))
        elif last not in frame_times:
            raise SystemExit('Sampling gap or surface change. Retry with a stable USB connection.')
        else:
            stamps.update(t for t in frame_times if t>last)
        last=max(frame_times)
        samples+=1
        if time.monotonic()>=end: break
        time.sleep(.4)
    ts=sorted(stamps)
    delta=[(b-a)/1e6 for a,b in zip(ts,ts[1:])]
    if not delta or sum(delta)<seconds*900: raise SystemExit('Not enough fresh timestamps')
    ticks=collections.Counter(round(t*1e6/period) for t in delta)
    print(f'{package}  {1e9/period:.2f} Hz  {len(delta)} intervals over {sum(delta)/1000:.3f}s  {samples} samples')
    print(f'{1000/statistics.mean(delta):.2f} FPS, median {statistics.median(delta):.3f} ms, p95 {sorted(delta)[math.ceil(len(delta)*.95)-1]:.3f} ms, max {max(delta):.3f} ms')
    print('Refresh intervals per present:',dict(sorted(ticks.items())))

if __name__=='__main__':
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('serial')
    ap.add_argument('--stock',action='store_true')
    ap.add_argument('--seconds',type=int,default=15)
    a=ap.parse_args()
    measure(a.serial,'org.diablo3.port' if a.stock else 'org.diablo3.odin',a.seconds)

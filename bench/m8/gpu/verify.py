"""Run from any directory. Only standard-library Python is needed."""
import gzip
import re
from pathlib import Path
from statistics import median

base = Path(__file__).resolve().parent

def read(name):
    with gzip.open(base / (name + '.log.gz'), 'rt') as f:
        return f.read()

def field(line, name):
    return int(re.search(r'\b' + name + r'=(\d+)', line)[1])

for name in ['A', 'B', 'C', 'D1', 'D2']:
    text = read(name)
    # Stop at the first settled diagnostic. B and D1 later leave for photography.
    stop = next(m for m in re.finditer(r'.*STAT .*connected=true .*', text)
                if 'manifest=1624 tiles=1624 published=1624' in m[0] and
                'pending=0 awaiting=0' in m[0])
    diag = stop[0]
    log = text[:stop.end()]
    assert all(item in diag for item in ('errors=0 ', 'fallback=0 ', 'radius=512 ', 'vanilla=8 ', 'voxyDist=16.0 ', 'disabled=false'))
    wire = [tuple(map(int, row)) for row in re.findall(r'WIRE (\d+) (\d+) (\d+) (\d+)', log)]
    pub = [tuple(map(int, row)) for row in re.findall(r'PUB (\d+) (\d+) (\d+)', log)]
    assert len({r[1] for r in wire}) == len(wire) == 1624 - field(diag, 'hits')
    assert sum(r[2] for r in wire) == field(diag, 'compressedBytes')
    assert field(diag, 'used') <= field(diag, 'limit')
    assert all(a[0] >= b[0] for a,b in zip(wire, wire[1:]))
    print(name, diag)
    if wire:
        print('max WIRE gap ms', max(b[3] - a[3] for a,b in zip(wire, wire[1:])))
    print('frames', len(wire), 'first/last receive HEAD ms per level',
          {l:(min(ts), max(ts)) for l in (4,3,2,1) if (ts := [r[3] for r in wire if r[0]==l])})
    print('publish TAIL ms first / roots / all', next(t for t,n,k in pub if n),
          next(t for t,n,k in pub if k == 788), next(t for t,n,k in pub if n == 1624))
    print('heartbeat events since first WIRE', log[log.find('WIRE '):].count('KEEPALIVE ') if wire else 'n/a')
    print('NodeManager warnings including subsequent photography', re.search(r'entire process\): (\d+)',text)[1])
for name in 'ABCD':
    monitor = read('mon' + name)
    values = [float(v) for v in re.findall(r' mspt=([\d.E+-]+)', monitor)]
    print(name, 'RCON full observation window samples / smoothed MSPT median / max',
          len(values), round(median(values), 3), round(max(values), 3))
    print('writable=false samples', monitor.count('writable=false'))

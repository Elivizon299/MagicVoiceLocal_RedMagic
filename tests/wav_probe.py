import hashlib, json, math, struct, sys
from pathlib import Path

for path in sorted(Path(sys.argv[1]).glob("*.wav")):
    b = path.read_bytes()
    if len(b)<12 or b[:4]!=b'RIFF' or b[8:12]!=b'WAVE':
        raise SystemExit(f"not RIFF/WAVE: {path.name}")
    riff = struct.unpack_from("<I",b,4)[0]
    i=12
    fmt=data=None
    chunks=[]
    while i+8<=len(b):
        tag=b[i:i+4].decode("ascii")
        n=struct.unpack_from("<I",b,i+4)[0]
        if i+8+n>len(b): raise SystemExit(f"truncated chunk: {path.name} {tag}")
        chunks.append([tag,n])
        if tag=="fmt ": fmt=struct.unpack_from("<HHIIHH",b,i+8)
        if tag=="data": data=b[i+8:i+8+n]
        i+=8+n+(n&1)
    assert riff+8==len(b) and fmt and data is not None
    code,channels,hz,byte_rate,align,bits=fmt
    assert code==1 and bits==16 and align==channels*2 and byte_rate==hz*align
    values=[v[0] for v in struct.iter_unpack("<h",data)]
    frames=len(data)//align
    print(json.dumps(dict(file=path.name, bytes=len(b), riff_size=riff, chunks=chunks,
        rate=hz, channels=channels, bits=bits, byte_rate=byte_rate, frame_bytes=align,
        data_bytes=len(data), frames=frames, seconds=frames/hz,
        rms=math.sqrt(sum(v*v for v in values)/len(values)) if values else 0,
        peak=max(map(abs,values),default=0), nonzero=sum(v!=0 for v in values),
        sha256=hashlib.sha256(b).hexdigest())))

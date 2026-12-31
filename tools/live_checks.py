"""Synthetic metric plane for the Android --stream/--merge tests. Requires Pillow."""
import argparse
import io
import json
import random
import struct
from pathlib import Path
from PIL import Image

def fixture(root, filtered=False):
    frames = root / "images"
    sparse = root / "sparse" / "0"
    frames.mkdir(parents=True, exist_ok=True)
    sparse.mkdir(parents=True, exist_ok=True)
    # 2m plane, 240px focal length and 8px disparity per step.
    rand = random.Random(17)
    pattern = bytes(rand.randrange(256) for _ in range(440*240))
    names = []
    views = bytearray()
    for i in range(12):
        if filtered and i == 4:
            continue
        name = "frame_%04d.jpg" % i
        names.append(name)
        texture = b"".join(pattern[y*440+i*8:y*440+i*8+320] for y in range(240))
        Image.frombytes("L", (320,240), texture).save(frames / name, quality=96)
        tx = -i/15
        (frames / (name + ".pose")).write_bytes(struct.pack(
            ">qfii11f", 100+i, 0., 320,240,240,240,159.5,119.5,0,0,0,1,tx,0,0))
        views += struct.pack("<i7di", i+1, 1,0,0,0, tx,0,0,1) + name.encode() + bytes(9)
    (frames / "list").write_bytes(("\n".join(names)+"\n").encode())
    (sparse / "images.bin").write_bytes(struct.pack("<Q", len(names))+views)
    (sparse / "cameras.bin").write_bytes(struct.pack("<QiiQQ4d",1,1,1,320,240,240,240,159.5,119.5))
    pts = bytearray(struct.pack("<Q", 200))
    for i in range(200):
        pts += struct.pack("<Q3d3BdQ",i+1,(i%20-8)*.14,(i//20-5)*.18,2.,100,100,100,0.,0)
    (sparse / "points3D.bin").write_bytes(pts)

def verify(root):
    with (root / "preview").open("rb") as stream:
        previews, timings = 0, []
        for _ in range(12):
            pairs, count, ms, n = map(int, stream.readline().split())
            timings.append(ms)
            if n:
                with Image.open(io.BytesIO(stream.read(n))) as im:
                    assert im.size == (160,120)
                    im.verify()
                previews += 1
        assert not stream.read(1) and count > 100 and pairs > 0 and previews >= 8
        print("previews", previews, "milliseconds", timings, "confirmed", count)
    for mode in ("full","filtered"):
        stats = json.loads((root / (mode+".json")).read_text())
        assert stats["cache"] == (mode=="full") and stats["added"] > 100
        data = (root / (mode+".bin")).read_bytes()
        orig = (root / mode / "sparse/0/points3D.bin").read_bytes()
        assert data[8:len(orig)] == orig[8:]
        added = struct.unpack_from("<Q",data)[0]-200
        assert added == stats["added"] and len(data)==len(orig)+added*51
        records = list(struct.iter_unpack("<Q3d3BdQ",data[len(orig):]))
        assert all(row[0]==201+i for i,row in enumerate(records))
        assert sum(abs(row[3]-2)>.075 for row in records) < .05 * added
        print(mode,stats)

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("folder", type=Path)
    parser.add_argument("--verify",action="store_true")
    args=parser.parse_args()
    if args.verify:
        verify(args.folder)
    else:
        for mode in ("full","filtered"):
            fixture(args.folder/mode, mode=="filtered")

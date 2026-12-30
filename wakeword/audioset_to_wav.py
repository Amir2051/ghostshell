"""Decode AudioSet parquet shards to 16 kHz mono WAVs for background noise."""
import io, sys, pathlib
import numpy as np, pyarrow.parquet as pq, soundfile as sf, librosa

src, dst = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
dst.mkdir(parents=True, exist_ok=True)
n = 0
for f in sorted(src.glob("*.parquet")):
    pf = pq.ParquetFile(f)
    for batch in pf.iter_batches(batch_size=64):
        col = batch.column("audio").to_pylist()
        for i, a in enumerate(col):
            try:
                data, sr = sf.read(io.BytesIO(a["bytes"]), dtype="float32")
                if data.ndim > 1: data = data.mean(axis=1)
                if sr != 16000: data = librosa.resample(data, orig_sr=sr, target_sr=16000)
                sf.write(dst / f"{f.stem}_{n:06d}.wav", (np.clip(data, -1, 1) * 32767).astype(np.int16), 16000)
                n += 1
            except Exception as e:
                print("skip", e, file=sys.stderr)
    print(f.name, "->", n, "clips", flush=True)

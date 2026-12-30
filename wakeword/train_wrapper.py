"""Runs openwakeword.train with "miya" added to the pronunciation dictionary."""
import runpy, sys
import pronouncing
pronouncing.init_cmu()
for w, p in {"miya": ["M IY1 Y AH0", "M AY1 AH0"], "miyagi": ["M IY0 Y AA1 G IY0"]}.items():
    pronouncing.lookup.setdefault(w, []).extend(p)
    pronouncing.pronunciations.extend((w, x) for x in p)
import soundfile, torch, torchaudio
def _load(path, *a, **k):
    data, sr = soundfile.read(str(path), dtype="float32", always_2d=True)
    return torch.from_numpy(data.T.copy()), sr
torchaudio.load = _load
class _Info:
    def __init__(self, i): self.sample_rate, self.num_frames, self.num_channels = i.samplerate, i.frames, i.channels
torchaudio.info = lambda path, *a, **k: _Info(soundfile.info(str(path)))
_export = torch.onnx.export
def _export_legacy(*a, **k):
    k.setdefault("dynamo", False)
    return _export(*a, **k)
torch.onnx.export = _export_legacy
sys.argv = ["openwakeword.train"] + sys.argv[1:]
runpy.run_module("openwakeword.train", run_name="__main__")

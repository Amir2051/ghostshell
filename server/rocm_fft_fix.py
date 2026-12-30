"""ROCm on the RX 6700 XT (gfx1031, run as gfx1030) has no rocFFT kernels, so torch.fft / stft on the
GPU fail with "CUDA driver error: 209". This runs those few calls on the CPU and moves the result
back; everything else (the model itself) stays on the GPU. Import before using the model."""
import torch

def _cpu(fn):
    def wrap(*a, **k):
        tensors = [v for v in list(a) + list(k.values()) if isinstance(v, torch.Tensor)]
        dev = next((v.device for v in tensors if v.is_cuda), None)
        if dev is None:
            return fn(*a, **k)
        a = tuple(v.cpu() if isinstance(v, torch.Tensor) else v for v in a)
        k = {key: (v.cpu() if isinstance(v, torch.Tensor) else v) for key, v in k.items()}
        out = fn(*a, **k)
        return out.to(dev) if isinstance(out, torch.Tensor) else out
    return wrap

for _name in ("fft", "ifft", "rfft", "irfft", "fftn", "ifftn", "rfftn", "irfftn"):
    setattr(torch.fft, _name, _cpu(getattr(torch.fft, _name)))
torch.stft = _cpu(torch.stft)
torch.istft = _cpu(torch.istft)
torch.functional.stft = torch.stft

# torchaudio's Kaldi features (used to fingerprint the reference voice) do their own FFTs.
try:
    import torchaudio.compliance.kaldi as _kaldi
    for _name in ("fbank", "spectrogram", "mfcc"):
        setattr(_kaldi, _name, _cpu(getattr(_kaldi, _name)))
except ImportError:
    pass

# The absolute value of a complex tensor has no GPU kernel either: compute it from the real and
# imaginary parts, which works on the GPU.
_tabs = torch.Tensor.abs
_fabs = torch.abs

def _cabs(x, *a, **k):
    if isinstance(x, torch.Tensor) and x.is_cuda and x.is_complex():
        return torch.view_as_real(x).pow(2).sum(-1).sqrt()
    return _fabs(x, *a, **k)

torch.abs = _cabs
torch.Tensor.abs = lambda self, *a, **k: _cabs(self) if (self.is_cuda and self.is_complex()) else _tabs(self, *a, **k)

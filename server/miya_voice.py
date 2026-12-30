"""MIYA's free, local voice: Chatterbox (MIT, Resemble AI) speaking in the voice from her saved
reference clips. Runs on the PC (AMD GPU via ROCm, or CPU) and answers only on 127.0.0.1.

  POST /speak  {"text": "..."}  ->  audio/mpeg (MP3)
  GET  /health                  ->  {"ok": true, "device": "cuda" | "cpu"}

Start (from its own environment):
  HSA_OVERRIDE_GFX_VERSION=10.3.0 ~/ghost-voice/chatterbox-env/bin/python miya_voice.py
The relay (ghost_relay.py) uses it first for speech and falls back to ElevenLabs if it is down.
"""
import http.server, io, json, os, pathlib, subprocess, sys, threading

VOICE_DIR = pathlib.Path(os.environ.get("MIYA_VOICE_DIR", pathlib.Path.home() / "ghost-voice" / "miya"))
REFERENCE = VOICE_DIR / "miya_reference_all.wav"
PORT = int(os.environ.get("MIYA_VOICE_PORT", "19420"))
MAX_CHARS = 600

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import rocm_fft_fix  # noqa: E402,F401  (must come before the model: works around missing ROCm kernels)
import torch, torchaudio  # noqa: E402

# MIYA_VOICE_MODEL: "turbo" (default, faster) or "standard" (a little more expressive, ~1.5x slower).
KIND = os.environ.get("MIYA_VOICE_MODEL", "turbo")
device = "cuda" if torch.cuda.is_available() and os.environ.get("MIYA_VOICE_CPU") != "1" else "cpu"
print("loading Chatterbox", KIND, "on", device, flush=True)
if KIND == "standard":
    from chatterbox.tts import ChatterboxTTS
    model = ChatterboxTTS.from_pretrained(device=device)
    model.prepare_conditionals(str(REFERENCE), exaggeration=0.5)
    GEN = dict(exaggeration=0.5, cfg_weight=0.5)
else:
    from chatterbox.tts_turbo import ChatterboxTurboTTS
    model = ChatterboxTurboTTS.from_pretrained(device=device)
    model.prepare_conditionals(str(REFERENCE))
    GEN = {}
lock = threading.Lock()
print("MIYA voice ready on 127.0.0.1:%d" % PORT, flush=True)


def speak(text):
    with lock, torch.inference_mode():
        wav = model.generate(text, **GEN)
    buf = io.BytesIO()
    torchaudio.save(buf, wav.cpu(), model.sr, format="wav")
    # WAV -> MP3 (the app plays MP3), through ffmpeg.
    mp3 = subprocess.run(["ffmpeg", "-v", "error", "-f", "wav", "-i", "pipe:0", "-b:a", "96k", "-f", "mp3", "pipe:1"],
                         input=buf.getvalue(), capture_output=True, check=True).stdout
    return mp3


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        sys.stderr.write("miya-voice %s\n" % (fmt % args))

    def reply(self, code, body, ctype):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self.reply(200, json.dumps({"ok": True, "device": device, "model": KIND}).encode(), "application/json")
        else:
            self.reply(404, b"{}", "application/json")

    def do_POST(self):
        if self.path != "/speak":
            return self.reply(404, b"{}", "application/json")
        try:
            n = int(self.headers.get("Content-Length", "0"))
            text = json.loads(self.rfile.read(min(n, 8192)))["text"].strip()[:MAX_CHARS]
            if not text:
                raise ValueError("empty text")
            self.reply(200, speak(text), "audio/mpeg")
        except Exception as e:  # report, keep serving
            self.reply(500, json.dumps({"error": str(e)[:200]}).encode(), "application/json")


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()

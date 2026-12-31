"""GhostShell relay: lets the tablet reach a local OpenAI-compatible model server over Tailscale.

- Listens only on the Tailscale address; accepts only Tailscale peers (100.64.0.0/10).
- Forwards only GET /health and POST /v1/chat/completions to the model server on 127.0.0.1
  (llama.cpp's llama-server, or any OpenAI-compatible server).
- Adds the API key, if the server needs one, on the PC side; the tablet never sees it.
- Forces stream=false and caps max_tokens so GHOST holds the single model slot briefly.
- POST /tts turns GHOST's replies into speech with ElevenLabs (optional). The key lives in the
  project's .env on the PC only; results are cached so repeats cost nothing.
- POST /tool (web, news, images, videos, weather, page, places, reverse, mail) and POST /vision (camera questions) serve the tablet's tools.

Usage: python3 ghost_relay.py --listen <tailscale-ip>:8080 --gate <model-server-port> [--key-file <path>]
"""
import argparse
import hashlib
import hmac
import threading
import os
import pathlib
import urllib.parse
import urllib.request
import http.client
import http.server
import ipaddress
import json
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))  # -I drops the script dir
import eleven_key  # noqa: E402
import ghost_tools  # noqa: E402
import ghost_vision  # noqa: E402

TAILNET = ipaddress.ip_network("100.64.0.0/10")
# Home-network fallback (works with no internet): private addresses only, and only with the app's token.
PRIVATE = [ipaddress.ip_network(n) for n in ("192.168.0.0/16", "10.0.0.0/8", "172.16.0.0/12")]
MAX_REQUEST = 32768
MAX_TOKENS = 512
CONF = pathlib.Path.home() / ".config" / "ghostshell"
TTS_CACHE = pathlib.Path.home() / ".cache" / "ghostshell-tts"
MAX_TTS_CHARS = 600


LOCAL_VOICE = os.environ.get("GHOST_LOCAL_VOICE", "http://127.0.0.1:19420")


def local_tts(text):
    """MIYA's free local voice (miya_voice.py, Chatterbox). Returns MP3 bytes, or None if it is not running."""
    if not LOCAL_VOICE:
        return None
    h = hashlib.sha256(("local|%s" % text).encode()).hexdigest()
    cached = TTS_CACHE / (h + ".mp3")
    if cached.is_file():
        return cached.read_bytes()
    try:
        req = urllib.request.Request(LOCAL_VOICE + "/speak", data=json.dumps({"text": text}).encode(),
                                     method="POST", headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=40) as r:
            audio = r.read(10_000_000)
    except Exception as e:
        sys.stderr.write("local voice unavailable: %s\n" % e)
        return None
    TTS_CACHE.mkdir(parents=True, exist_ok=True)
    cached.write_bytes(audio)
    return audio


def eleven_tts(text):
    """Returns MP3 bytes for text, from cache or ElevenLabs. Raises if not configured."""
    key = eleven_key.api_key()
    vf = CONF / "elevenlabs.voice"
    # Until a GHOST voice is designed, use Daniel, ElevenLabs' pre-made British male voice.
    voice = vf.read_text().strip() if vf.is_file() else os.environ.get("GHOST_TTS_VOICE", "onwK4e9ZLuTAKqWW03F9")
    model = os.environ.get("GHOST_TTS_MODEL", "eleven_flash_v2_5")
    h = hashlib.sha256(("%s|%s|%s" % (voice, model, text)).encode()).hexdigest()
    cached = TTS_CACHE / (h + ".mp3")
    if cached.is_file():
        return cached.read_bytes()
    body = json.dumps({
        "text": text, "model_id": model,
        "voice_settings": {"stability": 0.55, "similarity_boost": 0.8, "style": 0.25, "use_speaker_boost": True},
    }).encode()
    req = urllib.request.Request(
        "https://api.elevenlabs.io/v1/text-to-speech/%s?output_format=mp3_44100_128" % voice,
        data=body, method="POST",
        headers={"xi-api-key": key, "Content-Type": "application/json", "Accept": "audio/mpeg"})
    with urllib.request.urlopen(req, timeout=20) as r:
        audio = r.read(5_000_000)
    TTS_CACHE.mkdir(parents=True, exist_ok=True)
    cached.write_bytes(audio)
    return audio


ELEVEN_PAUSED_UNTIL = 0.0


def voice_order():
    """~/.config/ghostshell/voice.order: "eleven" = ElevenLabs first (most human), anything else = free voice first."""
    f = CONF / "voice.order"
    return f.read_text().strip().lower() if f.is_file() else "local"


def speak_any(text):
    """Speech in the preferred voice, falling back to the other one. If ElevenLabs fails (credits used up,
    no internet), it is skipped for an hour and the free local voice takes over."""
    global ELEVEN_PAUSED_UNTIL
    if voice_order() == "eleven" and time.time() >= ELEVEN_PAUSED_UNTIL:
        try:
            return eleven_tts(text)
        except FileNotFoundError:
            pass
        except Exception as e:
            sys.stderr.write("ElevenLabs unavailable, using local voice for an hour: %s\n" % e)
            ELEVEN_PAUSED_UNTIL = time.time() + 3600
        audio = local_tts(text)
        if audio is None:
            raise RuntimeError("no voice available")
        return audio
    return local_tts(text) or eleven_tts(text)


class Relay(http.server.BaseHTTPRequestHandler):
    server_version = "GhostRelay/1.0"

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s\n" % (self.client_address[0], fmt % args))

    def allowed(self):
        try:
            ip = ipaddress.ip_address(self.client_address[0])
        except ValueError:
            return False
        if ip in TAILNET:
            return True
        token = getattr(self.server, "lan_token", "")
        return bool(token) and any(ip in n for n in PRIVATE) and \
            hmac.compare_digest(self.headers.get("X-Ghost-Token", ""), token)

    def reply(self, status, raw, ctype="application/json"):
        if isinstance(raw, dict):
            raw = json.dumps(raw).encode()
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def gate(self, method, path, body=None, timeout=120):
        c = http.client.HTTPConnection("127.0.0.1", self.server.gate_port, timeout=timeout)
        try:
            headers = {"Connection": "close"}
            if self.server.key:
                headers["Authorization"] = "Bearer " + self.server.key
            if body is not None:
                headers["Content-Type"] = "application/json"
            c.request(method, path, body, headers)
            r = c.getresponse()
            return r.status, r.read(300000)
        finally:
            c.close()

    def do_GET(self):
        if not self.allowed():
            return self.reply(403, {"error": "forbidden"})
        if self.path != "/health":
            return self.reply(404, {"error": "not_found"})
        try:
            status, data = self.gate("GET", "/health", timeout=5)
            self.reply(status, data)
        except Exception:
            self.reply(503, {"error": "gate_unreachable"})

    def do_POST(self):
        if not self.allowed():
            return self.reply(403, {"error": "forbidden"})
        if self.path == "/tts":
            return self.tts()
        if self.path == "/tool":
            return self.tool()
        if self.path == "/vision":
            return self.vision()
        if self.path != "/v1/chat/completions":
            return self.reply(404, {"error": "not_found"})
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= MAX_REQUEST:
                return self.reply(413, {"error": "request_size"})
            p = json.loads(self.rfile.read(size))
            if not isinstance(p, dict) or not isinstance(p.get("messages"), list):
                raise ValueError
        except (ValueError, UnicodeError):
            return self.reply(400, {"error": "invalid_request"})
        p["stream"] = False
        p["max_tokens"] = min(int(p.get("max_tokens") or MAX_TOKENS), MAX_TOKENS)
        body = json.dumps(p).encode()
        if len(body) > MAX_REQUEST:
            return self.reply(413, {"error": "request_size"})
        try:
            status, data = self.gate("POST", "/v1/chat/completions", body)
            self.reply(status, data)
        except Exception:
            self.reply(503, {"error": "gate_unreachable"})


    def tts(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 8192:
                return self.reply(413, {"error": "request_size"})
            p = json.loads(self.rfile.read(size))
            text = str(p.get("text", "")).strip()[:MAX_TTS_CHARS]
            free_only = p.get("free") is True
            if not text:
                raise ValueError
        except (ValueError, UnicodeError, AttributeError):
            return self.reply(400, {"error": "invalid_request"})
        try:
            if free_only:
                # Pre-made phrases never spend ElevenLabs credits.
                audio = local_tts(text)
                if audio is None:
                    return self.reply(503, {"error": "local_voice_unavailable"})
                return self.reply(200, audio, "audio/mpeg")
            self.reply(200, speak_any(text), "audio/mpeg")
        except FileNotFoundError:
            self.reply(503, {"error": "tts_not_configured"})
        except Exception as e:
            sys.stderr.write("tts failed: %s\n" % e)
            self.reply(502, {"error": "tts_failed"})


    def tool(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 8192:
                return self.reply(413, {"error": "request_size"})
            p = json.loads(self.rfile.read(size))
            name = str(p.get("name", ""))
            if name not in ("web", "weather", "page", "places", "reverse", "mail", "news", "images", "videos", "convert", "trivia", "joke", "word", "aegis"):
                raise ValueError
        except (ValueError, UnicodeError, AttributeError):
            return self.reply(400, {"error": "invalid_request"})
        r = ghost_tools.run(name, p)
        self.reply(200, r if isinstance(r, dict) else {"result": r})
    def vision(self):
        """Body: raw JPEG. Optional question in the X-Question header (URL-encoded)."""
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= ghost_vision.MAX_IMAGE:
                return self.reply(413, {"error": "request_size"})
            jpeg = self.rfile.read(size)
            q = urllib.parse.unquote(self.headers.get("X-Question", ""))[:300]
        except (ValueError, UnicodeError):
            return self.reply(400, {"error": "invalid_request"})
        try:
            self.reply(200, {"result": ghost_vision.describe(jpeg, q)})
        except Exception as e:
            sys.stderr.write("vision failed: %s\n" % e)
            self.reply(200, {"result": "The PC's vision model failed (%s)." % e.__class__.__name__})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--listen", required=True, help="ip:port, must be a Tailscale address")
    ap.add_argument("--gate", type=int, default=19235, help="port of the model server on 127.0.0.1")
    ap.add_argument("--key-file", help="file holding the model server's API key, if it needs one")
    ap.add_argument("--lan", help="optional ip:port for the home-network fallback, e.g. 0.0.0.0:8090")
    ap.add_argument("--lan-token-file", help="file holding the token the app must send on the home network")
    a = ap.parse_args()
    host, port = a.listen.rsplit(":", 1)
    if ipaddress.ip_address(host) not in TAILNET:
        ap.error("listen address must be on the Tailscale network")
    key = ""
    if a.key_file:
        with open(a.key_file) as f:
            key = f.read().strip()
    srv = http.server.ThreadingHTTPServer((host, int(port)), Relay)
    srv.key = key
    srv.gate_port = a.gate
    print("ghost relay on %s -> 127.0.0.1:%d" % (a.listen, a.gate), flush=True)
    if a.lan:
        if not a.lan_token_file:
            ap.error("--lan needs --lan-token-file")
        with open(a.lan_token_file) as f:
            token = f.read().strip()
        if len(token) < 24:
            ap.error("the LAN token is too short")
        lhost, lport = a.lan.rsplit(":", 1)
        lan = http.server.ThreadingHTTPServer((lhost, int(lport)), Relay)
        lan.key = key
        lan.gate_port = a.gate
        lan.lan_token = token
        threading.Thread(target=lan.serve_forever, daemon=True).start()
        print("home-network fallback on %s (token required)" % a.lan, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()

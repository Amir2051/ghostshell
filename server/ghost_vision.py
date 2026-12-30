"""Camera vision for GhostShell: describes a photo from the tablet with Qwen2.5-VL-7B on the PC GPU.

The vision model is started only when a photo arrives and stopped after IDLE_STOP seconds without
one, so it shares the GPU with the 35B as little as possible. Photos are kept in memory only.
Paths can be changed with GHOST_VISION_MODEL, GHOST_VISION_MMPROJ and GHOST_LLAMA_SERVER.
"""
import base64
import json
import os
import pathlib
import subprocess
import threading
import time
import urllib.request

HOME = pathlib.Path.home()
SNAP = next((HOME / ".cache/huggingface/hub/models--ggml-org--Qwen2.5-VL-7B-Instruct-GGUF/snapshots").glob("*"), None) \
    if (HOME / ".cache/huggingface/hub/models--ggml-org--Qwen2.5-VL-7B-Instruct-GGUF/snapshots").is_dir() else None
MODEL = os.environ.get("GHOST_VISION_MODEL", str(SNAP / "Qwen2.5-VL-7B-Instruct-Q4_K_M.gguf") if SNAP else "")
MMPROJ = os.environ.get("GHOST_VISION_MMPROJ", str(SNAP / "mmproj-Qwen2.5-VL-7B-Instruct-Q8_0.gguf") if SNAP else "")
SERVER = os.environ.get("GHOST_LLAMA_SERVER", str(HOME / "llama-vulkan/llama-b13584/llama-server"))
PORT = int(os.environ.get("GHOST_VISION_PORT", "19410"))
IDLE_STOP = 300
MAX_IMAGE = 2_500_000

_lock = threading.Lock()
_proc = None
_last = 0.0


def configured():
    return all(pathlib.Path(p).is_file() for p in (MODEL, MMPROJ, SERVER) if p) and MODEL and MMPROJ


def _healthy():
    try:
        with urllib.request.urlopen("http://127.0.0.1:%d/health" % PORT, timeout=2) as r:
            return json.load(r).get("status") == "ok"
    except Exception:
        return False


def _start():
    global _proc
    if _proc and _proc.poll() is None and _healthy():
        return
    if _proc and _proc.poll() is None:
        _proc.terminate()
    args = [SERVER, "-m", MODEL, "--mmproj", MMPROJ, "--device", "Vulkan0", "-ngl", "99", "-c", "4096",
            "--host", "127.0.0.1", "--port", str(PORT), "--parallel", "1", "--no-webui", "--log-disable", "--jinja"]
    _proc = subprocess.Popen(args, env={**os.environ, "LD_LIBRARY_PATH": str(pathlib.Path(SERVER).parent)},
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    for _ in range(120):
        if _proc.poll() is not None:
            raise RuntimeError("vision model exited while loading")
        if _healthy():
            return
        time.sleep(1)
    raise RuntimeError("vision model did not start")


def _reaper():
    global _proc
    while True:
        time.sleep(20)
        with _lock:
            if _proc and _proc.poll() is None and time.time() - _last > IDLE_STOP:
                _proc.terminate()
                try:
                    _proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    _proc.kill()
                _proc = None


threading.Thread(target=_reaper, daemon=True).start()


def describe(jpeg, question):
    """Returns a short description of the photo, answering [question] if given."""
    global _last
    if not configured():
        return "Vision isn't set up on the PC (Qwen2.5-VL model files not found)."
    if not jpeg or len(jpeg) > MAX_IMAGE:
        return "The photo was empty or too large."
    q = (question or "").strip()[:300] or "Describe what you see."
    with _lock:
        _last = time.time()
        _start()
        body = json.dumps({
            "messages": [
                {"role": "system", "content": "You describe photos taken by a tablet camera for a voice assistant. "
                 "Be factual and concise (2-4 sentences). Read any clearly visible text. Don't guess who a person is; "
                 "describe people only by appearance and what they are doing."},
                {"role": "user", "content": [
                    {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + base64.b64encode(jpeg).decode()}},
                    {"type": "text", "text": q},
                ]},
            ],
            "max_tokens": 220, "temperature": 0.2, "stream": False,
        }).encode()
        req = urllib.request.Request("http://127.0.0.1:%d/v1/chat/completions" % PORT, data=body,
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=120) as r:
            out = json.load(r)["choices"][0]["message"]["content"].strip()
        _last = time.time()
        return out or "I couldn't make anything out."

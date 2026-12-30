"""Finds the ElevenLabs API key for GhostShell's PC-side scripts. The key never goes to the tablet.

Order: ELEVENLABS_API_KEY in the environment, then the project's .env (written by
`npx @elevenlabs/cli onboard init`), then the older ~/.config/ghostshell/elevenlabs.key.
"""
import os
import pathlib

ENV_FILE = pathlib.Path(__file__).resolve().parent.parent / ".env"
LEGACY = pathlib.Path.home() / ".config" / "ghostshell" / "elevenlabs.key"


def load_env_file(path=ENV_FILE):
    """Puts KEY=VALUE lines from the env file into os.environ, without overriding existing values."""
    try:
        lines = path.read_text().splitlines()
    except OSError:
        return
    for line in lines:
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        k = k.strip().removeprefix("export ").strip()
        v = v.strip().strip('"').strip("'")
        os.environ.setdefault(k, v)


def api_key():
    load_env_file()
    key = os.environ.get("ELEVENLABS_API_KEY", "").strip()
    if key:
        return key
    return LEGACY.read_text().strip()  # raises if nothing is configured

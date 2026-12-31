# GhostShell

A futuristic home-screen launcher for Android tablets with two built-in AI assistants:

- **MIYA** runs entirely on the tablet (Qwen3-1.7B through llama.cpp). Wake her by saying a wake word.
- **GHOST** is a larger model on your own PC, reached privately over [Tailscale](https://tailscale.com).
  When the PC is unreachable, MIYA answers instead.

Built and tested on a Samsung Galaxy Tab S9 FE (6 GB RAM, Android 16). Any arm64 Android 8+ device
with 6 GB of RAM should work; MIYA needs about 1.5 GB of free memory.

## What it does

- **Aurora home screen**: frosted glass in cyan, a large clock, MIYA as a **live anime character** (idle, listening, thinking and talking loops; `avatar holo` brings back the hologram, which breathes, tilts her head, her hair sways, her eyes glance around and her lips move as she speaks) whose colour changes every 10 seconds (`avatar cycle` also changes her shape: hologram, orb, robot, ghost, cat, crystal; `avatar <shape>` keeps one), an **Orbit drawer** with every app (swipe up or tap *All apps*), sorted into Comms, Media, Web, Tools, Games and Other with neon ring icons, and
  reacts to her state (listening, hearing, thinking, speaking), a dock of round app icons, a command
  bar and GhostShell's own frosted-glass keyboard (`keyboard system` switches to the normal one).
  `theme classic` switches to the original green terminal with floating apps.
- **Lock screen**: an animated arc-reactor HUD (rings, radar sweep, rings of scrolling code, power, systems and security panels), over Android's own lock (fingerprint, PIN, optional voice ID). MIYA's live avatar sits in the core by default; `change my lock screen picture` puts your own picture there, `set my callsign to Neo` names you on it (`reset my lock screen picture` / `reset my callsign` to undo).
- **Pull-down HUD panel**: swipe down on the home screen for GhostShell's own quick settings: Wi-Fi, Bluetooth, airplane, rotate, do not disturb, lock, settings, a talk-to-MIYA tile, brightness and volume bars, and your latest notifications. Draw a circle with one finger to open the app menu.
- **Hand gestures (experimental, off by default)**: `turn on hand gestures` watches the front camera only while the home screen is showing: open palm opens the app menu, a fist closes it. Runs on the tablet with Google's MediaPipe; no frames are saved or sent.
- **Important alerts through Do Not Disturb**: prayer wake-ups, reminders and camera alerts play as alarms, so they're heard in Do Not Disturb; in total silence MIYA briefly switches it to alarms-only and restores it. `respect do not disturb` turns this off.
- **Prayer wake-ups**: when [Muslim Pro](https://www.muslimpro.com) posts a prayer alert (or, as a backup, at times MIYA works out from the tablet's location), the screen turns on over the lock screen, MIYA calls you at alarm volume, the Makkah adhan plays, and she keeps calling, louder each time, until you say "I'm up" or tap the button. "Five more minutes" snoozes. `only wake me for fajr`, `turn off the adhan`, `prayer times`, `test the fajr wake-up`.
- **Learns how you talk**, on the tablet only: listens harder for the words you use, picks the guess that sounds like you, remembers corrections ("no, I said …") and tells the assistant your style. `what have you learned about how I talk`, `forget how I talk`.
- **Always-on wake word** with [openWakeWord](https://github.com/dscripka/openWakeWord), all on-device.
- **Tools** the assistants use on their own: open apps (and search inside YouTube, Maps, Play Store,
  Spotify), alarms, timers and reminders, battery, storage and network status, volume, brightness,
  Do Not Disturb, long-term memory, notes and to-dos, web search and browsing, news, image and video search (shown as tappable thumbnails), weather, reading web
  pages, the camera, a morning briefing (also spoken daily at a set time), routines (goodnight, focus, movie or your own), replying to chats (always confirmed first), translation, maths and unit/currency conversion, reading text through the camera, playing music by name, trivia, jokes and bedtime stories, optional control of an [AegisGraph](https://github.com/Amir2051/aegisgraph) server (status, tasks, reports, new investigations and the kill-switch; approvals stay in its console), your location and places nearby (OpenStreetMap), directions, and reading your
  recent chats and emails.
- **Camera vision**: "who's in front of me?" takes a photo and a vision model on your PC describes it.
  Photos are never saved.
- **Face recognition**, on-device only, for people you enroll with their consent. Only face prints
  (128 numbers per photo) are stored, never the photos.
- **Voice ID** (CAM++) to unlock GhostShell's lock screen or to lock the tablet by voice.
- **Notification access**: read and reply to messages, media controls, calendar and contacts, and
  spoken alerts from camera apps.
- **Free local voice** (`server/miya_voice.py`): Chatterbox Turbo (MIT) speaks replies in any voice you own from a short
  reference clip, on your PC's GPU (works on AMD via ROCm, see `server/rocm_fft_fix.py`), or **ElevenLabs** for the most
  natural voice: put `eleven` in `~/.config/ghostshell/voice.order` to use ElevenLabs first, with the free voice taking over
  if credits run out. The tablet fetches speech sentence by sentence, keeps short lines it has heard so they replay
  instantly (even offline), and falls back to the most natural installed Android voice when the PC can't be reached.

## How it fits together

```
Tablet (GhostShell APK)                         Your PC
  MIYA: Qwen3-1.7B, llama.cpp (JNI)                ghost_relay.py  (listens on Tailscale only)
  wake word, voice ID, face ID (ONNX Runtime)  ──►    /v1/chat/completions ─► llama-server (GHOST)
  camera, tools, reminders                            /tool    web · weather · page
                                                      /vision  Qwen2.5-VL, started on demand
                                                      /tts     local voice (miya_voice.py), else ElevenLabs
```

The PC side is optional. Without it, MIYA still works: wake word, tools, reminders, memory, face
recognition. Web lookups, camera descriptions and GHOST need the PC.

## Build the app

You need the Android SDK (platform 34), NDK 27.0.12077973, CMake 3.22.1, JDK 17 or newer and Gradle 8.x.

```bash
scripts/get-llama.sh                  # clones llama.cpp b13548 into third_party/
echo "sdk.dir=$HOME/Android/Sdk" >> local.properties
echo "ghost.server=100.x.y.z:8080" >> local.properties   # optional: your PC's Tailscale IP and relay port
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`local.properties` stays on your machine. You can also set the PC address later in the app with
`server 100.x.y.z:8080`.

**Signing**: if `keystore/ghostshell.keystore` exists it signs every build, so updates install over
the old version and keep the app's data. Otherwise the standard debug key is used. Keep your keystore
backed up and out of git.

## Install the models

```bash
scripts/fetch-models.sh               # about 1.2 GB, checked by SHA-256
scripts/install-models.sh             # copies them into the app over USB (debug build)
```

Then open GhostShell, press Home and choose it as the default home app, and type `access` to grant
notification, camera, contacts and calendar access.

## Wake word

The default wake word is openWakeWord's pre-trained "hey jarvis". `wake` lists the models on the
tablet, and `wake 0.4` changes the sensitivity.

To train your own phrase, see `wakeword/`. `hey_miya.yml` is the config used for "Hey Miya". Follow
openWakeWord's
[training guide](https://github.com/dscripka/openWakeWord/blob/main/notebooks/automatic_model_training.ipynb),
run it through `train_wrapper.py` (it adds custom pronunciations and works around newer torch and
torchaudio versions), copy the resulting `.onnx` into the tablet's `files/wake/`, and select it with
`wake <name>`.

## PC side (optional)

1. Run any OpenAI-compatible model server on `127.0.0.1`, for example llama.cpp's `llama-server`:
   `llama-server -m your-model.gguf --port 8081 -ngl 99`
2. Start the relay on your Tailscale address. It refuses any address outside Tailscale's
   100.64.0.0/10 range and only accepts Tailscale peers:
   `python3 server/ghost_relay.py --listen 100.x.y.z:8080 --gate 8081`
   Add `--key-file <path>` if your model server needs an API key. A systemd unit template is in
   `server/systemd/`.
3. Optional: copy `.env.example` to `.env` and add an ElevenLabs key (GHOST's voice), a Brave
   Search key (better web answers, news, images, videos and local places), or an email app password (read-only inbox reading over IMAP;
   without it, the assistants read email notifications only).
4. Optional camera vision: put Qwen2.5-VL-7B-Instruct GGUF and its mmproj file in your Hugging Face
   cache, or point `GHOST_VISION_MODEL`, `GHOST_VISION_MMPROJ` and `GHOST_LLAMA_SERVER` at them. The
   relay starts the vision server when a photo arrives and stops it after 5 idle minutes.

Web tools use official APIs only: Wikipedia, DuckDuckGo Instant Answers, Open-Meteo, and Brave if
configured. Page reading refuses private and local network addresses.

## Commands

Type into the command bar, or just ask MIYA in plain words.

| Command | What it does |
|---|---|
| `<app name>` / `ls` | launch or list apps |
| `ask <text>` / `local <text>` | ask GHOST (PC) / MIYA (tablet) |
| `brain local\|auto` | force the tablet model, or PC first |
| `voice on\|off`, `wake`, `listen` | wake word on/off, models and sensitivity, talk now |
| `remind me in 20 minutes to …`, `reminders` | reminders |
| `set an alarm for 7am`, `set a timer for 10 minutes` | alarms and timers (Samsung Clock) |
| `memory`, `notes`, `todo` | what the assistants remember, notes, to-dos |
| `look [back] [question]` | describe what the camera sees |
| `face enroll <name>`, `face who`, `face list`, `face forget <name>` | face recognition |
| `voiceid enroll\|test\|reset`, `voicelock` | voice ID |
| `lockscreen on\|off`, `lock` | GhostShell's lock screen |
| `mute alerts for 2 hours`, `camalerts` | silence or toggle spoken camera alerts |
| `cloudvoice`, `say <text>` | ElevenLabs voice on/off, voice test |
| `theme aurora\|classic`, `keyboard ghost\|system`, `icons`, `matrix` | looks and keyboard |
| `server <ip:port>`, `access`, `sysinfo`, `reset`, `clear` | setup and misc |

## Privacy

- Everything MIYA does runs on the tablet. Wake-word audio never leaves it.
- GHOST's conversations go only to your own PC, over Tailscale.
- Photos for camera questions go only to your PC and are never saved. Face prints and voice prints
  stay in the app's private storage.
- Enroll only people who agree to it. Check the laws on face recognition where you live.
- **No internet?** If the relay also listens on your home network (`--lan`, token-protected), the app falls back to it when Tailscale can't connect, so GHOST keeps working at home with the internet down.
- API keys and the email app password stay on the PC in `.env`. The tablet never sees them. The
  inbox is opened read-only: nothing is marked read, moved or sent.
- Chats and emails seen in notifications are kept in memory for 24 hours, never written to disk.
- Location is read only when you ask. "Where am I" and "places near me" send your coordinates from
  your PC to OpenStreetMap's Nominatim service.

## Third-party software and models

| Component | License |
|---|---|
| [llama.cpp](https://github.com/ggml-org/llama.cpp) | MIT |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) | MIT |
| [Qwen3-1.7B](https://huggingface.co/Qwen/Qwen3-1.7B), GGUF by [unsloth](https://huggingface.co/unsloth/Qwen3-1.7B-GGUF) | Apache 2.0 |
| [openWakeWord](https://github.com/dscripka/openWakeWord) code and feature models | Apache 2.0 |
| openWakeWord pre-trained wake words ("hey jarvis") | CC BY-NC-SA 4.0 (non-commercial) |
| [CAM++](https://github.com/modelscope/3D-Speaker) via [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) | Apache 2.0 |
| [YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) | MIT |
| [SFace](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface) | Apache 2.0 |
| [Qwen2.5-VL-7B](https://huggingface.co/Qwen/Qwen2.5-VL-7B-Instruct) (PC, optional) | Apache 2.0 |
| Adhan recording, Great Mosque of Mecca, by Seyfula Islam ([Wikimedia Commons](https://commons.wikimedia.org/wiki/File:Adhan,_Great_Mosque_of_Mecca_-_Jan_21,_2013.webm)), trimmed and normalised, in `app/src/main/assets/adhan` | CC BY 3.0 |
| [MediaPipe Tasks Vision](https://github.com/google-ai-edge/mediapipe) and its gesture recognizer model, in `app/src/main/assets/gesture` | Apache 2.0 |

Models are downloaded by the scripts and not included in this repository. The adhan and MIYA's avatar loops are included in `app/src/main/assets`.

## License

GhostShell's own code is released under the [MIT License](LICENSE). The third-party software and
models above keep their own licenses.

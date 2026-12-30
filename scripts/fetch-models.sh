#!/usr/bin/env bash
# Downloads the on-device models into ./models and checks each file's SHA-256.
# About 1.2 GB in total, almost all of it the Qwen3-1.7B model.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p models/models models/wake models/voiceid models/face

get() { # url dest sha256
  if [ -f "$2" ] && echo "$3  $2" | sha256sum -c --status; then echo "ok    $2"; return; fi
  echo "fetch $2"
  curl -fL --retry 3 -o "$2.part" "$1"
  echo "$3  $2.part" | sha256sum -c --status || { echo "checksum mismatch: $2" >&2; rm -f "$2.part"; exit 1; }
  mv "$2.part" "$2"
}

OWW=https://github.com/dscripka/openWakeWord/releases/download/v0.5.1
ZOO=https://github.com/opencv/opencv_zoo/raw/main/models

# MIYA, the on-device assistant (Apache 2.0)
get https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf \
    models/models/qwen3-1.7b-q4_k_m.gguf b139949c5bd74937ad8ed8c8cf3d9ffb1e99c866c823204dc42c0d91fa181897
# Wake word: openWakeWord feature models (Apache 2.0) and the pre-trained "hey jarvis" model (CC BY-NC-SA 4.0)
get $OWW/melspectrogram.onnx   models/wake/melspectrogram.onnx   ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f
get $OWW/embedding_model.onnx  models/wake/embedding_model.onnx  70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f
get $OWW/hey_jarvis_v0.1.onnx  models/wake/hey_jarvis_v0.1.onnx  94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb
# Voice ID: CAM++ speaker embedding (Apache 2.0)
get https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx \
    models/voiceid/campplus.onnx 98daf9bcf1c8abf3db374fec4c27a5eda7c58705bb3f180d057b085a72a88bb5
# Face recognition: YuNet detector (MIT) and SFace recogniser (Apache 2.0)
get $ZOO/face_detection_yunet/face_detection_yunet_2023mar.onnx   models/face/face_detection_yunet_2023mar.onnx   8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4
get $ZOO/face_recognition_sface/face_recognition_sface_2021dec.onnx models/face/face_recognition_sface_2021dec.onnx 0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79
echo "All models ready in ./models"

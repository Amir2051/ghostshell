#!/usr/bin/env bash
# Copies ./models into GhostShell's private storage on a USB-connected tablet.
# Needs a debug build of GhostShell installed (run-as only works on debuggable apps).
# Usage: scripts/install-models.sh [adb-serial]
set -euo pipefail
cd "$(dirname "$0")/.."
ADB=(adb); [ $# -ge 1 ] && ADB=(adb -s "$1")
PKG=dev.ghost.launcher
for dir in models wake voiceid face; do
  [ -d "models/$dir" ] || continue
  "${ADB[@]}" shell run-as $PKG mkdir -p "files/$dir"
  for f in models/$dir/*; do
    [ -f "$f" ] || continue
    name=$(basename "$f")
    echo "push  $dir/$name"
    "${ADB[@]}" push -q "$f" "/data/local/tmp/$name"
    "${ADB[@]}" shell "run-as $PKG cp /data/local/tmp/$name files/$dir/$name && rm /data/local/tmp/$name"
  done
done
echo "Done. Restart GhostShell (or type 'listen on') to load the models."

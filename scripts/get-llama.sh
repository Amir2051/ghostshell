#!/usr/bin/env bash
# Fetches the llama.cpp version GhostShell is built and tested against.
set -euo pipefail
cd "$(dirname "$0")/.."
TAG=b13548
if [ -d third_party/llama.cpp ]; then echo "third_party/llama.cpp already exists"; exit 0; fi
git clone --depth 1 --branch "$TAG" https://github.com/ggml-org/llama.cpp third_party/llama.cpp
echo "llama.cpp $TAG ready"

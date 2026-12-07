#!/usr/bin/env bash
# Builds librr_shim.so against a local NGX SDK on Linux. Nothing from the SDK is copied into this repo.
# Usage: NGX_SDK_DIR=/path/to/DLSS ./build.sh [Release|Debug]
set -euo pipefail
cd "$(dirname "$0")"
config="${1:-Release}"
if [[ -z "${NGX_SDK_DIR:-}" ]]; then
  echo "Set NGX_SDK_DIR to an NGX SDK root (a checkout of https://github.com/NVIDIA/DLSS)." >&2
  exit 1
fi
build_dir="build-linux/$config"
cmake -S . -B "$build_dir" -DCMAKE_BUILD_TYPE="$config" -DNGX_SDK_DIR="$NGX_SDK_DIR"
cmake --build "$build_dir" -j "$(nproc)"
echo "Built $build_dir/librr_shim.so"

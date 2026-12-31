#!/bin/bash
set -eu
scripts/desktop.sh --smoke
mkdir -p build
fixture=$(mktemp -d "$PWD/build/smoke.XXXXXXXX")
export HOME="$fixture"
trap 'rm -rf -- "$fixture"' EXIT
export XDG_CONFIG_HOME="$HOME/.config" XDG_DATA_HOME="$HOME/.local/share" QT_QPA_PLATFORM=offscreen
target/release/smoke "${1:?local ZIP fixture URL}"

#!/bin/bash
set -eu
g++ -DMYDL_SMOKE -std=c++20 -Os -fPIC -I"$UI_DIR/qt/include" -I"$UI_DIR/qt/applications/mydl" desktop/main.cpp $(pkg-config --cflags --libs Qt6Widgets) -o target/release/smoke
export HOME=$(mktemp -d "$PWD/build/smoke.XXXXXXXX")
export XDG_CONFIG_HOME="$HOME/.config" XDG_DATA_HOME="$HOME/.local/share" QT_QPA_PLATFORM=offscreen
target/release/smoke "${1:?local ZIP fixture URL}"

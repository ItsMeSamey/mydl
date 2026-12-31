#!/bin/bash
set -eu
: "${UI_DIR:?}"
cargo build --release --locked
g++ -std=c++20 -Os -s -fPIC -I"$UI_DIR/qt/include" -I"$UI_DIR/qt/applications/mydl" desktop/main.cpp $(pkg-config --cflags --libs Qt6Widgets) -o target/release/mydl-desktop

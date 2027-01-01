#!/bin/bash
set -eu
: "${UI_DIR:?}"
qt="$UI_DIR/qt"
output=mydl-desktop
flags=(-Os -s)
if [[ ${1:-} == --smoke ]]; then
  output=smoke
  flags=(-DMYDL_SMOKE)
fi
cargo build --release --locked
resource=$(mktemp --suffix=.cpp)
trap 'rm -f "$resource"' EXIT
"$(pkg-config --variable=libexecdir Qt6Core)/rcc" "$qt/applications/mydl/mydl.qrc" -o "$resource"
g++ -std=c++20 "${flags[@]}" -fPIC -I"$qt/include" -I"$qt/applications/mydl" \
  desktop/main.cpp "$resource" "$qt"/{controls,surfaces,pane}.cpp \
  $(pkg-config --cflags --libs Qt6Widgets Qt6Network mysync) -o "target/release/$output"

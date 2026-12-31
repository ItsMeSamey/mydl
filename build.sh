#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build
export UI_DIR="${UI_DIR:-$PWD/build/ui}"
if ! test -e "$UI_DIR"; then
    git clone --depth=1 --branch mydl/apps https://github.com/SmallThingz/ui.git "$UI_DIR"
    git -C "$UI_DIR" fetch --depth=1 origin "$(cat ui.lock)"
    git -C "$UI_DIR" checkout --detach "$(cat ui.lock)"
fi
test "$(git -C "$UI_DIR" rev-parse HEAD)" = "$(cat ui.lock)" || { echo "Shared UI revision mismatch"; exit 1; }
export UI_DIR="$(cd "$UI_DIR" && pwd)"
case "${1:-desktop}" in
 desktop) bash scripts/desktop.sh ;;
 android)
   : "${ANDROID_NDK_HOME:?}" "${JAVA_HOME:?}" "${ANDROID_HOME:?}"
   export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
   export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=aarch64-linux-android28-clang
   export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"
   bash scripts/native.sh
   cargo build --locked --release --target aarch64-linux-android
   bash scripts/apk.sh ;;
 *) echo "Usage: ./build.sh desktop|android"; exit 2 ;;
esac

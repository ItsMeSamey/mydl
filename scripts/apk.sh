#!/bin/bash
set -euo pipefail
: "${ANDROID_HOME:?}" "${UI_DIR:?}" "${JAVA_HOME:?}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/37.0.0:$PATH"
# AGP compiles the pinned shared UI project and its resource generators.
# Package only our ARM executables and let R8 discard unused adapters.
libs=build/jni/arm64-v8a
mkdir -p "$libs"
install -m 755 build/native/libaria.so "$libs/libaria.so"
install -m 755 target/aarch64-linux-android/release/mydl "$libs/libmydl.so"
(cd android && ./gradlew "$@" :app:assembleRelease)
release=android/app/build/outputs/apk/release
unsigned=$release/app-release-unsigned.apk
if [[ -f "$HOME/.gradle/release.env" ]]; then
    cp "$release/app-release.apk" build/mydl.apk
elif [[ -n "${MYDL_KEYSTORE:-}" ]]; then
    apksigner sign --ks "$MYDL_KEYSTORE" --out build/mydl.apk "$unsigned"
else
    echo "Test build · signing with local Android debug key" >&2
    apksigner sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out build/mydl.apk "$unsigned"
fi
apksigner verify build/mydl.apk
zipalign -c -P 16 4 build/mydl.apk
du -h build/mydl.apk

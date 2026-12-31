#!/bin/bash
set -eu
: "${ANDROID_HOME:?}" "${UI_DIR:?}" "${JAVA_HOME:?}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/build-tools/37.0.0:$PATH"
platform="$ANDROID_HOME/platforms/android-37.0/android.jar"
src=android/app/src/main
work=$(mktemp -d "$PWD/build/apk.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work"/{classes,dex}
javac -source 17 -target 17 -classpath "$platform" -d "$work/classes" "$src"/java/app/smallthingz/mydl/*.java "$UI_DIR"/applications/mydl/src/main/java/smallthingz/ui/mydl/*.java
jar cf "$work/app.jar" -C "$work/classes" .
d8 --release --min-api 29 --lib "$platform" --output "$work/dex" "$work/app.jar"
aapt2 link -o "$work/res.apk" -I "$platform" --manifest "$src/AndroidManifest.xml"
python3 - "$work" <<'PY'
import zipfile,sys
w=sys.argv[1]
with zipfile.ZipFile(w+'/res.apk','a',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
 z.write(w+'/dex/classes.dex','classes.dex')
 z.write('build/native/libaria.so','lib/arm64-v8a/libaria.so')
 z.write('target/aarch64-linux-android/release/mydl','lib/arm64-v8a/libmydl.so')
PY
zipalign -f 4 "$work/res.apk" "$work/align.apk"
apksigner sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out build/mydl.apk "$work/align.apk"
apksigner verify build/mydl.apk
du -h build/mydl.apk

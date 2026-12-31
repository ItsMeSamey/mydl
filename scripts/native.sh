#!/bin/bash
set -eu
mkdir -p build/native
cd build/native
base=$PWD
export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME:?}"
export PATH="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
fetch() {
  test -f "$1" || curl -fLSs --retry 3 "$2" -o "$1"
  echo "$3  $1" | sha256sum -c -
  test -d "$4" || tar xf "$1"
}
fetch aria.tar.xz https://github.com/aria2/aria2/releases/download/release-1.37.0/aria2-1.37.0.tar.xz 60a420ad7085eb616cb6e2bdf0a7206d68ff3d37fb5a956dc44242eb2f79b66b aria2-1.37.0
fetch ssl.tar.gz https://github.com/openssl/openssl/releases/download/openssl-3.5.10/openssl-3.5.10.tar.gz 809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03 openssl-3.5.10
if ! test -e "$base/prefix/lib/libssl.a"; then
 cd openssl-3.5.10
 ./Configure android-arm64 -D__ANDROID_API__=28 --prefix="$base/prefix" --libdir=lib no-shared no-tests no-apps no-docs no-module -Os -ffunction-sections -fdata-sections
 make -j5 install_dev
 cd ..
fi
cd aria2-1.37.0
export CC=aarch64-linux-android28-clang CXX=aarch64-linux-android28-clang++ AR=llvm-ar RANLIB=llvm-ranlib STRIP=llvm-strip
export PKG_CONFIG_LIBDIR="$base/prefix/lib/pkgconfig"
export CFLAGS="-Os -ffunction-sections -fdata-sections"
export CXXFLAGS="$CFLAGS -std=c++14"
export LDFLAGS="-static-libstdc++ -Wl,--gc-sections -Wl,-z,max-page-size=16384 -L$base/prefix/lib"
export CPPFLAGS="-I$base/prefix/include"
test -f Makefile || ./configure --host=aarch64-linux-android --disable-nls --disable-shared --disable-libaria2 --disable-dependency-tracking --without-gnutls --without-libxml2 --without-libexpat --without-sqlite3 --without-libcares --with-openssl --with-ca-bundle=/system/etc/security/cacerts
make -j5 -C deps
make -j5 -C src
llvm-strip -o "$base/libaria.so" src/aria2c
llvm-readelf -d "$base/libaria.so" | grep NEEDED

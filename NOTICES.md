# Third-party components

The Rust and platform application sources in this repository use GPL-3.0-or-later. The separate shared UI library uses its own license. The APK bundles an aria2 executable compiled from the source archive pinned in scripts/native.sh, with OpenSSL and Android system libraries. The script records source URLs, checksums, build flags and toolchain selection. The Android package is a local test build. Prepare license notices and corresponding source for all redistributed dependencies before distributing binaries.

* [aria2](https://github.com/aria2/aria2) 1.37.0, GPL-2.0-or-later with OpenSSL exception
* [OpenSSL](https://github.com/openssl/openssl) 3.5.10, Apache-2.0
* [SmallThingz UI](https://github.com/SmallThingz/ui) at ui.lock, Apache-2.0 with the Qt palette attribution in qt/include/smallthingz/LICENSE-myted
* Qt 6 Widgets dynamically linked on desktop, under the terms of the installed Qt distribution
* Cargo.lock lists the exact Rust dependency versions

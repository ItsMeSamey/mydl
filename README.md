# mydl

Rust download supervisor and streaming archive reader for Linux/Qt 6 and Android ARM64. Both frontends use the shared [SmallThingz UI](https://github.com/SmallThingz/ui/tree/mydl/apps) revision in `ui.lock`. The beta stays at `0.1.0`. Keep only the current data format, without migrations or backward compatibility code.

## Start a transfer

Paste an HTTP, HTTPS, FTP, DAV(S) file URL or magnet. New download keeps the URL and thread count visible. Choose 1–16 threads (default 4). For HTTP and HTTPS files, you can edit the suggested filename after the metadata lookup. Torrent contents keep their original names. Range support, server limits and file size determine the actual parallelism. A connection count of one is useful for metered or constrained networks. Clear removes a completed queue entry and leaves its files in place.

On Android, choose New download, use Share, or choose mydl as the download manager in Control. Tap a filename for details and actions. Long-press a row to select several jobs. Search matches a filename or source. Removing completed jobs from the list keeps the files. Files publish through MediaStore under Downloads/mydl. A foreground data-sync service serializes queued jobs. The UI observes progress in memory. After a process restart, resume interrupted jobs manually. Android system timeouts and background restrictions apply.

On Linux, run `target/release/mydl-desktop`. Ctrl+L opens New download. Ctrl+, opens Settings. Ctrl+F searches the queue. Use Ctrl or Shift to select multiple rows. Batch actions apply to the selection or, without one, the current filtered view. Enter starts a job. Show files opens its payload folder in Downloads/mydl. Keep the Rust executable beside the desktop executable. Direct links, local torrent paths, file URLs and magnet links can be passed on the command line. After a desktop build, run `bash scripts/install-desktop.sh` to install both executables, the launcher and the gradient icon under `/usr` (set `PREFIX="$HOME/.local"` for a user install). Keep the same UI_DIR setting for both steps.

## Linked downloads

Open **Linked downloads** on Android or **Devices** on Linux. Choose another linked MySync device and send a public HTTP(S) link. MySync receives the full URL, including query parameters. Avoid private links and tokens. Each direction allows one pending request per device pair.

The receiving app checks on open and resume. On Android, choose **Download**, **Later** or **Decline**. On Linux, open **Requests** to review the sender and URL. Choose **Queue paused** and then **Resume** to start, or **Decline**. Use **Refresh** to check again. This feature sends a link only. Each device downloads from the source.

## Settings

Incoming links start automatically by default. Enable **Ask before downloading** in Settings to review them first. Set the default thread count and archive extraction there too. Submitting the same URL again, ignoring surrounding whitespace, leaves the existing job in place. Clear a completed job to download that URL again.

On Android the folder opens Downloads, the centered mydl icon opens About, and the gear opens Settings. Use the checkmark to apply changes or Back to discard them. Active downloads first groups running and queued jobs above the rest.

On Linux, the toolbar gear saves defaults immediately. Both platforms support system, light and dark appearance. Changing defaults leaves existing jobs alone.

## Transfer behavior

* aria2 handles parallel ranges, retries, partial files and BitTorrent v1. Magnets can use DHT. Seeding stops on completion. A local torrent can be opened through Android's content URI handler or from the desktop. Direct torrent URLs should end in .torrent.
* The archive toggle recognizes ZIP (stored/Deflate), TAR, Gzip, XZ, Bzip2, Zstandard and compressed TAR by URL suffix. Streamed extraction uses one ordered lane for a fresh transfer. The staging reader follows the growing file. Resumed archives wait for completion, and ZIP entries needing a central directory fall back to indexed extraction. Output is published only on success. The original archive is retained.
* Allow free space for the original, extracted data and Android publication copies. Limits are 10,000 regular files and 16 GiB of decoded data. Special TAR entries and links are rejected. ZIP entries are created as ordinary files. Use a private, fresh working directory for the CLI. Job folders contain resume metadata.
* The CLI reads one URL on stdin and runs in its job directory. LANES, optional FILENAME for direct files, optional SHA256 and presence of UNPACK configure it. Create the pause marker in that directory to suspend a job. Remove the marker before restarting with the same input. An address match does not prove the server content is unchanged. Supply SHA256 for integrity-sensitive HTTP transfers.
* Job URLs are persisted locally for resume. Avoid credentials or long-lived secrets in URLs. The Android app does not import browser cookies. The desktop uses QSettings. Both frontends run without an embedded browser.

## Build and test

Use a Linux x86-64 host, current stable Rust, C++20, pkg-config, Qt 6 Widgets and Network, MySync client development files (`pkg-config mysync`) and runtime (`libmysync.so.1`), Qt resource compiler, Qt SVG plugin, Python 3, Git and aria2. `./build.sh desktop` produces the desktop frontend and Rust executable. Set UI_DIR to an existing checkout at the pinned revision for offline UI builds. MySync requires the installed executable at `/usr/bin/mydl-desktop`.

For Android install Rust target aarch64-linux-android, JDK 21, Android SDK platform android-37.0, build tools 37.0.0 and NDK 29. Set JAVA_HOME, ANDROID_HOME and ANDROID_NDK_HOME. Native compilation also needs curl, tar, perl, make, Python 3 and pkg-config. `./build.sh android` builds pinned aria2 and OpenSSL sources, then uses the Gradle wrapper and R8 to package the shared UI and native binaries into build/mydl.apk using `~/.gradle/release.env` and its configured store (default `~/.gradle/release.key`). Without that file, set `MYDL_KEYSTORE` for interactive signing or use the default test key at `~/.android/debug.keystore`. Android updates require the original signing identity.

Debug builds use the separate application ID `app.itsmesamey.mydl.debug` so device testing keeps release data isolated.

Run the following from the project root after a desktop build with Python 3 and zstd installed.

```sh
python3 tests/transfer.py
python3 tests/torrent.py
# For a two-terminal desktop smoke test, serve this fixture in terminal one
python3 tests/transfer.py 38673
# In terminal two
UI_DIR="$PWD/build/ui" bash scripts/smoke.sh http://127.0.0.1:38673/bundle.zip
```

The fixture tests use loopback, generated bytes and a private torrent with a local tracker and web seed. The smoke test runs Qt offscreen in a temporary home. These tests do not measure Internet throughput or long-term battery use.

## Release gaps

Validate public swarms, HTTPS interoperability across providers, network changes, power consumption, interrupted Android publication and disk exhaustion before shipping. HTTP resume lacks an independent server-validator journal. The preview has no multi-network bonding, scheduler, torrent file selection, v2 torrents, seeding controls, media playlist assembly, remote device management or automatic proxy setup. DAV support is direct file GET only. RAR, 7z, password-protected archives and split volumes require an external extractor. Desktop builds currently target Linux. Android targets ARM64 and API 29 or newer.

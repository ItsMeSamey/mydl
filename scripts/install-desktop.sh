#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${UI_DIR:=$PWD/build/ui}"
test "$(git -C "$UI_DIR" rev-parse HEAD)" = "$(cat ui.lock)"
prefix="${PREFIX:-$HOME/.local}"
apps="$prefix/share/applications"
icons="$prefix/share/icons/hicolor"
install -Dm755 target/release/mydl "$prefix/bin/mydl"
install -Dm755 target/release/mydl-desktop "$prefix/bin/mydl-desktop"
install -Dm644 "$UI_DIR/qt/applications/mydl/mydl.svg" "$icons/scalable/apps/mydl.svg"
mkdir -p "$apps"
# Launchers often have a smaller PATH than the user's terminal.
python3 - "$prefix" <<'PY'
from pathlib import Path
import sys
root=Path(sys.argv[1]).resolve()
exe=str(root/"bin/mydl-desktop")
if any(c in exe for c in '"\\$`%\n'):
    raise ValueError("Unsupported installation prefix")
entry=Path("desktop/mydl.desktop").read_text()
(root/"share/applications/mydl.desktop").write_text(entry.replace("Exec=mydl-desktop",f'Exec="{exe}"'))
PY
if command -v gtk-update-icon-cache >/dev/null; then gtk-update-icon-cache -f -t "$icons"; fi
if command -v update-desktop-database >/dev/null; then update-desktop-database "$apps"; fi

#!/bin/sh
set -eu
umask 077

: "${HOME:?HOME is not set}"
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
presence_dir=$(dirname -- "$script_dir")
unit_src="$presence_dir/systemd/arzxsh-presence.service"
unit_dir="$HOME/.config/systemd/user"
unit_dst="$unit_dir/arzxsh-presence.service"
config_dir="$HOME/.config/arzxsh-presence"
env_file="$config_dir/env"

if ! command -v systemctl >/dev/null 2>&1; then
    echo "systemctl not found. This installer needs systemd (most Linux desktops)."
    echo "Run the bridge manually instead: cd \"$presence_dir\" && python3 -m arzxsh_presence.server"
    exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
    echo "python3 not found. Install Python 3.10 or newer, then run this again."
    exit 1
fi
python_path=$(command -v python3)
if ! "$python_path" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)'; then
    echo "Python 3.10 or newer is required. Found: $("$python_path" --version 2>&1)"
    exit 1
fi

mkdir -p "$unit_dir" "$config_dir"
if [ ! -L "$config_dir" ]; then
    chmod 700 "$config_dir"
fi
if [ ! -e "$env_file" ]; then
    : > "$env_file"
fi
chmod 600 "$env_file"

escape_value() {
    printf '%s' "$1" | sed 's/\\/\\\\/g; s/&/\\&/g; s/|/\\|/g; s/%/%%/g'
}
case "$python_path" in
    *' '*)
        exec_start="\"$python_path\""
        ;;
    *)
        exec_start="$python_path"
        ;;
esac
sed \
    -e "s|^WorkingDirectory=.*|WorkingDirectory=$(escape_value "$presence_dir")|" \
    -e "s|^ExecStart=.*|ExecStart=$(escape_value "$exec_start") -m arzxsh_presence.server|" \
    "$unit_src" > "$unit_dst.tmp"
mv "$unit_dst.tmp" "$unit_dst"

systemctl --user daemon-reload
systemctl --user enable arzxsh-presence.service
systemctl --user restart arzxsh-presence.service

echo
systemctl --user status arzxsh-presence.service --no-pager || true
echo
echo "Done. The presence bridge now starts automatically when you log in,"
echo "survives reboots, and restarts itself if it crashes. You never need"
echo "to start it by hand again."
echo
echo "Optional settings (Instagram session, LAN token, Last.fm keys) go in:"
echo "  $env_file"
echo "one KEY=value per line, then: systemctl --user restart arzxsh-presence"
echo
echo "Stop it:    systemctl --user stop arzxsh-presence"
echo "Disable it: systemctl --user disable --now arzxsh-presence"
echo "Logs:       journalctl --user -u arzxsh-presence -f"

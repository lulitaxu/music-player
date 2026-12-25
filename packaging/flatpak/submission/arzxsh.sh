#!/bin/sh
# Log before anything can fail: a silent no-window launch must
# always leave a trace in shell.log, even if python3 or the
# shell file itself is missing from the package.
umask 077
DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/arzxsh"
mkdir -p "$DATA_DIR" 2>/dev/null
chmod 700 "$DATA_DIR" 2>/dev/null
LOG="$DATA_DIR/shell.log"
echo "$(date '+%Y-%m-%dT%H:%M:%S%z') wrapper start pid=$$ args=$*" >>"$LOG" 2>/dev/null
for d in /app/lib/python3*/site-packages; do
  if [ -d "$d" ]; then
    PYTHONPATH="$d${PYTHONPATH:+:$PYTHONPATH}"
  fi
done
export PYTHONPATH
export GDK_BACKEND="${GDK_BACKEND:-x11}"
export WEBKIT_DISABLE_DMABUF_RENDERER="${WEBKIT_DISABLE_DMABUF_RENDERER:-1}"
export WEBKIT_DISABLE_COMPOSITING_MODE="${WEBKIT_DISABLE_COMPOSITING_MODE:-1}"
SHELL_PY="/app/share/arzxsh/shell/arzxsh_shell.py"
if [ ! -f "$SHELL_PY" ]; then
  echo "$(date '+%Y-%m-%dT%H:%M:%S%z') wrapper ERROR missing $SHELL_PY" >>"$LOG" 2>/dev/null
  echo "arzxsh: missing $SHELL_PY" >&2
  exit 127
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "$(date '+%Y-%m-%dT%H:%M:%S%z') wrapper ERROR python3 not found in PATH=$PATH" >>"$LOG" 2>/dev/null
  echo "arzxsh: python3 not found" >&2
  exit 127
fi
echo "$(date '+%Y-%m-%dT%H:%M:%S%z') wrapper exec python3 $SHELL_PY" >>"$LOG" 2>/dev/null
exec python3 -u "$SHELL_PY" "$@"
echo "$(date '+%Y-%m-%dT%H:%M:%S%z') wrapper ERROR exec python3 failed" >>"$LOG" 2>/dev/null
exit 127

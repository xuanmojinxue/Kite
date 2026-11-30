#!/system/bin/sh
BASE=/data/adb/kite-core
BIN="$BASE/bin/kite-core"
DATA="$BASE/data"
CFG="$BASE/config.dae"
LOG="$BASE/kite-core.log"
PIDFILE="$BASE/kite-core.pid"
STOP_FLAG="$BASE/stop-request"

while true; do
  if [ -f "$STOP_FLAG" ] || [ -f /data/adb/modules/kite_core/disable ]; then
    sleep 3
    continue
  fi
  if [ -x "$BIN" ] && [ -f "$CFG" ]; then
    P=$(pidof kite-core 2>/dev/null || true)
    if [ -z "$P" ]; then
      mkdir -p "$DATA"
      "$BIN" -d "$DATA" -c "$CFG" >> "$LOG" 2>&1 &
      CHILD=$!
      echo "$CHILD" > "$PIDFILE"
      wait "$CHILD"
      rm -f "$PIDFILE"
    fi
  fi
  sleep 3
done

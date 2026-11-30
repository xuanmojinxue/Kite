#!/system/bin/sh
BASE=/data/adb/honk-ssr
BIN="$BASE/bin/honk"
DATA="$BASE/data"
CFG="$BASE/config.dae"
LOG="$BASE/honk.log"
PIDFILE="$BASE/honk.pid"
STOP_FLAG="$BASE/stop-request"

while true; do
  if [ -f "$STOP_FLAG" ] || [ -f /data/adb/modules/honk_ssr/disable ]; then
    sleep 3
    continue
  fi
  if [ -x "$BIN" ] && [ -f "$CFG" ]; then
    P=$(pidof honk 2>/dev/null || true)
    if [ -z "$P" ]; then
      mkdir -p "$DATA"
      "$BIN" -d "$DATA" -c "$CFG" --store db >> "$LOG" 2>&1 &
      CHILD=$!
      echo "$CHILD" > "$PIDFILE"
      wait "$CHILD"
      rm -f "$PIDFILE"
    fi
  fi
  sleep 3
done

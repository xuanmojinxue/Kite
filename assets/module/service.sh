#!/system/bin/sh
MODDIR=${0%/*}
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
done
sleep 2
if [ -x /data/adb/modules/daenext/bin/daenextctl ]; then
  /data/adb/modules/daenext/bin/daenextctl stop >/dev/null 2>&1 || true
fi
rm -f /data/adb/honk-ssr/stop-request
setsid /system/bin/sh "$MODDIR/supervise.sh" >/dev/null 2>&1 </dev/null &
setsid /system/bin/sh "$MODDIR/traffic-daemon.sh" >/dev/null 2>&1 </dev/null &
if [ -f /data/adb/honk-ssr/lanproxy.enabled ] && [ -f /data/adb/honk-ssr/lanproxy.dex ]; then
  CLASSPATH=/data/adb/honk-ssr/lanproxy.dex setsid /system/bin/app_process64 /system/bin io.github.honkssr.LanProxyServer 7890 >/dev/null 2>&1 </dev/null &
fi

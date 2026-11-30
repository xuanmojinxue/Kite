#!/system/bin/sh
BASE=/data/adb/honk-ssr
WWW="$BASE/www"
STATE_FILE="$BASE/node_traffic.tsv"
OUT_FILE="$WWW/traffic.json"
BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=busybox

mkdir -p "$WWW"
touch "$STATE_FILE"

if ! pgrep -f "127.0.0.1:9528" >/dev/null 2>&1; then
  "$BB" httpd -p 127.0.0.1:9528 -h "$WWW"
fi

get_active_node() {
  curl -s --max-time 1 http://127.0.0.1:9090/proxies 2>/dev/null | "$BB" awk '
    BEGIN { RS="}" }
    /"总模式"/ { if (match($0, /"now":"[^"]*"/)) m = substr($0, RSTART+7, RLENGTH-8) }
    /"智能策略 \/ ALL"/ { if (match($0, /"now":"[^"]*"/)) a = substr($0, RSTART+7, RLENGTH-8) }
    /"手动选择"/ { if (match($0, /"now":"[^"]*"/)) s = substr($0, RSTART+7, RLENGTH-8) }
    END {
      if (m == "手动选择" && s != "") print s;
      else if (a != "") print a;
      else print s;
    }
  '
}

while true; do
  if [ -f /data/adb/modules/honk_ssr/disable ]; then
    sleep 3
    continue
  fi
  CUR_NODE="$(get_active_node)"
  [ -n "$CUR_NODE" ] || CUR_NODE="default"
  TICK=0
  curl -sN http://127.0.0.1:9090/traffic 2>/dev/null | while IFS= read -r line; do
    case "$line" in
      *'"up":'*)
        UP=$(echo "$line" | "$BB" sed -n 's/.*"up":\([0-9]*\).*/\1/p')
        DOWN=$(echo "$line" | "$BB" sed -n 's/.*"down":\([0-9]*\).*/\1/p')
        [ -n "$UP" ] || UP=0
        [ -n "$DOWN" ] || DOWN=0
        TICK=$((TICK + 1))
        if [ $((TICK % 5)) -eq 0 ]; then
          N2="$(get_active_node)"
          [ -n "$N2" ] && CUR_NODE="$N2"
        fi
        if [ "$UP" -gt 0 ] || [ "$DOWN" -gt 0 ] || [ $((TICK % 3)) -eq 0 ]; then
          "$BB" awk -v node="$CUR_NODE" -v u="$UP" -v d="$DOWN" -v out="$OUT_FILE.tmp" '
            BEGIN { FS="\t"; OFS="\t"; found=0 }
            NF >= 3 {
              if ($1 == node) { $2 += u; $3 += d; found=1 }
              lines[++n] = $1 OFS $2 OFS $3
              up_map[$1] = $2; dn_map[$1] = $3; nodes[++k] = $1
            }
            END {
              if (!found && node != "") {
                lines[++n] = node OFS u OFS d
                up_map[node] = u; dn_map[node] = d; nodes[++k] = node
              }
              for (i=1; i<=n; i++) print lines[i] > FILENAME
              close(FILENAME)
              printf "{" > out
              for (i=1; i<=k; i++) {
                nm = nodes[i]; gsub(/"/, "\\\"", nm)
                if (i > 1) printf "," >> out
                printf "\"%s\":[%s,%s]", nm, up_map[nodes[i]], dn_map[nodes[i]] >> out
              }
              printf "}" >> out
              close(out)
            }
          ' "$STATE_FILE" 2>/dev/null && mv -f "$OUT_FILE.tmp" "$OUT_FILE"
        fi
        ;;
    esac
  done
  sleep 2
done

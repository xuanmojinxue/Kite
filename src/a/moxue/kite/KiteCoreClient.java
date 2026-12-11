package a.moxue.kite;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

public final class KiteCoreClient {
    public static final String BASE_DIR = "/data/adb/kite-core";
    public static final String BIN_PATH = BASE_DIR + "/bin/kite-core";
    public static final String DATA_DIR = BASE_DIR + "/data";
    public static final String CONFIG_PATH = BASE_DIR + "/config.dae";
    public static final String LOG_PATH = BASE_DIR + "/kite-core.log";
    public static final String PID_PATH = BASE_DIR + "/kite-core.pid";
    public static final String STOP_FLAG_PATH = BASE_DIR + "/stop-request";
    public static final String ASSET_VER_PATH = BASE_DIR + "/.asset_ver";
    public static final String MODULE_DIR = "/data/adb/modules/kite_core";
    public static final int ASSET_VERSION = 9;

    public static final class Status {
        public boolean running;
        public int pid;
        public boolean binaryReady;
        public boolean rootGranted;
        public boolean moduleReady;
        public String subUrlMasked = "";
    }

    public static final class EnvCheck {
        public boolean rootGranted;
        public boolean archArm64;
        public boolean bpfFsReady;
        public boolean deployed;
        public boolean needsSync;
        public String kernelVersion = "";
        public String arch = "";
        public String detail = "";
    }

    public static final class CustomRule {
        public String domain;
        public String target; // direct | 总模式 | block
    }

    public static final class AppRule {
        public String packageName;
        public String target; // direct | 总模式 | block
    }

    public static final class ShareSettings {
        public boolean hotspotEnabled;
        public boolean lanProxyEnabled;
        public String wifiIp = "";
        public int lanPort = 7890;
    }

    public static String runSu(String script) throws Exception {
        Process p = new ProcessBuilder("su", "-c", "sh").redirectErrorStream(true).start();
        try (OutputStream os = p.getOutputStream()) {
            os.write(script.getBytes(StandardCharsets.UTF_8));
            os.write('\n');
            os.flush();
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new RuntimeException("su exit " + code + ": " + sb.toString().trim());
        }
        return sb.toString();
    }

    public static EnvCheck checkEnvironment() {
        EnvCheck ec = new EnvCheck();
        try {
            String out = runSu(
                "ARCH=$(uname -m)\n" +
                "KVER=$(uname -r)\n" +
                "BPF=0; [ -d /sys/fs/bpf ] && BPF=1\n" +
                "DEP=0; [ -x " + BIN_PATH + " ] && [ -f " + CONFIG_PATH + " ] && [ -f " + MODULE_DIR + "/service.sh ] && DEP=1\n" +
                "AVER=$(cat " + ASSET_VER_PATH + " 2>/dev/null || echo 0)\n" +
                "echo \"ARCH=$ARCH\"\n" +
                "echo \"KVER=$KVER\"\n" +
                "echo \"BPF=$BPF\"\n" +
                "echo \"DEP=$DEP\"\n" +
                "echo \"AVER=$AVER\"\n"
            );
            ec.rootGranted = true;
            int localVer = 0;
            for (String line : out.split("\n")) {
                if (line.startsWith("ARCH=")) {
                    ec.arch = line.substring(5).trim();
                    ec.archArm64 = ec.arch.contains("aarch64") || ec.arch.contains("arm64");
                } else if (line.startsWith("KVER=")) {
                    ec.kernelVersion = line.substring(5).trim();
                } else if (line.startsWith("BPF=")) {
                    ec.bpfFsReady = "1".equals(line.substring(4).trim());
                } else if (line.startsWith("DEP=")) {
                    ec.deployed = "1".equals(line.substring(4).trim());
                } else if (line.startsWith("AVER=")) {
                    try { localVer = Integer.parseInt(line.substring(5).trim()); } catch (Exception ignored) {}
                }
            }
            ec.needsSync = ec.deployed && localVer < ASSET_VERSION;
            ec.detail = "内核 " + ec.kernelVersion + " (" + ec.arch + ") · eBPF " + (ec.bpfFsReady ? "就绪" : "未挂载");
        } catch (Exception e) {
            ec.rootGranted = false;
            ec.detail = "未获取到 Root 权限，请在 KernelSU / Magisk 中授权 Kite";
        }
        return ec;
    }

    public static void deployFromAssets(Context ctx) throws Exception {
        File stage = new File(ctx.getCacheDir(), "kite_stage");
        if (!stage.exists() && !stage.mkdirs()) {
            throw new RuntimeException("无法创建缓存目录");
        }
        String[] assetFiles = {
                "kite-core", "geosite.dat", "geoip.dat", "lanproxy.dex", "config.dae.template",
                "module/module.prop", "module/service.sh", "module/supervise.sh"
        };
        for (String rel : assetFiles) {
            File outFile = new File(stage, rel.replace('/', '_'));
            try (InputStream is = ctx.getAssets().open(rel);
                 FileOutputStream fos = new FileOutputStream(outFile)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = is.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
            }
        }
        String sDir = stage.getAbsolutePath();
        String cmd =
            "set -e\n" +
            "pkill -f '[k]ite_core/supervise.sh' 2>/dev/null || true\n" +
            "P_CUR=$(pidof kite-core 2>/dev/null || true); [ -n \"$P_CUR\" ] && kill -TERM $P_CUR 2>/dev/null || true\n" +
            "sleep 1\n" +
            "ip link del dae0 2>/dev/null || true\n" +
            "ip netns del daens 2>/dev/null || true\n" +
            "mkdir -p " + BASE_DIR + "/bin " + DATA_DIR + " " + MODULE_DIR + "\n" +
            "rm -f " + BIN_PATH + "\n" +
            "cp -f " + sDir + "/kite-core " + BIN_PATH + "\n" +
            "chmod 755 " + BIN_PATH + "\n" +
            "cp -f " + sDir + "/lanproxy.dex " + BASE_DIR + "/lanproxy.dex\n" +
            "chmod 644 " + BASE_DIR + "/lanproxy.dex\n" +
            "cp -f " + sDir + "/geosite.dat " + DATA_DIR + "/geosite.dat && chmod 644 " + DATA_DIR + "/geosite.dat\n" +
            "cp -f " + sDir + "/geoip.dat " + DATA_DIR + "/geoip.dat && chmod 644 " + DATA_DIR + "/geoip.dat\n" +
            "if [ ! -s " + CONFIG_PATH + " ]; then cp -f " + sDir + "/config.dae.template " + CONFIG_PATH + "; chmod 600 " + CONFIG_PATH + "; fi\n" +
            "cp -f " + sDir + "/module_module.prop " + MODULE_DIR + "/module.prop\n" +
            "cp -f " + sDir + "/module_service.sh " + MODULE_DIR + "/service.sh\n" +
            "cp -f " + sDir + "/module_supervise.sh " + MODULE_DIR + "/supervise.sh\n" +
            "chmod 644 " + MODULE_DIR + "/module.prop\n" +
            "chmod 755 " + MODULE_DIR + "/service.sh " + MODULE_DIR + "/supervise.sh\n" +
            "echo " + ASSET_VERSION + " > " + ASSET_VER_PATH + "\n" +
            "rm -f " + MODULE_DIR + "/disable " + STOP_FLAG_PATH + "\n" +
            "rm -rf " + sDir + "\n" +
            "if [ -x /data/adb/modules/daenext/bin/daenextctl ]; then /data/adb/modules/daenext/bin/daenextctl stop >/dev/null 2>&1 || true; touch /data/adb/modules/daenext/disable; fi\n" +
            "if ! pgrep -f '[k]ite_core/supervise.sh' >/dev/null 2>&1; then setsid /system/bin/sh " + MODULE_DIR + "/supervise.sh >/dev/null 2>&1 </dev/null & fi\n" +
            "sleep 2\n";
        runSu(cmd);
    }

    public static final class GoogleCompatState {
        public boolean colorOs;
        public boolean restricted;
    }

    public static GoogleCompatState checkGoogleCompat() {
        GoogleCompatState st = new GoogleCompatState();
        try {
            String out = runSu(
                "[ -f /system/framework/oplus-framework.jar ] || exit 0\n" +
                "echo 'COLOROS=1'\n" +
                "for pkg in com.android.vending com.google.android.gms com.google.android.configupdater; do\n" +
                "  uid=$(cmd package list packages -U --user 0 \"$pkg\" </dev/null 2>/dev/null | awk -v p=\"package:$pkg\" '$1==p {sub(/^uid:/,\"\",$2); print $2; exit}')\n" +
                "  case \"$uid\" in ''|*[!0-9]*) continue;; esac\n" +
                "  ans=$(service call networking_control 2 i32 \"$uid\" </dev/null 2>/dev/null || true)\n" +
                "  if printf '%s' \"$ans\" | grep -q '00000000 00000004'; then echo 'RESTRICTED=1'; break; fi\n" +
                "done\n"
            );
            st.colorOs = out.contains("COLOROS=1");
            st.restricted = out.contains("RESTRICTED=1");
        } catch (Exception ignored) {
        }
        return st;
    }

    public static void ensureGoogleNetAllowed() {
        try {
            runSu(
                "[ -f /system/framework/oplus-framework.jar ] || exit 0\n" +
                "for pkg in com.android.vending com.google.android.gms com.google.android.configupdater; do\n" +
                "  uid=$(cmd package list packages -U --user 0 \"$pkg\" </dev/null 2>/dev/null | awk -v p=\"package:$pkg\" '$1==p {sub(/^uid:/,\"\",$2); print $2; exit}')\n" +
                "  case \"$uid\" in ''|*[!0-9]*) continue;; esac\n" +
                "  [ \"$uid\" -ge 10000 ] && [ \"$uid\" -lt 100000 ] || continue\n" +
                "  ans=$(service call networking_control 2 i32 \"$uid\" </dev/null 2>/dev/null || true)\n" +
                "  if printf '%s' \"$ans\" | grep -q '00000000 00000004'; then\n" +
                "    su 1000 -c \"service call networking_control 1 i32 $uid i32 0\" </dev/null >/dev/null 2>&1 || true\n" +
                "  fi\n" +
                "done\n"
            );
        } catch (Exception ignored) {
        }
    }

    public static Status getStatus(boolean tryRoot) {
        Status s = new Status();
        if (tryRoot) {
            try {
                String out = runSu(
                    "BIN=0; [ -x " + BIN_PATH + " ] && BIN=1\n" +
                    "MOD=0; [ -f " + MODULE_DIR + "/service.sh ] && MOD=1\n" +
                    "PID=''; if [ -f " + PID_PATH + " ]; then P=$(cat " + PID_PATH + " 2>/dev/null); if [ -n \"$P\" ] && kill -0 \"$P\" 2>/dev/null; then PID=$P; fi; fi\n" +
                    "if [ -z \"$PID\" ]; then PID=$(pidof kite-core 2>/dev/null | awk '{print $1}'); fi\n" +
                    "SUB=$(grep -oE \"https?://[^'\\\"]*\" " + CONFIG_PATH + " 2>/dev/null | head -n 1 | sed -E \"s/(token=)[A-Za-z0-9]{4}[A-Za-z0-9]*/\\1****/\")\n" +
                    "echo \"BIN=$BIN\"\n" +
                    "echo \"MOD=$MOD\"\n" +
                    "echo \"PID=$PID\"\n" +
                    "echo \"SUB=$SUB\"\n"
                );
                s.rootGranted = true;
                for (String line : out.split("\n")) {
                    if (line.startsWith("BIN=")) s.binaryReady = "1".equals(line.substring(4).trim());
                    else if (line.startsWith("MOD=")) s.moduleReady = "1".equals(line.substring(4).trim());
                    else if (line.startsWith("PID=")) {
                        String v = line.substring(4).trim();
                        if (!v.isEmpty()) {
                            s.pid = Integer.parseInt(v);
                            s.running = s.pid > 0;
                        }
                    } else if (line.startsWith("SUB=")) {
                        s.subUrlMasked = line.substring(4).trim();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (!s.running) {
            try {
                HttpURLConnection conn = (HttpURLConnection)
                        new URL("http://127.0.0.1:9090/version").openConnection();
                conn.setConnectTimeout(800);
                conn.setReadTimeout(800);
                if (conn.getResponseCode() == 200) {
                    s.running = true;
                    s.binaryReady = true;
                }
                conn.disconnect();
            } catch (Exception ignored2) {
            }
        }
        return s;
    }

    public static void start() throws Exception {
        runSu(
            "set -e\n" +
            "[ -x " + BIN_PATH + " ] || { echo 'kite-core binary missing'; exit 1; }\n" +
            "[ -f " + CONFIG_PATH + " ] || { echo 'config.dae missing'; exit 1; }\n" +
            "if [ -x /data/adb/modules/daenext/bin/daenextctl ]; then /data/adb/modules/daenext/bin/daenextctl stop >/dev/null 2>&1 || true; fi\n" +
            "rm -f " + STOP_FLAG_PATH + "\n" +
            "P=$(pidof kite-core 2>/dev/null || true)\n" +
            "if [ -n \"$P\" ]; then exit 0; fi\n" +
            "mkdir -p " + DATA_DIR + "\n" +
            "nohup " + BIN_PATH + " -d " + DATA_DIR + " -c " + CONFIG_PATH + " >> " + LOG_PATH + " 2>&1 </dev/null &\n" +
            "echo $! > " + PID_PATH + "\n" +
            "sleep 1\n"
        );
    }

    public static void stop() throws Exception {
        runSu(
            "touch " + STOP_FLAG_PATH + "\n" +
            "P=''\n" +
            "if [ -f " + PID_PATH + " ]; then P=$(cat " + PID_PATH + " 2>/dev/null); fi\n" +
            "if [ -z \"$P\" ]; then P=$(pidof kite-core 2>/dev/null || true); fi\n" +
            "if [ -n \"$P\" ]; then kill -TERM $P 2>/dev/null || true; fi\n" +
            "i=0; while [ $i -lt 15 ]; do if ! pidof kite-core >/dev/null 2>&1; then break; fi; sleep 0.2; i=$((i+1)); done\n" +
            "rm -f " + PID_PATH + "\n"
        );
    }

    public static final class SubItem {
        public String name;
        public String maskedUrl;
    }

    public static java.util.List<SubItem> listSubscriptions() {
        java.util.List<SubItem> list = new java.util.ArrayList<>();
        try {
            String out = runSu(
                "sed -n '/^subscription {/,/^}/p' " + CONFIG_PATH + " 2>/dev/null | " +
                "grep -E \"^[[:space:]]*[A-Za-z0-9_-]+:[[:space:]]*'https?://\" | " +
                "sed -E \"s/^[[:space:]]*([A-Za-z0-9_-]+):[[:space:]]*'([^']*)'.*/\\1|\\2/; s/(token=)[A-Za-z0-9]{4}[A-Za-z0-9]*/\\1****/\"\n"
            );
            for (String line : out.split("\n")) {
                line = line.trim();
                int sep = line.indexOf('|');
                if (sep > 0) {
                    SubItem item = new SubItem();
                    item.name = line.substring(0, sep).trim();
                    item.maskedUrl = line.substring(sep + 1).trim();
                    list.add(item);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static void addSubscription(String name, String url) throws Exception {
        String safeName = name == null ? "" : name.trim().replaceAll("[^A-Za-z0-9_-]", "");
        if (safeName.isEmpty()) {
            safeName = "sub_" + (System.currentTimeMillis() % 10000);
        }
        String b64 = Base64.getEncoder().encodeToString(url.trim().getBytes(StandardCharsets.UTF_8));
        runSu(
            "set -e\n" +
            "URL=$(echo '" + b64 + "' | base64 -d)\n" +
            "sed -i \"/^subscription {/a\\\\\n  " + safeName + ": '$URL' {\\\\\n    interval: 3600s\\\\\n    route: direct\\\\\n  }\" " + CONFIG_PATH + "\n"
        );
    }

    public static void deleteSubscription(String name) throws Exception {
        String safeName = name.trim().replaceAll("[^A-Za-z0-9_-]", "");
        if (safeName.isEmpty()) return;
        runSu(
            "set -e\n" +
            "awk -v tgt=\"" + safeName + "\" '\n" +
            "  /^subscription \\{/ { in_sub=1; print; next }\n" +
            "  in_sub && /^\\}/ { in_sub=0; print; next }\n" +
            "  in_sub && $0 ~ \"^  \" tgt \":\" { skip=1; next }\n" +
            "  skip && /^  \\}/ { skip=0; next }\n" +
            "  skip { next }\n" +
            "  { print }\n" +
            "' " + CONFIG_PATH + " > " + CONFIG_PATH + ".tmp && mv -f " + CONFIG_PATH + ".tmp " + CONFIG_PATH + "\n" +
            "chmod 600 " + CONFIG_PATH + "\n"
        );
    }

    public static void addSingleNodeUri(String uri) throws Exception {
        String clean = uri.trim().replace("'", "");
        String b64 = Base64.getEncoder().encodeToString(clean.getBytes(StandardCharsets.UTF_8));
        runSu(
            "set -e\n" +
            "URI=$(echo '" + b64 + "' | base64 -d)\n" +
            "sed -i \"/^node {/a\\\\\n  '$URI'\" " + CONFIG_PATH + "\n"
        );
        reloadOrSignal();
    }

    public static void refreshSubscription() throws Exception {
        reloadOrSignal();
        Thread.sleep(1500);
    }

    public static void reloadOrSignal() throws Exception {
        String err = ClashApiClient.reloadConfigOrError();
        if (err == null) {
            return;
        }
        if (!err.startsWith("UNREACHABLE:")) {
            throw new RuntimeException(err);
        }
        runSu(
            "P=$(pidof kite-core 2>/dev/null || true)\n" +
            "if [ -n \"$P\" ]; then kill -HUP $P 2>/dev/null || true; fi\n"
        );
    }

    public static ShareSettings getShareSettings() {
        ShareSettings ss = new ShareSettings();
        try {
            String out = runSu(
                "LAN=$(grep -E '^\\s*lan_interface:' " + CONFIG_PATH + " 2>/dev/null | head -n 1)\n" +
                "LP=0; if [ -f " + BASE_DIR + "/lanproxy.enabled ] || pgrep -f '[L]anProxyServer' >/dev/null 2>&1; then LP=1; fi\n" +
                "IP=$(ip -4 addr show wlan0 2>/dev/null | sed -n 's/.*inet \\([0-9.]*\\)\\/.*/\\1/p' | head -n 1)\n" +
                "echo \"LAN=$LAN\"\n" +
                "echo \"LP=$LP\"\n" +
                "echo \"IP=$IP\"\n"
            );
            for (String line : out.split("\n")) {
                if (line.startsWith("LAN=")) {
                    String v = line.substring(4);
                    ss.hotspotEnabled = v.contains("ap0") || v.contains("wlan1") || v.contains("swlan0");
                } else if (line.startsWith("LP=")) {
                    ss.lanProxyEnabled = "1".equals(line.substring(3).trim());
                } else if (line.startsWith("IP=")) {
                    ss.wifiIp = line.substring(3).trim();
                }
            }
        } catch (Exception ignored) {
        }
        return ss;
    }

    public static void setShareSettings(boolean hotspot, boolean lanProxy) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        sb.append("OLD_HOTSPOT=0; grep -Eq '^\\s*lan_interface:.*(ap0|wlan1|swlan0)' ").append(CONFIG_PATH).append(" 2>/dev/null && OLD_HOTSPOT=1\n");
        sb.append("NEW_HOTSPOT=").append(hotspot ? "1" : "0").append("\n");
        sb.append("if [ \"$OLD_HOTSPOT\" != \"$NEW_HOTSPOT\" ]; then\n");
        sb.append("  sed -i '/^\\s*lan_interface:/d' ").append(CONFIG_PATH).append("\n");
        if (hotspot) {
            sb.append("  sed -i '/^\\s*wan_interface:/a\\\\\n  lan_interface: '\''ap0'\'', '\''wlan1'\'', '\''swlan0'\'', '\''softap0'\'', '\''rndis0'\''' ").append(CONFIG_PATH).append("\n");
            sb.append("  sed -i '/sip(192\\.168\\.42\\.0\\/24)/d' ").append(CONFIG_PATH).append("\n");
            sb.append("  sysctl -w net.ipv4.ip_forward=1 >/dev/null 2>&1 || true\n");
        }
        sb.append("  P=$(pidof kite-core 2>/dev/null || true)\n");
        sb.append("  if [ -n \"$P\" ]; then kill -TERM $P 2>/dev/null || true; fi\n");
        sb.append("fi\n");

        if (lanProxy) {
            sb.append("touch ").append(BASE_DIR).append("/lanproxy.enabled\n");
            sb.append("if ! pgrep -f '[L]anProxyServer' >/dev/null 2>&1; then\n");
            sb.append("  CLASSPATH=").append(BASE_DIR).append("/lanproxy.dex setsid /system/bin/app_process64 /system/bin a.moxue.kite.LanProxyServer 7890 >/dev/null 2>&1 </dev/null &\n");
            sb.append("fi\n");
        } else {
            sb.append("rm -f ").append(BASE_DIR).append("/lanproxy.enabled\n");
            sb.append("for p in $(ps -ef | awk '/LanProxyServer/ && !/awk/ {print $2}'); do kill $p 2>/dev/null || true; done\n");
        }
        runSu(sb.toString());
    }

    public static String getNodeShareUri(String nodeName) throws Exception {
        if (nodeName == null || nodeName.isEmpty()) return "";
        // 1. Search local node {} lines in config.dae
        String localNodes = runSu("sed -n '/^node {/,/^}/p' " + CONFIG_PATH + " 2>/dev/null || true\n");
        for (String line : localNodes.split("\n")) {
            String t = line.trim();
            if (t.startsWith("'") && t.endsWith("'")) t = t.substring(1, t.length() - 1);
            int hash = t.indexOf('#');
            if (hash > 0) {
                String frag = java.net.URLDecoder.decode(t.substring(hash + 1), "UTF-8");
                if (nodeName.equals(frag)) return t;
            }
        }
        // 2. Search subscription URLs in config.dae
        String subUrls = runSu(
            "sed -n '/^subscription {/,/^}/p' " + CONFIG_PATH + " 2>/dev/null | " +
            "grep -oE \"'https?://[^']*'\" | tr -d \"'\"\n"
        );
        for (String url : subUrls.split("\n")) {
            url = url.trim();
            if (!url.startsWith("http")) continue;
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = br.readLine()) != null) sb.append(l);
                }
                conn.disconnect();
                String raw = sb.toString().trim();
                String decoded;
                try {
                    decoded = new String(Base64.getMimeDecoder().decode(raw), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    decoded = raw;
                }
                for (String uline : decoded.split("\\r?\\n")) {
                    uline = uline.trim();
                    int hash = uline.indexOf('#');
                    if (hash > 0) {
                        String frag = java.net.URLDecoder.decode(uline.substring(hash + 1), "UTF-8");
                        if (nodeName.equals(frag)) return uline;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return "";
    }

    public static void deleteNode(String nodeName) throws Exception {
        if (nodeName == null || nodeName.isEmpty()) return;
        String safe = nodeName.replace("'", "");
        String b64Name = Base64.getEncoder().encodeToString(safe.getBytes(StandardCharsets.UTF_8));
        runSu(
            "set -e\n" +
            "TGT=$(echo '" + b64Name + "' | base64 -d)\n" +
            "ENC=$(python3 -c \"import urllib.parse,sys;print(urllib.parse.quote(sys.argv[1]))\" \"$TGT\" 2>/dev/null || echo \"\")\n" +
            "awk -v tgt=\"$TGT\" '\n" +
            "  /^node \\{/ { in_node=1; print; next }\n" +
            "  in_node && /^\\}/ { in_node=0; print; next }\n" +
            "  in_node && index($0, \"#\" tgt) > 0 { next }\n" +
            "  { print }\n" +
            "' " + CONFIG_PATH + " > " + CONFIG_PATH + ".tmp && mv -f " + CONFIG_PATH + ".tmp " + CONFIG_PATH + "\n" +
            "if ! sed -n '/^group {/,/^}/p' " + CONFIG_PATH + " | grep -qF \"'$TGT'\"; then\n" +
            "  sed -i \"s|filter: !name('direct', 'block')|filter: !name('direct', 'block', '$TGT')|g\" " + CONFIG_PATH + "\n" +
            "  sed -i \"s|filter: !name('direct', 'block', |filter: !name('direct', 'block', '$TGT', |g\" " + CONFIG_PATH + "\n" +
            "fi\n" +
            "chmod 600 " + CONFIG_PATH + "\n"
        );
        reloadOrSignal();
    }

    public static java.util.List<CustomRule> listCustomRules() {
        java.util.List<CustomRule> list = new java.util.ArrayList<>();
        try {
            String out = runSu("grep '# kite-custom' " + CONFIG_PATH + " 2>/dev/null || true\n");
            for (String line : out.split("\n")) {
                line = line.trim();
                if (!line.startsWith("domain(suffix:")) continue;
                int endDom = line.indexOf(')');
                int arrow = line.indexOf("->");
                int comment = line.indexOf("# kite-custom");
                if (endDom > 14 && arrow > endDom && comment > arrow) {
                    CustomRule r = new CustomRule();
                    r.domain = line.substring(14, endDom).trim().replace("'", "").replace("\"", "");
                    String tgt = line.substring(arrow + 2, comment).trim();
                    r.target = tgt.startsWith("direct") ? "direct" : tgt;
                    list.add(r);
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static void addCustomRule(String domain, String target) throws Exception {
        String cleanDom = domain.trim().toLowerCase(java.util.Locale.US)
                .replaceAll("^https?://", "").replaceAll("/.*$", "").replaceAll("[^a-z0-9.-]", "");
        if (cleanDom.isEmpty()) throw new IllegalArgumentException("域名格式无效");
        String safeTarget = ("direct".equals(target) || "block".equals(target)) ? target : "总模式";
        String routingLine = "direct".equals(safeTarget)
                ? "  domain(suffix:" + cleanDom + ") \\&\\& !dport(53) -> direct(must) # kite-custom"
                : "  domain(suffix:" + cleanDom + ") -> " + safeTarget + " # kite-custom";
        String dnsCmd = "direct".equals(safeTarget)
                ? "sed -i \"/request {/a\\\\\n      qname(suffix:" + cleanDom + ") -> alidns_doh # kite-custom\" " + CONFIG_PATH + "\n"
                : "";
        runSu(
            "set -e\n" +
            "sed -i '/qname(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "sed -i '/domain(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            dnsCmd +
            "sed -i \"/^routing {/a\\\\\n" + routingLine + "\" " + CONFIG_PATH + "\n"
        );
        reloadOrSignal();
    }

    public static void deleteCustomRule(String domain) throws Exception {
        String cleanDom = domain.trim().toLowerCase(java.util.Locale.US).replaceAll("[^a-z0-9.-]", "");
        if (cleanDom.isEmpty()) return;
        runSu(
            "set -e\n" +
            "sed -i '/qname(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "sed -i '/domain(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n"
        );
        reloadOrSignal();
    }

    public static void unblockDomain(String domain) throws Exception {
        String cleanDom = domain.trim().toLowerCase(java.util.Locale.US)
                .replaceAll("^https?://", "").replaceAll("/.*$", "").replaceAll("[^a-z0-9.-]", "");
        if (cleanDom.isEmpty()) throw new IllegalArgumentException("域名格式无效");
        runSu(
            "set -e\n" +
            "if grep -q 'domain(suffix:" + cleanDom + ") -> block # kite-custom' " + CONFIG_PATH + "; then\n" +
            "  sed -i '/qname(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "  sed -i '/domain(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "else\n" +
            "  sed -i '/qname(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "  sed -i '/domain(suffix:" + cleanDom + ") .*# kite-custom/d' " + CONFIG_PATH + "\n" +
            "  sed -i \"/request {/a\\\\\n      qname(suffix:" + cleanDom + ") -> alidns_doh # kite-custom\" " + CONFIG_PATH + "\n" +
            "  sed -i \"/^routing {/a\\\\\n  domain(suffix:" + cleanDom + ") \\&\\& !dport(53) -> direct(must) # kite-custom\" " + CONFIG_PATH + "\n" +
            "fi\n"
        );
        reloadOrSignal();
    }

    public static java.util.Map<String, String> listAppRules() {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        try {
            String out = runSu("grep '# kite-app:' " + CONFIG_PATH + " 2>/dev/null || true\n");
            for (String line : out.split("\n")) {
                line = line.trim();
                int arrow = line.indexOf("->");
                int tag = line.indexOf("# kite-app:");
                if (arrow > 0 && tag > arrow) {
                    String target = line.substring(arrow + 2, tag).trim();
                    if (target.startsWith("direct")) target = "direct";
                    String pkg = line.substring(tag + 11).trim();
                    if (!pkg.isEmpty()) {
                        map.put(pkg, target);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    public static void setAppRule(String packageName, String target) throws Exception {
        String cleanPkg = packageName.trim().replaceAll("[^A-Za-z0-9._-]", "");
        if (cleanPkg.isEmpty()) return;
        String comm = cleanPkg.length() > 15 ? cleanPkg.substring(0, 15) : cleanPkg;
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        sb.append("sed -i '/# kite-app:").append(cleanPkg.replace(".", "\\.")).append("$/d' ").append(CONFIG_PATH).append("\n");
        if (!"default".equals(target) && !target.isEmpty()) {
            String safeTarget = ("direct".equals(target) || "block".equals(target)) ? target : "总模式";
            if ("direct".equals(safeTarget)) {
                sb.append("sed -i \"/^routing {/a\\\\\n  pname('").append(comm)
                  .append("') \\&\\& !dport(53) -> direct(must) # kite-app:").append(cleanPkg).append("\" ")
                  .append(CONFIG_PATH).append("\n");
            } else {
                sb.append("sed -i \"/^routing {/a\\\\\n  pname('").append(comm).append("') -> ")
                  .append(safeTarget).append(" # kite-app:").append(cleanPkg).append("\" ")
                  .append(CONFIG_PATH).append("\n");
            }
        }
        runSu(sb.toString());
        reloadOrSignal();
    }

    public static String readLogs() {
        try {
            return runSu("tail -n 120 " + LOG_PATH + " 2>/dev/null || echo '暂无日志'");
        } catch (Exception e) {
            return "读取日志失败: " + e.getMessage();
        }
    }
}

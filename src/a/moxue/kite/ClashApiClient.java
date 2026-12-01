package a.moxue.kite;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class ClashApiClient {
    private static final String BASE = "http://127.0.0.1:9090";

    public static final class ProxyNode {
        public String name;
        public String type;
        public int delayMs = -1; // -1 = untested, 0 = timeout/error, >0 = ms
        public int score = 100;
        public boolean selected;
    }

    public static final class AppStatItem {
        public String process;
        public long proxyUp;
        public long proxyDown;
        public long directUp;
        public long directDown;
        public long connCount;
        public long blockCount;
    }

    public static final class TraceEventItem {
        public long tsMs;
        public String process;
        public String domain;
        public String destination;
        public String network;
        public String outbound;
        public String rule;
        public boolean blocked;
    }

    public static final class HotspotClientItem {
        public String ip;
        public String mac;
        public String iface;
        public boolean reachable;
    }

    public static final class RuleGroup {
        public String name;
        public String now;
        public final List<String> all = new ArrayList<>();
    }

    public static final class Snapshot {
        public String activeGroup = "手动选择";
        public String mainGroupNow = "";
        public String currentNode = "";
        public final List<ProxyNode> nodes = new ArrayList<>();
    }

    public interface TrafficListener {
        void onTraffic(long upRate, long downRate, long totalUp, long totalDown);
    }

    private static volatile Thread trafficThread;
    private static volatile boolean trafficActive = false;
    private static volatile String activeTrafficNode = "";
    private static final ConcurrentHashMap<String, long[]> nodeTrafficMap = new ConcurrentHashMap<>();

    public static void setActiveTrafficNode(String nodeName) {
        activeTrafficNode = nodeName == null ? "" : nodeName;
    }

    public static void seedNodeTraffic(String nodeName, long upBytes, long downBytes) {
        if (nodeName == null || nodeName.isEmpty()) return;
        nodeTrafficMap.put(nodeName, new long[]{upBytes, downBytes});
    }

    public static Map<String, long[]> snapshotNodeTraffic() {
        java.util.HashMap<String, long[]> copy = new java.util.HashMap<>();
        for (Map.Entry<String, long[]> e : nodeTrafficMap.entrySet()) {
            long[] v = e.getValue();
            synchronized (v) {
                copy.put(e.getKey(), new long[]{v[0], v[1]});
            }
        }
        return copy;
    }

    public static long[] fetchKernelNodeTotal(String nodeName) {
        try {
            String body = request("GET", BASE + "/kite/status", null);
            JSONObject obj = new JSONObject(body);
            long gUp = obj.optLong("up_total", 0);
            long gDown = obj.optLong("down_total", 0);
            if (gUp > 0 || gDown > 0) {
                return new long[]{gUp, gDown};
            }
            if (nodeName != null && !nodeName.isEmpty()) {
                JSONObject nt = obj.optJSONObject("node_traffic");
                if (nt != null) {
                    JSONArray arr = nt.optJSONArray(nodeName);
                    if (arr != null && arr.length() >= 2) {
                        long nUp = arr.optLong(0, 0);
                        long nDown = arr.optLong(1, 0);
                        if (nUp > 0 || nDown > 0) {
                            return new long[]{nUp, nDown};
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static void startTrafficStream(TrafficListener listener) {
        if (trafficActive && trafficThread != null && trafficThread.isAlive()) {
            return;
        }
        stopTrafficStream();
        trafficActive = true;
        Thread t = new Thread(() -> {
            while (trafficActive) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(BASE + "/traffic").openConnection();
                    conn.setConnectTimeout(2000);
                    conn.setReadTimeout(5000);
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (trafficActive && (line = br.readLine()) != null) {
                            line = line.trim();
                            if (!line.startsWith("{")) continue;
                            JSONObject obj = new JSONObject(line);
                            long up = obj.optLong("up", 0);
                            long down = obj.optLong("down", 0);
                            String key = activeTrafficNode;
                            long nodeUp = 0;
                            long nodeDown = 0;
                            if (!key.isEmpty()) {
                                long[] acc = nodeTrafficMap.computeIfAbsent(key, k -> new long[2]);
                                synchronized (acc) {
                                    acc[0] += up;
                                    acc[1] += down;
                                    nodeUp = acc[0];
                                    nodeDown = acc[1];
                                }
                            }
                            if (listener != null) {
                                listener.onTraffic(up, down, nodeUp, nodeDown);
                            }
                        }
                    }
                } catch (Exception ignored) {
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException ie) {
                        break;
                    }
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }, "kite-traffic-stream");
        t.setDaemon(true);
        trafficThread = t;
        t.start();
    }

    public static void stopTrafficStream() {
        trafficActive = false;
        Thread t = trafficThread;
        if (t != null) {
            t.interrupt();
            trafficThread = null;
        }
    }

    public static Snapshot fetchSnapshot() throws Exception {
        Snapshot snap = new Snapshot();
        JSONObject root = new JSONObject(request("GET", BASE + "/proxies", null));
        JSONObject proxies = root.getJSONObject("proxies");

        JSONObject totalGroup = proxies.optJSONObject("总模式");
        if (totalGroup != null) {
            snap.mainGroupNow = totalGroup.optString("now", "");
        }
        JSONObject manualGroup = proxies.optJSONObject("手动选择");
        if (manualGroup != null) {
            snap.activeGroup = "手动选择";
            snap.currentNode = manualGroup.optString("now", "");
            JSONArray all = manualGroup.optJSONArray("all");
            if (all != null) {
                for (int i = 0; i < all.length(); i++) {
                    String n = all.getString(i);
                    if ("direct".equals(n) || "block".equals(n) || "REJECT".equalsIgnoreCase(n)) continue;
                    JSONObject obj = proxies.optJSONObject(n);
                    ProxyNode node = new ProxyNode();
                    node.name = n;
                    node.type = obj != null ? obj.optString("type", "") : "";
                    if (obj != null) {
                        JSONArray hist = obj.optJSONArray("history");
                        if (hist != null && hist.length() > 0) {
                            node.delayMs = hist.getJSONObject(hist.length() - 1).optInt("delay", -1);
                        }
                    }
                    node.selected = n.equals(snap.currentNode);
                    snap.nodes.add(node);
                }
            }
        }
        if (snap.nodes.isEmpty()) {
            Iterator<String> keys = proxies.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject obj = proxies.optJSONObject(k);
                if (obj == null) continue;
                String t = obj.optString("type", "");
                if ("selector".equalsIgnoreCase(t) || "urltest".equalsIgnoreCase(t) || "fallback".equalsIgnoreCase(t)
                        || "loadbalance".equalsIgnoreCase(t) || "score".equalsIgnoreCase(t) || "direct".equalsIgnoreCase(t)
                        || "reject".equalsIgnoreCase(t)) continue;
                ProxyNode node = new ProxyNode();
                node.name = k;
                node.type = t;
                JSONArray hist = obj.optJSONArray("history");
                if (hist != null && hist.length() > 0) {
                    node.delayMs = hist.getJSONObject(hist.length() - 1).optInt("delay", -1);
                }
                node.selected = k.equals(snap.currentNode);
                snap.nodes.add(node);
            }
        }
        return snap;
    }

    public static List<RuleGroup> fetchRuleGroups() throws Exception {
        JSONObject root = new JSONObject(request("GET", BASE + "/proxies", null));
        JSONObject proxies = root.getJSONObject("proxies");
        List<RuleGroup> list = new ArrayList<>();
        Iterator<String> keys = proxies.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if ("GLOBAL".equals(k) || "手动选择".equals(k) || "总模式".equals(k)) continue;
            JSONObject obj = proxies.optJSONObject(k);
            if (obj == null) continue;
            if (!"selector".equalsIgnoreCase(obj.optString("type", ""))) continue;
            RuleGroup g = new RuleGroup();
            g.name = k;
            g.now = obj.optString("now", "");
            JSONArray all = obj.optJSONArray("all");
            if (all != null) {
                for (int i = 0; i < all.length(); i++) {
                    g.all.add(all.getString(i));
                }
            }
            list.add(g);
        }
        return list;
    }

    public static void selectGroupTarget(String groupName, String target) throws Exception {
        JSONObject body = new JSONObject();
        body.put("name", target);
        request("PUT", BASE + "/proxies/" + encode(groupName), body.toString());
    }

    public static void selectNode(String nodeName) throws Exception {
        JSONObject body = new JSONObject();
        body.put("name", nodeName);
        request("PUT", BASE + "/proxies/" + encode("手动选择"), body.toString());

        JSONObject mainBody = new JSONObject();
        mainBody.put("name", "手动选择");
        request("PUT", BASE + "/proxies/" + encode("总模式"), mainBody.toString());

        // Close existing connections so browsers/apps switch immediately
        closeAllConnections();
    }

    public static void closeAllConnections() {
        try {
            request("DELETE", BASE + "/connections", null);
        } catch (Exception ignored) {
        }
    }

    public static int testDelay(String nodeName) {
        try {
            String url = BASE + "/proxies/" + encode(nodeName)
                    + "/delay?timeout=5000&url=" + encode("https://cp.cloudflare.com/generate_204");
            String res = request("GET", url, null);
            JSONObject obj = new JSONObject(res);
            int d = obj.optInt("delay", 0);
            return d > 0 ? d : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public static String testSpeed(String nodeName) {
        try {
            String url = BASE + "/proxies/" + encode(nodeName) + "/speed?timeout=10000";
            String res = request("GET", url, null, 12000);
            JSONObject obj = new JSONObject(res);
            double mbps = obj.optDouble("mbps", 0);
            long bytes = obj.optLong("bytes", 0);
            long ms = obj.optLong("ms", 0);
            if (bytes > 0 && ms > 0) {
                return String.format(java.util.Locale.US, "%.2f Mbps (%d KB / %d ms)", mbps, bytes / 1024, ms);
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public static Map<String, Integer> testGroupDelays(String groupName) {
        Map<String, Integer> map = new java.util.HashMap<>();
        try {
            String url = BASE + "/group/" + encode(groupName)
                    + "/delay?timeout=5000&url=" + encode("https://cp.cloudflare.com/generate_204");
            String res = request("GET", url, null, 8000);
            JSONObject obj = new JSONObject(res);
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                int d = obj.optInt(k, 0);
                if (d > 0) map.put(k, d);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    public static final class ConnItem {
        public String id = "";
        public String process = "";
        public String host = "";
        public String rule = "";
        public String proxy = "";
        public String category = "proxy"; // proxy | direct | block
        public String network = "tcp";
        public String destination = "";
        public long upload = 0;
        public long download = 0;
    }

    public static String reloadConfigOrError() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(BASE + "/kite/reload").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(4000);
            int code = conn.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while (br != null && (line = br.readLine()) != null) sb.append(line);
            if (code == 200) return null;
            try {
                JSONObject obj = new JSONObject(sb.toString());
                String err = obj.optString("error", obj.optString("message", sb.toString()));
                return err.isEmpty() ? ("HTTP " + code) : err;
            } catch (Exception ignored) {
                return "HTTP " + code + ": " + sb;
            }
        } catch (Exception e) {
            return "UNREACHABLE:" + e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void setPowerMode(boolean sleep) {
        try {
            request("POST", BASE + "/kite/power", "{\"mode\":\"" + (sleep ? "sleep" : "active") + "\"}", 2500);
        } catch (Exception ignored) {
        }
    }

    public static void notifyNetChange() {
        try {
            request("POST", BASE + "/kite/net-change", "{}", 3000);
        } catch (Exception ignored) {
        }
    }

    public static boolean flushDnsCache() {
        try {
            request("POST", BASE + "/cache/dns/flush", "{}", 3000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean closeConnection(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            request("DELETE", BASE + "/connections/" + encode(id), null, 3000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String testRoute(String domain) {
        try {
            String res = request("GET", BASE + "/kite/route-test?domain=" + encode(domain), null, 3000);
            JSONObject obj = new JSONObject(res);
            String out = obj.optString("outbound", "");
            String rType = obj.optString("rule_type", "");
            String rPay = obj.optString("rule_payload", "");
            String outLabel = "direct".equalsIgnoreCase(out) ? "直连 (direct)"
                    : ("block".equalsIgnoreCase(out) || "广告拦截".equals(out) ? "拦截 (" + out + ")" : "代理 (" + out + ")");
            return "出口: " + outLabel + "\n命中规则: " + rType + (rPay.isEmpty() ? "" : (" (" + rPay + ")"));
        } catch (Exception e) {
            return "分流诊断失败: " + e.getMessage();
        }
    }

    public static String fetchKiteFooterLine() {
        try {
            String body = request("GET", BASE + "/kite/status", null, 2000);
            JSONObject obj = new JSONObject(body);
            String ver = obj.optString("version", "KiteCore");
            long rssMb = obj.optLong("rss_bytes", 0) / (1024 * 1024);
            long upSec = obj.optLong("uptime_sec", 0);
            String pwr = "sleep".equals(obj.optString("power_mode", "active")) ? "息屏省电" : "活跃";
            String upStr = upSec >= 3600 ? ((upSec / 3600) + "h" + ((upSec % 3600) / 60) + "m") : ((upSec / 60) + "m");
            return ver + " · 内存 " + rssMb + " MB · 运行 " + upStr + " · " + pwr;
        } catch (Exception e) {
            return "KiteCore 未运行";
        }
    }

    public static Map<String, Integer> fetchNodeScores() {
        Map<String, Integer> map = new java.util.HashMap<>();
        try {
            String body = request("GET", BASE + "/kite/node-scores", null, 2000);
            JSONObject scores = new JSONObject(body).optJSONObject("scores");
            if (scores != null) {
                Iterator<String> it = scores.keys();
                while (it.hasNext()) {
                    String name = it.next();
                    JSONObject item = scores.optJSONObject(name);
                    if (item != null) {
                        map.put(name, item.optInt("score", 100));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    public static List<AppStatItem> fetchAppStats() {
        List<AppStatItem> list = new ArrayList<>();
        try {
            String body = request("GET", BASE + "/kite/app-stats", null, 3000);
            JSONArray arr = new JSONObject(body).optJSONArray("apps");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                AppStatItem item = new AppStatItem();
                item.process = o.optString("process", "");
                item.proxyUp = o.optLong("proxy_up", 0);
                item.proxyDown = o.optLong("proxy_down", 0);
                item.directUp = o.optLong("direct_up", 0);
                item.directDown = o.optLong("direct_down", 0);
                item.connCount = o.optLong("conn_count", 0);
                item.blockCount = o.optLong("block_count", 0);
                list.add(item);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static List<TraceEventItem> fetchAppTrace(String process, boolean onlyBlocked, int limit) {
        List<TraceEventItem> list = new ArrayList<>();
        try {
            String url = BASE + "/kite/app-trace?limit=" + limit
                    + "&only_blocked=" + onlyBlocked
                    + (process != null && !process.isEmpty() ? "&process=" + encode(process) : "");
            String body = request("GET", url, null, 3000);
            JSONArray arr = new JSONObject(body).optJSONArray("events");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                TraceEventItem item = new TraceEventItem();
                item.tsMs = o.optLong("ts_ms", 0);
                item.process = o.optString("process", "");
                item.domain = o.optString("domain", "");
                item.destination = o.optString("destination", "");
                item.network = o.optString("network", "");
                item.outbound = o.optString("outbound", "");
                item.rule = o.optString("rule", "");
                item.blocked = o.optBoolean("blocked", false);
                list.add(item);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static String inspectNodeReport(String nodeName) {
        try {
            String body = request("GET", BASE + "/kite/node-inspect?name=" + encode(nodeName), null, 22000);
            JSONObject o = new JSONObject(body);
            StringBuilder sb = new StringBuilder();
            sb.append("节点: ").append(o.optString("node", nodeName)).append("\n");
            sb.append("入口 IP: ").append(o.optString("server_ip", "-")).append("\n\n");

            sb.append("【跳 Ping 与稳定度（8连测）】\n");
            sb.append("平均: ").append(o.optLong("avg_ms", 0)).append(" ms")
              .append("  (最小 ").append(o.optLong("min_ms", 0))
              .append(" / 最大 ").append(o.optLong("max_ms", 0)).append(" ms)\n");
            sb.append("抖动 (Jitter): ").append(o.optLong("jitter_ms", 0)).append(" ms")
              .append("  ·  丢包率: ").append(o.optInt("loss_pct", 0)).append("%\n\n");

            sb.append("【真实落地与 AI 解锁】\n");
            String egIp = o.optString("egress_ip", "");
            String egCountry = o.optString("egress_country", "");
            String egColo = o.optString("egress_colo", "");
            String egIsp = o.optString("egress_isp", "");
            sb.append("落地 IP: ").append(egIp.isEmpty() ? "探测失败" : egIp);
            if (!egCountry.isEmpty()) sb.append(" (").append(egCountry).append(")");
            if (!egColo.isEmpty()) sb.append(" [").append(egColo).append("]");
            sb.append("\n");
            if (!egIsp.isEmpty()) {
                String attr = o.has("is_hosting") ? (o.optBoolean("is_hosting") ? "机房线路" : "原生/家宽") : "";
                sb.append("运营商: ").append(egIsp).append(attr.isEmpty() ? "" : (" · " + attr)).append("\n");
            }
            sb.append("ChatGPT: ").append(o.optString("chatgpt", "-"))
              .append("  ·  Claude: ").append(o.optString("claude", "-"))
              .append("  ·  Gemini: ").append(o.optString("gemini", "-")).append("\n\n");

            JSONArray hops = o.optJSONArray("hops");
            sb.append("【去程路由追踪（手机 → 节点）】\n");
            if (hops == null || hops.length() == 0) {
                sb.append("未能获取路由跳点（可能为域名动态入口或网关限制）\n");
            } else {
                for (int i = 0; i < hops.length(); i++) {
                    JSONObject h = hops.optJSONObject(i);
                    if (h == null) continue;
                    int ttl = h.optInt("ttl", i + 1);
                    String ip = h.optString("ip", "*");
                    long rtt = h.optLong("rtt_ms", 0);
                    String loc = h.optString("location", "");
                    String asn = h.optString("asn", "");
                    sb.append(ttl).append(". ").append(ip);
                    if (!"*".equals(ip)) {
                        sb.append("  ").append(rtt).append("ms");
                        if (!loc.isEmpty() || !asn.isEmpty()) {
                            sb.append("  [").append(loc).append(!asn.isEmpty() ? (" · " + asn) : "").append("]");
                        }
                    }
                    sb.append("\n");
                }
            }
            String speedRes = testSpeed(nodeName);
            sb.append("\n【下载带宽测速】\n");
            sb.append(speedRes.isEmpty() ? "带宽测速超时或不可用\n" : (speedRes + "\n"));
            return sb.toString();
        } catch (Exception e) {
            return "深度体检失败: " + e.getMessage();
        }
    }

    public static void setAppPins(Map<String, String> pins) {
        try {
            JSONObject obj = new JSONObject();
            if (pins != null) {
                for (Map.Entry<String, String> e : pins.entrySet()) {
                    obj.put(e.getKey(), e.getValue());
                }
            }
            request("POST", BASE + "/kite/app-pins", obj.toString(), 2500);
        } catch (Exception ignored) {
        }
    }

    public static void setHotspotPins(Map<String, String> pins) {
        try {
            JSONObject obj = new JSONObject();
            if (pins != null) {
                for (Map.Entry<String, String> e : pins.entrySet()) {
                    obj.put(e.getKey(), e.getValue());
                }
            }
            request("POST", BASE + "/kite/hotspot-pins", obj.toString(), 2500);
        } catch (Exception ignored) {
        }
    }

    public static List<HotspotClientItem> fetchHotspotClients() {
        return fetchClients("/kite/hotspot-clients");
    }

    public static List<HotspotClientItem> fetchLanClients() {
        return fetchClients("/kite/lan-clients");
    }

    private static List<HotspotClientItem> fetchClients(String endpoint) {
        List<HotspotClientItem> list = new ArrayList<>();
        try {
            String body = request("GET", BASE + endpoint, null, 2500);
            JSONArray arr = new JSONObject(body).optJSONArray("clients");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                HotspotClientItem c = new HotspotClientItem();
                c.ip = o.optString("ip", "");
                c.mac = o.optString("mac", "");
                c.iface = o.optString("iface", "");
                c.reachable = o.optBoolean("reachable", false);
                list.add(c);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static void setDualWan(boolean enabled, String wifiIface, String cellIface, List<String> cellApps, boolean failover) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("enabled", enabled);
            obj.put("wifi_iface", wifiIface == null ? "" : wifiIface);
            obj.put("cell_iface", cellIface == null ? "" : cellIface);
            JSONArray arr = new JSONArray();
            if (cellApps != null) {
                for (String s : cellApps) arr.put(s);
            }
            obj.put("cell_apps", arr);
            obj.put("failover_on_stall", failover);
            request("POST", BASE + "/kite/dual-wan", obj.toString(), 2500);
        } catch (Exception ignored) {
        }
    }

    public static void setForegroundState(String fgPkg, List<String> restricted) {
        try {
            JSONObject obj = new JSONObject();
            if (fgPkg != null) obj.put("foreground", fgPkg);
            if (restricted != null) {
                JSONArray arr = new JSONArray();
                for (String s : restricted) arr.put(s);
                obj.put("restricted", arr);
            }
            request("POST", BASE + "/kite/foreground", obj.toString(), 2000);
        } catch (Exception ignored) {
        }
    }

    public static boolean setPortCloak(boolean enabled) {
        try {
            request("POST", BASE + "/kite/cloak", "{\"enabled\":" + enabled + "}", 2500);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static List<ConnItem> fetchConnections() {
        List<ConnItem> list = new ArrayList<>();
        try {
            String res = request("GET", BASE + "/connections", null);
            JSONObject obj = new JSONObject(res);
            JSONArray arr = obj.optJSONArray("connections");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) continue;
                ConnItem item = new ConnItem();
                item.id = c.optString("id", "");
                item.upload = c.optLong("upload", 0);
                item.download = c.optLong("download", 0);
                JSONObject meta = c.optJSONObject("metadata");
                if (meta != null) {
                    item.host = meta.optString("host", "");
                    String dip = meta.optString("destinationIP", "");
                    String dport = meta.optString("destinationPort", "");
                    item.destination = dip + (dport.isEmpty() ? "" : (":" + dport));
                    if (item.host.isEmpty()) item.host = dip;
                    item.process = meta.optString("process", "");
                    item.network = meta.optString("network", "tcp");
                }
                item.rule = c.optString("rule", "");
                JSONArray chains = c.optJSONArray("chains");
                if (chains != null && chains.length() > 0) {
                    item.proxy = chains.optString(0, "");
                }
                String pLow = item.proxy.toLowerCase(java.util.Locale.US);
                if (pLow.contains("direct")) item.category = "direct";
                else if (pLow.contains("block") || pLow.contains("reject") || item.proxy.contains("拦截")) item.category = "block";
                else item.category = "proxy";
                list.add(item);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    public static String fetchExitIpInfo() {
        try {
            String res = request("GET", "https://ipinfo.io/json", null);
            JSONObject obj = new JSONObject(res);
            String ip = obj.optString("ip", "");
            String country = obj.optString("country", "");
            if (!ip.isEmpty()) {
                return country.isEmpty() ? ip : (country + " " + ip);
            }
        } catch (Exception ignored) {
        }
        try {
            String ip = request("GET", "https://api.ipify.org", null).trim();
            if (!ip.isEmpty() && ip.length() < 48) return ip;
        } catch (Exception ignored2) {
        }
        return "";
    }

    private static String encode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private static String request(String method, String urlStr, String jsonBody) throws Exception {
        return request(method, urlStr, jsonBody, 5000);
    }

    private static String request(String method, String urlStr, String jsonBody, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(2500);
        conn.setReadTimeout(readTimeoutMs);
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while (br != null && (line = br.readLine()) != null) {
            sb.append(line);
        }
        if (code >= 400) {
            throw new RuntimeException("HTTP " + code + ": " + sb);
        }
        return sb.toString();
    }
}

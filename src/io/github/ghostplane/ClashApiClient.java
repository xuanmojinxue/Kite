package io.github.ghostplane;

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
        public boolean selected;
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
        if (nodeName == null || nodeName.isEmpty()) return null;
        try {
            String body = request("GET", BASE + "/kite/status", null);
            JSONObject obj = new JSONObject(body);
            JSONObject nt = obj.optJSONObject("node_traffic");
            if (nt != null) {
                JSONArray arr = nt.optJSONArray(nodeName);
                if (arr != null && arr.length() >= 2) {
                    return new long[]{arr.optLong(0, 0), arr.optLong(1, 0)};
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
        }, "ghostplane-traffic-stream");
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

    public static String fetchConnectionsText() {
        try {
            String res = request("GET", BASE + "/connections", null);
            JSONObject obj = new JSONObject(res);
            JSONArray arr = obj.optJSONArray("connections");
            if (arr == null || arr.length() == 0) {
                return "当前没有活跃连接";
            }
            StringBuilder sb = new StringBuilder();
            int show = Math.min(arr.length(), 40);
            sb.append("活跃连接数: ").append(arr.length()).append("\n\n");
            for (int i = 0; i < show; i++) {
                JSONObject c = arr.optJSONObject(i);
                if (c == null) continue;
                JSONObject meta = c.optJSONObject("metadata");
                String host = meta != null ? meta.optString("host", "") : "";
                if (host.isEmpty() && meta != null) host = meta.optString("destinationIP", "");
                String proc = meta != null ? meta.optString("process", "") : "";
                String rule = c.optString("rule", "");
                JSONArray chains = c.optJSONArray("chains");
                String proxy = (chains != null && chains.length() > 0) ? chains.optString(0, "") : "";
                sb.append("• ");
                if (!proc.isEmpty()) sb.append("[").append(proc).append("] ");
                sb.append(host);
                if (!rule.isEmpty() || !proxy.isEmpty()) {
                    sb.append("\n  → ").append(rule).append(" / ").append(proxy);
                }
                sb.append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "读取连接失败: " + e.getMessage();
        }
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

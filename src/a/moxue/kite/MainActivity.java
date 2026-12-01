package a.moxue.kite;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.animation.OvershootInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int COLOR_PINK = 0xFFE11D48;
    private static final int COLOR_PINK_LIGHT = 0xFFF43F5E;
    private static final int COLOR_PINK_DARK = 0xFFE11D48;
    private static final int COLOR_IDLE_FAB = 0xFF64748B;
    private static final int COLOR_ORANGE = 0xFFF59E0B;
    private static final int COLOR_DARK_BAR = 0xFF1E293B;
    private static final int COLOR_BG = 0xFFF8FAFC;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioPool = Executors.newCachedThreadPool();

    private LinearLayout toolbarView;
    private LinearLayout listContainer;
    private LinearLayout bottomBarView;
    private TextView statusTitleView;
    private TextView statusSubView;
    private FrameLayout fabView;

    private volatile boolean isRunning = false;
    private volatile boolean isBusy = false;
    private volatile boolean envChecked = false;
    private volatile String currentSubMasked = "";
    private volatile String currentExitIp = "";
    private volatile String lastIpCheckedNode = "";
    private volatile KiteCoreClient.EnvCheck lastEnv = new KiteCoreClient.EnvCheck();
    private volatile ClashApiClient.Snapshot currentSnapshot = new ClashApiClient.Snapshot();

    private volatile long liveUp = 0;
    private volatile long liveDown = 0;
    private volatile long totalUp = 0;
    private volatile long totalDown = 0;
    private volatile int persistTick = 0;

    private final Runnable pollTask = this::pollTick;
    private BroadcastReceiver screenReceiver;
    private ConnectivityManager.NetworkCallback netCallback;
    private ConnectivityManager.NetworkCallback cellCallback;
    private volatile long lastNetCallbackMs = 0;
    private volatile boolean extSyncedOnce = false;
    private volatile String activeCellIface = "";
    private final Map<String, Integer> nodeScoresMap = new java.util.concurrent.ConcurrentHashMap<>();

    private void pollTick() {
        refreshStateAsync(false, false);
        mainHandler.postDelayed(pollTask, 3000);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COLOR_PINK_DARK);
        getWindow().setNavigationBarColor(COLOR_DARK_BAR);
        loadNodeTotals();
        buildUi();
        ClashApiClient.startTrafficStream((up, down, tUp, tDown) -> {
            liveUp = up;
            liveDown = down;
            totalUp = tUp;
            totalDown = tDown;
            if (++persistTick >= 10) {
                persistTick = 0;
                saveNodeTotals();
            }
            mainHandler.post(() -> {
                if (isRunning) {
                    updateTrafficTextOnly();
                }
            });
        });
        runStartupEnvCheckAndRefresh();
        registerMobileWatchers();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mainHandler.removeCallbacks(pollTask);
        mainHandler.post(pollTask);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(pollTask);
        saveNodeTotals();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterMobileWatchers();
        applyDualWanWatcher(false);
        saveNodeTotals();
        ClashApiClient.stopTrafficStream();
    }

    private static final class CellNetworkCallback extends ConnectivityManager.NetworkCallback {
        private final MainActivity host;

        CellNetworkCallback(MainActivity host) {
            this.host = host;
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
            if (linkProperties != null && linkProperties.getInterfaceName() != null) {
                host.activeCellIface = linkProperties.getInterfaceName();
                host.ioPool.execute(host::pushDualWanToCore);
            }
        }

        @Override
        public void onAvailable(Network network) {
            ConnectivityManager cm = (ConnectivityManager) host.getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                LinkProperties lp = cm.getLinkProperties(network);
                if (lp != null && lp.getInterfaceName() != null) {
                    host.activeCellIface = lp.getInterfaceName();
                }
            }
            host.ioPool.execute(host::pushDualWanToCore);
        }
    }

    private SharedPreferences extPrefs() {
        return getSharedPreferences("kite_ext_prefs", MODE_PRIVATE);
    }

    private Map<String, String> loadExtMap(String key) {
        Map<String, String> map = new HashMap<>();
        try {
            JSONObject obj = new JSONObject(extPrefs().getString(key, "{}"));
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = obj.optString(k, "");
                if (!k.isEmpty() && !v.isEmpty()) map.put(k, v);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private void saveExtMap(String key, Map<String, String> map) {
        JSONObject obj = new JSONObject();
        try {
            for (Map.Entry<String, String> e : map.entrySet()) {
                obj.put(e.getKey(), e.getValue());
            }
        } catch (Exception ignored) {
        }
        extPrefs().edit().putString(key, obj.toString()).apply();
    }

    private List<String> loadExtList(String key) {
        List<String> list = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(extPrefs().getString(key, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) list.add(s);
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private void saveExtList(String key, List<String> list) {
        JSONArray arr = new JSONArray();
        for (String s : list) arr.put(s);
        extPrefs().edit().putString(key, arr.toString()).apply();
    }

    private void pushDualWanToCore() {
        boolean enabled = extPrefs().getBoolean("dual_wan", false);
        List<String> cellApps = loadExtList("dual_wan_apps");
        ClashApiClient.setDualWan(enabled, "", activeCellIface, cellApps, enabled);
    }

    private void applyDualWanWatcher(boolean enabled) {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            if (cellCallback != null) {
                try {
                    cm.unregisterNetworkCallback(cellCallback);
                } catch (Exception ignored) {
                }
                cellCallback = null;
            }
            if (enabled) {
                cellCallback = new CellNetworkCallback(this);
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                cm.requestNetwork(req, cellCallback);
            } else {
                activeCellIface = "";
            }
            ioPool.execute(this::pushDualWanToCore);
        } catch (Exception ignored) {
        }
    }

    private boolean isGoogleCompatEnabled() {
        return getSharedPreferences("kite_ext", MODE_PRIVATE).getBoolean("google_compat", false);
    }

    private void setGoogleCompatEnabled(boolean enabled) {
        getSharedPreferences("kite_ext", MODE_PRIVATE).edit().putBoolean("google_compat", enabled).apply();
    }

    private void syncGoogleCompatIfEnabled() {
        if (isGoogleCompatEnabled()) {
            KiteCoreClient.ensureGoogleNetAllowed();
        }
    }

    private void syncKiteExtensionsToCore() {
        ioPool.execute(() -> {
            ClashApiClient.setAppPins(loadExtMap("app_pins"));
            ClashApiClient.setHotspotPins(loadExtMap("hotspot_pins"));
            ClashApiClient.setPortCloak(true);
            try {
                ClashApiClient.selectGroupTarget("广告拦截", "block");
                ClashApiClient.selectGroupTarget("WebRTC", "block");
            } catch (Exception ignored) {
            }
            syncGoogleCompatIfEnabled();
        });
    }

    private static final class ScreenStateReceiver extends BroadcastReceiver {
        private final ExecutorService pool;

        ScreenStateReceiver(ExecutorService pool) {
            this.pool = pool;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                pool.execute(() -> ClashApiClient.setPowerMode(true));
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                pool.execute(() -> ClashApiClient.setPowerMode(false));
            }
        }
    }

    private static final class MobileNetCallback extends ConnectivityManager.NetworkCallback {
        private final MainActivity host;

        MobileNetCallback(MainActivity host) {
            this.host = host;
        }

        @Override
        public void onAvailable(Network network) {
            long now = System.currentTimeMillis();
            if (now - host.lastNetCallbackMs > 2500 && host.isRunning) {
                host.lastNetCallbackMs = now;
                host.ioPool.execute(() -> {
                    ClashApiClient.notifyNetChange();
                    host.syncGoogleCompatIfEnabled();
                });
            }
        }
    }

    private void registerMobileWatchers() {
        try {
            screenReceiver = new ScreenStateReceiver(ioPool);
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            registerReceiver(screenReceiver, filter);
        } catch (Exception ignored) {
        }

        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                lastNetCallbackMs = System.currentTimeMillis();
                netCallback = new MobileNetCallback(this);
                cm.registerDefaultNetworkCallback(netCallback);
            }
        } catch (Exception ignored) {
        }
    }

    private void unregisterMobileWatchers() {
        try {
            if (screenReceiver != null) unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null && netCallback != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {
        }
    }

    private void runStartupEnvCheckAndRefresh() {
        ioPool.execute(() -> {
            lastEnv = KiteCoreClient.checkEnvironment();
            if (lastEnv.rootGranted && lastEnv.needsSync) {
                try {
                    KiteCoreClient.deployFromAssets(this);
                    lastEnv = KiteCoreClient.checkEnvironment();
                    mainHandler.post(() -> toast("已自动同步新版内置组件"));
                } catch (Exception ignored) {
                }
            }
            envChecked = true;
            refreshStateAsync(true, lastEnv.rootGranted);
        });
    }

    private void loadNodeTotals() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences("node_traffic", MODE_PRIVATE);
            for (java.util.Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                if (e.getValue() instanceof String) {
                    String[] parts = ((String) e.getValue()).split(",");
                    if (parts.length == 2) {
                        ClashApiClient.seedNodeTraffic(e.getKey(), Long.parseLong(parts[0]), Long.parseLong(parts[1]));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void saveNodeTotals() {
        try {
            android.content.SharedPreferences.Editor ed = getSharedPreferences("node_traffic", MODE_PRIVATE).edit();
            for (java.util.Map.Entry<String, long[]> e : ClashApiClient.snapshotNodeTraffic().entrySet()) {
                long[] v = e.getValue();
                ed.putString(e.getKey(), v[0] + "," + v[1]);
            }
            ed.apply();
        } catch (Exception ignored) {
        }
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(COLOR_BG);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. Modern Rose-Pink Gradient ActionBar
        toolbarView = new LinearLayout(this);
        toolbarView.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable tbBg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{COLOR_PINK_LIGHT, COLOR_PINK});
        toolbarView.setBackground(tbBg);
        toolbarView.setGravity(Gravity.CENTER_VERTICAL);
        toolbarView.setPadding(dp(18), dp(12), dp(6), dp(12));
        toolbarView.setElevation(dp(4));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText("Kite");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(0.02f);
        titleCol.addView(title);

        toolbarView.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        toolbarView.addView(makeIconBtn(R.drawable.ic_bolt, "节点测速", v -> testAllDelays()));
        toolbarView.addView(makeIconBtn(R.drawable.ic_apps, "应用网络", v -> showAppNetworkDialog(false)));
        toolbarView.addView(makeIconBtn(R.drawable.ic_add, "订阅与导入", v -> showImportAndSubDialog(readClipboardText())));
        toolbarView.addView(makeIconBtn(R.drawable.ic_tune, "设置", v -> showShareSettingsDialog()));

        column.addView(toolbarView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Card List
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(dp(8), dp(8), dp(8), dp(92));
        scroll.addView(listContainer);
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 3. Slate Bottom Bar with top hairline & tabular-nums
        bottomBarView = new LinearLayout(this);
        bottomBarView.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(COLOR_DARK_BAR);
        bottomBarView.setBackground(barBg);
        bottomBarView.setGravity(Gravity.CENTER_VERTICAL);
        bottomBarView.setPadding(dp(18), dp(12), dp(88), dp(12));
        bottomBarView.setElevation(dp(8));
        bottomBarView.setOnClickListener(v -> testCurrentNodeDelayAndIp());

        statusTitleView = new TextView(this);
        statusTitleView.setText("○ 未连接");
        statusTitleView.setTextColor(0xFFF8FAFC);
        statusTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        statusTitleView.setSingleLine(true);
        statusTitleView.setEllipsize(TextUtils.TruncateAt.END);
        bottomBarView.addView(statusTitleView);

        statusSubView = new TextView(this);
        statusSubView.setText("点击右下角按钮连接");
        statusSubView.setTextColor(0xFF94A3B8);
        statusSubView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusSubView.setFontFeatureSettings("tnum");
        statusSubView.setPadding(0, dp(2), 0, 0);
        statusSubView.setSingleLine(true);
        statusSubView.setEllipsize(TextUtils.TruncateAt.END);
        bottomBarView.addView(statusSubView);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.BOTTOM;
        root.addView(bottomBarView, barLp);

        // 4. Iconic Paper-Plane FAB with spring press feel
        fabView = new FrameLayout(this);
        fabView.setElevation(dp(10));
        ImageView planeIcon = new ImageView(this);
        planeIcon.setImageResource(R.drawable.ic_paper_plane);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(dp(25), dp(25));
        iconLp.gravity = Gravity.CENTER;
        fabView.addView(planeIcon, iconLp);
        fabView.setOnClickListener(v -> {
            fabView.setScaleX(0.86f);
            fabView.setScaleY(0.86f);
            fabView.animate().scaleX(1f).scaleY(1f)
                    .setDuration(260)
                    .setInterpolator(new OvershootInterpolator(2.2f))
                    .start();
            toggleCore();
        });
        updateFabColor(COLOR_IDLE_FAB);

        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(dp(56), dp(56));
        fabLp.gravity = Gravity.BOTTOM | Gravity.END;
        fabLp.rightMargin = dp(16);
        fabLp.bottomMargin = dp(30);
        root.addView(fabView, fabLp);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 30) {
                top = insets.getInsets(WindowInsets.Type.systemBars()).top;
                bottom = insets.getInsets(WindowInsets.Type.systemBars()).bottom;
            }
            toolbarView.setPadding(dp(16), top + dp(10), dp(4), dp(10));
            bottomBarView.setPadding(dp(16), dp(12), dp(88), bottom + dp(12));
            FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) fabView.getLayoutParams();
            flp.bottomMargin = bottom + dp(32);
            fabView.setLayoutParams(flp);
            listContainer.setPadding(dp(8), dp(8), dp(8), bottom + dp(96));
            return insets;
        });

        setContentView(root);
    }

    private FrameLayout makeIconBtn(int drawableRes, String desc, View.OnClickListener listener) {
        FrameLayout btn = new FrameLayout(this);
        btn.setContentDescription(desc);
        TypedValue outValue = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true);
        btn.setBackgroundResource(outValue.resourceId);
        ImageView iv = new ImageView(this);
        iv.setImageResource(drawableRes);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(22), dp(22));
        lp.gravity = Gravity.CENTER;
        btn.addView(iv, lp);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        btn.setOnClickListener(listener);
        return btn;
    }

    private void updateFabColor(int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (color == COLOR_PINK) {
            bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{COLOR_PINK_LIGHT, COLOR_PINK});
            bg.setShape(GradientDrawable.OVAL);
        } else {
            bg.setColor(color);
        }
        fabView.setBackground(bg);
    }

    private void updateTrafficTextOnly() {
        if (!isRunning) return;
        statusSubView.setText("▲ " + fmtRate(liveUp) + "  ▼ " + fmtRate(liveDown)
                + "  |  总计 " + fmtBytes(totalUp + totalDown));
    }

    private void refreshStateAsync(boolean rebuildList, boolean tryRoot) {
        ioPool.execute(() -> {
            KiteCoreClient.Status st = KiteCoreClient.getStatus(tryRoot);
            isRunning = st.running;
            if (!st.subUrlMasked.isEmpty()) currentSubMasked = st.subUrlMasked;

            ClashApiClient.Snapshot snap = new ClashApiClient.Snapshot();
            if (st.running) {
                try {
                    snap = ClashApiClient.fetchSnapshot();
                    Map<String, Integer> scores = ClashApiClient.fetchNodeScores();
                    nodeScoresMap.clear();
                    nodeScoresMap.putAll(scores);
                    if (!extSyncedOnce) {
                        extSyncedOnce = true;
                        syncKiteExtensionsToCore();
                    }
                } catch (Exception ignored) {
                }
            } else {
                extSyncedOnce = false;
            }
            currentSnapshot = snap;
            final ClashApiClient.Snapshot finalSnap = snap;
            ClashApiClient.setActiveTrafficNode(snap.currentNode);
            if (st.running) {
                long[] daemonTot = ClashApiClient.fetchKernelNodeTotal(snap.currentNode);
                if (daemonTot != null && (daemonTot[0] + daemonTot[1]) >= (totalUp + totalDown)) {
                    ClashApiClient.seedNodeTraffic(snap.currentNode, daemonTot[0], daemonTot[1]);
                    totalUp = daemonTot[0];
                    totalDown = daemonTot[1];
                }
            }

            mainHandler.post(() -> {
                if (!isBusy) {
                    updateFabColor(st.running ? COLOR_PINK : COLOR_IDLE_FAB);
                }
                if (st.running) {
                    String active = finalSnap.currentNode.isEmpty() ? "连接中..." : finalSnap.currentNode;
                    statusTitleView.setText("● 已连接  ·  " + active);
                    updateTrafficTextOnly();
                } else {
                    statusTitleView.setText("○ 未连接");
                    if (!envChecked) {
                        statusSubView.setText("正在自检运行环境...");
                    } else if (!lastEnv.rootGranted) {
                        statusSubView.setText("未获取 Root 权限，点击此处重试");
                    } else if (!lastEnv.deployed) {
                        statusSubView.setText("尚未初始化，点击上方卡片一键部署");
                    } else {
                        statusSubView.setText("点击右下角按钮连接");
                    }
                }
                if (rebuildList || listContainer.getChildCount() == 0 || (st.running && !finalSnap.nodes.isEmpty())) {
                    renderNodeList(st, finalSnap);
                }
            });
        });
    }

    private void renderNodeList(KiteCoreClient.Status st, ClashApiClient.Snapshot snap) {
        listContainer.removeAllViews();
        if (!st.running) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.WHITE);
            bg.setCornerRadius(dp(2));
            card.setBackground(bg);
            card.setElevation(dp(1));
            card.setPadding(dp(16), dp(16), dp(16), dp(16));

            TextView tv1 = new TextView(this);
            tv1.setText(!lastEnv.rootGranted ? "需要 Root 权限" : (!lastEnv.deployed ? "首次使用：一键初始化" : "代理未连接"));
            tv1.setTextColor(0xFF212121);
            tv1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            tv1.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(tv1);

            TextView tv2 = new TextView(this);
            StringBuilder msg = new StringBuilder("\n");
            msg.append("• 环境状态: ").append(lastEnv.detail.isEmpty() ? "检测中..." : lastEnv.detail).append("\n");
            if (!lastEnv.rootGranted) {
                msg.append("• 请先在 KernelSU / Magisk 中授权 Kite Root 权限，然后点此卡片重试。");
            } else if (!lastEnv.deployed) {
                msg.append("• 点此卡片一键释放内置核心与分流规则库。");
            } else {
                msg.append("• 已就绪，点击右下角按钮即可连接\n• 当前订阅: ")
                        .append(currentSubMasked.isEmpty() ? "未配置（点击顶栏 + 导入）" : currentSubMasked);
            }
            tv2.setText(msg.toString());
            tv2.setTextColor(0xFF757575);
            tv2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            card.addView(tv2);

            if (!lastEnv.rootGranted) {
                card.setOnClickListener(v -> runStartupEnvCheckAndRefresh());
            } else if (!lastEnv.deployed) {
                card.setOnClickListener(v -> deployKernelNow());
            }
            listContainer.addView(card);
            return;
        }

        listContainer.addView(makeSectionHeader("节点列表 (" + snap.nodes.size() + ")"));
        if (snap.nodes.isEmpty()) {
            TextView loading = new TextView(this);
            loading.setText("暂无节点，请点击右上角 + 添加订阅或单条节点链接");
            loading.setTextColor(0xFF757575);
            loading.setPadding(dp(12), dp(16), dp(12), dp(16));
            listContainer.addView(loading);
            return;
        }

        for (ClashApiClient.ProxyNode n : snap.nodes) {
            String proto = n.type.isEmpty() ? "PROXY" : n.type.toUpperCase(Locale.US);
            if ("HYSTERIA2".equals(proto)) proto = "HY2";
            listContainer.addView(makeNodeCard(
                    n.name,
                    proto,
                    n.selected,
                    n.delayMs,
                    v -> selectNode(n.name),
                    v -> {
                        showNodeActionDialog(n.name);
                        return true;
                    }
            ));
        }
    }

    private void deployKernelNow() {
        if (isBusy) return;
        isBusy = true;
        toast("正在解压部署内核与规则库，请稍候...");
        ioPool.execute(() -> {
            try {
                KiteCoreClient.deployFromAssets(this);
                lastEnv = KiteCoreClient.checkEnvironment();
                mainHandler.post(() -> toast("部署完成！请点击右上角 + 添加订阅"));
            } catch (Exception e) {
                mainHandler.post(() -> toast("部署失败: " + e.getMessage()));
            } finally {
                isBusy = false;
                refreshStateAsync(true, true);
            }
        });
    }

    private TextView makeSectionHeader(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFF64748B);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(6), dp(6), dp(6), dp(6));
        return tv;
    }

    private View makeNodeCard(String title, String proto, boolean selected, int delayMs,
                              View.OnClickListener onClick, View.OnLongClickListener onLongClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setCornerRadius(dp(12));
        if (selected) {
            cardBg.setColor(0xFFFFF1F2);
            cardBg.setStroke(dp(1), 0xFFFDA4AF);
        } else {
            cardBg.setColor(Color.WHITE);
            cardBg.setStroke(dp(1), 0xFFE2E8F0);
        }
        RippleDrawable ripple = new RippleDrawable(
                ColorStateList.valueOf(0x1AE11D48), cardBg, null);
        card.setBackground(ripple);
        card.setElevation(selected ? dp(2) : dp(1));
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setMinimumHeight(dp(62));
        card.setPadding(dp(10), dp(10), dp(12), dp(10));
        card.setOnClickListener(onClick);
        if (onLongClick != null) card.setOnLongClickListener(onLongClick);

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(8);
        card.setLayoutParams(cardLp);

        View bar = new View(this);
        GradientDrawable barBg = new GradientDrawable();
        barBg.setCornerRadius(dp(3));
        barBg.setColor(selected ? COLOR_PINK : Color.TRANSPARENT);
        bar.setBackground(barBg);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(4), dp(28));
        barLp.rightMargin = dp(10);
        card.addView(bar, barLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(selected ? 0xFFBE123C : 0xFF0F172A);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvTitle.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvTitle.setSingleLine(true);
        tvTitle.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(tvTitle);

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setPadding(0, dp(4), 0, 0);

        TextView tvProto = new TextView(this);
        tvProto.setText(proto);
        tvProto.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tvProto.setTypeface(Typeface.DEFAULT_BOLD);
        tvProto.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable protoBg = new GradientDrawable();
        protoBg.setCornerRadius(dp(6));
        if ("VLESS".equals(proto)) {
            protoBg.setColor(0xFFEEF2FF);
            tvProto.setTextColor(0xFF4F46E5);
        } else if ("HY2".equals(proto)) {
            protoBg.setColor(0xFFECFEFF);
            tvProto.setTextColor(0xFF0891B2);
        } else {
            protoBg.setColor(0xFFF1F5F9);
            tvProto.setTextColor(0xFF475569);
        }
        tvProto.setBackground(protoBg);
        metaRow.addView(tvProto);
        Integer sc = nodeScoresMap.get(title);
        if (sc != null && sc < 60) {
            TextView tvScore = new TextView(this);
            tvScore.setText("连接不稳");
            tvScore.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            tvScore.setTypeface(Typeface.DEFAULT_BOLD);
            tvScore.setPadding(dp(7), dp(2), dp(7), dp(2));
            GradientDrawable scBg = new GradientDrawable();
            scBg.setCornerRadius(dp(6));
            scBg.setColor(0xFFFEE2E2);
            tvScore.setTextColor(0xFFB91C1C);
            tvScore.setBackground(scBg);
            LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            scLp.leftMargin = dp(6);
            metaRow.addView(tvScore, scLp);
        }
        textCol.addView(metaRow);

        card.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvDelay = new TextView(this);
        tvDelay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvDelay.setTypeface(Typeface.DEFAULT_BOLD);
        tvDelay.setFontFeatureSettings("tnum");
        tvDelay.setPadding(dp(10), dp(4), dp(10), dp(4));
        if (delayMs > 0) {
            tvDelay.setText(delayMs + " ms");
            GradientDrawable dBg = new GradientDrawable();
            dBg.setCornerRadius(dp(12));
            if (delayMs < 200) {
                dBg.setColor(0xFFDCFCE7);
                tvDelay.setTextColor(0xFF15803D);
            } else if (delayMs < 450) {
                dBg.setColor(0xFFFEF3C7);
                tvDelay.setTextColor(0xFFB45309);
            } else {
                dBg.setColor(0xFFFEE2E2);
                tvDelay.setTextColor(0xFFB91C1C);
            }
            tvDelay.setBackground(dBg);
        } else if (delayMs == 0) {
            tvDelay.setText("超时");
            GradientDrawable dBg = new GradientDrawable();
            dBg.setCornerRadius(dp(12));
            dBg.setColor(0xFFFEE2E2);
            tvDelay.setTextColor(0xFFB91C1C);
            tvDelay.setBackground(dBg);
        } else {
            tvDelay.setText("");
            tvDelay.setBackground(null);
        }
        LinearLayout.LayoutParams delayLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        delayLp.leftMargin = dp(8);
        card.addView(tvDelay, delayLp);
        return card;
    }

    private void showNodeActionDialog(String nodeName) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] holder = new AlertDialog[1];

        body.addView(makeOptionRow("节点检测", "延迟抖动 + 带宽测速 + 去程路由 + 落地与 AI 解锁", v -> {
            holder[0].dismiss();
            toast("正在检测 " + nodeName + "，约需 5~10 秒...");
            ioPool.execute(() -> {
                String report = ClashApiClient.inspectNodeReport(nodeName);
                mainHandler.post(() -> showTextDialog("节点检测 · " + nodeName, report));
            });
        }));

        body.addView(makeOptionRow("分享节点", "复制节点链接到剪贴板并展示", v -> {
            holder[0].dismiss();
            toast("正在提取节点链接...");
            ioPool.execute(() -> {
                try {
                    String uri = KiteCoreClient.getNodeShareUri(nodeName);
                    mainHandler.post(() -> {
                        if (uri.isEmpty()) {
                            toast("未找到该节点的原始链接");
                            return;
                        }
                        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("kite_node", uri));
                        }
                        toast("已复制链接到剪贴板");
                        showTextDialog("分享节点 · " + nodeName, uri);
                    });
                } catch (Exception e) {
                    mainHandler.post(() -> toast("提取失败(需授 Root): " + e.getMessage()));
                }
            });
        }));

        body.addView(makeOptionRow("删除节点", "从节点列表中移除此节点", v -> {
            holder[0].dismiss();
            toast("正在移除 " + nodeName + " ...");
            ioPool.execute(() -> {
                try {
                    KiteCoreClient.deleteNode(nodeName);
                    mainHandler.post(() -> toast("已移除 " + nodeName));
                    refreshStateAsync(true, true);
                } catch (Exception e) {
                    mainHandler.post(() -> toast("移除失败(需授 Root): " + e.getMessage()));
                }
            });
        }));

        LinearLayout actions = makeActionRow(makeDialogBtn("取消", false, v -> holder[0].dismiss()));
        holder[0] = showModernDialog(nodeName, "针对当前选中节点进行操作", body, actions);
    }

    private void showCustomRulesDialog() {
        ioPool.execute(() -> {
            List<KiteCoreClient.CustomRule> rules = KiteCoreClient.listCustomRules();
            mainHandler.post(() -> {
                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);
                final AlertDialog[] holder = new AlertDialog[1];

                if (!rules.isEmpty()) {
                    ScrollView sv = new ScrollView(this);
                    sv.setLayoutParams(new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Math.min(dp(220), dp(46) * rules.size() + dp(8))));
                    LinearLayout list = new LinearLayout(this);
                    list.setOrientation(LinearLayout.VERTICAL);
                    for (KiteCoreClient.CustomRule r : rules) {
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        GradientDrawable rbg = new GradientDrawable();
                        rbg.setColor(0xFFF8FAFC);
                        rbg.setCornerRadius(dp(10));
                        rbg.setStroke(dp(1), 0xFFE2E8F0);
                        row.setBackground(rbg);
                        row.setPadding(dp(12), dp(8), dp(8), dp(8));
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.bottomMargin = dp(8);
                        row.setLayoutParams(rlp);

                        TextView tv = new TextView(this);
                        String tName = "direct".equals(r.target) ? "直连" : ("block".equals(r.target) ? "拦截" : "代理");
                        tv.setText(r.domain + "  ·  " + tName);
                        tv.setTextColor(0xFF0F172A);
                        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        TextView delBtn = makeDialogBtn("删除", false, v -> {
                            holder[0].dismiss();
                            ioPool.execute(() -> {
                                try {
                                    KiteCoreClient.deleteCustomRule(r.domain);
                                    mainHandler.post(() -> {
                                        toast("已删除 " + r.domain);
                                        showCustomRulesDialog();
                                    });
                                } catch (Exception e) {
                                    mainHandler.post(() -> toast("删除失败: " + e.getMessage()));
                                }
                            });
                        });
                        delBtn.setTextColor(0xFFB91C1C);
                        row.addView(delBtn);
                        list.addView(row);
                    }
                    sv.addView(list);
                    body.addView(sv);
                }

                EditText domInput = makeRoundedInput("输入域名，如 openai.com 或 bilibili.com", "", false);
                body.addView(domInput);

                LinearLayout actions = makeActionRow(
                        makeDialogBtn("返回", false, v -> {
                            holder[0].dismiss();
                            showShareSettingsDialog();
                        }),
                        makeDialogBtn("直连", false, v -> applyCustomRule(holder[0], domInput.getText().toString(), "direct")),
                        makeDialogBtn("拦截", false, v -> applyCustomRule(holder[0], domInput.getText().toString(), "block")),
                        makeDialogBtn("代理", true, v -> applyCustomRule(holder[0], domInput.getText().toString(), "总模式"))
                );
                holder[0] = showModernDialog("域名规则", "指定域名走直连、代理或拦截，优先级高于默认规则", body, actions);
            });
        });
    }

    private void applyCustomRule(AlertDialog dlg, String domain, String target) {
        if (domain == null || domain.trim().isEmpty()) {
            toast("请输入域名");
            return;
        }
        dlg.dismiss();
        ioPool.execute(() -> {
            try {
                KiteCoreClient.addCustomRule(domain, target);
                mainHandler.post(() -> {
                    toast("规则已生效");
                    showCustomRulesDialog();
                });
            } catch (Exception e) {
                mainHandler.post(() -> showTextDialog("规则应用失败", e.getMessage()));
            }
        });
    }

    private void toggleCore() {
        if (isBusy) return;
        if (!lastEnv.rootGranted) {
            runStartupEnvCheckAndRefresh();
            toast("请先在 KernelSU / Magisk 授予 Root 权限");
            return;
        }
        if (!lastEnv.deployed) {
            deployKernelNow();
            return;
        }
        isBusy = true;
        updateFabColor(COLOR_ORANGE);
        statusTitleView.setText(isRunning ? "正在断开..." : "正在连接...");
        ioPool.execute(() -> {
            try {
                if (isRunning) {
                    KiteCoreClient.stop();
                } else {
                    syncGoogleCompatIfEnabled();
                    KiteCoreClient.start();
                }
            } catch (Exception e) {
                mainHandler.post(() -> toast("操作失败: " + e.getMessage()));
            } finally {
                isBusy = false;
                refreshStateAsync(true, true);
            }
        });
    }

    private void selectNode(String name) {
        currentExitIp = "";
        lastIpCheckedNode = name;
        ioPool.execute(() -> {
            try {
                ClashApiClient.selectNode(name);
                mainHandler.post(() -> toast("已切换到 " + name));
                refreshStateAsync(true, false);
                probeExitIpAsync(name, true);
            } catch (Exception e) {
                mainHandler.post(() -> toast("切换失败: " + e.getMessage()));
            }
        });
    }

    private void probeExitIpAsync(String nodeName, boolean showToast) {
        ioPool.execute(() -> {
            int d = ClashApiClient.testDelay(nodeName);
            String ipInfo = ClashApiClient.fetchExitIpInfo();
            if (!ipInfo.isEmpty()) {
                currentExitIp = ipInfo;
            }
            for (ClashApiClient.ProxyNode n : currentSnapshot.nodes) {
                if (nodeName.equals(n.name)) {
                    n.delayMs = d;
                    break;
                }
            }
            mainHandler.post(() -> {
                if (isRunning) {
                    statusTitleView.setText("● 已连接  ·  " + nodeName);
                }
                renderNodeList(buildTempRunningStatus(), currentSnapshot);
                if (showToast) {
                    String msg = d > 0 ? (d + " ms") : "超时";
                    if (!ipInfo.isEmpty()) msg = ipInfo + " · " + msg;
                    toast(nodeName + "  →  " + msg);
                }
            });
        });
    }

    private void testCurrentNodeDelayAndIp() {
        if (!isRunning) {
            runStartupEnvCheckAndRefresh();
            return;
        }
        ClashApiClient.Snapshot snap = currentSnapshot;
        final String target = snap.currentNode;
        if (target == null || target.isEmpty()) {
            toast("当前暂无选中节点");
            return;
        }
        toast("正在测速并检测落地 IP...");
        probeExitIpAsync(target, true);
    }

    private void testAllDelays() {
        if (!isRunning) {
            toast("请先启动内核");
            return;
        }
        List<ClashApiClient.ProxyNode> copy = new ArrayList<>(currentSnapshot.nodes);
        if (copy.isEmpty()) {
            toast("暂无节点可测速");
            return;
        }
        toast("开始测速 (" + copy.size() + " 个节点)...");
        for (ClashApiClient.ProxyNode n : copy) {
            ioPool.execute(() -> {
                int d = ClashApiClient.testDelay(n.name);
                n.delayMs = d;
                mainHandler.post(() -> renderNodeList(
                        buildTempRunningStatus(), currentSnapshot));
            });
        }
    }

    private KiteCoreClient.Status buildTempRunningStatus() {
        KiteCoreClient.Status s = new KiteCoreClient.Status();
        s.running = isRunning;
        s.binaryReady = true;
        s.subUrlMasked = currentSubMasked;
        return s;
    }

    private String readClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0 && cd.getItemAt(0).getText() != null) {
                    return cd.getItemAt(0).getText().toString().trim();
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static boolean isNodeUri(String s) {
        if (s == null) return false;
        String low = s.trim().toLowerCase(Locale.US);
        return low.startsWith("vless://") || low.startsWith("hysteria2://") || low.startsWith("hy2://")
                || low.startsWith("trojan://");
    }

    private void showImportAndSubDialog(String rawClip) {
        String prefill = "";
        if (rawClip != null) {
            String t = rawClip.trim();
            if (t.startsWith("http://") || t.startsWith("https://") || isNodeUri(t)) {
                prefill = t;
            }
        }
        final String finalPrefill = prefill;
        ioPool.execute(() -> {
            List<KiteCoreClient.SubItem> subs = KiteCoreClient.listSubscriptions();
            mainHandler.post(() -> {
                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);

                final AlertDialog[] holder = new AlertDialog[1];
                if (!subs.isEmpty()) {
                    ScrollView subSv = new ScrollView(this);
                    subSv.setLayoutParams(new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Math.min(dp(190), dp(58) * subs.size())));
                    LinearLayout subList = new LinearLayout(this);
                    subList.setOrientation(LinearLayout.VERTICAL);
                    for (KiteCoreClient.SubItem item : subs) {
                        LinearLayout row = new LinearLayout(this);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        GradientDrawable rbg = new GradientDrawable();
                        rbg.setColor(0xFFF8FAFC);
                        rbg.setCornerRadius(dp(10));
                        rbg.setStroke(dp(1), 0xFFE2E8F0);
                        row.setBackground(rbg);
                        row.setPadding(dp(12), dp(10), dp(10), dp(10));
                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        rlp.bottomMargin = dp(8);
                        row.setLayoutParams(rlp);

                        LinearLayout col = new LinearLayout(this);
                        col.setOrientation(LinearLayout.VERTICAL);
                        TextView tvName = new TextView(this);
                        tvName.setText(item.name);
                        tvName.setTextColor(0xFF0F172A);
                        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        tvName.setTypeface(Typeface.DEFAULT_BOLD);
                        col.addView(tvName);

                        TextView tvUrl = new TextView(this);
                        tvUrl.setText(item.maskedUrl);
                        tvUrl.setTextColor(0xFF64748B);
                        tvUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                        tvUrl.setSingleLine(true);
                        tvUrl.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                        col.addView(tvUrl);
                        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        TextView delBtn = makeDialogBtn("删除", false, v -> {
                            holder[0].dismiss();
                            ioPool.execute(() -> {
                                try {
                                    KiteCoreClient.deleteSubscription(item.name);
                                    KiteCoreClient.refreshSubscription();
                                    mainHandler.post(() -> {
                                        toast("已删除 " + item.name);
                                        showImportAndSubDialog("");
                                    });
                                    refreshStateAsync(true, true);
                                } catch (Exception e) {
                                    mainHandler.post(() -> toast("删除失败: " + e.getMessage()));
                                }
                            });
                        });
                        delBtn.setTextColor(0xFFB91C1C);
                        row.addView(delBtn);
                        subList.addView(row);
                    }
                    subSv.addView(subList);
                    body.addView(subSv);
                }

                EditText input = makeRoundedInput(
                        "粘贴 https:// 订阅链接，或 vless:// / hy2:// / trojan:// 节点链接", finalPrefill, true);
                body.addView(input);

                EditText nameInput = makeRoundedInput("订阅名称（添加订阅时选填）", "", false);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                nlp.topMargin = dp(8);
                nameInput.setLayoutParams(nlp);
                body.addView(nameInput);

                List<View> btns = new ArrayList<>();
                btns.add(makeDialogBtn("关闭", false, v -> holder[0].dismiss()));
                if (!subs.isEmpty()) {
                    btns.add(makeDialogBtn("更新订阅", false, v -> {
                        holder[0].dismiss();
                        toast("正在更新订阅...");
                        ioPool.execute(() -> {
                            try {
                                KiteCoreClient.refreshSubscription();
                                mainHandler.post(() -> toast("订阅已更新"));
                                refreshStateAsync(true, true);
                            } catch (Exception e) {
                                mainHandler.post(() -> toast("更新失败: " + e.getMessage()));
                            }
                        });
                    }));
                }
                btns.add(makeDialogBtn("导入", true, v -> {
                    String raw = input.getText().toString().trim();
                    String n = nameInput.getText().toString().trim();
                    if (raw.isEmpty()) {
                        toast("请粘贴订阅或节点链接");
                        return;
                    }
                    String[] lines = raw.split("\\r?\\n");
                    List<String> nodeUris = new ArrayList<>();
                    for (String line : lines) {
                        if (isNodeUri(line)) nodeUris.add(line.trim());
                    }
                    if (!nodeUris.isEmpty()) {
                        holder[0].dismiss();
                        ioPool.execute(() -> {
                            try {
                                if (!lastEnv.deployed) KiteCoreClient.deployFromAssets(this);
                                for (String uri : nodeUris) {
                                    KiteCoreClient.addSingleNodeUri(uri);
                                }
                                mainHandler.post(() -> toast("已导入 " + nodeUris.size() + " 个节点"));
                                refreshStateAsync(true, true);
                            } catch (Exception e) {
                                mainHandler.post(() -> showTextDialog("节点导入失败", e.getMessage()));
                            }
                        });
                    } else if (raw.startsWith("http://") || raw.startsWith("https://")) {
                        holder[0].dismiss();
                        toast("正在导入订阅...");
                        ioPool.execute(() -> {
                            try {
                                if (!lastEnv.deployed) KiteCoreClient.deployFromAssets(this);
                                KiteCoreClient.addSubscription(n, raw);
                                KiteCoreClient.refreshSubscription();
                                mainHandler.post(() -> toast("订阅已导入"));
                                refreshStateAsync(true, true);
                            } catch (Exception e) {
                                mainHandler.post(() -> toast("导入失败: " + e.getMessage()));
                            }
                        });
                    } else {
                        toast("链接格式不支持，请粘贴 http(s):// 订阅或节点链接");
                    }
                }));

                LinearLayout actions = makeActionRow(btns.toArray(new View[0]));
                holder[0] = showModernDialog("订阅与导入", "自动识别订阅链接或单条节点链接", body, actions);
            });
        });
    }

    private void showShareSettingsDialog() {
        ioPool.execute(() -> {
            KiteCoreClient.ShareSettings cur = KiteCoreClient.getShareSettings();
            KiteCoreClient.GoogleCompatState gc = KiteCoreClient.checkGoogleCompat();
            String footer = ClashApiClient.fetchKiteFooterLine();
            mainHandler.post(() -> {
                String addr = (cur.wifiIp.isEmpty() ? "未连 WiFi" : cur.wifiIp) + ":" + cur.lanPort;
                final AlertDialog[] holder = new AlertDialog[1];

                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);
                body.addView(makeOptionRow(
                        "热点代理",
                        (cur.hotspotEnabled ? "已开启" : "已关闭") + " · 管理热点共享与连接设备",
                        v -> {
                            holder[0].dismiss();
                            showHotspotDialog(cur);
                        }));
                body.addView(makeOptionRow(
                        "局域网代理",
                        cur.lanProxyEnabled ? ("已开启 · " + addr) : "已关闭 · 供同 Wi-Fi 设备填写代理",
                        v -> {
                            holder[0].dismiss();
                            showLanProxyDialog(cur);
                        }));
                body.addView(makeOptionRow(
                        "域名规则",
                        "指定域名走直连、代理或拦截",
                        v -> {
                            holder[0].dismiss();
                            showCustomRulesDialog();
                        }));
                boolean gcEnabled = isGoogleCompatEnabled();
                if (gc.colorOs && (gc.restricted || gcEnabled)) {
                    body.addView(makeSwitchRow(
                            "Google 联网兼容",
                            gc.restricted
                                    ? "检测到系统限制了 Google 服务联网，开启即可自动放行"
                                    : "启动与切网时自动保持 Play 商店与 GMS 联网",
                            gcEnabled,
                            checked -> {
                                setGoogleCompatEnabled(checked);
                                if (checked) {
                                    ioPool.execute(() -> {
                                        KiteCoreClient.ensureGoogleNetAllowed();
                                        mainHandler.post(() -> toast("已放行 Google 服务联网"));
                                    });
                                } else {
                                    toast("已关闭 Google 联网兼容");
                                }
                            }));
                }
                body.addView(makeOptionRow(
                        "官方频道",
                        "t.me/moxue_kite · 点击跳转加入 Telegram 频道",
                        v -> {
                            try {
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/moxue_kite")));
                            } catch (Exception e) {
                                toast("未找到可打开链接的应用");
                            }
                        }));

                TextView tvFoot = new TextView(this);
                tvFoot.setText(footer + "  ·  查看日志");
                tvFoot.setTextColor(0xFF64748B);
                tvFoot.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                tvFoot.setPadding(dp(6), dp(10), dp(6), dp(6));
                tvFoot.setOnClickListener(v -> {
                    holder[0].dismiss();
                    ioPool.execute(() -> {
                        String logs = KiteCoreClient.readLogs();
                        mainHandler.post(() -> showTextDialog("运行日志", logs));
                    });
                });
                body.addView(tvFoot);

                LinearLayout actions = makeActionRow(makeDialogBtn("关闭", true, v -> holder[0].dismiss()));
                holder[0] = showModernDialog("设置", "共享代理与规则管理", body, actions);
            });
        });
    }

    private void showHotspotDialog(KiteCoreClient.ShareSettings cur) {
        showShareModeDialog(cur, true);
    }

    private void showLanProxyDialog(KiteCoreClient.ShareSettings cur) {
        showShareModeDialog(cur, false);
    }

    private void showShareModeDialog(KiteCoreClient.ShareSettings cur, boolean isHotspot) {
        String addr = (cur.wifiIp.isEmpty() ? "未连 WiFi" : cur.wifiIp) + ":" + cur.lanPort;
        ioPool.execute(() -> {
            List<ClashApiClient.HotspotClientItem> clients = isHotspot
                    ? ClashApiClient.fetchHotspotClients()
                    : ClashApiClient.fetchLanClients();
            Map<String, String> pins = loadExtMap("hotspot_pins");
            mainHandler.post(() -> {
                final AlertDialog[] holder = new AlertDialog[1];

                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);
                body.addView(makeSwitchRow(
                        isHotspot ? "开启热点代理" : "开启局域网代理",
                        isHotspot
                                ? "连入手机热点的设备自动接管，无需填代理"
                                : "代理地址: " + addr + " · 同 Wi-Fi 设备填入此 HTTP 代理",
                        isHotspot ? cur.hotspotEnabled : cur.lanProxyEnabled,
                        checked -> ioPool.execute(() -> {
                            try {
                                boolean nextHotspot = isHotspot ? checked : cur.hotspotEnabled;
                                boolean nextLan = isHotspot ? cur.lanProxyEnabled : checked;
                                KiteCoreClient.setShareSettings(nextHotspot, nextLan);
                                cur.hotspotEnabled = nextHotspot;
                                cur.lanProxyEnabled = nextLan;
                                mainHandler.post(() -> toast(isHotspot
                                        ? (checked ? "热点代理已开启" : "热点代理已关闭")
                                        : (checked ? "局域网代理已开启" : "局域网代理已关闭")));
                                refreshStateAsync(true, true);
                            } catch (Exception e) {
                                mainHandler.post(() -> toast("设置失败: " + e.getMessage()));
                            }
                        })));

                TextView tvHead = new TextView(this);
                tvHead.setText(isHotspot ? "连入热点的设备" : "局域网设备");
                tvHead.setTextColor(0xFF64748B);
                tvHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                tvHead.setTypeface(Typeface.DEFAULT_BOLD);
                tvHead.setPadding(dp(4), dp(8), dp(4), dp(6));
                body.addView(tvHead);

                ScrollView sv = new ScrollView(this);
                sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));
                LinearLayout list = new LinearLayout(this);
                list.setOrientation(LinearLayout.VERTICAL);
                if (clients.isEmpty()) {
                    TextView empty = new TextView(this);
                    empty.setText(isHotspot
                            ? "当前未检测到连入设备。\n打开手机热点并有设备连接后，点击设备可设置直连、禁止联网或专属节点。"
                            : "当前未检测到局域网设备。\n同 Wi-Fi 设备填入代理 " + addr + " 或与本机通信后，将显示于此。");
                    empty.setTextColor(0xFF94A3B8);
                    empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    empty.setPadding(dp(4), dp(8), dp(4), dp(8));
                    list.addView(empty);
                } else {
                    for (ClashApiClient.HotspotClientItem c : clients) {
                        String rawPin = pins.getOrDefault(c.ip, "");
                        String badge = rawPin.isEmpty() ? "跟随全局"
                                : ("direct".equals(rawPin) ? "直连"
                                : ("block".equals(rawPin) ? "禁止联网" : rawPin));
                        list.addView(makeOptionRow(c.ip + "  ·  " + badge,
                                "MAC: " + c.mac + " · 接口: " + c.iface, v -> {
                                    holder[0].dismiss();
                                    showHotspotDevicePicker(cur, isHotspot, c.ip, c.mac);
                                }));
                    }
                }
                sv.addView(list);
                body.addView(sv);

                LinearLayout actions = makeActionRow(
                        makeDialogBtn("返回", true, v -> {
                            holder[0].dismiss();
                            showShareSettingsDialog();
                        })
                );
                holder[0] = showModernDialog(
                        isHotspot ? "热点代理" : "局域网代理",
                        "拨动开关即刻生效，点击设备可单独分流",
                        body, actions);
            });
        });
    }

    private void showHotspotDevicePicker(KiteCoreClient.ShareSettings cur, boolean isHotspot, String ip, String mac) {
        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        String[][] opts = {
                {"default", "跟随全局", "随手机当前主节点上网"},
                {"direct", "直连", "直接走本地网络，不经过代理"},
                {"block", "禁止联网", "阻断该设备的网络访问"}
        };
        for (String[] o : opts) {
            body.addView(makeOptionRow(o[1], o[2], v -> {
                holder[0].dismiss();
                Map<String, String> pins = loadExtMap("hotspot_pins");
                if ("default".equals(o[0])) pins.remove(ip);
                else pins.put(ip, o[0]);
                saveExtMap("hotspot_pins", pins);
                ioPool.execute(() -> {
                    ClashApiClient.setHotspotPins(pins);
                    mainHandler.post(() -> {
                        toast(ip + " 已设为 " + o[1]);
                        showShareModeDialog(cur, isHotspot);
                    });
                });
            }));
        }

        body.addView(makeOptionRow("专属节点", "为该设备单独指定一个节点", v -> {
            holder[0].dismiss();
            showNodePinPicker(ip, ip, true, () -> showShareModeDialog(cur, isHotspot));
        }));

        LinearLayout actions = makeActionRow(makeDialogBtn("返回", false, v -> {
            holder[0].dismiss();
            showShareModeDialog(cur, isHotspot);
        }));
        holder[0] = showModernDialog("设备分流 · " + ip, "MAC: " + mac, body, actions);
    }

    private static final class AppMeta {
        String label;
        String pkg;
        boolean isSystem;
    }

    private static final class AppConnGroup {
        String key;
        String label;
        String pkg;
        boolean isSystem;
        long upBytes;
        long downBytes;
        int proxyCount;
        int directCount;
        int blockCount;
        final List<ClashApiClient.ConnItem> conns = new ArrayList<>();
    }

    private Map<String, AppMeta> buildAppMetaIndex() {
        Map<String, AppMeta> index = new HashMap<>();
        PackageManager pm = getPackageManager();
        for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
            CharSequence cs = pm.getApplicationLabel(ai);
            AppMeta m = new AppMeta();
            m.pkg = ai.packageName;
            m.label = cs != null ? cs.toString() : ai.packageName;
            m.isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            index.put(ai.packageName, m);
            if (ai.packageName.length() > 15) {
                index.putIfAbsent(ai.packageName.substring(0, 15), m);
            }
        }
        return index;
    }

    private interface SearchCallback {
        void onQuery(String q);
    }

    private static final class SimpleTextWatcher implements TextWatcher {
        private final SearchCallback cb;
        SimpleTextWatcher(SearchCallback cb) { this.cb = cb; }
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable s) {
            cb.onQuery(s == null ? "" : s.toString().trim().toLowerCase(Locale.US));
        }
    }

    private EditText makeSearchBox(String hint, SearchCallback onChanged) {
        EditText search = makeRoundedInput(hint, "", false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = dp(8);
        search.setLayoutParams(slp);
        search.addTextChangedListener(new SimpleTextWatcher(onChanged));
        return search;
    }

    private TextView makeFilterChip(String label, boolean active, View.OnClickListener onClick) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setTypeface(Typeface.DEFAULT_BOLD);
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        bg.setColor(active ? COLOR_PINK : 0xFFF1F5F9);
        chip.setTextColor(active ? Color.WHITE : 0xFF475569);
        chip.setBackground(bg);
        chip.setOnClickListener(onClick);
        return chip;
    }

    private AppMeta resolveMetaForProcess(Map<String, AppMeta> appIndex, String proc) {
        if (proc == null || proc.isEmpty()) return null;
        AppMeta meta = appIndex.get(proc);
        if (meta == null && proc.length() >= 12) {
            for (AppMeta candidate : appIndex.values()) {
                if (candidate.pkg.startsWith(proc)) return candidate;
            }
        }
        return meta;
    }

    private static final Map<String, Drawable> ICON_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private Drawable loadAppIconCached(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        Drawable d = ICON_CACHE.get(pkg);
        if (d != null) return d;
        try {
            d = pm.getApplicationIcon(pkg);
            if (d != null) ICON_CACHE.put(pkg, d);
        } catch (Exception ignored) {
        }
        return d;
    }

    private int largePanelHeight() {
        int h = getResources().getDisplayMetrics().heightPixels;
        return Math.max(dp(360), (int) (h * 0.56f));
    }

    private View makeAppRow(Drawable icon, String label, String badge, int badgeBg, int badgeFg,
                            String sub, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF8FAFC);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFFE2E8F0);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1AE11D48), bg, null));
        row.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        row.setLayoutParams(rlp);

        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(36), dp(36));
            ilp.rightMargin = dp(12);
            row.addView(iv, ilp);
        }

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvT = new TextView(this);
        tvT.setText(label);
        tvT.setTextColor(0xFF0F172A);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvT.setTypeface(Typeface.DEFAULT_BOLD);
        tvT.setSingleLine(true);
        tvT.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(tvT, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (badge != null && !badge.isEmpty()) {
            TextView tvB = new TextView(this);
            tvB.setText(badge);
            tvB.setTextColor(badgeFg);
            tvB.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            tvB.setTypeface(Typeface.DEFAULT_BOLD);
            tvB.setPadding(dp(7), dp(2), dp(7), dp(2));
            GradientDrawable bbg = new GradientDrawable();
            bbg.setCornerRadius(dp(8));
            bbg.setColor(badgeBg);
            tvB.setBackground(bbg);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(8);
            titleRow.addView(tvB, blp);
        }
        col.addView(titleRow);

        TextView tvS = new TextView(this);
        tvS.setText(sub);
        tvS.setTextColor(0xFF64748B);
        tvS.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvS.setSingleLine(true);
        tvS.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        tvS.setPadding(0, dp(3), 0, 0);
        col.addView(tvS);

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.setOnClickListener(onClick);
        return row;
    }

    private void showAppNetworkDialog(boolean initialShowSystem) {
        ioPool.execute(() -> {
            Map<String, String> rules = KiteCoreClient.listAppRules();
            Map<String, String> appPins = loadExtMap("app_pins");
            List<ClashApiClient.ConnItem> liveConns = ClashApiClient.fetchConnections();
            List<ClashApiClient.AppStatItem> statsList = ClashApiClient.fetchAppStats();
            Map<String, AppMeta> appIndex = buildAppMetaIndex();
            PackageManager pm = getPackageManager();

            Map<String, Integer> liveCountMap = new HashMap<>();
            Map<String, Long> upMap = new HashMap<>();
            Map<String, Long> downMap = new HashMap<>();
            for (ClashApiClient.ConnItem c : liveConns) {
                AppMeta m = resolveMetaForProcess(appIndex, c.process == null ? "" : c.process.trim());
                String key = m != null ? m.pkg : (c.process == null ? "" : c.process.trim());
                if (!key.isEmpty()) {
                    liveCountMap.put(key, liveCountMap.getOrDefault(key, 0) + 1);
                    upMap.put(key, upMap.getOrDefault(key, 0L) + c.upload);
                    downMap.put(key, downMap.getOrDefault(key, 0L) + c.download);
                }
            }
            for (ClashApiClient.AppStatItem st : statsList) {
                AppMeta m = resolveMetaForProcess(appIndex, st.process);
                String key = m != null ? m.pkg : st.process;
                if (!key.isEmpty() && !upMap.containsKey(key)) {
                    upMap.put(key, st.proxyUp + st.directUp);
                    downMap.put(key, st.proxyDown + st.directDown);
                }
            }

            List<AppEntry> items = new ArrayList<>();
            String selfPkg = getPackageName();
            Set<String> seenPkg = new HashSet<>();
            for (AppMeta meta : appIndex.values()) {
                if (selfPkg.equals(meta.pkg) || !seenPkg.add(meta.pkg)) continue;
                String r = rules.get(meta.pkg);
                AppEntry e = new AppEntry();
                e.pkg = meta.pkg;
                e.label = meta.label;
                e.rule = r != null ? r : "";
                e.isSystem = meta.isSystem;
                if (!meta.isSystem || !e.rule.isEmpty() || appPins.containsKey(meta.pkg)
                        || liveCountMap.containsKey(meta.pkg)) {
                    e.icon = loadAppIconCached(pm, meta.pkg);
                }
                items.add(e);
            }
            items.sort((a, b) -> {
                boolean ar = !a.rule.isEmpty() || appPins.containsKey(a.pkg);
                boolean br = !b.rule.isEmpty() || appPins.containsKey(b.pkg);
                if (ar != br) return ar ? -1 : 1;
                int la = liveCountMap.getOrDefault(a.pkg, 0);
                int lb = liveCountMap.getOrDefault(b.pkg, 0);
                if (la != lb) return Integer.compare(lb, la);
                return a.label.compareToIgnoreCase(b.label);
            });

            mainHandler.post(() -> {
                final AlertDialog[] holder = new AlertDialog[1];
                final boolean[] showSystem = {initialShowSystem};
                final String[] curQuery = {""};

                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);

                LinearLayout topRow = new LinearLayout(this);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams trlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                trlp.bottomMargin = dp(8);
                topRow.setLayoutParams(trlp);

                LinearLayout segWrap = new LinearLayout(this);
                segWrap.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams swlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                swlp.rightMargin = dp(8);
                segWrap.setLayoutParams(swlp);

                LinearLayout list = new LinearLayout(this);
                list.setOrientation(LinearLayout.VERTICAL);

                final Runnable[] render = new Runnable[1];
                render[0] = () -> {
                    segWrap.removeAllViews();
                    LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp1.rightMargin = dp(4);
                    segWrap.addView(makeFilterChip("用户应用", !showSystem[0], v -> {
                        if (showSystem[0]) {
                            showSystem[0] = false;
                            render[0].run();
                        }
                    }), lp1);
                    segWrap.addView(makeFilterChip("系统应用", showSystem[0], v -> {
                        if (!showSystem[0]) {
                            showSystem[0] = true;
                            render[0].run();
                        }
                    }));

                    list.removeAllViews();
                    int count = 0;
                    for (AppEntry e : items) {
                        if (e.isSystem != showSystem[0]) continue;
                        if (!curQuery[0].isEmpty()
                                && !e.label.toLowerCase(Locale.US).contains(curQuery[0])
                                && !e.pkg.toLowerCase(Locale.US).contains(curQuery[0])) {
                            continue;
                        }
                        if (e.icon == null) {
                            e.icon = loadAppIconCached(pm, e.pkg);
                        }
                        count++;
                        String badge = "";
                        int bBg = 0xFFF1F5F9;
                        int bFg = 0xFF64748B;
                        if (appPins.containsKey(e.pkg)) {
                            badge = appPins.get(e.pkg);
                            bBg = 0xFFFCE7F3;
                            bFg = COLOR_PINK;
                        } else if ("direct".equals(e.rule)) {
                            badge = "直连";
                            bBg = 0xFFDCFCE7;
                            bFg = 0xFF15803D;
                        } else if ("block".equals(e.rule)) {
                            badge = "禁止联网";
                            bBg = 0xFFFEE2E2;
                            bFg = 0xFFB91C1C;
                        }
                        int live = liveCountMap.getOrDefault(e.pkg, 0);
                        long up = upMap.getOrDefault(e.pkg, 0L);
                        long down = downMap.getOrDefault(e.pkg, 0L);
                        StringBuilder sub = new StringBuilder();
                        if (live > 0) sub.append("活跃 ").append(live).append(" 条");
                        if (up > 0 || down > 0) {
                            if (sub.length() > 0) sub.append("  ·  ");
                            sub.append("↑").append(fmtBytes(up)).append(" ↓").append(fmtBytes(down));
                        }
                        if (sub.length() == 0) sub.append(e.pkg);
                        list.addView(makeAppRow(e.icon, e.label, badge, bBg, bFg, sub.toString(), v -> {
                            holder[0].dismiss();
                            showSingleAppRulePicker(e.label, e.pkg, showSystem[0]);
                        }));
                    }
                    if (count == 0) {
                        TextView empty = new TextView(MainActivity.this);
                        empty.setText("未找到匹配的应用");
                        empty.setTextColor(0xFF94A3B8);
                        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                        empty.setGravity(Gravity.CENTER);
                        empty.setPadding(dp(12), dp(36), dp(12), dp(36));
                        list.addView(empty);
                    }
                };

                EditText search = makeSearchBox("搜索应用...", q -> {
                    curQuery[0] = q;
                    render[0].run();
                });
                search.setPadding(dp(10), dp(8), dp(10), dp(8));
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                search.setLayoutParams(slp);

                topRow.addView(segWrap);
                topRow.addView(search);
                body.addView(topRow);

                ScrollView sv = new ScrollView(this);
                sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, largePanelHeight()));
                sv.addView(list);
                body.addView(sv);

                render[0].run();

                LinearLayout actions = makeActionRow(
                        makeDialogBtn("刷新", false, v -> {
                            holder[0].dismiss();
                            showAppNetworkDialog(showSystem[0]);
                        }),
                        makeDialogBtn("关闭", true, v -> holder[0].dismiss())
                );
                holder[0] = showModernDialog("应用网络", "点击应用设置分流策略或查看连接记录", body, actions);
            });
        });
    }

    private void showAppConnectionsDetail(String appLabel, String pkg, boolean backShowSystem) {
        ioPool.execute(() -> {
            List<ClashApiClient.ConnItem> allConns = ClashApiClient.fetchConnections();
            List<ClashApiClient.ConnItem> activeConns = new ArrayList<>();
            String shortPkg = pkg.length() > 15 ? pkg.substring(0, 15) : pkg;
            for (ClashApiClient.ConnItem c : allConns) {
                String proc = c.process == null ? "" : c.process.trim();
                if (pkg.equals(proc) || (!shortPkg.isEmpty() && proc.startsWith(shortPkg))) {
                    activeConns.add(c);
                }
            }
            List<ClashApiClient.TraceEventItem> traceEvents = ClashApiClient.fetchAppTrace(shortPkg, false, 100);

            mainHandler.post(() -> {
                final AlertDialog[] holder = new AlertDialog[1];
                final String[] filterMode = {"all"};
                final String[] curQuery = {""};

                LinearLayout body = new LinearLayout(this);
                body.setOrientation(LinearLayout.VERTICAL);

                LinearLayout chips = new LinearLayout(this);
                chips.setOrientation(LinearLayout.HORIZONTAL);
                chips.setPadding(0, 0, 0, dp(8));

                LinearLayout list = new LinearLayout(this);
                list.setOrientation(LinearLayout.VERTICAL);

                final Runnable[] render = new Runnable[1];
                render[0] = () -> {
                    chips.removeAllViews();
                    String[][] modes = {{"all", "全部"}, {"active", "活跃"}, {"blocked", "已拦截"}};
                    for (String[] m : modes) {
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp.rightMargin = dp(6);
                        chips.addView(makeFilterChip(m[1], m[0].equals(filterMode[0]), v -> {
                            filterMode[0] = m[0];
                            render[0].run();
                        }), lp);
                    }

                    list.removeAllViews();
                    int shown = 0;

                    if (!"blocked".equals(filterMode[0])) {
                        for (ClashApiClient.ConnItem c : activeConns) {
                            String dest = c.destination.isEmpty() ? c.host : c.destination;
                            if (!curQuery[0].isEmpty()
                                    && !c.host.toLowerCase(Locale.US).contains(curQuery[0])
                                    && !dest.toLowerCase(Locale.US).contains(curQuery[0])) {
                                continue;
                            }
                            shown++;
                            String proto = c.network.toUpperCase(Locale.US);
                            String title = "[活跃 · " + proto + "] " + c.host;
                            String sub = dest + " · " + c.rule + " → " + c.proxy
                                    + " · ↑" + fmtBytes(c.upload) + " ↓" + fmtBytes(c.download);
                            list.addView(makeOptionRow(title, sub, v -> {
                                holder[0].dismiss();
                                showPacketItemAction(appLabel, pkg, backShowSystem, c.host, dest, c.id,
                                        "block".equals(c.category));
                            }));
                        }
                    }

                    if (!"active".equals(filterMode[0])) {
                        Set<String> seen = new HashSet<>();
                        for (ClashApiClient.TraceEventItem ev : traceEvents) {
                            if ("blocked".equals(filterMode[0]) && !ev.blocked) continue;
                            if (!curQuery[0].isEmpty()
                                    && !ev.domain.toLowerCase(Locale.US).contains(curQuery[0])
                                    && !ev.destination.toLowerCase(Locale.US).contains(curQuery[0])) {
                                continue;
                            }
                            if (!seen.add(ev.domain + "|" + ev.destination + "|" + ev.outbound)) continue;
                            shown++;
                            String tag = ev.blocked ? "已拦截" : ev.outbound;
                            String title = "[" + ev.network.toUpperCase(Locale.US) + " · " + tag + "] " + ev.domain;
                            String sub = ev.destination + " · " + ev.rule;
                            list.addView(makeOptionRow(title, sub, v -> {
                                holder[0].dismiss();
                                showPacketItemAction(appLabel, pkg, backShowSystem, ev.domain, ev.destination, null,
                                        ev.blocked);
                            }));
                        }
                    }

                    if (shown == 0) {
                        TextView empty = new TextView(MainActivity.this);
                        empty.setText("暂无匹配记录，打开该应用产生请求后点击刷新即可。");
                        empty.setTextColor(0xFF94A3B8);
                        empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                        empty.setGravity(Gravity.CENTER);
                        empty.setPadding(dp(12), dp(32), dp(12), dp(32));
                        list.addView(empty);
                    }
                };

                body.addView(makeSearchBox("搜索域名、IP 或端口...", q -> {
                    curQuery[0] = q;
                    render[0].run();
                }));
                body.addView(chips);

                ScrollView sv = new ScrollView(this);
                sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, largePanelHeight()));
                sv.addView(list);
                body.addView(sv);

                render[0].run();

                LinearLayout actions = new LinearLayout(this);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.setGravity(Gravity.END);
                actions.setPadding(0, dp(10), 0, 0);
                actions.addView(makeDialogBtn("返回", false, v -> {
                    holder[0].dismiss();
                    showSingleAppRulePicker(appLabel, pkg, backShowSystem);
                }));
                actions.addView(makeDialogBtn("刷新", false, v -> {
                    holder[0].dismiss();
                    showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                }));
                if (!activeConns.isEmpty()) {
                    actions.addView(makeDialogBtn("全部断开", true, v -> {
                        holder[0].dismiss();
                        ioPool.execute(() -> {
                            for (ClashApiClient.ConnItem c : activeConns) {
                                ClashApiClient.closeConnection(c.id);
                            }
                            mainHandler.post(() -> {
                                toast("已断开 " + appLabel + " 全部活跃连接");
                                showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                            });
                        });
                    }));
                }
                holder[0] = showModernDialog("连接记录 · " + appLabel, pkg, body, actions);
            });
        });
    }

    private void showPacketItemAction(String appLabel, String pkg, boolean backShowSystem,
                                      String domainOrIp, String destination, String connId, boolean isBlocked) {
        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        body.addView(makeOptionRow("复制目标地址", domainOrIp + " (" + destination + ")", v -> {
            holder[0].dismiss();
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("kite_target", domainOrIp));
            }
            toast("已复制 " + domainOrIp);
            showAppConnectionsDetail(appLabel, pkg, backShowSystem);
        }));

        if (isBlocked) {
            body.addView(makeOptionRow("取消拦截", "解除对该域名的拦截限制", v -> {
                holder[0].dismiss();
                ioPool.execute(() -> {
                    try {
                        KiteCoreClient.unblockDomain(domainOrIp);
                        mainHandler.post(() -> {
                            toast("已取消拦截 " + domainOrIp);
                            showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> showTextDialog("取消拦截失败", e.getMessage()));
                    }
                });
            }));
        } else {
            body.addView(makeOptionRow("拦截该域名", "阻止 " + domainOrIp + " 的后续请求", v -> {
                holder[0].dismiss();
                ioPool.execute(() -> {
                    try {
                        KiteCoreClient.addCustomRule(domainOrIp, "block");
                        if (connId != null && !connId.isEmpty()) {
                            ClashApiClient.closeConnection(connId);
                        }
                        mainHandler.post(() -> {
                            toast("已拦截 " + domainOrIp);
                            showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> showTextDialog("拦截失败", e.getMessage()));
                    }
                });
            }));
        }

        if (connId != null && !connId.isEmpty()) {
            body.addView(makeOptionRow("断开连接", "立即断开当前活跃连接", v -> {
                holder[0].dismiss();
                ioPool.execute(() -> {
                    boolean ok = ClashApiClient.closeConnection(connId);
                    mainHandler.post(() -> {
                        toast(ok ? "已断开连接" : "连接已结束");
                        showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                    });
                });
            }));
        }

        LinearLayout actions = makeActionRow(makeDialogBtn("返回", false, v -> {
            holder[0].dismiss();
            showAppConnectionsDetail(appLabel, pkg, backShowSystem);
        }));
        holder[0] = showModernDialog("连接操作 · " + domainOrIp, destination, body, actions);
    }

    private static final class AppEntry {
        String label;
        String pkg;
        String rule;
        boolean isSystem;
        Drawable icon;
    }

    private void showNodePinPicker(String title, String key, boolean isHotspot, Runnable onDone) {
        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        ScrollView sv = new ScrollView(this);
        sv.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340)));
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);

        String mapKey = isHotspot ? "hotspot_pins" : "app_pins";
        Map<String, String> curPins = loadExtMap(mapKey);
        String curPin = curPins.getOrDefault(key, "");

        for (ClashApiClient.ProxyNode node : currentSnapshot.nodes) {
            boolean isSelected = node.name.equals(curPin);
            String rowTitle = isSelected ? (node.name + "  ·  已指定") : node.name;
            String rowSub = isSelected ? "再次点击取消专属节点，恢复跟随全局" : node.type;
            list.addView(makeOptionRow(rowTitle, rowSub, v -> {
                holder[0].dismiss();
                Map<String, String> pins = loadExtMap(mapKey);
                boolean canceling = node.name.equals(pins.get(key));
                if (canceling) {
                    pins.remove(key);
                } else {
                    pins.put(key, node.name);
                }
                saveExtMap(mapKey, pins);
                ioPool.execute(() -> {
                    try {
                        if (!isHotspot) {
                            KiteCoreClient.setAppRule(key, canceling ? "default" : "总模式");
                            ClashApiClient.setAppPins(pins);
                        } else {
                            ClashApiClient.setHotspotPins(pins);
                        }
                        mainHandler.post(() -> {
                            toast(canceling
                                    ? (title + " 已取消专属节点")
                                    : (title + " 已设为 " + node.name));
                            if (onDone != null) onDone.run();
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> toast("操作失败: " + e.getMessage()));
                    }
                });
            }));
        }
        sv.addView(list);
        body.addView(sv);
        LinearLayout actions = makeActionRow(makeDialogBtn("返回", false, v -> {
            holder[0].dismiss();
            if (onDone != null) onDone.run();
        }));
        holder[0] = showModernDialog("专属节点 · " + title, "点击节点指定，再次点击同一节点取消", body, actions);
    }

    private void showSingleAppRulePicker(String appLabel, String pkg, boolean backShowSystem) {
        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        String[][] opts = {
                {"default", "跟随全局", "按默认规则与当前主节点自动分流"},
                {"direct", "直连", "绕过代理直接联网，防国内应用风控"},
                {"block", "禁止联网", "阻断该应用的一切网络请求"}
        };
        for (String[] o : opts) {
            body.addView(makeOptionRow(o[1], o[2], v -> {
                holder[0].dismiss();
                ioPool.execute(() -> {
                    try {
                        Map<String, String> pins = loadExtMap("app_pins");
                        if (pins.remove(pkg) != null) {
                            saveExtMap("app_pins", pins);
                            ClashApiClient.setAppPins(pins);
                        }
                        KiteCoreClient.setAppRule(pkg, o[0]);
                        mainHandler.post(() -> {
                            toast(appLabel + " 已设为 " + o[1]);
                            showAppNetworkDialog(backShowSystem);
                        });
                    } catch (Exception e) {
                        mainHandler.post(() -> showTextDialog("设置未通过", e.getMessage()));
                    }
                });
            }));
        }

        body.addView(makeOptionRow("专属节点", "点击指定独立节点，再次点击取消", v -> {
            holder[0].dismiss();
            showNodePinPicker(appLabel, pkg, false, () -> showAppNetworkDialog(backShowSystem));
        }));

        LinearLayout actions = makeActionRow(
                makeDialogBtn("返回", false, v -> {
                    holder[0].dismiss();
                    showAppNetworkDialog(backShowSystem);
                }),
                makeDialogBtn("连接记录", true, v -> {
                    holder[0].dismiss();
                    showAppConnectionsDetail(appLabel, pkg, backShowSystem);
                })
        );
        holder[0] = showModernDialog(appLabel, pkg, body, actions);
    }

    private void showTextDialog(String title, String text) {
        ScrollView sv = new ScrollView(this);
        GradientDrawable svBg = new GradientDrawable();
        svBg.setColor(0xFFF8FAFC);
        svBg.setCornerRadius(dp(10));
        svBg.setStroke(dp(1), 0xFFE2E8F0);
        sv.setBackground(svBg);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, largePanelHeight()));

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFF334155);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(0, 1.25f);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        sv.addView(tv);

        final AlertDialog[] holder = new AlertDialog[1];
        LinearLayout actions = makeActionRow(
                makeDialogBtn("关闭", false, v -> holder[0].dismiss()),
                makeDialogBtn("导出", false, v -> ioPool.execute(() -> {
                    try {
                        String b64 = android.util.Base64.encodeToString(
                                text.getBytes(StandardCharsets.UTF_8),
                                android.util.Base64.NO_WRAP);
                        KiteCoreClient.runSu("echo '" + b64 + "' | base64 -d > /sdcard/Download/kite-log.txt\n");
                        mainHandler.post(() -> toast("已导出到 /sdcard/Download/kite-log.txt"));
                    } catch (Exception e) {
                        mainHandler.post(() -> toast("导出失败: " + e.getMessage()));
                    }
                })),
                makeDialogBtn("复制全部", true, v -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("kite_log", text));
                        toast("已复制到剪贴板");
                    }
                })
        );
        holder[0] = showModernDialog(title, "支持长按选择复制", sv, actions);
    }

    private interface BoolCallback {
        void onChange(boolean checked);
    }

    private AlertDialog showModernDialog(String title, String subtitle, View body, LinearLayout actions) {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(18));
        container.setBackground(bg);
        container.setPadding(dp(20), dp(20), dp(20), dp(16));

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(0xFF0F172A);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        container.addView(tvTitle);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView tvSub = new TextView(this);
            tvSub.setText(subtitle);
            tvSub.setTextColor(0xFF64748B);
            tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tvSub.setLineSpacing(0, 1.3f);
            tvSub.setPadding(0, dp(4), 0, dp(14));
            container.addView(tvSub);
        } else {
            View spacer = new View(this);
            spacer.setLayoutParams(new LinearLayout.LayoutParams(1, dp(12)));
            container.addView(spacer);
        }

        container.addView(body);

        if (actions != null) {
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            alp.topMargin = dp(16);
            container.addView(actions, alp);
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(container)
                .create();
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.94f);
            dialog.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return dialog;
    }

    private View makeSwitchRow(String title, String sub, boolean initial, BoolCallback cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF8FAFC);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFFE2E8F0);
        row.setBackground(bg);
        row.setPadding(dp(14), dp(12), dp(12), dp(12));

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tvT = new TextView(this);
        tvT.setText(title);
        tvT.setTextColor(0xFF0F172A);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvT.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(tvT);

        TextView tvS = new TextView(this);
        tvS.setText(sub);
        tvS.setTextColor(0xFF64748B);
        tvS.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvS.setLineSpacing(0, 1.25f);
        tvS.setPadding(0, dp(3), 0, 0);
        col.addView(tvS);

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> cb.onChange(isChecked));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(10);
        row.addView(sw, slp);
        row.setOnClickListener(v -> sw.toggle());
        return row;
    }

    private View makeOptionRow(String title, String sub, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF8FAFC);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFFE2E8F0);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x1AE11D48), bg, null));
        row.setPadding(dp(14), dp(12), dp(14), dp(12));

        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(10);
        row.setLayoutParams(rlp);

        TextView tvT = new TextView(this);
        tvT.setText(title);
        tvT.setTextColor(0xFF0F172A);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvT.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(tvT);

        TextView tvS = new TextView(this);
        tvS.setText(sub);
        tvS.setTextColor(0xFF64748B);
        tvS.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvS.setPadding(0, dp(3), 0, 0);
        row.addView(tvS);

        row.setOnClickListener(onClick);
        return row;
    }

    private EditText makeRoundedInput(String hint, String prefill, boolean multiLine) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setHintTextColor(0xFF94A3B8);
        input.setTextColor(0xFF0F172A);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        if (multiLine) {
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            input.setMinLines(2);
            input.setMaxLines(4);
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFF8FAFC);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0xFFCBD5E1);
        input.setBackground(bg);
        input.setPadding(dp(12), dp(12), dp(12), dp(12));
        if (prefill != null && !prefill.isEmpty()) input.setText(prefill);
        return input;
    }

    private LinearLayout makeActionRow(View... buttons) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(buttons[i], lp);
        }
        return row;
    }

    private TextView makeDialogBtn(String label, boolean primary, View.OnClickListener onClick) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding(dp(16), dp(9), dp(16), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        if (primary) {
            bg.setColor(COLOR_PINK);
            btn.setTextColor(Color.WHITE);
        } else {
            bg.setColor(0xFFF1F5F9);
            btn.setTextColor(0xFF475569);
        }
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x22000000), bg, null));
        btn.setOnClickListener(onClick);
        return btn;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String fmtRate(long bytesPerSec) {
        if (bytesPerSec < 1024) return bytesPerSec + " B/s";
        if (bytesPerSec < 1024 * 1024) return (bytesPerSec / 1024) + " KB/s";
        return String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0));
    }

    private static String fmtBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}

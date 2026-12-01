# Kite

基于 **Root + eBPF + TPROXY** 的轻量级 Android 透明代理客户端（包名 `a.moxue.kite`），内置定制内核 **KiteCore**。无需占用系统 VPN 通道，安装即可一键部署使用。

---

## 使用前置要求

在安装与使用之前，请确认设备满足以下条件：

- **CPU 架构**：`arm64-v8a`（`aarch64`）
- **Root 权限**：已刷入 **KernelSU**（推荐）或 **Magisk**，并在授权管理中允许 **Kite** 获取 Root 权限
- **系统内核**：Linux 内核需为 **6.1+**（GKI 6.1+ 自动走 Netlink `clsact` 回退，**6.6+** 启用原生 TCX），并开启 `eBPF`、`TC` 与 `TPROXY` 支持（已在 Android 15 · `6.6.118` 真机验证）
- **首次初始化**：安装 [Kite-v0.4.0.apk](https://github.com/xuanmojinxue/Kite/releases/tag/v0.4.0) 后打开，授予 Root 权限并点击首页卡片一键释放内置核心与开机守护模块，随后在顶部 `+` 导入订阅或节点即可连接

---

## 核心特性

- **真·透明代理，不占 VPN 槽位**
  通过 eBPF 与 TPROXY 在内核态直接接管流量，不走 Android `VpnService`：状态栏无钥匙图标，可避免依赖 VPN 状态检测的应用风控，且可与其他系统网络能力共存。
- **开箱即用的隐私与安全防护**
  内置并默认常驻开启 **广告拦截**、**WebRTC 防泄漏** 与 **本地控制端口隐身（`CloakListener`）**——本地 API 仅放行 `root` 与 `Kite` 自身 UID，第三方应用扫描本地端口直接拒绝连接。
- **极简四入口顶栏，拒绝层层套娃**
  - **节点测速（⚡）**：全节点并发测延迟；长按单个节点可做 **节点检测**（8 连测延迟抖动与丢包 + 下载带宽测速 + 去程逐跳路由追踪 + 精确落地城市 + ChatGPT / Claude / Gemini 解锁检测）。
  - **应用网络**：展示真实应用图标，区分 **用户应用 / 系统应用** 并支持实时搜索；每个应用提供互不冲突的四选一策略（**跟随全局 / 直连 / 禁止联网 / 专属节点**），点击 **连接记录** 即可免证书查看活跃与历史请求，支持域名/IP 搜索、拦截域名、取消拦截与断开连接。
  - **订阅与导入（`+`）**：自动识别剪贴板或输入的订阅链接与单条/多行节点链接（`VLESS` / `Hysteria2` / `Trojan`），支持多订阅管理与一键更新。
  - **设置（⚙）**：统一管理即拨即生效的 **热点代理**、**局域网代理**（支持对连入设备独立分流）及 **域名规则**；点击底部内核状态行即可查看与导出运行日志。
- **为移动网络场景深度优化**
  - **Wi-Fi ↔ 5G 切网毫秒级自愈**：切网瞬间清理失效连接与旧网卡会话并刷新 DNS，不卡断、不假死。
  - **息屏省电联动**：息屏后自动降频后台探活与清理周期，亮屏瞬间恢复。

---

## 本地构建

本机需配置 JDK 11+ 与 Android SDK（`platforms` / `build-tools`），无需 Gradle：

```bash
python3 build.py
```

构建产物输出至 `dist/Kite-v0.4.0.apk`。

---

## 关联仓库与致谢

- **内核仓库**：[xuanmojinxue/KiteCore](https://github.com/xuanmojinxue/KiteCore)
- **分流规则库**：[xuanmojinxue/kite-rules-dat](https://github.com/xuanmojinxue/kite-rules-dat)
- **上游基线**：[Wcoom/honk](https://github.com/Wcoom/honk) · [Glassyiris/honk](https://github.com/Glassyiris/honk) · [daeuniverse/dae](https://github.com/daeuniverse/dae)
- **Root 框架**：[tiann/KernelSU](https://github.com/tiann/KernelSU) · [topjohnwu/Magisk](https://github.com/topjohnwu/Magisk)

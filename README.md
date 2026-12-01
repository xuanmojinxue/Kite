# Kite

Android Root **eBPF 透明代理**与移动端定制 **KiteCore** 内核控制器（包名 `a.moxue.kite`）。无需占用 Android VPN 通道，开箱即用。

## 核心特性

### 1. 移动端深度定制内核（KiteCore）
- **纯粹现代协议栈**：仅保留 `VLESS`（Reality / Vision / TLS / TCP / WebSocket）、`Hysteria2`（QUIC）与 `Trojan`，移除老旧冗余协议与桌面端依赖。
- **无感防检测与默认安全防护**：
  - 全链路 eBPF + TPROXY 透明代理，不占用系统 VPN 槽位，无状态栏钥匙图标。
  - **API 端口隐身（`CloakListener`）**：本地控制端口校验对端 Socket UID，仅允许 `root` 与 `a.moxue.kite` 访问。
  - **广告拦截 & WebRTC 防泄漏**：默认常驻开启。
- **息屏省电联动（`/kite/power`）**：息屏后自动拉长 eBPF Map 清扫周期、暂停后台探活与连接预热，亮屏瞬间恢复。
- **Wi-Fi ↔ 5G 切网毫秒级自愈（`/kite/net-change`）**：切网瞬间清空失效连接池、释放旧网卡 QUIC 会话、刷新 DNS 缓存并平滑重绑出口网卡。
- **节点深度检测（`/kite/node-inspect`）**：并发探测 8 连测延迟抖动与丢包、去程逐跳路由追踪、精确落地城市、AI 平台解锁及真实下载带宽。

### 2. 轻量原生客户端（Kite）
- **极简顶栏四入口**：**节点测速** · **应用网络** · **订阅与导入** · **设置**。
- **应用网络（含真实应用图标）**：
  - 区分 **用户应用 / 系统应用**，支持实时搜索与活跃流量/连接数聚合。
  - 策略四选一：**跟随全局** · **直连** · **禁止联网** · **专属节点**（点一次指定，再点取消）。
  - **连接记录（免证书抓包视图）**：支持 `全部 / 活跃 / 已拦截` 筛选与域名/IP 搜索；普通连接支持复制地址、拦截该域名、断开连接；已拦截记录支持复制地址与一键取消拦截。
- **订阅与导入合一**：自动识别剪贴板或输入的 `http(s)://` 订阅链接及单条/多行 `vless://`、`hy2://`、`trojan://` 节点链接，支持多订阅管理与一键更新。
- **共享代理（即拨即生效）**：
  - **热点代理**：自动接管连入热点的设备，支持按设备 IP 独立设置直连、禁止联网或专属节点。
  - **局域网代理**：内置轻量 HTTP 共享代理，同 Wi-Fi 设备填入地址即可使用；自动排除路由器网关。
  - **域名规则 & 运行日志**：统一收口在设置内，点击底部内核状态栏即可查看与导出运行日志。

## 构建

需要本机已配置 JDK（11+）与 Android SDK（`platforms` / `build-tools`）：

```bash
python3 build.py
```

构建产物输出至 `dist/Kite-v0.4.0.apk`（首次构建自动在 `private/` 生成本地签名证书）。

## 内核与致谢

- **内核仓库**：[xuanmojinxue/honk-android](https://github.com/xuanmojinxue/honk-android)（移动端定制 `KiteCore`）
- **规则仓库**：[xuanmojinxue/kite-rules-dat](https://github.com/xuanmojinxue/kite-rules-dat)（每日自动构建）
- **上游基线**：[Wcoom/honk](https://github.com/Wcoom/honk) · [Glassyiris/honk](https://github.com/Glassyiris/honk) · [daeuniverse/dae](https://github.com/daeuniverse/dae)
- **Root 框架**：[tiann/KernelSU](https://github.com/tiann/KernelSU) · [topjohnwu/Magisk](https://github.com/topjohnwu/Magisk)

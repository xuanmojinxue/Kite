# Kite

Android Root **eBPF 透明代理**与移动端定制 **KiteCore** 内核控制器（包名 `io.github.kite`）。无需占用 Android VPN 通道，开箱即用。

## 核心特性

### 1. 移动端深度定制内核（KiteCore）
- **纯粹现代协议栈**：仅保留 `VLESS`（Reality / Vision / TLS / TCP / WebSocket）、`Hysteria2`（QUIC）与 `Trojan`，彻底移除老旧臃肿协议与冗余桌面依赖。
- **息屏低功耗模式（`/kite/power` + 背光自动感知）**：息屏后自动拉长 eBPF Map 清扫周期、暂停后台探活与连接预热，释放空闲会话，亮屏瞬间满血恢复。
- **Wi-Fi ↔ 5G 切网毫秒级自愈（`/kite/net-change` + Netlink 路由监听）**：切网瞬间清空失效连接池、释放旧网卡 QUIC 会话、刷新 DNS 缓存并平滑重绑出口网卡。
- **双路并发 DNS Bootstrap 与安卓网关兜底**：主备 Bootstrap 200ms 竞速查询，超时自动回退系统 `getprop net.dns1` 网关 DNS，防止校园网/酒店 Wi-Fi 失联。
- **快速故障熔断与语法预检热重载（`/kite/reload`）**：当前节点连续握手失败时快速降权秒切；配置热重载前做完整语法校验并向客户端回显行号报错，不断开现有连接。

### 2. 原生轻量客户端（Kite）
- **自包含自动部署**：内置 `KiteCore`、自建规则库（[`kite-rules-dat`](https://github.com/xuanmojinxue/kite-rules-dat)，每日两次自动构建）与 KernelSU 守护模块。
- **节点与测速**：多订阅管理、剪贴板导入、切换节点自动提示出口 IP、右上角「一键测速」、长按节点支持 **延迟测速 / 512KB 真实带宽测速 / 分享 / 删除**。
- **分流与 eBPF 应用防火墙**：
  - 自定义域名分流 + **一键分流命中诊断**（`/kite/route-test`）
  - **应用分流与防火墙**：eBPF 内核级按应用包名设置 **强制代理 / 强制直连 / 禁止联网**
- **实时连接观测**：支持按「全部 / 代理 / 直连 / 拦截」筛选活跃连接，点击单条连接可直接掐断。

## 构建

需要本机已配置 JDK（11+）与 Android SDK（`platforms` / `build-tools`）：

```bash
python3 build.py
```

构建产物输出至 `dist/Kite-v0.4.0.apk`（首次构建自动在 `private/` 生成 `CN=Kite` 签名证书）。

## 引用与致谢

本项目基于以下开源项目的架构与上游工作定制改造，感谢原作者们的贡献：

- **[Wcoom/honk](https://github.com/Wcoom/honk)** / **[Glassyiris/honk](https://github.com/Glassyiris/honk)** — 上游 Rust eBPF 透明代理核心基线
- **[daeuniverse/dae](https://github.com/daeuniverse/dae)** — eBPF 透明代理架构与 `.dae` 配置语法设计
- **[MetaCubeX/meta-rules-dat](https://github.com/MetaCubeX/meta-rules-dat)** / **[TG-Twilight/AWAvenue-Ads-Rule](https://github.com/TG-Twilight/AWAvenue-Ads-Rule)** / **[blackmatrix7/ios_rule_script](https://github.com/blackmatrix7/ios_rule_script)** — [`kite-rules-dat`](https://github.com/xuanmojinxue/kite-rules-dat) 规则上游
- **[tiann/KernelSU](https://github.com/tiann/KernelSU)** / **[topjohnwu/Magisk](https://github.com/topjohnwu/Magisk)** — Root 模块化开机守护框架

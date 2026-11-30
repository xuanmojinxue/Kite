# Kite

Android Root **eBPF 透明代理**控制器。基于 `honk` 内核与 KernelSU/Magisk 模块守护，无需占用 Android VPN 通道，开箱即用。

## 特性

- **自包含自动部署**：APK 内置定制精简版 **KiteCore**（基于 `honk-core` 裁剪掉冗余内嵌 WebUI 并新增 `/kite/status` 状态快照接口）、`geosite.dat` / `geoip.dat` 规则库与 KernelSU 守护脚本，安装后自动部署同步，无需额外外挂流量守护进程。
- **订阅与节点管理**：
  - 支持多订阅链接管理（添加 / 删除 / 手动更新）
  - 支持从剪贴板导入单节点
  - 长按节点卡片支持 **节点测速 / 分享节点 / 删除节点**
  - 切换节点后自动获取并提示当前出口 IP 与归属地
- **分流与系统集成**：
  - 支持全局模式切换（智能策略 / 手动选择 / 直连 / 拦截）
  - 支持自定义域名分流规则（代理 / 直连 / 拦截）
  - 支持局域网 HTTP 代理开关（`7890` 端口）
  - 支持系统下拉控制中心快捷磁贴（Quick Settings Tile）
- **轻量原生构建**：无 Gradle 依赖，纯 Java + `aapt2` / `javac` / `d8` / `apksigner` 构建。

## 构建

需要本机已配置 JDK（11+）与 Android SDK（`platforms` / `build-tools`）：

```bash
python3 build.py
```

构建产物输出至 `dist/GhostPlane-v0.2.1.apk`（首次构建会自动在 `private/` 下生成本地签名证书，该目录已在 `.gitignore` 中忽略）。

## 运行环境要求

- 已获取 Root 权限的 Android 设备（推荐 **KernelSU**，兼容 Magisk / APatch）
- 内核支持 eBPF（`CONFIG_BPF`, `CONFIG_BPF_SYSCALL`, `/sys/fs/bpf` 已挂载）

## 引用与致谢

本项目基于以下开源项目构建，感谢原作者们的贡献：

- **[Wcoom/honk](https://github.com/Wcoom/honk)** — 核心 eBPF 透明代理内核及 Clash API 支持
- **[Wcoom/honk-rules-dat](https://github.com/Wcoom/honk-rules-dat)** — 内置与自动更新使用的 `geosite.dat` / `geoip.dat` 规则数据
- **[daeuniverse/dae](https://github.com/daeuniverse/dae)** — eBPF 透明代理架构与 `.dae` 配置语法上游
- **[tiann/KernelSU](https://github.com/tiann/KernelSU)** / **[topjohnwu/Magisk](https://github.com/topjohnwu/Magisk)** — Root 模块化开机守护框架

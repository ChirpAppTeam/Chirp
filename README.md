<div align="center">

<a href="https://chirp.youzifeile.com">
  <img src="Client/apple/macOS/Assets.xcassets/AppIcon.appiconset/icon_256x256.png" alt="Chirp V6 海盐海鸥图标" width="84" height="84">
</a>

# Chirp · V6

**自托管 · 全面后量子端到端加密（PQC E2EE）与可否认性语音房间**

<p>
  <strong>简体中文</strong>
  &nbsp;|&nbsp;
  <a href="docs/README.en.md"><strong>English</strong></a>
</p>

<p>
  <a href="https://github.com/YouZiFeiLe/Chirp/releases"><img src="https://img.shields.io/github/v/release/YouZiFeiLe/Chirp?display_name=tag&style=for-the-badge&color=095EB5&label=Release" alt="Latest Release"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/stargazers"><img src="https://img.shields.io/github/stars/YouZiFeiLe/Chirp?style=for-the-badge&color=1559AC&label=Stars" alt="GitHub Stars"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/commits/main"><img src="https://img.shields.io/github/last-commit/YouZiFeiLe/Chirp?style=for-the-badge&color=086787&label=Last%20Commit" alt="Last Commit"></a>
  <a href="https://hub.docker.com/r/youzifeile/chirp-server"><img src="https://img.shields.io/docker/pulls/youzifeile/chirp-server?style=for-the-badge&logo=docker&logoColor=white&color=2496ED&label=Docker%20Pulls" alt="Docker Pulls"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/issues"><img src="https://img.shields.io/github/issues/YouZiFeiLe/Chirp?style=for-the-badge&color=d97706&label=Issues" alt="Open Issues"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-B0233F?style=for-the-badge" alt="AGPL-3.0-only"></a>
</p>

<p>
  <a href="Client/apple/"><img src="https://img.shields.io/badge/macOS_27+-Apple_Silicon-12243B?style=flat-square&logo=apple&logoColor=white" alt="macOS Client"></a>
  <a href="Client/apple/"><img src="https://img.shields.io/badge/iOS_27+-arm64-1E3A5F?style=flat-square&logo=apple&logoColor=white" alt="iOS Client"></a>
  <a href="Client/android/"><img src="https://img.shields.io/badge/Android_15+-Jetpack_Compose-165F7A?style=flat-square&logo=android&logoColor=white" alt="Android Client"></a>
  <a href="Client/windows/"><img src="https://img.shields.io/badge/Windows_10_1809%2B_%2F_11-WinUI_3_%2B_Go-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows Client"></a>
  <a href="Client/apple/MLS/native/"><img src="https://img.shields.io/badge/Crypto-ML--KEM--1024_%C2%B7_ML--DSA--87_%C2%B7_OpenMLS_0x0022-095EB5?style=flat-square&logo=rust&logoColor=white" alt="Post-Quantum Rust Core"></a>
  <a href="https://chirp.youzifeile.com"><img src="https://img.shields.io/badge/Docs-chirp.youzifeile.com-10634D?style=flat-square&logo=vitepress&logoColor=white" alt="Documentation"></a>
</p>

<p>
  <a href="deploy/README.md"><strong>🚀 从零部署 V6</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/guide/first-call"><strong>🎙️ 第一次通话</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/reference/e2ee-v6"><strong>🔐 V6 后量子加密</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/reference/deniability"><strong>🎭 可否认性设计</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/reference/security-audit"><strong>🛡️ 安全评估报告</strong></a>
</p>

<picture>
  <source media="(max-width: 600px)" srcset="Client/Branding/chirp-cover-mobile.webp">
  <img src="Client/Branding/chirp-cover.webp" alt="Chirp V6 海盐主题封面，海鸥掠过浪尖，旁边是 macOS 语音房间和 iOS 通话界面" width="1500">
</picture>

<sub>Chirp V6「海盐 Salt v1.0.1」macOS 与 iOS 客户端界面实景</sub>

</div>

---

> **合规与法律声明**
>
> 本项目以技术分享为目的，作者不运营任何公开通信服务、不提供持续技术支持、不获取收入或对价。使用本项目前，请阅读 [`COMPLIANCE.md`](docs/COMPLIANCE.md)，其中包含项目定位、密码学出口管制、GDPR 对接说明及中国法下的使用边界。使用、复制、分发或部署本项目，即表示你已阅读并理解该文件全部内容。

## 👋 开发者的话 & 项目初衷

> 我开发 **Chirp** 的初衷，其实是想替代掉自己一直在使用的 TeamSpeak。
>
> 并不是说 TeamSpeak 不够好——相反，TS 的音质和降噪表现确实非常出色；但它最大的痛点是没有**端到端加密（E2EE）**，而且代码并不开源。于是乎便有了 **Chirp**：我尽全力维持了同样高水准的音质和降噪体验，并在保证加密安全性的前提下，尽可能降低自托管部署难度、打磨日常使用的易用性。
>
> 从 V5 破坏性重构至 **V6**，我把整套传输与端到端加密彻底切换到了 **NIST 标准化后量子密码（ML-KEM-1024 + ML-DSA-87 + OpenMLS `0x0022`）**，加上**每 60 秒全组自动重建 × 每帧二叉树语音棘轮**与**消息来源可否认性设计**，同时换上了全新的**「海盐 Salt v1.0.1」**界面。它不像 Element 那样堆砌大量花哨却沉重的功能，但它足以让你和身边的朋友放心地待在同一个语音房里，不再为「通话安不安全」而烦恼。
>
> 音质与媒体转发由独立部署的 **LiveKit** 负责，同时各端统一接入了深度学习开源降噪算法 **RNNoise**（Windows 端还引入了 **Sonora AEC3 + AGC2** 软件回声消除与增益），我自己实际开黑用下来的音质和降噪效果都很不错。
>
> **还好有 Astra 大人，再加上 AI 的协助，我终于能够凭一己之力把服务端、共享 Rust 后量子核心和全部原生客户端都完整搓了出来。** 如果你在使用中发现了 Bug 或体验不够顺手的地方，烦请随手提一个 [Issue](https://github.com/YouZiFeiLe/Chirp/issues)。疑似安全漏洞请按[安全策略](.github/SECURITY.md)私下报告。
>
> 一个人精力实在有限，哪怕有 AI 协助，独自同时维护一套 Go 后端、Rust 密码学核心和多个平台的原生客户端还是非常吃力。这个项目肯定还有很多不够完美的地方，如果你有任何建议、想法或者优化思路，非常欢迎提出，也十分欢迎直接提交 PR 一起完善它！

本地开发、测试与提交 PR 的步骤见[贡献指南](.github/CONTRIBUTING.md)。

[Apple 客户端隐私政策与联系方式](PRIVACY.md) · [官方 Apple 客户端分发说明](APP_STORE_DISTRIBUTION.md)

---

## 🔐 E2EE 与后量子隧道

Alice 和 Bob 加入同一房间后，两人的设备通过 OpenMLS `0x0022` 分别派生聊天和语音密钥。**Chirp 服务端和 LiveKit 都不持有这些密钥。**

![Alice 和 Bob 的设备各自与 Chirp 服务端建立后量子隧道，传输信令和聊天密文。加密语音帧单独经 LiveKit 转发。](Client/Branding/chirp-encryption.svg)

- **聊天与信令（青色）**　每台设备通过 `WSS /v6/tunnel` 与 Chirp 服务端建立独立的后量子 TLS 1.3 隧道。服务端能读取房间信令，但 Alice 的消息从一条隧道转入另一条时仍是密文，只有到达 Bob 的设备后才解密。
- **实时语音（金色）**　Alice 的设备用独立的 AES-256-GCM 密钥加密每一帧 Opus 音频。语音帧不经过上述隧道，由 LiveKit 通过 WebRTC（`7882/UDP`）转发给 Bob 的设备解密和播放。

---

## ✨ V6 核心技术特性

| 能力维度 | V6 实现说明 | 深入文档 |
| :--- | :--- | :--- |
| **全链路原生后量子密码** | 外层 WebSocket `/v6/tunnel` 内嵌自建 **ML-KEM-1024 + ML-DSA-87 + AES-256-GCM TLS 1.3** 隧道与确定性 CBOR；站点离线根、COSE_Sign1 设备证书链（≤8 层）、四包承诺 PQ-SAS、房间内 `pqKK` 与 **OpenMLS `0x0022`** 均无经典算法降级 | [后量子隧道](https://chirp.youzifeile.com/reference/architecture) · [站点 PKI](https://chirp.youzifeile.com/reference/identity-and-pki) |
| **60 秒重建 × 逐帧语音棘轮** | 即使房间成员不变，每 **60 秒**自动创建全新 OpenMLS 组（120 秒硬截止、减员 0ms 立即截止）；单轮内每位发言者使用 **65,536 槽 16 层二叉树**每帧消耗独立 AES-256-GCM 叶钥并即刻清零，兼顾 32 槽 / 500 ms 乱序容忍与 37B `audio_boxes` 静音清理 | [V6 后量子 E2EE](https://chirp.youzifeile.com/reference/e2ee-v6) |
| **密码学消息来源可否认性** | 长期 ML-DSA-87 私钥从不签发聊天、语音、登录或管理确认；每轮 OpenMLS 叶钥临时生成且无长期绑定证书；群聊采用基于 `pqKK` 的**逐接收人对称 HMAC-SHA384**，内置 3 人边界测试与 **10 人离线可否认性模拟**（`TestRoomDeniabilitySimulation`） | [可否认性设计](https://chirp.youzifeile.com/reference/deniability) |
| **极小公网暴露与原生治理** | 彻底移除 Passkeys、独立 `authorization.db` 与公网 Web 管理台（外层 `/rtc`、`/admin` 固定返回 `404`）；单库 SQLite **`schema 101`**、`scratch` 非特权只读容器、`logging: { driver: none }` + 7 日 JSONL 日志；所有治理收归应用内 **428 二次确认空间管理** | [应用内空间管理](https://chirp.youzifeile.com/hosting/admin-console) · [安全评估](https://chirp.youzifeile.com/reference/security-audit) |
| **多端原生 + 海盐 Salt 设计** | Apple（iOS / iPadOS / macOS `27+`）、Android（`15+` Jetpack Compose M3）、Windows（Win10 `1809+` / Win11 `x64`，`.NET 11` WinUI 3 + Go IPC）共用同一份 Rust `1.100.1` 核心（`CHIRP_FRAME_ABI = 2`）与海盐视觉语言 | [海盐设计与共享内核](https://chirp.youzifeile.com/clients/shared-and-design) |

---

## 🚀 V6 快速部署与兼容性

> [!CAUTION]
> **V5 / Schema 100 无就地升级路径**：V6 采用全新的单库 SQLite `schema 101` 与 Format v2 备份（`.chirpkey` / `.chirproot`）。请保留并隔离原有 V5 数据，在全新目录、新卷与独立站点地址上部署 V6，所有成员需使用 V6 客户端重新注册并核验设备。

### 服务端部署（Linux x86_64 · Docker Compose）

对外仅需开放 **`443/TCP`**（HTTPS / WSS `/v6/tunnel` / 1 MiB 附件分块，HTTP-01 另开 `80/TCP`）与双向 **`7882/UDP`**（LiveKit 加密语音直连）。

- **预构建镜像快速部署（推荐）**：配置根目录 [`compose.yaml`](compose.yaml) 配套 `.env` 后执行：
  ```sh
  sh deploy/start.sh
  ```
- **从源码构建部署**：使用 [`deploy/compose.yaml`](deploy/compose.yaml) 并在 `deploy/` 目录执行 `sh start.sh`（或按手工手册挂载离线介质运行 `chirp init`）。
- **首次建站必做**：空站点自动初始化后，请**立即下载、核对 SHA-256 并分开离线保存** `root-backup/server-root.chirproot` 与 `root-backup/root-password.txt`，随后**删除服务器上的 `root-backup/`**。
- **引导首位管理员**：运行 `docker compose exec app chirp invite` 获取连接码 → 客户端注册并校验 `.chirpkey` → 主机执行 `docker compose exec app chirp admin bootstrap --request <64位申请编号>` 核对 96 位指纹批准 → 回原设备激活进入「空间管理」。详见 [V6 部署指南](deploy/README.md) 与 [在线部署手册](https://chirp.youzifeile.com/hosting/)。

### 各平台 V6 客户端状态

| 平台 | 运行要求 | 核心实现 | 当前状态 |
| :--- | :--- | :--- | :--- |
| **Apple**（[`Client/apple/`](Client/apple/)） | iOS / iPadOS / macOS `27.0+`（Mac 面向 Apple Silicon） | Swift 6 + 5 份 LiveKit `2.21.0` 补丁 + `ChirpVoiceReceiver.mm` + RNNoise `0.2` | V6 参考实现，已完成宿主与双端联调 |
| **Android**（[`Client/android/`](Client/android/)） | Android `15+`（API `35–37`，`arm64-v8a` / `x86_64`） | Jetpack Compose M3 + `libchirp_mls.so` + LiveKit `2.31.0` 补丁 + Core-Telecom | 已接入 V6 并通过 API 35/37 模拟器与联调，真机音频/蓝牙持续实测 |
| **Windows**（[`Client/windows/`](Client/windows/)） | Windows 10 `1809 (17763)+`（含 LTSC 2019）/ Win11 `x64` | `.NET 11` WinUI 3 + `Chirp.Protocol.exe` + `chirp_mls_native.dll` + Sonora AEC3/AGC2 + Inno Setup 7 | 已接入 V6 并通过 Win11 自动化测试，LTSC 2019 与硬件实测持续完善 |

---

## 📚 官方知识库（80 篇双语文档 · 17 个交互式组件）

完整的成员教程、Docker 自托管运维、在线证书离线轮换、V6 后量子密码公式、可否认性验证实验、`.chirpkey` / `.chirplog` 规范、83 项客户端错误码检索与源码构建指南均收录在独立文档站：

- 📖 **中文知识库**：**[https://chirp.youzifeile.com](https://chirp.youzifeile.com)**
- 📖 **English Docs**：**[https://chirp.youzifeile.com/en/](https://chirp.youzifeile.com/en/)**

| 想做什么？ | 推荐直达页面 |
| :--- | :--- |
| 🎙️ **加入朋友的 V6 服务器** | [第一次通话](https://chirp.youzifeile.com/guide/first-call) · [客户端安装与平台](https://chirp.youzifeile.com/guide/clients) · [设备配对与身份恢复](https://chirp.youzifeile.com/guide/devices) |
| 🖥️ **在自己的服务器部署与运维** | [从零部署 V6](https://chirp.youzifeile.com/hosting/) · [应用内空间管理](https://chirp.youzifeile.com/hosting/admin-console) · [升级、换证与灾备恢复](https://chirp.youzifeile.com/hosting/maintenance) · [故障排查](https://chirp.youzifeile.com/hosting/troubleshooting) |
| 🔐 **审阅后量子加密与可否认性** | [V6 后量子端到端加密](https://chirp.youzifeile.com/reference/e2ee-v6) · [可否认性设计](https://chirp.youzifeile.com/reference/deniability) · [系统架构与后量子隧道](https://chirp.youzifeile.com/reference/architecture) · [安全扫描与加密链路评估](https://chirp.youzifeile.com/reference/security-audit) |
| 🛠️ **从源码构建或参与开发** | [服务端构建与协议回归](https://chirp.youzifeile.com/development/building) · [各平台客户端构建](https://chirp.youzifeile.com/development/clients) · [V6 接口与原生 ABI](https://chirp.youzifeile.com/reference/api) · [V6 更新日志](https://chirp.youzifeile.com/changelog/2026-12-13-v6) |

---

## 合规与法律声明

本项目的完整合规声明见 [`COMPLIANCE.md`](docs/COMPLIANCE.md)，包括：

- 项目定位与边界：作者不运营公开服务、不提供持续支持、不获取收入；
- 密码学与出口管制立场；
- 数据保护设计（GDPR 第 25 条对接）说明；
- 中国法律框架下的商用密码定位、不提供后续介入承诺及禁止性使用条款；
- 一般免责声明。

该文件与 [`LICENSE`](./LICENSE) 一并构成使用本项目时应阅读的法律文本。

## 📈 仓库动态与开源协议

<div align="center">

<a href="https://star-history.com/#YouZiFeiLe/Chirp&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=YouZiFeiLe/Chirp&type=Date&theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=YouZiFeiLe/Chirp&type=Date" />
    <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=YouZiFeiLe/Chirp&type=Date" width="680" />
  </picture>
</a>

</div>

<p align="center">
  Chirp 的原创内容采用 <a href="LICENSE"><strong>GNU Affero General Public License v3.0（AGPL-3.0-only）</strong></a> 开源许可。<br>
  如果这个项目对你和朋友有帮助，欢迎点亮右上角的 ⭐ Star！
</p>

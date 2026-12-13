<div align="center">

<a href="https://chirp.youzifeile.com">
  <img src="internal/webui/icon.svg" alt="Chirp Logo" width="76" height="76">
</a>

# Chirp

**自托管 · 端到端加密语音房间**



<p>
  <strong>简体中文</strong>
  &nbsp;|&nbsp;
  <a href="docs/README.en.md"><strong>English</strong></a>
</p>

<p>
  <a href="https://github.com/YouZiFeiLe/Chirp/releases"><img src="https://img.shields.io/github/v/release/YouZiFeiLe/Chirp?display_name=tag&style=for-the-badge&color=246448&label=Release" alt="Latest Release"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/stargazers"><img src="https://img.shields.io/github/stars/YouZiFeiLe/Chirp?style=for-the-badge&color=2b7a58&label=Stars" alt="GitHub Stars"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/commits/main"><img src="https://img.shields.io/github/last-commit/YouZiFeiLe/Chirp?style=for-the-badge&color=358f69&label=Last%20Commit" alt="Last Commit"></a>
  <a href="https://hub.docker.com/r/youzifeile/chirp-server"><img src="https://img.shields.io/docker/pulls/youzifeile/chirp-server?style=for-the-badge&logo=docker&logoColor=white&color=2496ED&label=Docker%20Pulls" alt="Docker Pulls"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/issues"><img src="https://img.shields.io/github/issues/YouZiFeiLe/Chirp?style=for-the-badge&color=d97706&label=Issues" alt="Open Issues"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-c2410c?style=for-the-badge" alt="AGPL-3.0-only"></a>
</p>

<p>
  <a href="Client/apple/"><img src="https://img.shields.io/badge/macOS_27+-Apple_Silicon-111827?style=flat-square&logo=apple&logoColor=white" alt="macOS Client"></a>
  <a href="Client/apple/"><img src="https://img.shields.io/badge/iOS_27+-arm64-1f2937?style=flat-square&logo=apple&logoColor=white" alt="iOS Client"></a>
  <a href="Client/android/"><img src="https://img.shields.io/badge/Android_15+-Jetpack_Compose-166534?style=flat-square&logo=android&logoColor=white" alt="Android Client"></a>
  <a href="Client/windows/"><img src="https://img.shields.io/badge/Windows_11_24H2+-WinUI_3_%2B_Go-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows Client"></a>
  <a href="Client/apple/MLS/native/"><img src="https://img.shields.io/badge/Crypto-Rust_OpenMLS_%2B_vodozemac-9a3412?style=flat-square&logo=rust&logoColor=white" alt="Rust OpenMLS Core"></a>
  <a href="https://chirp.youzifeile.com"><img src="https://img.shields.io/badge/Docs-chirp.youzifeile.com-246448?style=flat-square&logo=vitepress&logoColor=white" alt="Documentation"></a>
</p>

<p>
  <a href="deploy/README.md"><strong>🚀 从零部署服务端</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/guide/first-call"><strong>🎙️ 第一次通话</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/clients/shared-and-design"><strong>📱 四端架构介绍</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/reference/architecture"><strong>🧱 系统架构</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/reference/security-audit"><strong>🛡️ 安全评估报告</strong></a>
</p>

<picture>
  <source media="(max-width: 600px)" srcset="Client/Branding/chirp-cover-mobile.webp">
  <img src="Client/Branding/chirp-cover.webp" alt="Chirp 的 macOS 语音房间和 iOS 好友页" width="1500">
</picture>

<sub>封面为 Apple 客户端离线设计预览示例</sub>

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
> 它不像 Element 那样堆砌大量花哨却沉重的功能，但它足以让你和身边的朋友放心地待在同一个语音房里，不再为「通话安不安全」而烦恼。
>
> 音质与媒体转发由独立部署的 **LiveKit** 负责，同时我还为各个端统一接入了深度学习开源降噪算法 **RNNoise**，我自己实际开黑用下来的音质和降噪效果都很不错。
>
> **还好有 Astra 大人，再加上 AI 的协助，我终于能够凭一己之力把服务端和全部 4 个平台的原生客户端都完整搓了出来。** 每个客户端的功能细节和界面我都人工复查过很多次，日常开黑已经基本稳当——如果还是发现了普通 Bug 或体验不够顺手的地方，烦请随手提一个 [Issue](https://github.com/YouZiFeiLe/Chirp/issues)。疑似安全漏洞请按[安全策略](.github/SECURITY.md)私下报告。
>
> 现在无论你和朋友用 macOS、iOS、Android 还是 Windows，都可以直接进入同一间语音房实时通话、发送临时文字消息或安全分享文件（虽然我不太推荐使用这个来分享大文件……😂）。
>
> 不过一个人精力实在有限，哪怕有 AI 协助，独自同时维护一套 Go 后端和四个平台的原生客户端还是非常吃力。这个项目肯定还有很多不够完美的地方，如果你有任何建议、想法或者优化思路，非常欢迎提出，也十分欢迎直接提交 PR 一起完善它！

本地开发、测试与提交 PR 的步骤见[贡献指南](.github/CONTRIBUTING.md)。

---

## V6 客户端与部署

[Apple 工程](Client/apple/Chirp.xcodeproj)支持 iOS 27 和 Apple Silicon 上的 macOS 27 及以上版本。通过已核验的服务器邀请加入。语音使用 UDP 7882，HTTPS 入口提供发现清单、V6 隧道和附件密文块传输。

使用匹配的 V6 镜像和[根目录配置](compose.yaml)，也可以[从源码构建](deploy/compose.yaml)。配好域名和媒体地址后，成品镜像在仓库根目录运行 `sh deploy/start.sh`，源码部署在 `deploy/` 运行 `sh start.sh`。脚本自动初始化空站并启动服务。请立即取回 `root-backup/` 中的根备份和随机口令，分开保管并删除服务器副本。详见 [V6 部署指南](deploy/README.md)。

上文作者关于四端互通的介绍和下方 V5 资料对应之前的版本。仓库保留 Android 与 Windows 源码供参考。

## 📚 知识库与 V5 参考资料

项目的部署运维、多端架构详解、V5 端到端加密协议规范、`.chirpkey` / `.chirplog` 文件格式、安全扫描报告以及编译测试指南均已整理在独立知识库站点中：

- 📖 **中文知识库**：**[https://chirp.youzifeile.com](https://chirp.youzifeile.com)**
- 📖 **English Docs**：**[https://chirp.youzifeile.com/en/](https://chirp.youzifeile.com/en/)**

| 想做什么？ | 推荐直达页面 |
| :--- | :--- |
| 🎙️ **加入朋友的服务器开黑** | [第一次通话](https://chirp.youzifeile.com/guide/first-call) · [选择和安装客户端](https://chirp.youzifeile.com/guide/clients) · [设备备份与恢复](https://chirp.youzifeile.com/guide/devices) |
| 🖥️ **在自己的服务器上搭建 Chirp** | [从零部署](https://chirp.youzifeile.com/hosting/) · [管理台指南](https://chirp.youzifeile.com/hosting/admin-console) · [故障排查](https://chirp.youzifeile.com/hosting/troubleshooting) |
| 🔐 **审计安全架构与四端实现** | [系统架构](https://chirp.youzifeile.com/reference/architecture) · [安全扫描与加密链路评估报告](https://chirp.youzifeile.com/reference/security-audit) · [Chirp V5 协议](https://chirp.youzifeile.com/reference/e2ee-v5) |
| 🛠️ **从源码构建或二次开发** | [服务端本地构建](https://chirp.youzifeile.com/development/building) · [各平台客户端构建](https://chirp.youzifeile.com/development/clients) · [人工验收清单](https://chirp.youzifeile.com/development/testing) |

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

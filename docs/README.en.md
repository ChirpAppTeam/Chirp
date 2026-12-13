<div align="center">

<a href="https://chirp.youzifeile.com/en/">
  <img src="../internal/webui/icon.svg" alt="Chirp Logo" width="76" height="76">
</a>

# Chirp

**Self-hosted, end-to-end encrypted voice rooms**

**V6 compatibility.** The server in this checkout works with the iOS and macOS clients at 2026.12.8 (build 1). Android and Windows still use V5. Keep your V5 deployment and backups if you need those clients. V6 requires a fresh database, a site-specific key pair and a separate offline root backup. See the [V6 deployment guide](../deploy/README.md) before starting Compose.

<p>
  <a href="../README.md"><strong>简体中文</strong></a>
  &nbsp;|&nbsp;
  <strong>English</strong>
</p>

<p>
  <a href="https://github.com/YouZiFeiLe/Chirp/releases"><img src="https://img.shields.io/github/v/release/YouZiFeiLe/Chirp?display_name=tag&style=for-the-badge&color=246448&label=Release" alt="Latest Release"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/stargazers"><img src="https://img.shields.io/github/stars/YouZiFeiLe/Chirp?style=for-the-badge&color=2b7a58&label=Stars" alt="GitHub Stars"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/commits/main"><img src="https://img.shields.io/github/last-commit/YouZiFeiLe/Chirp?style=for-the-badge&color=358f69&label=Last%20Commit" alt="Last Commit"></a>
  <a href="https://hub.docker.com/r/youzifeile/chirp-server"><img src="https://img.shields.io/docker/pulls/youzifeile/chirp-server?style=for-the-badge&logo=docker&logoColor=white&color=2496ED&label=Docker%20Pulls" alt="Docker Pulls"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/issues"><img src="https://img.shields.io/github/issues/YouZiFeiLe/Chirp?style=for-the-badge&color=d97706&label=Issues" alt="Open Issues"></a>
  <a href="../LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-c2410c?style=for-the-badge" alt="AGPL-3.0-only"></a>
</p>

<p>
  <a href="../Client/apple/"><img src="https://img.shields.io/badge/macOS_27+-Apple_Silicon-111827?style=flat-square&logo=apple&logoColor=white" alt="macOS Client"></a>
  <a href="../Client/apple/"><img src="https://img.shields.io/badge/iOS_27+-arm64-1f2937?style=flat-square&logo=apple&logoColor=white" alt="iOS Client"></a>
  <a href="../Client/android/"><img src="https://img.shields.io/badge/Android_15+-Jetpack_Compose-166534?style=flat-square&logo=android&logoColor=white" alt="Android Client"></a>
  <a href="../Client/windows/"><img src="https://img.shields.io/badge/Windows_11_24H2+-WinUI_3_%2B_Go-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows Client"></a>
  <a href="../Client/apple/MLS/native/"><img src="https://img.shields.io/badge/Crypto-Rust_OpenMLS_%2B_vodozemac-9a3412?style=flat-square&logo=rust&logoColor=white" alt="Rust OpenMLS Core"></a>
  <a href="https://chirp.youzifeile.com/en/"><img src="https://img.shields.io/badge/Docs-chirp.youzifeile.com-246448?style=flat-square&logo=vitepress&logoColor=white" alt="Documentation"></a>
</p>

<p>
  <a href="../deploy/README.md"><strong>🚀 Self-Host Server</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/guide/first-call"><strong>🎙️ Your First Call</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/clients/shared-and-design"><strong>📱 4-Client Architecture</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/reference/architecture"><strong>🧱 System Architecture</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/reference/security-audit"><strong>🛡️ Security Review</strong></a>
</p>

<picture>
  <source media="(max-width: 600px)" srcset="../Client/Branding/chirp-cover-mobile.webp">
  <img src="../Client/Branding/chirp-cover.webp" alt="Chirp macOS voice room and iOS friends views" width="1500">
</picture>

<sub>Cover shows an offline design preview of the Apple clients</sub>

</div>

---

> **Compliance & Legal Notice**
>
> This project is released for technical sharing. The author does not operate any public communication service, does not provide ongoing technical support, and receives no revenue or consideration. Before using this project, please read [`COMPLIANCE.md`](./COMPLIANCE.md), which sets out the project's positioning, cryptography export-control posture, GDPR alignment, and use boundaries under PRC law. By using, copying, distributing, or deploying this project, you acknowledge that you have read and understood that document in its entirety.

## 👋 A Note from the Author & Why Chirp Exists

> I originally started building **Chirp** to replace the TeamSpeak setup I was using with friends.
>
> Not because TeamSpeak wasn't good—its audio quality and noise suppression really are great—but its biggest pain points were **no end-to-end encryption (E2EE)** and **closed source**. That's how **Chirp** was born: I kept the high bar for voice clarity and noise cancellation while lowering self-hosting friction and making everyday use as straightforward as possible without compromising security.
>
> Unlike Element, Chirp doesn't try to pack in dozens of flashy, heavyweight features. Instead, it gives you and your friends one focused place where you never have to worry about whether your voice calls are actually private.
>
> Audio transport runs over a self-hosted **LiveKit** SFU paired with **RNNoise** neural noise suppression across every client—in real daily calls with friends, the clarity and background cleanup feel genuinely great.
>
> **Huge thanks to Astra—and AI assistance—for making it possible for one solo developer to build the entire backend alongside all 4 native platform clients.** I've manually reviewed every single client screen and feature many times over, so everything should be solid—and if you do spot a rough edge or a non-security bug, please open an [Issue](https://github.com/YouZiFeiLe/Chirp/issues)! If you suspect a vulnerability, please follow the [security policy](../.github/SECURITY.md#english) to report it privately.
>
> Whether your friends are on macOS, iOS, Android, or Windows, everyone joins the same encrypted rooms for live voice chat, ephemeral text messages, and secure file sharing (though personally I still wouldn't recommend using this as your main file-sharing drive… 😅).
>
> One person's time and energy only go so far—even with AI helping out, solo-maintaining one Go backend plus four native client apps is still a heavy lift. There is plenty of room to polish, so suggestions, ideas, and pull requests are all warmly welcome!

For local development, testing and pull requests, see the [contributing guide](CONTRIBUTING.en.md).

---

## V6 clients and deployment

Build the Apple apps from [Chirp.xcodeproj](../Client/apple/Chirp.xcodeproj) for iOS 27 or macOS 27 on Apple Silicon. Join with a verified server invitation. Voice uses UDP 7882. The HTTPS endpoint carries discovery, the V6 tunnel and encrypted attachment chunks.

Use the [published image configuration](../compose.yaml) with a matching V6 image, or [build from source](../deploy/compose.yaml). After configuring the public origin and media address, run `sh deploy/start.sh` at the repository root for the published image or `sh start.sh` inside `deploy/` for a source build. The launcher initializes an empty site once and starts Compose. Immediately retrieve `root-backup/server-root.chirproot` and `root-backup/root-password.txt`. Verify the copies, keep the encrypted backup offline, store the password separately and remove both server copies. See the [deployment guide](../deploy/README.md) for manual initialization, administrator enrollment and key rotation.

The author's cross-platform notes and the V5 resources below describe the previous release. The Android and Windows sources remain in the repository for reference.

## 📚 Documentation and V5 references

Deployment guides, per-platform client architecture, the V5 E2EE protocol spec, `.chirpkey` / `.chirplog` formats, security review notes, and build instructions all live on the documentation portal:

- 📖 **English Docs**: **[https://chirp.youzifeile.com/en/](https://chirp.youzifeile.com/en/)**
- 📖 **中文文档**: **[https://chirp.youzifeile.com](https://chirp.youzifeile.com)**

| Looking to… | Recommended Starting Points |
| :--- | :--- |
| 🎙️ **Join a friend's server** | [First Call](https://chirp.youzifeile.com/en/guide/first-call) · [Installing Clients](https://chirp.youzifeile.com/en/guide/clients) · [Devices & Recovery](https://chirp.youzifeile.com/en/guide/devices) |
| 🖥️ **Self-host your own instance** | [Getting Started](https://chirp.youzifeile.com/en/hosting/) · [Admin Console Guide](https://chirp.youzifeile.com/en/hosting/admin-console) · [Troubleshooting](https://chirp.youzifeile.com/en/hosting/troubleshooting) |
| 🔐 **Audit E2EE & client internals** | [System Architecture](https://chirp.youzifeile.com/en/reference/architecture) · [Security Audit & E2EE Review](https://chirp.youzifeile.com/en/reference/security-audit) · [V5 Protocol](https://chirp.youzifeile.com/en/reference/e2ee-v5) |
| 🛠️ **Build from source & test** | [Server Build & Testing](https://chirp.youzifeile.com/en/development/building) · [Native Client Builds](https://chirp.youzifeile.com/en/development/clients) · [Manual QA Checklist](https://chirp.youzifeile.com/en/development/testing) |

---

## Compliance & Legal Notice

The complete compliance statement for this project is set out in [`COMPLIANCE.md`](./COMPLIANCE.md), covering:

- Project positioning and boundary: the author does not operate a public service, provide ongoing support, or receive revenue;
- Cryptography and export-control posture;
- Data protection by design (GDPR Article 25 alignment);
- Commercial cryptography status under PRC law, no-subsequent-involvement commitment, and prohibited uses;
- General disclaimer.

That document, together with [`LICENSE`](../LICENSE), forms the legal texts that should be read when using this project.

## 📈 Repository Activity & License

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
  Original work in Chirp is licensed under the <a href="../LICENSE"><strong>GNU Affero General Public License v3.0 (AGPL-3.0-only)</strong></a>.<br>
  If Chirp helps you and your friends talk securely, consider leaving a ⭐ Star!
</p>

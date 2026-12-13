<div align="center">

<a href="https://chirp.youzifeile.com/en/">
  <img src="../Client/apple/macOS/Assets.xcassets/AppIcon.appiconset/icon_256x256.png" alt="Chirp V6 Sea-Salt Seagull Logo" width="84" height="84">
</a>

# Chirp · V6

**Self-hosted, full post-quantum end-to-end encrypted (PQC E2EE) & deniable voice rooms**

<p>
  <a href="../README.md"><strong>简体中文</strong></a>
  &nbsp;|&nbsp;
  <strong>English</strong>
</p>

<p>
  <a href="https://github.com/YouZiFeiLe/Chirp/releases"><img src="https://img.shields.io/github/v/release/YouZiFeiLe/Chirp?display_name=tag&style=for-the-badge&color=095EB5&label=Release" alt="Latest Release"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/stargazers"><img src="https://img.shields.io/github/stars/YouZiFeiLe/Chirp?style=for-the-badge&color=1559AC&label=Stars" alt="GitHub Stars"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/commits/main"><img src="https://img.shields.io/github/last-commit/YouZiFeiLe/Chirp?style=for-the-badge&color=086787&label=Last%20Commit" alt="Last Commit"></a>
  <a href="https://hub.docker.com/r/youzifeile/chirp-server"><img src="https://img.shields.io/docker/pulls/youzifeile/chirp-server?style=for-the-badge&logo=docker&logoColor=white&color=2496ED&label=Docker%20Pulls" alt="Docker Pulls"></a>
  <a href="https://github.com/YouZiFeiLe/Chirp/issues"><img src="https://img.shields.io/github/issues/YouZiFeiLe/Chirp?style=for-the-badge&color=d97706&label=Issues" alt="Open Issues"></a>
  <a href="../LICENSE"><img src="https://img.shields.io/badge/License-AGPL--3.0--only-B0233F?style=for-the-badge" alt="AGPL-3.0-only"></a>
</p>

<p>
  <a href="../Client/apple/"><img src="https://img.shields.io/badge/macOS_27+-Apple_Silicon-12243B?style=flat-square&logo=apple&logoColor=white" alt="macOS Client"></a>
  <a href="../Client/apple/"><img src="https://img.shields.io/badge/iOS_27+-arm64-1E3A5F?style=flat-square&logo=apple&logoColor=white" alt="iOS Client"></a>
  <a href="../Client/android/"><img src="https://img.shields.io/badge/Android_15+-Jetpack_Compose-165F7A?style=flat-square&logo=android&logoColor=white" alt="Android Client"></a>
  <a href="../Client/windows/"><img src="https://img.shields.io/badge/Windows_10_1809%2B_%2F_11-WinUI_3_%2B_Go-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows Client"></a>
  <a href="../Client/apple/MLS/native/"><img src="https://img.shields.io/badge/Crypto-ML--KEM--1024_%C2%B7_ML--DSA--87_%C2%B7_OpenMLS_0x0022-095EB5?style=flat-square&logo=rust&logoColor=white" alt="Post-Quantum Rust Core"></a>
  <a href="https://chirp.youzifeile.com/en/"><img src="https://img.shields.io/badge/Docs-chirp.youzifeile.com-10634D?style=flat-square&logo=vitepress&logoColor=white" alt="Documentation"></a>
</p>

<p>
  <a href="../deploy/README.md"><strong>🚀 Self-Host V6</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/guide/first-call"><strong>🎙️ First Call</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/reference/e2ee-v6"><strong>🔐 V6 Post-Quantum E2EE</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/reference/deniability"><strong>🎭 Deniability Design</strong></a>
  &nbsp;·&nbsp;
  <a href="https://chirp.youzifeile.com/en/reference/security-audit"><strong>🛡️ Security Review</strong></a>
</p>

<picture>
  <source media="(max-width: 600px)" srcset="../Client/Branding/chirp-cover-mobile.webp">
  <img src="../Client/Branding/chirp-cover.webp" alt="Chirp V6 Salt cover with a gull above the waves, a macOS voice room and an iOS call" width="1500">
</picture>

<sub>Chirp V6 "Salt v1.0.1" native macOS & iOS interfaces</sub>

</div>

---

> **Compliance & Legal Notice**
>
> This project is released for technical sharing. The author does not operate any public communication service, does not provide ongoing technical support, and receives no revenue or consideration. Before using this project, please read [`COMPLIANCE.md`](./COMPLIANCE.md), which sets out the project's positioning, cryptography export-control posture, GDPR alignment, and use boundaries under PRC law. By using, copying, distributing, or deploying this project, you acknowledge that you have read and understood that document in its entirety.

## 👋 A Note from the Author & Why Chirp Exists

> I originally started building **Chirp** to replace the TeamSpeak setup I was using with friends.
>
> Not because TeamSpeak wasn't good—its audio quality and noise suppression really are great—but its biggest pain points were **no end-to-end encryption (E2EE)** and **closed source**. That's how **Chirp** was born: I tried my best to keep the same crisp audio quality and noise suppression while making self-hosting approachable and day-to-day calls effortless.
>
> With the breaking overhaul to **V6**, the entire transport and E2EE stack has moved onto **NIST-standardized post-quantum primitives (ML-KEM-1024 + ML-DSA-87 + OpenMLS `0x0022`)**, adding **60-second automatic group rebuilds × a per-frame binary-tree voice ratchet**, deliberate **message-source cryptographic deniability**, and the fresh **Salt (`v1.0.1`)** visual design. It doesn't try to copy Element's sprawling feature surface, yet it gives close friends a room where you never have to wonder whether your conversation is private.
>
> Voice media routing is handled by a self-hosted **LiveKit** SFU, paired with **RNNoise** across every client (plus **Sonora AEC3 + AGC2** software echo cancellation and adaptive gain on Windows).
>
> **With huge thanks to Astra and help from AI, I managed to build the Go backend, shared Rust post-quantum core, and native clients solo.** If you spot a bug or rough edge, feel free to open an [Issue](https://github.com/YouZiFeiLe/Chirp/issues). For suspected security vulnerabilities, please follow the [security policy](../.github/SECURITY.md#english) to report privately.
>
> Solo-maintaining a Go server, a Rust cryptographic core, and multiple native platforms is still a heavy lift—suggestions, ideas, and pull requests are all warmly welcome!

For local development, testing, and pull requests, see the [contributing guide](CONTRIBUTING.en.md).

---

## 🔐 E2EE and Post-Quantum Tunnels

When Alice and Bob join the same room, their devices use OpenMLS `0x0022` to derive separate keys for chat and voice. **Neither the Chirp server nor LiveKit receives these keys.**

![Alice and Bob each have a post-quantum tunnel to the Chirp server for signaling and encrypted messages. LiveKit forwards encrypted voice frames over a separate connection.](../Client/Branding/chirp-encryption.svg)

- **Chat and signaling (teal)** — Each device opens its own post-quantum TLS 1.3 tunnel to Chirp over `WSS /v6/tunnel`. The server can read room signaling. Alice’s message stays encrypted as it crosses between tunnels until Bob’s device decrypts it.
- **Voice (gold)** — Alice’s device encrypts each Opus frame with a fresh AES-256-GCM key. LiveKit forwards the frames over WebRTC (`7882/UDP`), outside the tunnels. Bob’s device decrypts and plays them.

---

## ✨ V6 Technical Highlights

| Pillar | V6 Architecture | Deep Dive |
| :--- | :--- | :--- |
| **Full-Stack Post-Quantum Crypto** | Inner self-built **ML-KEM-1024 + ML-DSA-87 + AES-256-GCM TLS 1.3** tunnel + HTTP/2 + deterministic CBOR over WSS `/v6/tunnel`; offline site root, COSE_Sign1 device chains (`≤ 8`), 4-packet PQ-SAS, pairwise `pqKK`, and **OpenMLS `0x0022`** with zero classical fallback | [PQ Tunnel](https://chirp.youzifeile.com/en/reference/architecture) · [Site PKI](https://chirp.youzifeile.com/en/reference/identity-and-pki) |
| **60s Rekey × Per-Frame Voice Tree** | Fresh OpenMLS group every **60 seconds** even on static rosters (`120s` hard cutoff, `0ms` cutoff on leave/revoke); per-speaker **65,536-slot binary tree** consumes and zeroizes a unique AES-256-GCM leaf key per Opus frame with a 32-slot / 500ms OOO window and 37B `audio_boxes` silent pruning | [V6 Post-Quantum E2EE](https://chirp.youzifeile.com/en/reference/e2ee-v6) |
| **Message-Source Deniability** | Long-term ML-DSA-87 never signs chats, voice, logins, or admin confirmations; per-round ephemeral OpenMLS leaf keys carry no long-term cert; chat uses pairwise symmetric HMAC-SHA384 verified by 3-member & **10-member offline deniability suites** (`TestRoomDeniabilitySimulation`) | [Cryptographic Deniability](https://chirp.youzifeile.com/en/reference/deniability) |
| **Minimal Surface & Native Admin** | Removes Passkeys, separate `authorization.db`, and public web admin (`/rtc` and `/admin` return `404`); single SQLite **`schema 101`**, shell-less `scratch` container (`65532:65532`, `read_only`), `logging: { driver: none }` + 7-day daily JSONL, and in-app **428 two-step Space Management** | [Space Management](https://chirp.youzifeile.com/en/hosting/admin-console) · [Security Audit](https://chirp.youzifeile.com/en/reference/security-audit) |
| **Native Clients + Salt v1.0.1** | Apple (iOS / iPadOS / macOS `27+`), Android (`15+` Jetpack Compose M3), and Windows (Win10 `1809+` / Win11 `x64`, `.NET 11` WinUI 3 + Go IPC) share one Rust `1.100.1` core (`CHIRP_FRAME_ABI = 2`) and the Salt visual system | [Salt Design & Shared Core](https://chirp.youzifeile.com/en/clients/shared-and-design) |

---

## 🚀 Quick V6 Deployment & Compatibility

> [!CAUTION]
> **No In-Place Upgrade from V5 or Schema 100**: V6 introduces single-DB SQLite `schema 101` and Format v2 backups (`.chirpkey` / `.chirproot`). Keep existing V5 deployments archived separately, deploy V6 in a fresh directory and origin, and re-register/re-verify with V6 clients.

### Server Deployment (Linux x86_64 · Docker Compose)

Only **`443/TCP`** (HTTPS / WSS `/v6/tunnel` / 1 MiB attachment chunks, plus `80/TCP` if using HTTP-01) and bidirectional **`7882/UDP`** (direct LiveKit encrypted voice) need to be publicly reachable.

- **Prebuilt Image (Recommended)**: Configure `.env` alongside root [`compose.yaml`](../compose.yaml), then run:
  ```sh
  sh deploy/start.sh
  ```
- **Source Build**: Use [`deploy/compose.yaml`](../deploy/compose.yaml) and run `sh start.sh` inside `deploy/` (or run manual `chirp init` directly against offline removable media).
- **Mandatory First-Run Handoff**: After empty-site auto-initialization, **immediately download, SHA-256 verify, and store separately offline** `root-backup/server-root.chirproot` and `root-backup/root-password.txt`, then **delete `root-backup/` from the server**.
- **Bootstrap First Admin**: Run `docker compose exec app chirp invite` → register & read-back verify `.chirpkey` on client → approve once on the host via `docker compose exec app chirp admin bootstrap --request <64-hex>` after checking the 96-hex SHA-384 fingerprint → activate on the original device to enter **Space Management**. See [`deploy/README.md`](../deploy/README.md) and the [Self-Hosting Guide](https://chirp.youzifeile.com/en/hosting/).

### V6 Client Matrix

| Platform | Requirements | Implementation | Status |
| :--- | :--- | :--- | :--- |
| **Apple** ([`Client/apple/`](../Client/apple/)) | iOS / iPadOS / macOS `27.0+` (Apple Silicon on Mac) | Swift 6 + 5 LiveKit `2.21.0` patches + `ChirpVoiceReceiver.mm` + RNNoise `0.2` | Reference V6 implementation; host & cross-device suites passing |
| **Android** ([`Client/android/`](../Client/android/)) | Android `15+` (API `35–37`, `arm64-v8a` / `x86_64`) | Jetpack Compose M3 + `libchirp_mls.so` + LiveKit `2.31.0` patch + Core-Telecom | V6 integrated; verified on API 35/37 emulators, physical audio/BT QA ongoing |
| **Windows** ([`Client/windows/`](../Client/windows/)) | Windows 10 `1809 (17763)+` (incl. LTSC 2019) / Win11 `x64` | `.NET 11` WinUI 3 + `Chirp.Protocol.exe` + `chirp_mls_native.dll` + Sonora AEC3/AGC2 + Inno Setup 7 | V6 integrated; Win11 automated checks passing, LTSC & hardware QA ongoing |

---

## 📚 Official Knowledge Base (80 Bilingual Pages · 17 Interactive Widgets)

Complete member onboarding, Docker self-hosting, offline online-cert rotation, V6 post-quantum formulas, deniability verification suites, `.chirpkey` / `.chirplog` specs, 83 searchable client error codes, and native build guides live on the documentation site:

- 📖 **English Docs**: **[https://chirp.youzifeile.com/en/](https://chirp.youzifeile.com/en/)**
- 📖 **中文文档**: **[https://chirp.youzifeile.com](https://chirp.youzifeile.com)**

| Looking to… | Recommended Starting Points |
| :--- | :--- |
| 🎙️ **Join a friend's V6 server** | [First Call](https://chirp.youzifeile.com/en/guide/first-call) · [Clients & Platforms](https://chirp.youzifeile.com/en/guide/clients) · [Devices, Pairing & Recovery](https://chirp.youzifeile.com/en/guide/devices) |
| 🖥️ **Self-host & operate V6** | [Getting Started](https://chirp.youzifeile.com/en/hosting/) · [In-App Space Management](https://chirp.youzifeile.com/en/hosting/admin-console) · [Upgrades, Rotation & Recovery](https://chirp.youzifeile.com/en/hosting/maintenance) · [Troubleshooting](https://chirp.youzifeile.com/en/hosting/troubleshooting) |
| 🔐 **Audit PQC E2EE & deniability** | [V6 Post-Quantum E2EE](https://chirp.youzifeile.com/en/reference/e2ee-v6) · [Cryptographic Deniability](https://chirp.youzifeile.com/en/reference/deniability) · [Architecture & PQ Tunnel](https://chirp.youzifeile.com/en/reference/architecture) · [Security Audit](https://chirp.youzifeile.com/en/reference/security-audit) |
| 🛠️ **Build from source & test** | [Server Build & Protocol Tests](https://chirp.youzifeile.com/en/development/building) · [Native Client Builds](https://chirp.youzifeile.com/en/development/clients) · [V6 API & Native ABI](https://chirp.youzifeile.com/en/reference/api) · [V6 Release Notes](https://chirp.youzifeile.com/en/changelog/2026-12-13-v6) |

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

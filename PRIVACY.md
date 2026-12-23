# Chirp 隐私政策与联系方式 · Privacy Policy & Contact

[简体中文](#简体中文) · [English](#english) · [GitHub Issues](https://github.com/YouZiFeiLe/Chirp/issues) · [私密报告漏洞 / Report a vulnerability privately](https://github.com/YouZiFeiLe/Chirp/security/advisories/new)

更新日期 / Last updated · 2026-12-23

## 简体中文

本政策适用于 [YouZiFeiLe](https://github.com/YouZiFeiLe) 维护的 Chirp 官方 macOS、iOS 和 iPadOS 客户端，以及通过本项目提交的反馈。自行修改的版本可能有不同的数据处理方式。

**你选择连接哪台服务器。** Chirp 是免费、开源的自托管通信软件。客户端没有预设公共聊天服务器。开发者不运营公共聊天服务，不集中保管你的站点账号、密钥或聊天记录。你连接的服务器（下称“站点”）由独立的管理员运营。加入前，请向邀请你的人确认运营者、隐私规则和联系方式。

### 联系开发者或站点管理员

- **客户端问题、建议和一般隐私问题**　请通过 [GitHub Issues](https://github.com/YouZiFeiLe/Chirp/issues) 联系开发者。帖子和附件对公众可见。请使用虚构示例，避免公开个人信息。
- **软件安全漏洞**　请使用 [GitHub 私密漏洞报告](https://github.com/YouZiFeiLe/Chirp/security/advisories/new)，参阅[项目安全政策](https://github.com/YouZiFeiLe/Chirp/security)。不要在公开 Issue 中披露漏洞细节。
- **站点账号与数据**　Mac 用户可在“账号与设置”中删除本站账号。查询、更正数据或需要管理员协助时，请通过邀请渠道私下联系站点管理员。开发者无法代你访问、修改或删除独立站点的数据。

请勿提交真实连接码、配对码、恢复文件、密码、私钥、原始日志或他人的通信内容。反馈时通常只需提供客户端版本、系统版本和脱敏的复现步骤。

### 客户端如何处理数据

| 使用场景 | 处理的信息和用途 |
| --- | --- |
| 连接与登录 | 设备保存连接信息、登录偏好和语言、音频等设置。设备私钥、账号同步密钥和暂存身份由系统钥匙串保管。系统验证设备持有者身份时，Chirp 只使用验证结果，不读取指纹或面容模板。 |
| 注册与账号管理 | 站点接收申请、昵称、账号和设备标识、公开密钥及设备证书，用于审批、登录和管理设备。昵称、可选头像及部分设备资料可供同站成员查看。好友核验记录和私人备注以加密形式通过站点在本人设备间同步。 |
| 通话、文字与文件 | 房内文字、语音主体、文件内容和文件描述采用端到端加密。当前获准接收的成员可以读取内容，即使彼此尚未手动核验。接收者可以另存、截图或录音。 |
| 网络与媒体转发 | 站点、反向代理和站点使用的 LiveKit 媒体服务可按各自职责处理 IP 地址、在线状态、房间成员关系、音轨、传输时间、大小和投递状态，用于路由、访问控制和故障排查。语音帧的首个 Opus 字节可见。端到端加密不隐藏全部元数据。 |

### 权限与选择

- **麦克风**　接通房间后默认尝试开麦。拒绝权限仍可收听。语音激活等待期间或输入音量为零时仍可能采集声音，请用静音按钮停止采集。麦克风测试仅在本机进行，最近最多 3 秒的试听样本暂存在内存中。
- **摄像头、照片和文件**　扫码画面在本机识别。你也可以导入二维码图片或手动输入连接码。你选择的头像会传给站点，主动发送的图片或文件会加密后传给指定接收者。导出备份、附件或日志时，由你选择保存位置。
- **本地网络**　用于连接你指定的局域网站点。可随时在系统的“隐私与安全性”设置中更改权限。撤回授权会影响依赖该权限的功能。

### 外部连接与反馈

登录界面或设备配对界面处于前台时，客户端会自动向 `time.windows.com`、`ntp.aliyun.com` 和 `time.cloudflare.com` 发起网络校时请求（UDP 123），可能早于你首次连接站点。时间服务可看到来源 IP 和请求时间。校时请求不携带 Chirp 账号、连接码或聊天内容。

Chirp 不展示广告，不出售个人信息，也不使用跨应用跟踪或第三方广告分析工具。开发者只允许集成的第三方组件为本政策所列目的处理数据，并要求受托处理个人信息的服务提供商提供与本政策同等或更高的保护。

打开本页或项目链接会访问 GitHub。提交反馈时，维护者会看到你的 GitHub 用户名和自愿提交的内容，用于回复和处理问题。记录可能随项目历史保留。你可以在 GitHub 上编辑或删除自己的评论，或请维护者协助处理。GitHub 对网站访问和提交内容的处理见 [GitHub 隐私声明](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement)。

### 保留与删除

- **聊天与附件**　离房时客户端清空本次聊天和草稿，释放本次文件密钥。可在账号设置中清空加密附件缓存。标准服务端的附件分发窗口自首次预留起最长 15 分钟，结束后安排清理。已另存的文件和接收者的副本不受影响。
- **诊断日志**　默认关闭。开启后，客户端在本机记录操作时间、版本、错误码和通话性能等信息，按最近 24 小时的窗口清理。日志不含账号标识、消息正文、音频或密钥，不自动上传。可在“日志管理”中停止、清除或导出。导出的 `.chirplog` 文件未加密，需自行保管和删除。
- **本机身份与备份**　退出登录会保留本机身份。要清除本机所有站点的身份、连接记录、信任记录、暂存申请和附件缓存，请在登录页设置中选择 Mac 的“本机数据 → 清空数据”或 iPhone、iPad 的“清空本机所有账号数据”。请先确认有其他可用设备或有效备份。本机诊断日志需在“日志管理”中单独清除。另存的 `.chirpkey` 恢复文件、明文密码文件、导出的日志及云盘副本需自行管理。
- **删除站点账号**　使用支持该功能的服务端时，可在 Mac 的“账号与设置 → 删除账号”中核对站点和身份，经本机身份验证后永久删除。站点必须保留一名可用管理员。删除会清除账号资料、设备登记、申请、头像、同步数据、本人上传的附件和接收记录，移除所有设备的访问权限。附件密文如正被使用，会在文件关闭后清理。站点长期保留不附带个人资料的账号编号、设备编号和公钥摘要，用于防止旧身份被重新使用。收到成功回执后，Mac 会清理该账号的本机身份。其他设备的本机数据、离线备份、另存的文件及他人保存的副本需单独处理。请手动删除 `.chirpkey`、密码文件和云盘副本。
- **站点记录**　清空本机不会删除服务器账号。站点的账号、申请、安全记录、运行日志和备份由运营者管理，具体保存期限及删除方式请向其确认。标准服务端会保留设备撤销与账号封禁记录，以防已撤销的身份重新获得访问权限。

本政策如有调整，会在本页更新内容和日期。历史版本可在 GitHub 文件历史中查阅。

## English

This policy covers the official Chirp clients for macOS, iOS and iPadOS maintained by [YouZiFeiLe](https://github.com/YouZiFeiLe), along with feedback submitted to this project. Modified builds may handle data differently.

**You choose the server.** Chirp is a free, open-source client for self-hosted communication. It includes no default public chat server. The developer does not operate a public chat service or keep a central copy of your server accounts, keys or conversations. Each server is independently administered. Before joining, ask the person who invited you about the operator, its privacy practices and how to reach it.

### Contact the developer or your server administrator

- **App support, suggestions and general privacy questions** — Contact the developer through [GitHub Issues](https://github.com/YouZiFeiLe/Chirp/issues). Posts and attachments are public. Use fictional examples and leave out personal information.
- **Software vulnerabilities** — [Report a vulnerability privately on GitHub](https://github.com/YouZiFeiLe/Chirp/security/advisories/new). See the [project security policy](https://github.com/YouZiFeiLe/Chirp/security). Keep vulnerability details out of public issues.
- **Server accounts and data** — On Mac you can delete your server account in Account & Settings. To access or correct data or request assistance, contact the administrator privately through your invitation channel. The developer cannot access, change or delete data on independent servers for you.

Never submit real connection or pairing codes, recovery files, passwords, private keys, raw logs or other people's communications. The app version, OS version and redacted steps to reproduce a problem are usually sufficient.

### How the app handles data

| Activity | Information and purpose |
| --- | --- |
| Connecting and signing in | Your device stores connection details and preferences for sign-in, language and audio. The system Keychain protects device private keys, account sync keys and pending identities. Chirp receives the result of local authentication without access to fingerprint or face templates. |
| Registration and account management | Your server receives applications, nicknames, account and device identifiers, public keys and device certificates for approval, sign-in and device management. Members of the same server can see nicknames, optional avatars and some device details. Verification records and private notes sync between your devices in encrypted form through your server. |
| Calls, messages and files | Room messages, voice payloads, file contents and file descriptions are end-to-end encrypted. Authorized recipients can access them even before manual verification. Recipients can save files, take screenshots or make recordings. |
| Network and media delivery | Your server, its reverse proxy and its LiveKit media service may process IP addresses, online status, room membership, track information, transfer times, sizes and delivery status for routing, access control and troubleshooting. The first Opus byte of each voice frame remains visible. End-to-end encryption does not hide all metadata. |

### Permissions and choices

- **Microphone.** Chirp tries to turn on the microphone by default when a call connects. You can listen without granting access. Capture may continue while voice activation is waiting or input volume is zero. Mute to stop capture. The local microphone test keeps up to the last three seconds in memory for playback.
- **Camera, photos and files.** QR code images are processed on your device. You can import an image or enter a connection code manually. The avatar you choose goes to your server. Photos and files you send are encrypted for the intended recipients. You choose where to export backups, attachments and logs.
- **Local network.** Chirp uses this permission to reach a server you select on your local network. You can change permissions in the system's Privacy & Security settings at any time. Features that rely on a revoked permission may stop working.

### External connections and feedback

While the sign-in or device pairing screen is in the foreground, Chirp automatically checks network time with `time.windows.com`, `ntp.aliyun.com` and `time.cloudflare.com` over UDP port 123. This can happen before you first connect to a server. Time providers can see your source IP address and request time. These requests do not include your Chirp account, connection code or messages.

Chirp displays no ads, sells no personal information and uses no cross-app tracking or third-party advertising analytics. The developer allows integrated third-party components to process data only for the purposes described here and requires providers processing personal information on the developer’s behalf to provide at least the level of protection described in this policy.

Opening this page or a project link takes you to GitHub. Maintainers see your GitHub username and the information you choose to submit to respond to feedback and resolve issues. Submissions may remain in the project history. You can edit or delete your own comments on GitHub or ask maintainers for help. The [GitHub Privacy Statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement) describes how GitHub handles visits and submissions.

### Retention and deletion

- **Chat and attachments.** Leaving a room clears that session's chat and drafts and releases the file keys. You can clear the encrypted attachment cache in account settings. In the standard server implementation, delivery lasts up to 15 minutes from the initial reservation. Cleanup follows the end of delivery. Files saved elsewhere and recipients' copies remain accessible to their holders.
- **Diagnostics.** Logging is off by default. When enabled, local logs record event times, versions, errors and call performance. Cleanup uses a rolling 24-hour window. These logs exclude account identifiers, message bodies, audio and keys. They are never automatically uploaded. Use Log management to stop recording, clear or export logs. Exported `.chirplog` files are unencrypted. Keep them safe and delete them separately.
- **Local identities and backups.** Signing out keeps your device identity. To remove identities, connection and trust records, pending applications and cached attachments for all servers on this device, open settings on the sign-in screen. Choose “Local data → Clear data” on Mac or “Clear All Accounts on This Device” on iPhone or iPad. First make sure you have another authorized device or a working backup. Clear local diagnostics separately in Log management. Manage exported `.chirpkey` recovery files, plaintext password files, exported logs and cloud copies separately.
- **Deleting a server account.** With a compatible server, open Account & Settings → Delete Account on Mac, review the server and identity, then authenticate locally to confirm permanent deletion. The server must retain one active administrator. Deletion removes your profile, device registrations, applications, avatar, synced data, uploaded attachments and recipient records. All devices lose access. Encrypted files in use are cleaned up after they close. The server retains hashes of account IDs, device IDs and public keys without associated profile data to prevent identity reuse. On confirmation the Mac clears this account’s local identity. Data on other devices, offline backups, exported files and copies held by recipients are separate. Delete your `.chirpkey` files, password files and cloud copies manually.
- **Server records.** Clearing local data leaves server accounts intact. Operators manage accounts, applications, security records, operational logs and backups. Ask your operator about retention and deletion. The standard server retains device revocations and account bans to prevent revoked identities from regaining access.

Changes to this policy will appear here with an updated date. Prior versions are available in the file history on GitHub.

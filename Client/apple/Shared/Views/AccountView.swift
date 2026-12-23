import ChirpMLS
import SwiftUI

struct SettingLinkLabel: View {
    let title: LocalizedStringKey
    let detail: LocalizedStringKey
    let symbol: String
    var colors: ChirpTheme.Swatch = (ChirpTheme.accentSubtle, ChirpTheme.accent)

    var artwork: GullArtwork.Pose?

    var body: some View {
        if let artwork {
            HStack(spacing: 14) {
                GullArtwork(pose: artwork, size: 48)
                caption
            }
        } else {
            Label { caption } icon: { Image(systemName: symbol) }
            #if os(iOS)
            .labelStyle(PhoneSectionIcon(colors: colors))
            #else
            .chirpSectionIcon()
            #endif
        }
    }

    private var caption: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.body.weight(.medium)).foregroundStyle(ChirpTheme.ink)
            Text(detail)
                #if os(macOS)
                .font(.callout)
                #else
                .font(.subheadline)
                #endif
                .foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }.padding(.vertical, 4)
    }
}

struct AboutChirpSection: View {
    @State private var showingLicenses = false
    private static let repositoryURL = URL(string: "https://github.com/YouZiFeiLe/Chirp")!
    @ScaledMetric(relativeTo: .body) private var markSize: CGFloat = 20

    var body: some View {
        Section(header: Text("关于 Chirp").foregroundStyle(ChirpTheme.secondary)) {
            if let version = ClientVersion() {
                LabeledContent("Chirp 版本") {
                    Text(verbatim: "\(version.version) (\(version.build))").monospacedDigit().textSelection(.enabled)
                        .foregroundStyle(ChirpTheme.secondary)
                }
            }
            Link(destination: Self.repositoryURL) {
                LabeledContent {
                    HStack(spacing: 6) {
                        Image(.gitHubMark)
                            .resizable().scaledToFit()
                            .frame(width: markSize, height: markSize)
                            .foregroundStyle(ChirpTheme.ink)
                            .accessibilityHidden(true)
                        Text(verbatim: "Chirp")
                            .font(.system(.body, design: .rounded, weight: .semibold))
                            .foregroundStyle(ChirpTheme.link)
                    }
                } label: {
                    Text("项目地址").foregroundStyle(ChirpTheme.ink)
                }
                #if os(iOS)
                .frame(minHeight: 44)
                #else
                .frame(minHeight: 28)
                #endif
                .contentShape(.rect)
            }
            #if os(macOS)
            .buttonStyle(.plain)
            .chirpPlainHover(padding: 6)
            .help(Text(verbatim: Self.repositoryURL.absoluteString))
            #endif
            .messageAccessibilityLabel("在 GitHub 上查看 Chirp")
            .accessibilityIdentifier("project-repository-link")
            Button {
                showingLicenses = true
            } label: {
                LabeledContent {
                    Image(systemName: "doc.text").foregroundStyle(ChirpTheme.link)
                } label: {
                    Text("许可声明").foregroundStyle(ChirpTheme.ink)
                }
                #if os(iOS)
                .frame(minHeight: 44)
                #else
                .frame(minHeight: 28)
                #endif
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .chirpPlainHover(padding: 6)
            .accessibilityIdentifier("about-licenses")
            .sheet(isPresented: $showingLicenses) { LicenseView().chirpSheet() }
        }
    }
}

struct AccountView: View {
    let app: ApplicationSession
    let audio: CallAudioController
    @Environment(\.scenePhase) private var phase
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var editingProfile = false
    @State private var authorizingDevice = false
    @State private var showCallSettings = false
    @State private var showMicrophoneTest = false
    @State private var confirmLogout = false

    var body: some View {
        NavigationStack {
            ChirpForm {
                Section {
                    heroProfileCard
                        #if os(macOS)
                        .containerValue(\.macFormRole, .plain)
                        #else
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                        #endif
                }
                if let attempt = app.pairingAttempt {
                    Section {
                        #if os(macOS)
                        MacReferenceValue(title: "最近配对的设备编号", value: attempt.device.hexString)
                        #else
                        PhoneReferenceValue(title: "最近配对的设备编号", value: attempt.device.hexString)
                        #endif
                        Text("请与「个人设备」中的本机编号核对。若不同，请退出登录并重新连接，在登录页检查这次配对。")
                            .foregroundStyle(ChirpTheme.warning.foreground)
                    }
                }
                if app.device != nil {
                    Section(header: Text("设备与安全").foregroundStyle(ChirpTheme.secondary)) {
                        if let api = app.api, let own = app.device {
                            OwnDevicesView(app: app, api: api, own: own, pairingActive: app.pairing != nil)
                        }
                        if let id = app.device?.bundle.account {
                            DisclosureGroup {
                                VStack(alignment: .leading, spacing: 12) {
                                    DeviceReference(title: "账号编号", value: id.hexString)
                                    if let ownDevice = app.ownDevice {
                                        DeviceReference(title: "设备编号", value: ownDevice.id.hexString)
                                        DeviceReference(title: "设备指纹", value: ownDevice.fingerprint.hexString)
                                    }
                                    if let site = app.api?.site {
                                        DeviceReference(title: "服务器编号", value: site.sid.hexString)
                                        DeviceReference(title: "服务器根指纹", value: site.pin.base64URL)
                                    }
                                }
                                .padding(.top, 8)
                                .privacySensitive()
                            } label: {
                                Label("本机身份与服务器信息", systemImage: "person.text.rectangle")
                                    #if os(iOS)
                                    .labelStyle(PhoneSectionIcon(colors: ChirpTheme.sand))
                                    #else
                                    .chirpSectionIcon()
                                    #endif
                            }
                        }
                    }
                }
                Section(header: Text("应用设置").foregroundStyle(ChirpTheme.secondary)) {
                    LanguagePicker().chirpSectionIcon()
                    AppearancePicker().chirpSectionIcon()
                    Toggle(isOn: Binding(get: { app.automaticLogin }, set: { enabled in
                        app.run { try await app.setAutomaticLogin(enabled) }
                    })) {
                        Label {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("下次自动登录")
                                Text("账号已在其他设备登录时跳过")
                                    .font(.footnote)
                                    .foregroundStyle(ChirpTheme.secondary)
                            }
                        } icon: {
                            Image(systemName: "lock.open")
                        }
                        .chirpSectionIcon()
                    }
                    .disabled(app.busy)
                    .accessibilityIdentifier("setting-auto-login")
                    #if os(macOS)
                    Button {
                        if app.call != nil { showCallSettings = true }
                        else { showMicrophoneTest = true }
                    } label: {
                        SettingLinkLabel(title: "声音与麦克风",
                                         detail: app.call != nil ? "切换播放设备、调整语音激活和降噪" : "选择设备和预设，在本机试听麦克风",
                                         symbol: "speaker.wave.2", artwork: .microphone)
                    }
                    .chirpNavigationRow()
                    .disabled(app.call == nil && app.busy)
                    .accessibilityIdentifier("open-call-settings")
                    #else
                    if app.call != nil {
                        Button { showCallSettings = true } label: {
                            SettingLinkLabel(title: "声音设置", detail: "切换播放设备、调整语音激活和降噪", symbol: "speaker.wave.2", colors: ChirpTheme.teal, artwork: .microphone)
                        }.accessibilityIdentifier("open-call-settings")
                    } else {
                        Button { showMicrophoneTest = true } label: {
                            SettingLinkLabel(title: "入房前声音设置", detail: "选择声音预设，试听麦克风", symbol: "mic", colors: ChirpTheme.teal, artwork: .microphone)
                        }.disabled(app.busy)
                    }
                    #endif
                }
                Section(header: Text("存储与诊断").foregroundStyle(ChirpTheme.secondary)) { storageLinks }
                AboutChirpSection()
                Section {
                    Button(role: .destructive) {
                        confirmLogout = true
                    } label: {
                        Label("退出登录", systemImage: "rectangle.portrait.and.arrow.right")
                            #if os(iOS)
                            .foregroundStyle(ChirpTheme.danger.foreground)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            #endif
                    }
                    #if os(macOS)
                    .macDestructiveAction()
                    .containerValue(\.macFormRole, .plain)
                    #endif
                    .disabled(app.busy)
                    .accessibilityIdentifier("sign-out")
                    .chirpConfirmation("退出登录", isPresented: $confirmLogout) {
                        Button("退出登录", role: .destructive) { app.run { await app.logout() } }
                        Button("取消", role: .cancel) {}
                    } message: {
                        if app.call != nil { Text("退出将结束当前通话并清空本次聊天记录。") }
                        else { Text("退出后，本机保留账号身份，并关闭下次自动登录。") }
                    }
                }
            }
            #if os(macOS)
            .navigationTitle("账号与设置")
            #else
            .navigationTitle("我的").navigationBarTitleDisplayMode(.inline)
            #endif
            .navigationDestination(isPresented: $authorizingDevice) { authorizeDevice }
            .sheet(isPresented: $editingProfile) { ProfileEditView(app: app).chirpSheet() }
            .sheet(isPresented: $showMicrophoneTest) { MicrophoneTestView(audio: audio).chirpSheet() }
            .sheet(isPresented: $showCallSettings) {
                if let call = app.call { AudioPresetSettingsView(call: call).chirpSheet() }
            }
            .onChange(of: app.call == nil) { _, ended in
                if ended { showCallSettings = false }
                else { showMicrophoneTest = false }
            }
        }
    }

    private var heroProfileCard: some View {
        let server = app.api?.site.authority
        return VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 16) {
                Button { editingProfile = true } label: {
                    ProfileAvatar(name: app.name, account: app.device?.bundle.account, size: 68)
                        .padding(3)
                        .background(.white.opacity(0.22), in: .circle)
                }
                .buttonStyle(.plain)
                .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 8) {
                        Text(verbatim: app.name)
                            .font(.system(.title2, design: .rounded, weight: .bold))
                            .foregroundStyle(.white)
                            .lineLimit(2)
                        if app.isAdmin {
                            ChirpCoverBadge("管理员", symbol: "checkmark.shield.fill")
                        }
                    }
                    if let server {
                        Label {
                            Text(verbatim: server).lineLimit(1).truncationMode(.middle)
                        } icon: {
                            Image(systemName: "lock.fill").imageScale(.small)
                        }
                        .font(.subheadline)
                        .foregroundStyle(.white.opacity(0.86))
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) { heroActions }
                VStack(spacing: 8) { heroActions }
            }
        }
        .padding(20)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            TidePanorama(placement: .roomCover)
        }
        .background(ChirpTheme.sea)
        .clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        .shadow(color: ChirpTheme.shadow.opacity(0.35), radius: 10, y: 4)
        .privacySensitive()
    }

    @ViewBuilder private var heroActions: some View {
        Button { editingProfile = true } label: {
            Label("编辑个人资料", systemImage: "pencil")
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity, minHeight: 38)
        }
        .buttonStyle(ChirpCoverButtonStyle(prominent: true))
        .accessibilityIdentifier("edit-profile")

        Button { authorizingDevice = true } label: {
            Label("授权新设备", systemImage: "qrcode.viewfinder")
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: .infinity, minHeight: 38)
        }
        .buttonStyle(ChirpCoverButtonStyle(prominent: false))
        .accessibilityIdentifier("authorize-new-device")
    }

    @ViewBuilder private var storageLinks: some View {
        NavigationLink { AttachmentCacheSettingsView() } label: {
            SettingLinkLabel(title: "附件缓存", detail: "查看占用空间，清理临时文件", symbol: "internaldrive", colors: ChirpTheme.sand, artwork: .folder)
        }
        .chirpNavigationRow()
        NavigationLink { LogManagementView() } label: {
            SettingLinkLabel(title: "日志管理", detail: "管理本机记录，导出排查问题所需的日志", symbol: "doc.text", colors: ChirpTheme.violet, artwork: .journal)
        }
        .chirpNavigationRow()
    }

    private var authorizeDevice: some View {
        ChirpForm {
            Section {
                #if os(macOS)
                MacPageHeading(title: "授权新设备", symbol: "qrcode.viewfinder")
                VStack(alignment: .leading, spacing: 14) {
                    Label("在新设备上连接同一服务器，选择「由已有设备授权本机」。", systemImage: "1.circle")
                    Label("用这台 Mac 扫描新设备上的二维码。", systemImage: "2.circle")
                    Label("对照两块屏幕，三组数字都相同才确认。", systemImage: "3.circle")
                }
                .chirpSectionIcon().fixedSize(horizontal: false, vertical: true)
                Label("只授权你自己的设备。", systemImage: "lock.shield")
                    .foregroundStyle(ChirpTheme.warning.foreground)
                #else
                Label("只授权你自己的设备。", systemImage: "lock.shield.fill")
                    .font(.headline).foregroundStyle(ChirpTheme.warning.foreground)
                    .fixedSize(horizontal: false, vertical: true)
                    .listRowBackground(ChirpTheme.warning.background)
                VStack(alignment: .leading, spacing: 14) {
                    Label("在新设备上连接同一服务器，选择「由已有设备授权本机」。", systemImage: "1.circle.fill")
                    Label("用本机扫描新设备上的二维码。", systemImage: "2.circle.fill")
                    Label("对照两块屏幕，三组数字都相同才确认。", systemImage: "3.circle.fill")
                }
                .foregroundStyle(ChirpTheme.ink)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.vertical, 8)
                #endif
                NetworkClockNotice(clock: app.networkClock)
                CodeInput(purpose: .verification) { code in
                    app.run {
                        guard let api = app.api, let own = app.device else { throw MLSError.rejected }
                        try await app.begin(DevicePairingSession.scanDevice(api, own: own, code: code))
                    }
                }
                .disabled(app.busy || app.networkClock.status != .ready)
                .frame(maxWidth: .infinity)
                if app.busy { ProgressView() }
            }
        }
        .navigationTitle("授权新设备")
        .task(id: phase) {
            if phase == .active { await app.networkClock.monitor() }
        }
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }
}

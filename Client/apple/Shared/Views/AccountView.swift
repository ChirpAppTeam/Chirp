import ChirpMLS
import SwiftUI

struct SettingLinkLabel: View {
    let title: LocalizedStringKey
    let detail: LocalizedStringKey
    let symbol: String
    var colors: ChirpTheme.Swatch = (ChirpTheme.accentSubtle, ChirpTheme.accent)

    var body: some View {
        Label {
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.body.weight(.medium))
                Text(detail)
                    #if os(macOS)
                    .font(.callout)
                    #else
                    .font(.subheadline)
                    #endif
                    .foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }.padding(.vertical, 4)
        } icon: { Image(systemName: symbol) }
        #if os(iOS)
        .labelStyle(PhoneSectionIcon(colors: colors))
        #else
        .chirpSectionIcon()
        #endif
    }
}

struct AboutChirpSection: View {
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
        }
    }
}

struct AccountView: View {
    let app: ApplicationSession
    let audio: CallAudioController
    @Environment(\.scenePhase) private var phase
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var editingProfile = false
    @State private var showCallSettings = false
    @State private var showMicrophoneTest = false
    @State private var confirmLogout = false

    var body: some View {
        NavigationStack {
            ChirpForm {
                Section {
                    #if os(macOS)
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 16) { profile.fixedSize(); Spacer(minLength: 0); editProfile.fixedSize() }
                        VStack(alignment: .leading, spacing: 8) { profile; editProfile }
                    }
                    #else
                    phoneProfile
                    #endif
                    if let id = app.device?.bundle.account {
                        #if os(macOS)
                        DisclosureGroup("账号编号") {
                            MacReferenceValue(title: "账号编号", value: id.hexString, showsHeading: false)
                        }
                        #else
                        DisclosureGroup {
                            PhoneReferenceValue(title: "账号编号", value: id.hexString, showsHeading: false)
                        } label: {
                            Label("账号编号", systemImage: "number").chirpSectionIcon()
                        }
                        #endif
                    }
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
                Section(header: Text("设备与安全").foregroundStyle(ChirpTheme.secondary)) {
                    NavigationLink {
                        authorizeDevice
                    } label: {
                        SettingLinkLabel(title: "授权新设备", detail: "让另一台设备登录这个账号", symbol: "qrcode.viewfinder")
                    }
                    .chirpNavigationRow()
                    if let api = app.api, let own = app.device {
                        OwnDevicesView(api: api, own: own, pairingActive: app.pairing != nil)
                    }
                }
                Section(header: Text("应用设置").foregroundStyle(ChirpTheme.secondary)) {
                    LanguagePicker()
                        .chirpSectionIcon()
                    #if os(macOS)
                    Button {
                        if app.call != nil { showCallSettings = true }
                        else { showMicrophoneTest = true }
                    } label: {
                        SettingLinkLabel(title: "声音与麦克风",
                                         detail: app.call != nil ? "切换播放设备、调整语音激活和降噪" : "选择设备和预设，在本机试听麦克风",
                                         symbol: "speaker.wave.2")
                    }
                    .chirpNavigationRow()
                    .disabled(app.call == nil && app.busy)
                    .accessibilityIdentifier("open-call-settings")
                    #else
                    if app.call != nil {
                        Button { showCallSettings = true } label: {
                            SettingLinkLabel(title: "声音设置", detail: "切换播放设备、调整语音激活和降噪", symbol: "speaker.wave.2", colors: ChirpTheme.teal)
                        }.accessibilityIdentifier("open-call-settings")
                    } else {
                        Button { showMicrophoneTest = true } label: {
                            SettingLinkLabel(title: "入房前声音设置", detail: "选择声音预设，试听麦克风", symbol: "mic", colors: ChirpTheme.teal)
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
                    .chirpConfirmation("退出登录", isPresented: $confirmLogout) {
                        Button("退出登录", role: .destructive) { app.run { await app.logout() } }
                        Button("取消", role: .cancel) {}
                    } message: {
                        if app.call != nil { Text("退出将结束当前通话并清空本次聊天记录。") }
                        else { Text("退出后，本机仍保留账号身份。下次登录需要解锁。") }
                    }
                }
            }
            #if os(macOS)
            .navigationTitle("账号与设置")
            #else
            .navigationTitle("我的").navigationBarTitleDisplayMode(.inline)
            #endif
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

    #if os(macOS)
    private var profile: some View {
        MacSpaceHeader(title: Text(verbatim: app.name), server: app.api?.site.authority ?? "") {
            profileButton(size: 56)
        }
    }

    private var editProfile: some View {
        Button { editingProfile = true } label: {
            Label("修改头像与昵称", systemImage: "pencil")
        }
        .macSecondaryAction()
        .accessibilityIdentifier("edit-profile")
    }

    private func profileButton(size: CGFloat) -> some View {
        Button { editingProfile = true } label: {
            ProfileAvatar(name: app.name, account: app.device?.bundle.account, size: size)
                .contentShape(.circle)
        }
        .buttonStyle(.plain)
        .background { MacHoverHighlight(shape: Circle(), fill: ChirpTheme.focusRing).padding(-3) }
        .accessibilityLabel("修改头像与昵称")
        .help("修改头像与昵称")
    }

    #else
    private var phoneProfile: some View {
        let server = app.api?.site.authority
        let stacked = typeSize.isAccessibilitySize
        let layout = stacked
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
            : AnyLayout(HStackLayout(spacing: 14))
        return Button { editingProfile = true } label: {
            layout {
                HStack(spacing: 12) {
                    ProfileAvatar(name: app.name, account: app.device?.bundle.account, size: 64)
                    if stacked { Spacer(minLength: 0); editGlyph }
                }
                VStack(alignment: .leading, spacing: 5) {
                    Text(verbatim: app.name).font(.system(.title2, design: .rounded, weight: .bold))
                        .foregroundStyle(ChirpTheme.ink).lineLimit(stacked ? nil : 2)
                    if let server {
                        Text(verbatim: server).font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                            .textSelection(.enabled)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                if !stacked { editGlyph }
            }
            .padding(.vertical, 12)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .privacySensitive()
        .accessibilityLabel("修改头像与昵称")
        .accessibilityValue(Text(verbatim: [app.name, server].compactMap { $0 }.joined(separator: " · ")))
        .accessibilityIdentifier("edit-profile")
        .listRowBackground(ChirpTheme.hero)
    }

    private var editGlyph: some View {
        Image(systemName: "pencil").font(.body.weight(.semibold))
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            .foregroundStyle(ChirpTheme.accent)
            .frame(width: 36, height: 36).background(ChirpTheme.surface, in: .circle)
            .accessibilityHidden(true)
    }
    #endif

    @ViewBuilder private var storageLinks: some View {
        NavigationLink { AttachmentCacheSettingsView() } label: {
            SettingLinkLabel(title: "附件缓存", detail: "查看占用空间，清理临时文件", symbol: "internaldrive", colors: ChirpTheme.sand)
        }
        .chirpNavigationRow()
        NavigationLink { LogManagementView() } label: {
            SettingLinkLabel(title: "日志管理", detail: "管理本机记录，导出排查问题所需的日志", symbol: "doc.text", colors: ChirpTheme.violet)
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

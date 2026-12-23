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
                #if os(macOS)
                MacSettingsArt(pose: artwork, tint: colors.fill)
                #else
                GullArtwork(pose: artwork, size: 48)
                #endif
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

#if os(macOS)
private struct MacProjectLink: View {
    enum Page { case repository, privacy }

    let page: Page
    private var project: Bool { page == .repository }
    private var destination: URL { project ? ChirpProject.repositoryURL : ChirpProject.privacyURL }

    var body: some View {
        Link(destination: destination) {
            HStack(spacing: 12) {
                MacSettingsArt(pose: project ? .laptop : .privacy,
                               tint: project ? ChirpTheme.hero : ChirpTheme.teal.fill, size: 38)
                Text(project ? "项目地址" : "隐私政策与联系方式")
                    .font(.body.weight(.medium)).foregroundStyle(ChirpTheme.ink)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if project {
                    HStack(spacing: 5) {
                        Image(.gitHubMark).resizable().scaledToFit()
                            .frame(width: 15, height: 15).accessibilityHidden(true)
                        ViewThatFits(in: .horizontal) {
                            Text(verbatim: String(destination.path().dropFirst())).fixedSize()
                            Text(verbatim: "GitHub").fixedSize()
                            EmptyView()
                        }
                    }
                    .font(.callout.weight(.medium))
                    .foregroundStyle(ChirpTheme.secondary)
                }
                Image(systemName: "arrow.up.right")
                    .font(.callout.weight(.semibold)).foregroundStyle(ChirpTheme.link)
                    .accessibilityHidden(true)
            }
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .chirpPlainHover(padding: 6)
        .help(Text(verbatim: destination.absoluteString))
        .messageAccessibilityLabel(project ? "在 GitHub 上查看 Chirp" : "隐私政策与联系方式")
        .accessibilityIdentifier(project ? "project-repository-link" : "privacy-policy-link")
    }
}

struct MacAboutView: View {
    var body: some View {
        VStack(spacing: 0) {
            Image(nsImage: NSApp.applicationIconImage)
                .resizable().interpolation(.high).scaledToFit()
                .frame(width: 96, height: 96)
                .accessibilityHidden(true)
            Text("Chirp")
                .font(.system(size: 26, weight: .bold, design: .rounded))
                .tracking(-0.8).foregroundStyle(ChirpTheme.ink)
                .padding(.top, 2)
            if let version = ClientVersion() {
                Text("版本 \(version.version) (\(String(version.build)))")
                    .monospacedDigit().foregroundStyle(ChirpTheme.secondary)
                    .textSelection(.enabled).padding(.top, 4)
            }
            VStack(spacing: 10) {
                MacProjectLink(page: .repository)
                Divider().overlay(ChirpTheme.separator)
                MacProjectLink(page: .privacy)
            }
            .padding(.vertical, 10).padding(.horizontal, 14)
            .macPanel().padding(.horizontal, 22).padding(.top, 22)
        }
        .frame(width: 366)
        .padding(.vertical, 28)
        .background {
            MacCoastalCover(daylight: .sail, textWidth: 120)
                .frame(height: 156)
                .mask(LinearGradient(colors: [.black, .black, .clear], startPoint: .top, endPoint: .bottom))
                .frame(maxHeight: .infinity, alignment: .top)
                .ignoresSafeArea(.container, edges: .top)
        }
        .background(ChirpTheme.canvas)
    }
}
#endif

struct AboutChirpSection: View {
    #if os(macOS)
    private let markSize: CGFloat = 32
    #else
    @ScaledMetric(relativeTo: .body) private var markSize: CGFloat = 20
    #endif

    var body: some View {
        Section {
            versionRow
            #if os(macOS)
            MacProjectLink(page: .repository)
            MacProjectLink(page: .privacy)
            #else
            Link(destination: ChirpProject.repositoryURL) {
                projectLabel.contentShape(.rect)
            }
            .messageAccessibilityLabel("在 GitHub 上查看 Chirp")
            .accessibilityIdentifier("project-repository-link")
            Link(destination: ChirpProject.privacyURL) {
                HStack(spacing: 11) {
                    Text("隐私政策与联系方式")
                        .foregroundStyle(ChirpTheme.ink)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Image(systemName: "arrow.up.right")
                        .font(.callout.weight(.semibold)).accessibilityHidden(true)
                }
                .foregroundStyle(ChirpTheme.link)
                .frame(minHeight: 44)
                .contentShape(.rect)
            }
            .accessibilityIdentifier("privacy-policy-link")
            LicenseButton()
            #endif
        } header: {
            #if os(iOS)
            Text("关于 Chirp").foregroundStyle(ChirpTheme.secondary)
            #endif
        }
    }

    @ViewBuilder private var versionRow: some View {
        let version = ClientVersion().map { Text(verbatim: "\($0.version) (\($0.build))") }
        #if os(macOS)
        HStack(spacing: 12) {
            Image(.chirpBrandMark)
                .resizable().scaledToFit()
                .frame(width: markSize, height: markSize)
                .background(ChirpTheme.markBackground)
                .clipShape(.rect(cornerRadius: 9, style: .continuous))
                .frame(width: 38)
                .accessibilityHidden(true)
            Text("关于 Chirp").font(.title3.weight(.semibold))
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            if let version {
                version.monospacedDigit().textSelection(.enabled)
                    .foregroundStyle(ChirpTheme.secondary)
                    .accessibilityLabel("Chirp 版本").accessibilityValue(version)
            }
        }
        #else
        if let version {
            LabeledContent("Chirp 版本") {
                version.monospacedDigit().textSelection(.enabled).foregroundStyle(ChirpTheme.secondary)
            }
        }
        #endif
    }

    #if os(iOS)
    private var gitHubMark: some View {
        Image(.gitHubMark)
            .resizable().scaledToFit()
            .frame(width: markSize, height: markSize)
            .foregroundStyle(ChirpTheme.ink)
            .accessibilityHidden(true)
    }

    private var projectLabel: some View {
        LabeledContent {
            HStack(spacing: 6) {
                gitHubMark
                Text(verbatim: "Chirp")
                    .font(.system(.body, design: .rounded, weight: .semibold))
                    .foregroundStyle(ChirpTheme.link)
            }
        } label: {
            Text("项目地址").foregroundStyle(ChirpTheme.ink)
        }
        .frame(minHeight: 44)
    }
    #endif
}

struct LicenseButton: View {
    @State private var showingLicenses = false

    var body: some View {
        Button { showingLicenses = true } label: {
            #if os(macOS)
            Label("许可声明", systemImage: "checkmark.seal")
            #else
            LabeledContent {
                Image(systemName: "doc.text").foregroundStyle(ChirpTheme.link)
            } label: {
                Text("许可声明").foregroundStyle(ChirpTheme.ink)
            }
            .frame(minHeight: 44)
            .contentShape(.rect)
            #endif
        }
        #if os(iOS)
        .buttonStyle(.plain)
        #endif
        .accessibilityIdentifier("about-licenses")
        .sheet(isPresented: $showingLicenses) {
            LicenseView()
                #if os(macOS)
                .withPresentationPreferences()
                #endif
                .chirpSheet()
        }
    }
}

#if os(macOS)
struct MacSettingsArt: View {
    let pose: GullArtwork.Pose
    let tint: Color
    var size: CGFloat = 48

    var body: some View {
        GullArtwork(pose: pose, size: size)
            .offset(y: pose == .language || pose == .palette ? -size * 0.045 : 0)
            .background {
                RoundedRectangle(cornerRadius: size * 0.32, style: .continuous)
                    .fill(LinearGradient(colors: [tint, tint.opacity(0.42)],
                                         startPoint: .topLeading, endPoint: .bottomTrailing))
            }
            .accessibilityHidden(true)
    }
}

private struct MacSettingsLabel: LabelStyle {
    let pose: GullArtwork.Pose
    let tint: Color

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 14) {
            MacSettingsArt(pose: pose, tint: tint)
            configuration.title.font(.body.weight(.medium)).foregroundStyle(ChirpTheme.ink)
        }
    }
}

@MainActor @ViewBuilder var macAppearanceRows: some View {
    LanguagePicker(title: "显示语言").chirpSectionIcon().controlSize(.large)
    AppearancePicker().chirpSectionIcon().controlSize(.large)
}

struct MacSettingsTools: View {
    var signedIn = false
    @State private var showingLogs = false

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { entries }
            VStack(spacing: 10) { entries }
        }
        .chirpSectionIcon()
        .buttonStyle(MacNavigationRowStyle())
        .sheet(isPresented: $showingLogs) {
            LogManagementView()
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    Button("完成") { showingLogs = false }
                        .macAction(.teal).keyboardShortcut(.defaultAction).macSheetFooter()
                }
                .frame(minWidth: 440, idealWidth: 500, minHeight: 360, idealHeight: 420)
                .presentationSizing(.fitted)
                .withPresentationPreferences()
                .chirpSheet()
        }
    }

    @ViewBuilder private var entries: some View {
        if signedIn {
            NavigationLink { AttachmentCacheSettingsView() } label: {
                Label("附件缓存", systemImage: "internaldrive")
                    .labelStyle(MacSettingsLabel(pose: .folder, tint: ChirpTheme.warning.background))
            }
            .padding(4).macPanel()
            NavigationLink { LogManagementView() } label: {
                logs.labelStyle(MacSettingsLabel(pose: .journal, tint: ChirpTheme.hero))
            }
            .padding(4).macPanel()
        } else {
            Button { showingLogs = true } label: {
                logs.labelStyle(MacSettingsLabel(pose: .journal, tint: ChirpTheme.hero))
            }
            .accessibilityIdentifier("login-logs")
            .padding(4).macPanel()
        }
        LicenseButton().labelStyle(MacSettingsLabel(pose: .license, tint: ChirpTheme.danger.background))
            .padding(4).macPanel()
    }

    private var logs: some View {
        Label("日志管理", systemImage: "list.bullet.rectangle")
    }
}
#endif

struct AccountView: View {
    let app: ApplicationSession
    let audio: CallAudioController
    @Environment(\.scenePhase) private var phase
    @State private var editingProfile = false
    @State private var authorizingDevice = false
    @State private var showCallSettings = false
    @State private var showMicrophoneTest = false
    @State private var confirmLogout = false
    #if os(macOS)
    @State private var deletion: MacAccountDeletion?
    #endif

    var body: some View {
        NavigationStack {
            ChirpForm {
                Section {
                    #if os(macOS)
                    macProfile.containerValue(\.macFormRole, .plain)
                    #else
                    heroProfileCard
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
                #if os(macOS)
                macPreferences
                #endif
                if app.device != nil {
                    Section {
                        #if os(macOS)
                        automaticLogin
                        #endif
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
                                    .labelStyle(MacSettingsLabel(pose: .identity, tint: ChirpTheme.teal.fill))
                                    #endif
                            }
                        }
                    } header: {
                        #if os(macOS)
                        settingsHeading("设备与安全", tint: ChirpTheme.teal.ink)
                        #else
                        Text("设备与安全").foregroundStyle(ChirpTheme.secondary)
                        #endif
                    }
                }
                #if os(iOS)
                Section(header: Text("应用设置").foregroundStyle(ChirpTheme.secondary)) {
                    LanguagePicker().chirpSectionIcon()
                    AppearancePicker().chirpSectionIcon()
                    automaticLogin
                    if app.call != nil {
                        Button { showCallSettings = true } label: {
                            SettingLinkLabel(title: "声音设置", detail: "切换播放设备、调整语音激活和降噪", symbol: "speaker.wave.2", colors: ChirpTheme.teal, artwork: .microphone)
                        }.accessibilityIdentifier("open-call-settings")
                    } else {
                        Button { showMicrophoneTest = true } label: {
                            SettingLinkLabel(title: "入房前声音设置", detail: "选择声音预设，试听麦克风", symbol: "mic", colors: ChirpTheme.teal, artwork: .microphone)
                        }.disabled(app.busy)
                    }
                }
                #endif
                Section {
                    #if os(macOS)
                    MacSettingsTools(signedIn: true).containerValue(\.macFormRole, .plain)
                    #else
                    storageLinks
                    #endif
                } header: {
                    #if os(macOS)
                    settingsHeading("存储与诊断", tint: ChirpTheme.violet.ink)
                    #else
                    Text("存储与诊断").foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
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
                    .disabled(app.busy)
                    .accessibilityIdentifier("sign-out")
                    #if os(macOS)
                    .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .neutral, compact: true))
                    .macActionRow {
                        HStack(spacing: 12) {
                            MacSettingsArt(pose: .signOut, tint: ChirpTheme.hero, size: 44)
                            logoutMessage.font(.callout).foregroundStyle(ChirpTheme.secondary)
                        }
                    }
                    #endif
                    .chirpConfirmation("退出登录", isPresented: $confirmLogout) {
                        Button("退出登录", role: .destructive) { app.run { await app.logout() } }
                        Button("取消", role: .cancel) {}
                    } message: { logoutMessage }
                    #if os(macOS)
                    if let api = app.api, let own = app.ownDevice {
                        Button(role: .destructive) {
                            deletion = MacAccountDeletion(name: app.name, own: own, api: api)
                        } label: {
                            Label("删除账号", systemImage: "trash")
                        }
                        .accessibilityIdentifier("delete-account")
                        .disabled(app.busy || app.pairing != nil)
                        .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .quietDanger, compact: true))
                        .macActionRow {
                            HStack(spacing: 12) {
                                MacSettingsArt(pose: .deleteAccount, tint: ChirpTheme.danger.background, size: 44)
                                Text("永久删除本站账号及关联数据，所有设备都会退出。")
                                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                            }
                        }
                    }
                    #endif
                }
            }
            #if os(macOS)
            .messageNavigationTitle("账号与设置")
            .sheet(item: $deletion) { target in
                MacAccountDeletionSheet(name: target.name, server: target.api.site.origin,
                                        account: target.own.account.hexString) {
                    try await app.deleteAccount(target.own, on: target.api)
                }
                .withPresentationPreferences()
                .chirpSheet()
            }
            #else
            .navigationTitle("我的").navigationBarTitleDisplayMode(.inline)
            #endif
            .navigationDestination(isPresented: $authorizingDevice) { authorizeDevice }
            .sheet(isPresented: $editingProfile) {
                ProfileEditView(app: app)
                    #if os(macOS)
                    .withPresentationPreferences()
                    #endif
                    .chirpSheet()
            }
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

    private var logoutMessage: Text {
        app.call != nil ? Text("退出将结束当前通话并清空本次聊天记录。") : Text("退出后，本机保留账号身份，并关闭下次自动登录。")
    }

    private var automaticLogin: some View {
        Toggle(isOn: Binding(get: { app.automaticLogin }, set: { enabled in
            app.run { try await app.setAutomaticLogin(enabled) }
        })) {
            Label {
                VStack(alignment: .leading, spacing: 2) {
                    Text("下次自动登录")
                    Text("账号已在其他设备登录时跳过")
                        #if os(macOS)
                        .font(.callout)
                        #else
                        .font(.footnote)
                        #endif
                        .foregroundStyle(ChirpTheme.secondary)
                }
            } icon: {
                Image(systemName: "lock.open")
            }
            #if os(macOS)
            .labelStyle(MacSettingsLabel(pose: .key, tint: ChirpTheme.warning.background))
            #else
            .chirpSectionIcon()
            #endif
        }
        .disabled(app.busy)
        .accessibilityLabel("下次自动登录")
        .accessibilityHint("账号已在其他设备登录时跳过")
        .accessibilityIdentifier("setting-auto-login")
    }

    #if os(macOS)
    private func settingsHeading(_ title: LocalizedStringKey, tint: Color) -> some View {
        Text(title).font(.system(size: 15, weight: .semibold))
            .foregroundStyle(tint).padding(.leading, 4)
    }

    private var macPreferences: some View {
        Section {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 22) {
                    language.frame(minWidth: 250, maxWidth: .infinity)
                    Rectangle().fill(ChirpTheme.separator).frame(width: 1, height: 32)
                    appearance.frame(minWidth: 250, maxWidth: .infinity)
                }
                VStack(spacing: 10) {
                    language
                    Divider()
                    appearance
                }
            }
            .controlSize(.large)
            Button {
                if app.call != nil { showCallSettings = true }
                else { showMicrophoneTest = true }
            } label: {
                SettingLinkLabel(title: "声音与麦克风",
                                 detail: app.call != nil ? "切换设备、调节音量与降噪" : "选择设备和预设，在本机试听麦克风",
                                 symbol: "speaker.wave.2", colors: ChirpTheme.teal, artwork: .microphone)
            }
            .chirpNavigationRow()
            .disabled(app.call == nil && app.busy)
            .accessibilityIdentifier("open-call-settings")
        } header: {
            settingsHeading("应用设置", tint: ChirpTheme.accent)
        }
    }

    private var language: some View {
        LanguagePicker(title: "显示语言")
            .labelStyle(MacSettingsLabel(pose: .language, tint: ChirpTheme.hero))
    }

    private var appearance: some View {
        AppearancePicker()
            .labelStyle(MacSettingsLabel(pose: .palette, tint: ChirpTheme.violet.fill))
    }

    private var macProfile: some View {
        HStack(spacing: 18) {
            Button { editingProfile = true } label: {
                ProfileAvatar(name: app.name, account: app.device?.bundle.account, size: 72)
                    .padding(3).background(ChirpTheme.surface, in: .circle)
                    .shadow(color: ChirpTheme.shadow, radius: 5, y: 2)
                    .contentShape(.circle)
            }
            .buttonStyle(.plain)
            .help("编辑个人资料")
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 10) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 8) {
                        Text(verbatim: app.name)
                            .font(.system(.title, design: .rounded, weight: .bold))
                            .lineLimit(2)
                        if app.isAdmin {
                            ChirpStatusPill("管理员", symbol: "checkmark.shield.fill", tone: ChirpTheme.info)
                                .fixedSize()
                        }
                    }
                    if let server = app.api?.site.authority {
                        Label { Text(verbatim: server).lineLimit(1).truncationMode(.middle) } icon: {
                            Image(systemName: "lock.fill").imageScale(.small)
                        }
                        .foregroundStyle(ChirpTheme.secondary)
                    }
                }
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) { macProfileActions }.fixedSize()
                    VStack(alignment: .leading, spacing: 6) { macProfileActions }
                }
            }
            .frame(maxWidth: 330, alignment: .leading)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 22).padding(.vertical, 18)
        .background { MacCoastalCover(daylight: .sail, textWidth: 406) }
        .clipShape(.rect(cornerRadius: 18, style: .continuous))
        .privacySensitive()
    }

    @ViewBuilder private var macProfileActions: some View {
        Button { editingProfile = true } label: {
            Label("编辑个人资料", systemImage: "pencil")
        }
        .macAction(.primary, compact: true)
        .accessibilityIdentifier("edit-profile")
        Button { authorizingDevice = true } label: {
            Label("授权新设备", systemImage: "qrcode.viewfinder")
        }
        .macAction(.neutral, compact: true)
        .accessibilityIdentifier("authorize-new-device")
    }
    #else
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

    #endif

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
                #if os(iOS)
                if app.busy { ProgressView() }
                #endif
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

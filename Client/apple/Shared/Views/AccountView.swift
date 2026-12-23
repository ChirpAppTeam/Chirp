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
                SettingsArt(pose: artwork, tint: colors.fill)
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

struct SettingsProjectLink: View {
    enum Page { case repository, privacy }

    let page: Page
    @Environment(\.dynamicTypeSize) private var typeSize
    private var project: Bool { page == .repository }
    private var destination: URL { project ? ChirpProject.repositoryURL : ChirpProject.privacyURL }

    var body: some View {
        Link(destination: destination) {
            HStack(spacing: 12) {
                SettingsArt(pose: project ? .laptop : .privacy,
                            tint: project ? ChirpTheme.hero : ChirpTheme.teal.fill, size: 38)
                Text(project ? "项目地址" : "隐私政策与联系方式")
                    .font(.body.weight(.medium)).foregroundStyle(ChirpTheme.ink)
                    .fixedSize(horizontal: false, vertical: true)
                    .layoutPriority(1)
                Spacer(minLength: 0)
                if project {
                    HStack(spacing: 5) {
                        Image(.gitHubMark).resizable().scaledToFit()
                            .frame(width: 15, height: 15).accessibilityHidden(true)
                        if !typeSize.isAccessibilitySize {
                            ViewThatFits(in: .horizontal) {
                                Text(verbatim: String(destination.path().dropFirst())).fixedSize()
                                Text(verbatim: "GitHub").fixedSize()
                                Color.clear.frame(width: 0, height: 0)
                            }
                        }
                    }
                    .font(.callout.weight(.medium))
                    .foregroundStyle(ChirpTheme.secondary)
                }
                Image(systemName: "arrow.up.right")
                    .font(.callout.weight(.semibold)).foregroundStyle(ChirpTheme.link)
                    .accessibilityHidden(true)
            }
            #if os(iOS)
            .frame(minHeight: 48)
            #endif
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .chirpPlainHover(padding: 6)
        .help(Text(verbatim: destination.absoluteString))
        .messageAccessibilityLabel(project ? "在 GitHub 上查看 Chirp" : "隐私政策与联系方式")
        .accessibilityIdentifier(project ? "project-repository-link" : "privacy-policy-link")
    }
}

#if os(macOS)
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
                SettingsProjectLink(page: .repository)
                Divider().overlay(ChirpTheme.separator)
                SettingsProjectLink(page: .privacy)
            }
            .padding(.vertical, 10).padding(.horizontal, 14)
            .macPanel().padding(.horizontal, 22).padding(.top, 22)
        }
        .frame(width: 366)
        .padding(.vertical, 28)
        .background {
            CoastalCover(daylight: .sail, textWidth: 120)
                .frame(height: 156)
                .mask(LinearGradient(colors: [.black, .black, .clear], startPoint: .top, endPoint: .bottom))
                .frame(maxHeight: .infinity, alignment: .top)
                .ignoresSafeArea(.container, edges: .top)
        }
        .background(ChirpTheme.canvas)
    }
}
#endif

struct SettingsVersionRow: View {
    var body: some View {
        let version = ClientVersion().map { Text(verbatim: "\($0.version) (\($0.build))") }
        let heading = HStack(spacing: 12) {
            Image(.chirpBrandMark)
                .resizable().scaledToFit()
                .frame(width: 32, height: 32)
                .background(ChirpTheme.markBackground)
                .clipShape(.rect(cornerRadius: 9, style: .continuous))
                .frame(width: 38)
                .accessibilityHidden(true)
            Text("关于 Chirp").font(.title3.weight(.semibold))
                .accessibilityAddTraits(.isHeader)
        }
        if let version {
            let value = version.monospacedDigit().textSelection(.enabled)
                .foregroundStyle(ChirpTheme.secondary)
                .accessibilityLabel("Chirp 版本").accessibilityValue(version)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) {
                    heading.fixedSize()
                    Spacer(minLength: 0)
                    value.fixedSize()
                }
                VStack(alignment: .leading, spacing: 6) {
                    heading
                    value.font(.subheadline)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        } else {
            heading
        }
    }
}

struct AboutChirpSection: View {
    var body: some View {
        Section {
            SettingsVersionRow()
            SettingsProjectLink(page: .repository)
            SettingsProjectLink(page: .privacy)
        }
    }
}

#if os(iOS)
struct PhoneSettingsTool: View {
    let title: LocalizedStringKey
    let pose: GullArtwork.Pose
    let tint: Color
    var tile = false

    var body: some View {
        let layout = tile ? AnyLayout(VStackLayout(spacing: 7)) : AnyLayout(HStackLayout(spacing: 9))
        layout {
            SettingsArt(pose: pose, tint: tint, size: 44)
            Text(title).font(.subheadline.weight(.semibold))
                .foregroundStyle(ChirpTheme.ink)
                .multilineTextAlignment(tile ? .center : .leading)
                .fixedSize(horizontal: false, vertical: true)
            if !tile {
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold))
                    .foregroundStyle(ChirpTheme.icon).accessibilityHidden(true)
            }
        }
        .padding(.horizontal, tile ? 5 : 12).padding(.vertical, 12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: tile ? .top : .center)
        .phonePanel(radius: 18)
        .contentShape(.rect)
    }
}
#endif

struct LicenseButton: View {
    #if os(iOS)
    var tile = false
    #endif
    @State private var showingLicenses = false

    var body: some View {
        Button { showingLicenses = true } label: {
            #if os(macOS)
            Label("许可声明", systemImage: "checkmark.seal")
            #else
            PhoneSettingsTool(title: "许可声明", pose: .license, tint: ChirpTheme.danger.background, tile: tile)
            #endif
        }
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

struct SettingsArt: View {
    let pose: GullArtwork.Pose
    let tint: Color
    #if os(macOS)
    var size: CGFloat = 48
    #else
    var size: CGFloat = 42
    #endif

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

struct SettingsLabel: LabelStyle {
    let pose: GullArtwork.Pose
    let tint: Color

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 14) {
            SettingsArt(pose: pose, tint: tint)
            configuration.title.font(.body.weight(.medium)).foregroundStyle(ChirpTheme.ink)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

#if os(macOS)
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
                    .labelStyle(SettingsLabel(pose: .folder, tint: ChirpTheme.warning.background))
            }
            .padding(4).macPanel()
            NavigationLink { LogManagementView() } label: {
                logs.labelStyle(SettingsLabel(pose: .journal, tint: ChirpTheme.hero))
            }
            .padding(4).macPanel()
        } else {
            Button { showingLogs = true } label: {
                logs.labelStyle(SettingsLabel(pose: .journal, tint: ChirpTheme.hero))
            }
            .accessibilityIdentifier("login-logs")
            .padding(4).macPanel()
        }
        LicenseButton().labelStyle(SettingsLabel(pose: .license, tint: ChirpTheme.danger.background))
            .padding(4).macPanel()
    }

    private var logs: some View {
        Label("日志管理", systemImage: "list.bullet.rectangle")
    }
}
#endif

#if os(iOS)
struct PhoneProfileHeader<Portrait: View, Identity: View>: View {
    let portrait: Portrait
    let identity: Identity

    var body: some View {
        HStack(spacing: 14) {
            portrait
            // Keep long names and server addresses clear of the sail on the right.
            identity.frame(maxWidth: 172, alignment: .leading)
                .padding(.trailing, 60)
        }
    }
}

extension View {
    func phoneProfileCard() -> some View {
        let shape = RoundedRectangle(cornerRadius: 20, style: .continuous)
        return padding(18)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(alignment: .top) {
                CoastalCover(daylight: .sail, textWidth: 222)
                    .frame(maxHeight: 132)
                    .mask(LinearGradient(colors: [.black, .clear],
                                         startPoint: UnitPoint(x: 0.5, y: 0.76), endPoint: .bottom))
            }
            .background(ChirpTheme.hero)
            .clipShape(shape)
            .contentShape(shape)
            .privacySensitive()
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
    #else
    private enum Tool: Hashable { case cache, logs }
    @State private var tool: Tool?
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
                preferences
                if app.device != nil {
                    Section {
                        automaticLogin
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
                                    .labelStyle(SettingsLabel(pose: .identity, tint: ChirpTheme.teal.fill))
                            }
                            .accessibilityIdentifier("account-identity")
                        }
                    } header: {
                        settingsHeading("设备与安全", tint: ChirpTheme.teal.ink)
                    }
                }
                Section {
                    #if os(macOS)
                    MacSettingsTools(signedIn: true).containerValue(\.macFormRole, .plain)
                    #else
                    storageTools
                        .listRowInsets(EdgeInsets())
                        .listRowBackground(Color.clear)
                    #endif
                } header: {
                    settingsHeading("存储与诊断", tint: ChirpTheme.violet.ink)
                }
                AboutChirpSection()
                Section {
                    #if os(iOS)
                    HStack(spacing: 12) {
                        SettingsArt(pose: .signOut, tint: ChirpTheme.hero)
                        logoutMessage.font(.footnote).foregroundStyle(ChirpTheme.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        signOut
                            .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .quietDanger, compact: true))
                            .fixedSize()
                    }
                    .padding(.vertical, 4)
                    #else
                    signOut
                        .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .neutral, compact: true))
                        .adaptiveActionRow {
                            HStack(spacing: 12) {
                                SettingsArt(pose: .signOut, tint: ChirpTheme.hero, size: 44)
                                logoutMessage.font(.callout).foregroundStyle(ChirpTheme.secondary)
                            }
                        }
                    if let api = app.api, let own = app.ownDevice {
                        Button(role: .destructive) {
                            deletion = MacAccountDeletion(name: app.name, own: own, api: api)
                        } label: {
                            Label("删除账号", systemImage: "trash")
                        }
                        .accessibilityIdentifier("delete-account")
                        .disabled(app.busy || app.pairing != nil)
                        .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .quietDanger, compact: true))
                        .adaptiveActionRow {
                            HStack(spacing: 12) {
                                SettingsArt(pose: .deleteAccount, tint: ChirpTheme.danger.background, size: 44)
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
            .navigationDestination(item: $tool) { selection in
                switch selection {
                case .cache: AttachmentCacheSettingsView()
                case .logs: LogManagementView()
                }
            }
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

    private var signOut: some View {
        Button(role: .destructive) {
            confirmLogout = true
        } label: {
            #if os(iOS)
            HStack(spacing: 6) {
                Image(systemName: "rectangle.portrait.and.arrow.right").accessibilityHidden(true)
                Text("退出登录")
            }
            #else
            Label("退出登录", systemImage: "rectangle.portrait.and.arrow.right")
            #endif
        }
        .disabled(app.busy)
        .accessibilityIdentifier("sign-out")
        .chirpConfirmation("退出登录", isPresented: $confirmLogout) {
            Button("退出登录", role: .destructive) { app.run { await app.logout() } }
            Button("取消", role: .cancel) {}
        } message: { logoutMessage }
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
            .labelStyle(SettingsLabel(pose: .key, tint: ChirpTheme.warning.background))
        }
        .disabled(app.busy)
        .accessibilityLabel("下次自动登录")
        .accessibilityHint("账号已在其他设备登录时跳过")
        .accessibilityIdentifier("setting-auto-login")
    }

    private func settingsHeading(_ title: LocalizedStringKey, tint: Color) -> some View {
        Text(title)
            #if os(macOS)
            .font(.system(size: 15, weight: .semibold)).padding(.leading, 4)
            #else
            .font(.subheadline.weight(.semibold)).textCase(nil)
            #endif
            .foregroundStyle(tint)
    }

    private var preferences: some View {
        Section {
            #if os(macOS)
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
            #else
            LanguagePicker(title: "显示语言")
            AppearancePicker()
            #endif
            Button {
                if app.call != nil { showCallSettings = true }
                else { showMicrophoneTest = true }
            } label: {
                #if os(macOS)
                SettingLinkLabel(title: "声音与麦克风",
                                 detail: app.call != nil ? "切换设备、调节音量与降噪" : "选择设备和预设，在本机试听麦克风",
                                 symbol: "speaker.wave.2", colors: ChirpTheme.teal, artwork: .microphone)
                #else
                HStack {
                    SettingLinkLabel(title: app.call != nil ? "声音设置" : "入房前声音设置",
                                     detail: app.call != nil ? "切换播放设备、调整语音激活和降噪" : "选择声音预设，试听麦克风",
                                     symbol: "mic", colors: ChirpTheme.teal, artwork: .microphone)
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.forward").font(.footnote.weight(.semibold))
                        .foregroundStyle(ChirpTheme.icon).accessibilityHidden(true)
                }
                .contentShape(.rect)
                #endif
            }
            .chirpNavigationRow()
            .disabled(app.call == nil && app.busy)
            .accessibilityIdentifier("open-call-settings")
        } header: {
            settingsHeading("应用设置", tint: ChirpTheme.accent)
        }
    }

    #if os(macOS)
    private var language: some View {
        LanguagePicker(title: "显示语言")
            .labelStyle(SettingsLabel(pose: .language, tint: ChirpTheme.hero))
    }

    private var appearance: some View {
        AppearancePicker()
            .labelStyle(SettingsLabel(pose: .palette, tint: ChirpTheme.violet.fill))
    }
    #endif

    private var portrait: some View {
        Button { editingProfile = true } label: {
            ProfileAvatar(name: app.name, account: app.device?.bundle.account, size: 72)
                .padding(3).background(ChirpTheme.surface, in: .circle)
                .shadow(color: ChirpTheme.shadow, radius: 5, y: 2)
                .contentShape(.circle)
        }
        .buttonStyle(.plain)
        .help("编辑个人资料")
        .accessibilityHidden(true)
    }

    private var profileIdentity: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Text(verbatim: app.name)
                    #if os(macOS)
                    .font(.system(.title, design: .rounded, weight: .bold))
                    #else
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    #endif
                    .foregroundStyle(ChirpTheme.ink)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
                if app.isAdmin {
                    ChirpStatusPill("管理员", symbol: "checkmark.shield.fill", tone: ChirpTheme.info)
                        .fixedSize()
                }
            }
            if let server = app.api?.site.authority {
                HStack(spacing: 5) {
                    Image(systemName: "lock.fill").imageScale(.small).accessibilityHidden(true)
                    Text(verbatim: server).lineLimit(1).truncationMode(.middle)
                }
                #if os(iOS)
                .font(.subheadline)
                .minimumScaleFactor(0.88)
                #endif
                .foregroundStyle(ChirpTheme.secondary)
            }
        }
    }

    @ViewBuilder private var profileActions: some View {
        Button { editingProfile = true } label: {
            Label("编辑个人资料", systemImage: "pencil")
        }
        #if os(macOS)
        .macAction(.primary, compact: true)
        #else
        .phoneAction(.primary, expand: true)
        #endif
        .accessibilityIdentifier("edit-profile")

        Button { authorizingDevice = true } label: {
            Label("授权新设备", systemImage: "qrcode.viewfinder")
        }
        #if os(macOS)
        .macAction(.neutral, compact: true)
        #else
        .phoneAction(.neutral, expand: true, outlined: true)
        #endif
        .accessibilityIdentifier("authorize-new-device")
    }

    #if os(macOS)
    private var macProfile: some View {
        HStack(spacing: 18) {
            portrait
            VStack(alignment: .leading, spacing: 10) {
                profileIdentity
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) { profileActions }.fixedSize()
                    VStack(alignment: .leading, spacing: 6) { profileActions }
                }
            }
            .frame(maxWidth: 330, alignment: .leading)
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 22).padding(.vertical, 18)
        .background { CoastalCover(daylight: .sail, textWidth: 406) }
        .clipShape(.rect(cornerRadius: 18, style: .continuous))
        .privacySensitive()
    }
    #else
    // A Form row can activate all of its NavigationLinks on one tap. Keep
    // the three hit targets separate and route from the enclosing stack.
    private var storageTools: some View {
        PhoneGridLayout(columns: .singleRow) {
            Button { tool = .cache } label: {
                PhoneSettingsTool(title: "附件缓存", pose: .folder, tint: ChirpTheme.warning.background, tile: true)
            }
            .accessibilityHint("查看占用空间，清理临时文件")
            .accessibilityIdentifier("account-cache")

            Button { tool = .logs } label: {
                PhoneSettingsTool(title: "日志管理", pose: .journal, tint: ChirpTheme.hero, tile: true)
            }
            .accessibilityHint("管理本机记录，导出排查问题所需的日志")
            .accessibilityIdentifier("account-logs")

            LicenseButton(tile: true)
        }
        .buttonStyle(ChirpInteractiveCardStyle(radius: 18))
    }

    private var heroProfileCard: some View {
        VStack(alignment: .leading, spacing: 16) {
            PhoneProfileHeader(portrait: portrait, identity: profileIdentity)
            PhoneActionRowLayout { profileActions }
                .labelStyle(.titleAndIcon)
        }
        .phoneProfileCard()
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

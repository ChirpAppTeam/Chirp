import SwiftUI

private struct LoginReviewHeader: View {
    let title: LocalizedStringKey
    var approved = false
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        Group {
            if approved {
                Label(title, systemImage: "checkmark.seal.fill")
                    .foregroundStyle(ChirpTheme.success.foreground)
            } else {
                Text(title).foregroundStyle(ChirpTheme.ink)
            }
        }
        .font(.title2.bold())
        .accessibilityAddTraits(.isHeader)
        .padding(.horizontal, 22)
        #if os(iOS)
        .padding(.vertical, 14)
        #endif
        .frame(maxWidth: .infinity, minHeight: 60, alignment: .leading)
        .background {
            CoastalCover(daylight: .sail, textWidth: 224)
                .opacity(typeSize.isAccessibilitySize ? 0.25 : 1)
        }
    }
}

private struct LoginReviewScroll<Details: View, Actions: View>: View {
    let header: LoginReviewHeader
    var allowsPartialHeight = false
    @ViewBuilder let details: () -> Details
    @ViewBuilder let actions: () -> Actions
    #if os(iOS)
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass
    #endif

    // In landscape or at accessibility sizes, fixed controls can cover the identity details.
    private var scrollEverything: Bool {
        #if os(iOS)
        heightClass == .compact || typeSize.isAccessibilitySize
        #else
        false
        #endif
    }

    private var footer: some View {
        LoginActions { actions() }
            #if os(macOS)
            .macSheetFooter()
            #else
            .phoneFooter()
            #endif
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                if scrollEverything { header }
                details()
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(22)
                    .privacySensitive()
                if scrollEverything { footer }
            }
        }
        #if os(iOS)
        .scrollBounceBehavior(.basedOnSize)
        .presentationDragIndicator(.visible)
        .presentationDetents(allowsPartialHeight && typeSize < .xxLarge && !scrollEverything
                             ? [.fraction(0.72), .large] : [.large])
        #endif
        .safeAreaInset(edge: .top, spacing: 0) {
            if !scrollEverything { header }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if !scrollEverything { footer }
        }
    }
}

struct LoginIdentitySummary: View {
    let identity: LoginIdentity
    let recent: SavedSignIn?
    var size: CGFloat = 48
    var showFingerprint = false

    private var saved: SavedSignIn? {
        guard !identity.pending, recent?.pin == identity.pin else { return nil }
        return recent
    }

    @ViewBuilder private var label: some View {
        if let name = identity.name ?? saved?.name {
            Text(verbatim: name)
        } else if identity.pairing {
            Text("已配对的设备")
        } else if identity.pending {
            Text("恢复账号")
        } else {
            Text("已保存的身份")
        }
    }

    var body: some View {
        HStack(spacing: 12) {
            if let saved {
                SavedLoginPortrait(choice: saved, size: size)
            } else if let name = identity.name {
                ChirpInitial(name: name, key: identity.pin.account.hexString, size: size)
            } else {
                GullArtwork(pose: identity.pending ? .mail : .key, size: size)
            }
            VStack(alignment: .leading, spacing: 5) {
                label.font(.headline).foregroundStyle(ChirpTheme.ink)
                    .lineLimit(2).multilineTextAlignment(.leading)
                if saved != nil {
                    ChirpStatusPill("上次登录", symbol: "checkmark.circle.fill", tone: ChirpTheme.success)
                }
                if showFingerprint {
                    MessageText("设备指纹 \(identity.pin.fingerprint.prefix(6).hexString)")
                        .font(.footnote.monospaced()).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
        .accessibilityElement(children: .combine)
        .privacySensitive()
    }
}

/// Keep the chosen credential and the identity it will replace immutable
/// while the user reviews them. Login checks both again after local unlock.
struct LoginConfirmation: View {
    let app: ApplicationSession
    let target: LoginTarget
    let recent: SavedSignIn?
    let paired: PairingAttempt?
    @State private var automatic: Bool
    @Environment(\.dismiss) private var dismiss

    init(app: ApplicationSession, target: LoginTarget, recent: SavedSignIn?, paired: PairingAttempt? = nil) {
        self.app = app
        self.target = target
        self.recent = recent
        self.paired = paired
        let automatic = recent?.pin == target.id ? (recent?.enabled == true && app.automaticLogin) : true
        _automatic = State(initialValue: automatic)
    }

    private var savedMatch: SavedSignIn? {
        guard !target.identity.pending, recent?.pin == target.identity.pin else { return nil }
        return recent
    }

    private var displayName: Text {
        if let name = target.identity.name ?? savedMatch?.name { Text(verbatim: name) }
        else if target.identity.pairing { Text("已配对的设备") }
        else if target.identity.pending { Text("恢复账号") }
        else { Text("已保存的身份") }
    }

    private var login: some View {
        Button {
            let enabled = automatic
            dismiss()
            app.run { try await app.login(target, paired: paired, automatic: enabled) }
        } label: {
            Label(target.identity.registering ? "激活并登录" : "登录", systemImage: "lock.open.fill")
                #if os(iOS)
                .frame(maxWidth: .infinity)
                #endif
        }
        .controlSize(.large)
        .accessibilityIdentifier("confirm-device-login")
        .disabled(app.busy || app.networkClock.status != .ready)
    }

    var body: some View {
        NavigationStack {
            let approved = target.identity.request != nil
            let header = LoginReviewHeader(title: approved ? "申请已通过" : "确认登录", approved: approved)
            LoginReviewScroll(header: header, allowsPartialHeight: true) {
                VStack(alignment: .leading, spacing: 18) {
                    VStack(spacing: 10) {
                        ZStack(alignment: .bottomTrailing) {
                            Group {
                                if let savedMatch {
                                    SavedLoginPortrait(choice: savedMatch, size: 72)
                                } else if let name = target.identity.name {
                                    ChirpInitial(name: name, key: target.id.account.hexString, size: 72)
                                } else {
                                    GullArtwork(pose: target.identity.pending ? .mail : .key, size: 72)
                                }
                            }
                            .padding(4)
                            .background(ChirpTheme.accentSubtle, in: .circle)
                            if target.identity.registering {
                                Image(systemName: "checkmark")
                                    .font(.caption.weight(.bold))
                                    .foregroundStyle(ChirpTheme.success.foreground)
                                    .frame(width: 24, height: 24)
                                    .background(ChirpTheme.success.background, in: .circle)
                                    .overlay { Circle().stroke(ChirpTheme.raised, lineWidth: 2) }
                            }
                        }
                        displayName
                            .font(.system(.title2, design: .rounded, weight: .bold))
                            .foregroundStyle(ChirpTheme.ink)
                            .multilineTextAlignment(.center)
                            .lineLimit(2)
                        HStack(spacing: 5) {
                            Image(systemName: "lock.fill").font(.caption2).accessibilityHidden(true)
                            Text(verbatim: target.site.authority).textSelection(.enabled)
                        }
                        .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.top, 4)

                    if target.identity.request != nil {
                        NetworkClockNotice(clock: app.networkClock)
                        if target.identity.registering, app.networkClock.status == .ready {
                            Text("请在本机解锁并登录，完成设备验证。")
                                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                                .multilineTextAlignment(.center)
                                .frame(maxWidth: .infinity)
                        }
                    }
                    if let old = target.replacing {
                        VStack(alignment: .leading, spacing: 10) {
                            Label("登录成功后将替换本机原有身份", systemImage: "exclamationmark.triangle.fill")
                                .font(.headline).foregroundStyle(ChirpTheme.warning.foreground)
                            DeviceReference(title: "原设备指纹", value: old.pin.fingerprint.hexString)
                        }
                        .padding(14)
                        .background(ChirpTheme.warning.background, in: .rect(cornerRadius: 14))
                    }
                    if !target.identity.registering {
                        Text("主动登录会结束该账号在其他设备上的登录和通话。")
                            .font(.callout).foregroundStyle(ChirpTheme.secondary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: .infinity)
                    }
                    Toggle(isOn: $automatic) {
                        Text("下次自动登录")
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .toggleStyle(.switch)
                    .font(.body.weight(.medium))
                    .accessibilityIdentifier("auto-sign-in")
                    .padding(.horizontal, 16).padding(.vertical, 13)
                    .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 14, style: .continuous))
                    DisclosureGroup("身份详情") {
                        VStack(alignment: .leading, spacing: 12) {
                            if let request = target.identity.request {
                                DeviceReference(title: "申请编号", value: request)
                            }
                            DeviceReference(title: "账号编号", value: target.id.account.hexString)
                            DeviceReference(title: "设备编号", value: target.id.device.hexString)
                            DeviceReference(title: "完整指纹", value: target.id.fingerprint.hexString)
                        }.padding(.top, 10)
                    }
                    #if os(macOS)
                    .disclosureGroupStyle(MacFormDisclosureStyle())
                    #endif
                }
            } actions: {
                Button(approved ? "稍后登录" : "取消", role: .cancel) { dismiss() }
                    .accessibilityIdentifier("defer-login")
                    .loginAction(.neutral)
                    .keyboardShortcut(.cancelAction)
                login.loginAction(.teal)
            }
        }
        #if os(macOS)
        .frame(width: 440, height: 472)
        .withPresentationPreferences()
        #endif
        .chirpSheet()
    }
}

struct PendingRemovalConfirmation: View {
    let review: Enrollment.Removal
    let confirm: () -> Void
    @Environment(\.dismiss) private var dismiss

    private var title: LocalizedStringKey {
        if review.target.identity.registering { return "取消注册申请？" }
        return review.target.identity.pairing ? "放弃暂存身份？" : "取消恢复申请？"
    }

    private var consequence: LocalizedStringKey {
        if !review.target.identity.registering {
            return "这会删除本机暂存的设备密钥。服务器上的申请和设备登记会保留，已登录设备不受影响。"
        }
        switch review.registration {
        case .pending:
            return "服务器上的申请无法撤回。删除本机密钥后，即使管理员批准，也无法激活这个账号，备份文件也将无法使用。"
        case .rejected:
            return "管理员已拒绝这份申请。删除本机记录后，请自行清理这次注册生成的两份备份文件，它们无法用于恢复账号。"
        case nil:
            return "服务器未查到这份申请。将删除本机的申请和设备密钥，已保存的两份文件会保留。"
        case .approved:
            return "请在本机解锁并登录，完成设备验证。"
        }
    }

    private var remove: some View {
        Button(role: .destructive) {
            dismiss()
            confirm()
        } label: {
            Label("删除本机暂存身份", systemImage: "trash")
                #if os(iOS)
                .frame(maxWidth: .infinity)
                #endif
        }
        .controlSize(.large)
        .disabled(review.registration == .approved)
    }

    var body: some View {
        NavigationStack {
            LoginReviewScroll(header: LoginReviewHeader(title: title)) {
                VStack(alignment: .leading, spacing: 18) {
                    LoginIdentitySummary(identity: review.target.identity, recent: nil)
                    Label {
                        Text(verbatim: review.target.site.authority).textSelection(.enabled)
                    } icon: { Image(systemName: "lock.shield.fill") }
                    Label(consequence, systemImage: "exclamationmark.triangle.fill")
                        .fixedSize(horizontal: false, vertical: true)
                        .foregroundStyle(ChirpTheme.danger.foreground)
                        .padding(14).background(ChirpTheme.danger.background, in: .rect(cornerRadius: 14))
                    if let request = review.target.identity.request {
                        DeviceReference(title: "申请编号", value: request)
                    }
                    DeviceReference(title: "完整指纹", value: review.id.fingerprint.hexString)
                }
            } actions: {
                Button(review.target.identity.pairing ? "保留暂存身份" : "保留申请", role: .cancel) { dismiss() }
                    .loginAction(.neutral)
                    .keyboardShortcut(.cancelAction)
                remove.loginAction(.quietDanger)
            }
        }
        #if os(macOS)
        .frame(width: 492, height: 568)
        #endif
        .chirpSheet()
    }
}

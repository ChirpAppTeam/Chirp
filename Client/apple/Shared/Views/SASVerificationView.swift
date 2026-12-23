import SwiftUI
import UniformTypeIdentifiers

private struct PairingImageExport: Transferable {
    weak var pairing: DevicePairingSession?

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .png) { item in
            guard let pairing = item.pairing else { throw ClientFailure(.verificationEnded) }
            return try await pairing.pairingPNG()
        }
    }
}

struct VerificationQR: View {
    let value: String

    private var image: Image? {
        guard let png = try? DevicePairingImages.png(value) else { return nil }
        #if os(iOS)
        guard let image = UIImage(data: png) else { return nil }
        return Image(uiImage: image)
        #else
        guard let image = NSImage(data: png) else { return nil }
        return Image(nsImage: image)
        #endif
    }

    var body: some View {
        if let image {
            image.interpolation(.none).resizable().scaledToFit()
                .frame(maxWidth: 256, maxHeight: 256)
                .padding(14)
                .background(.white, in: .rect(cornerRadius: 20, style: .continuous))
                .shadow(color: ChirpTheme.shadow, radius: 12, y: 4)
                .accessibilityLabel("核验二维码")
                .privacySensitive()
        } else {
            FailureText(ClientFailure(.qrGenerationFailed)).foregroundStyle(ChirpTheme.danger.foreground)
        }
    }
}

struct SASVerificationView: View {
    let app: ApplicationSession
    let pairing: DevicePairingSession
    @State private var exporting = false
    @State private var exportResult: Bool?

    var body: some View {
        #if os(macOS)
        if let request = pairing.request {
            let nickname = app.profileName(request.account)
            MacRoomVerification(
                phase: pairing.phase, incoming: request.invitationID != nil,
                invitationID: pairing.id, code: pairing.code, deadline: pairing.deadline,
                peer: request.room.peer, nickname: nickname, platform: app.call?.platform(request.room.peerEntry) ?? "",
                label: Binding(get: { pairing.roomLabelDraft ?? nickname ?? "" },
                               set: { pairing.roomLabelDraft = $0 }),
                busy: app.busy,
                confirm: { app.confirmVerification(pairing, label: $0) },
                reject: { app.rejectVerification(pairing) },
                collapse: { app.pairingCollapsed = true },
                cancel: {
                    guard pairing.phase.canCancelRoomVerification else { return }
                    app.stopPairing(pairing)
                }
            )
            .id(ObjectIdentifier(pairing))
            .environment(app)
            .safeAreaInset(edge: .top, spacing: 0) { macFailure }
            .macVerificationSheet()
            .withPresentationPreferences()
        } else {
            standardVerification
        }
        #else
        standardVerification
        #endif
    }

    private var standardVerification: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    if pairing.isDevicePairing { NetworkClockNotice(clock: app.networkClock) }
                    #if os(iOS)
                    if pairing.request != nil {
                        MessageText(pairing.roomProgress).font(.headline)
                    }
                    #endif
                    if let code = pairing.code {
                        comparison(code)
                    } else {
                        if let qr = pairing.qr, pairing.phase == .waiting {
                            Text("请用已登录的设备扫描此二维码").font(.title2.bold())
                                #if os(iOS)
                                .foregroundStyle(ChirpTheme.ink).accessibilityAddTraits(.isHeader)
                                .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                                #endif
                            #if os(macOS)
                            Text("在已登录的设备上选择「授权新设备」，然后扫描下方的二维码。")
                                .foregroundStyle(ChirpTheme.secondary)
                            #else
                            Text("在那台设备上打开「我的」，选择「授权新设备」。")
                                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                                .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                            #endif
                            VerificationQR(value: qr).frame(maxWidth: .infinity)
                            Button {
                                guard pairing.phase == .waiting, .now < pairing.deadline else { return }
                                exportResult = nil
                                exporting = true
                            } label: {
                                Label("保存配对码为 PNG", systemImage: "square.and.arrow.down")
                            }
                            #if os(macOS)
                            .macSecondaryAction()
                            .frame(maxWidth: .infinity)
                            #else
                            .buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 13), tone: .secondary,
                                                         fullSize: true, compact: app.signedIn, outlined: !app.signedIn))
                            #endif
                            .accessibilityIdentifier("export-device-pairing-png")
                            #if os(iOS)
                            Text("图片仅供你自己的已登录设备使用，配对结束后失效。两台设备仍需核对三组数字。")
                                .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                            #else
                            Text("请只将图片交给你自己的已登录设备。图片随本次配对失效，两台设备仍须核对三组数字。")
                                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                            #endif
                            if let exportResult {
                                if exportResult {
                                    Label("配对码图片已保存", systemImage: "checkmark.circle")
                                        .foregroundStyle(ChirpTheme.success.foreground)
                                        .accessibilityIdentifier("pairing-image-saved")
                                } else {
                                    Label("未能保存图片，请检查保存位置后重试。", systemImage: "exclamationmark.triangle")
                                        .foregroundStyle(ChirpTheme.danger.foreground)
                                }
                            }
                        }
                        #if os(iOS)
                        if let request = pairing.request {
                            VStack(alignment: .leading, spacing: 14) {
                                HStack(spacing: 12) {
                                    IdentityAvatar(identity: .pending(account: request.account))
                                    FriendProfileHint(app: app, account: request.account)
                                }
                                Divider()
                                MessageText("邀请编号 \(String(pairing.id.hexString.prefix(12)))")
                                    .font(.subheadline.monospaced()).foregroundStyle(ChirpTheme.secondary)
                                if request.invitationID == nil {
                                    Text("等待回应期间无法核验其他设备。取消即可撤回邀请。")
                                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(18).phonePanel().privacySensitive()
                        }
                        HStack(spacing: 10) {
                            ProgressView().controlSize(.small).accessibilityHidden(true)
                            Text("等待对方设备").font(.subheadline.weight(.medium))
                        }
                        .foregroundStyle(ChirpTheme.secondary).frame(maxWidth: .infinity)
                        #else
                        ProgressView("等待对方设备").controlSize(.small).frame(maxWidth: .infinity)
                        #endif
                    }
                }
                #if os(iOS)
                .foregroundStyle(ChirpTheme.ink)
                #endif
                .frame(maxWidth: 500, alignment: .leading)
                .padding(20)
                .frame(maxWidth: .infinity)
            }
            .defaultScrollAnchor(.center, for: .alignment)
            .scrollDismissesKeyboard(.interactively)
            .background(ChirpTheme.canvas)
            .navigationTitle("设备核验")
            #if os(iOS)
            .safeAreaInset(edge: .bottom) {
                if let failure = app.bannerFailure {
                    PhoneFailureTray(failure: failure) { app.failure = nil }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                DeadlineLabel(deadline: pairing.deadline, purpose: .verification).phoneFooter()
            }
            .toolbar {
                if pairing.request != nil {
                    ToolbarItem(placement: .primaryAction) { collapse }
                }
                if let call = app.call {
                    ToolbarItem(placement: .primaryAction) { CallMuteButton(call: call) }
                }
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消", role: .cancel) { app.stopPairing(pairing) }
                        .accessibilityLabel("取消核验")
                        .accessibilityIdentifier("cancel-verification")
                }
            }
            #else
            .safeAreaInset(edge: .top, spacing: 0) { macFailure }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 10) {
                        DeadlineLabel(deadline: pairing.deadline, purpose: .verification).fixedSize()
                        Spacer(minLength: 0)
                        cancelDevicePairing.fixedSize()
                    }
                    VStack(alignment: .trailing, spacing: 10) {
                        DeadlineLabel(deadline: pairing.deadline, purpose: .verification)
                        cancelDevicePairing
                    }
                }.macSheetFooter()
            }
            #endif
        }
        .fileExporter(isPresented: $exporting, item: PairingImageExport(pairing: pairing), contentTypes: [.png],
                      defaultFilename: "Chirp-pairing.png") { result in
            switch result {
            case .success: exportResult = true
            case .failure: exportResult = false
            }
        } onCancellation: {
            exportResult = nil
        }
        .onChange(of: pairing.phase) { exporting = false; exportResult = nil }
        #if os(macOS)
        .frame(minWidth: 460, idealWidth: 540, minHeight: 400, idealHeight: 580)
        #endif
    }

    #if os(macOS)
    @ViewBuilder private var macFailure: some View {
        if let failure = app.bannerFailure {
            MacInlineNotice { ChirpFailureNotice(failure) { app.failure = nil } }
        }
    }

    private var cancelDevicePairing: some View {
        Button("取消核验", role: .cancel) { app.stopPairing(pairing) }
            .accessibilityIdentifier("cancel-verification")
    }
    #else
    private var collapse: some View {
        Button("收起核验") { app.pairingCollapsed = true }
            .accessibilityHint("保留本次核验，可从房间继续。")
            .accessibilityIdentifier("collapse-verification")
    }
    #endif

    @ViewBuilder private func comparison(_ code: String) -> some View {
        Text("核对三组安全码").font(.system(.title2, design: .rounded, weight: .bold))
            .accessibilityAddTraits(.isHeader)
        if pairing.friend != nil {
            Text("逐组核对，开头的零也要读。在房内念出数字时，其他人也能听见。首次核验请优先当面或通过独立可信的渠道核对。")
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
        } else {
            Text("请对照两台设备的屏幕，逐组核对数字。")
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
        }
        SASDecimalGroups(decimals: code.split(separator: "-").map(String.init))
            .privacySensitive()
        if pairing.friend == nil {
            Text("确认后请保持两台设备在线，直到新设备保存成功。如果取消或超时，请在「个人设备」中核对登记结果。")
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        if pairing.candidateID != nil {
            Text("如果本机已有同账号身份，新身份登录并通过授权核验后会替换它。")
                .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                .fixedSize(horizontal: false, vertical: true)
        }
        if pairing.phase == .comparing {
            VerificationConfirmation(app: app, pairing: pairing,
                                     label: pairing.roomLabelDraft ?? pairing.friend.flatMap { app.profileName($0.account) } ?? "")
                .id(ObjectIdentifier(pairing))
        } else {
            HStack(spacing: 10) {
                ProgressView().controlSize(.small)
                Text("等待对方确认").font(.callout).foregroundStyle(ChirpTheme.secondary)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 8)
        }
    }
}

struct DeadlineLabel: View {
    enum Purpose { case verification, confirmation, join }
    let deadline: ContinuousClock.Instant
    let purpose: Purpose

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            let remaining = ContinuousClock.now.duration(to: deadline).components
            let seconds = max(0, remaining.seconds + (remaining.attoseconds > 0 ? 1 : 0))
            let clock = String(format: "%lld:%02lld", seconds / 60, seconds % 60)
            let message: LocalizedMessage = switch purpose {
            case .verification: "核验剩余 \(clock)"
            case .confirmation: "确认剩余 \(clock)"
            case .join: "申请剩余 \(clock)"
            }
            MessageLabel(message, systemImage: "clock")
                .font(.callout.monospacedDigit())
                #if os(iOS)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .accessibilityShowsLargeContentViewer()
                #endif
                .foregroundStyle(seconds <= 30 ? ChirpTheme.warning.foreground : ChirpTheme.secondary)
                .padding(.horizontal, 12).padding(.vertical, 6)
                .background(seconds <= 30 ? ChirpTheme.warning.background : ChirpTheme.surfaceSubtle, in: .capsule)
                .overlay { Capsule().strokeBorder(seconds <= 30 ? ChirpTheme.warning.border : ChirpTheme.separator) }
        }
    }
}

private extension ApplicationSession {
    func confirmVerification(_ pairing: DevicePairingSession, label: String?, replacing: Data? = nil) {
        run {
            guard self.pairing === pairing else { return }
            try await self.confirmPairing(friendLabel: label, replacing: replacing)
        }
    }

    func rejectVerification(_ pairing: DevicePairingSession) {
        guard self.pairing === pairing, pairing.phase == .comparing else { return }
        stopPairing(pairing)
        failure = ClientFailure(.verificationMismatch)
    }
}

private struct VerificationConfirmation: View {
    let app: ApplicationSession
    let pairing: DevicePairingSession
    @State var label: String

    var body: some View {
        let friend = pairing.friend
        let name = friend == nil ? nil : FriendDevice.normalizedLabel(label)
        #if os(iOS)
        if let friend {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 12) {
                    ProfileAvatar(name: app.profileName(friend.account) ?? "?", account: friend.account, size: 42)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(verbatim: app.profileName(friend.account) ?? String(friend.account.hexString.prefix(12)))
                            .font(.headline).foregroundStyle(ChirpTheme.ink).lineLimit(1)
                        if let entry = pairing.request?.room.peerEntry {
                            PlatformBadge(platform: app.call?.platform(entry) ?? "")
                        }
                    }
                    Spacer(minLength: 0)
                }
                FriendLabelField(text: $label)
                    .onChange(of: label) { if pairing.request != nil { pairing.roomLabelDraft = label } }
                if let nickname = app.profileName(friend.account), !nickname.isEmpty {
                    Button("填入对方昵称", systemImage: "text.badge.plus") { label = nickname }
                        .phoneAction(.neutral, expand: true)
                        .disabled(app.busy || label == nickname)
                        .accessibilityIdentifier("use-friend-nickname")
                }
                if pairing.request?.room.peerEntry != nil {
                    DisclosureGroup("设备信息与指纹") {
                        DeviceReferences(peer: friend).padding(.top, 8)
                    }
                }
            }
            .padding(16)
            .phonePanel()
            .privacySensitive()
        }
        #endif
        let replacing = app.replacingFingerprint
        if let replacing { PendingIdentityWarning(fingerprint: replacing) }
        let title: LocalizedStringKey = replacing == nil ? "三组数字一致，确认" : "三组数字一致，替换暂存身份"
        let confirm = Button {
            app.confirmVerification(pairing, label: name, replacing: replacing)
        } label: {
            #if os(macOS)
            Label(title, systemImage: "checkmark")
            #else
            Text(title).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity)
            #endif
        }
        .controlSize(.large)
        .disabled(app.busy || (friend != nil && name == nil) || (pairing.isDevicePairing && app.networkClock.status != .ready))
        .accessibilityIdentifier("confirm-verification")
        let reject = Button(role: .destructive) {
            app.rejectVerification(pairing)
        } label: {
            #if os(macOS)
            Label("数字不一致", systemImage: "xmark")
            #else
            Text("数字不一致").frame(maxWidth: .infinity)
            #endif
        }
        .accessibilityIdentifier("reject-verification")
        #if os(macOS)
        LoginActions(centered: true) {
            reject.macDestructiveAction()
            confirm.macAction(replacing == nil ? .teal : .danger)
        }
        #else
        if pairing.isDevicePairing && !app.signedIn {
            LoginActions(centered: true) {
                reject.loginAction(.quietDanger)
                confirm.loginAction(replacing == nil ? .teal : .danger)
            }
        } else {
            VStack(spacing: 10) {
                confirm.chirpPrimaryAction(destructive: replacing != nil)
                reject.phoneAction(.quietDanger, expand: true)
            }
        }
        #endif
    }
}

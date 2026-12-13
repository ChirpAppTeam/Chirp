import Accessibility
import SwiftUI

extension CallController {
    func verificationOptions(in app: ApplicationSession) -> VerificationOptions {
        VerificationOptions(targets: verificationTargets, invitations: app.invitations, roomOnly: true)
    }

    func verificationStatus(in app: ApplicationSession) -> RoomVerificationStatus? {
        guard requests.contains(where: { $0.status == .verification }) else { return nil }
        if !verificationOptions(in: app).incoming.isEmpty { return .invitation }
        return needsVerification ? .devices(verificationPeers.count) : .waiting
    }
}

enum RoomVerificationStatus: Equatable {
    case devices(Int), invitation, waiting

    var symbol: String { self == .waiting ? "clock" : "exclamationmark.shield.fill" }
    var tone: ChirpTheme.Status { self == .waiting ? ChirpTheme.info : ChirpTheme.warning }

    var title: LocalizedMessage {
        switch self {
        case .devices(1): "有 1 台设备待核验"
        case .devices(let count): "有 \(count) 台设备待核验"
        case .invitation: "收到核验邀请"
        case .waiting: "等待其他成员核验"
        }
    }
}

/// Keep the original join action in place through preflight, automatic checks
/// and admission. The delay affects only the copy, never permission or routing.
struct RoomJoinControls: View {
    let call: CallController?
    let cancelling: Bool
    var checkingTarget = false
    let cancel: () -> Void
    @Environment(\.locale) private var locale
    @State private var delayedScreen: RoomEntry.Screen?

    private var screen: RoomEntry.Screen { call?.entry.screen ?? .negotiating }
    private var connecting: Bool { screen == .connecting }
    private var slow: Bool { delayedScreen == screen }
    static var negotiatingTitle: LocalizedMessage {
        #if os(macOS)
        "正在建立加密连接…"
        #else
        "密钥协商中～"
        #endif
    }

    private var title: LocalizedMessage {
        if cancelling { return "正在取消申请…" }
        if checkingTarget { return "正在检查目标房间…" }
        return connecting && slow ? "已加入，正在连接语音" : Self.negotiatingTitle
    }

    var body: some View {
        joinStatus
            .task(id: screen) {
                delayedScreen = nil
                guard !checkingTarget else { return }
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
                delayedScreen = screen
            }
            .onChange(of: title) { _, value in
                AccessibilityNotification.Announcement(value.localized(in: locale)).post()
            }
    }

    private var cancelButton: some View {
        CancelJoinButton(admitted: connecting, cancel: cancel).disabled(cancelling)
    }

    #if os(macOS)
    private var progress: some View {
        HStack(spacing: 10) {
            ProgressView().controlSize(.small).accessibilityHidden(true)
            MessageText(title).font(.body.weight(.medium)).foregroundStyle(ChirpTheme.accent)
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("room-join")
    }
    #endif

    private var joinStatus: some View {
        #if os(macOS)
        VStack(alignment: .leading, spacing: 10) {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 14) { progress.fixedSize(); Spacer(minLength: 0); cancelButton.fixedSize() }
                VStack(alignment: .leading, spacing: 10) { progress; cancelButton }
            }
            if let call { JoinDetails(call: call, slow: slow) }
        }
        #else
        VStack(spacing: 10) {
            Button(action: {}) {
                HStack {
                    ProgressView().controlSize(.small).accessibilityHidden(true)
                    MessageText(title).fixedSize(horizontal: false, vertical: true)
                }
            }
            .chirpPrimaryAction().controlSize(.large).disabled(true)
            .messageAccessibilityLabel(title)
            .accessibilityIdentifier("room-join")
            if let call { JoinDetails(call: call, slow: slow) }
            cancelButton
        }
        #endif
    }
}

private struct CancelJoinButton: View {
    var admitted = false
    let cancel: () -> Void

    var body: some View {
        Button(action: cancel) {
            MessageLabel(admitted ? "离开房间" : "取消加入", systemImage: "xmark.circle")
                .frame(minHeight: 32)
        }
        #if os(iOS)
        .phoneAction(admitted ? .quietDanger : .neutral, expand: true)
        #else
        .chirpBorderedButtons()
        #endif
        .accessibilityIdentifier("cancel-room-join")
    }
}

private struct JoinDetails: View {
    @Environment(\.locale) private var locale
    @ObservedObject var call: CallController
    let slow: Bool

    var body: some View {
        if let request = call.ownRequest {
            if slow, let reason = call.joinDelayReason {
                MessageText(reason).font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("room-join-reason")
            }
            WaitingExpiry(request: request)
        }
        if call.audioStartDelayed {
            let names = call.delayedAudioMembers.compactMap { member -> String? in
                guard case .friend(let label, _, _) = member.identity else { return nil }
                return label
            }
            if names.isEmpty {
                Text("语音尚未就绪。可以继续等待，或离开后重新加入。")
                    .foregroundStyle(ChirpTheme.warning.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                let list = names.formatted(.list(type: .and, width: .short).locale(locale))
                MessageText("已加入房间，正在等待接收 \(list) 的语音。")
                    .foregroundStyle(ChirpTheme.warning.foreground)
                    .fixedSize(horizontal: false, vertical: true)
                    .privacySensitive()
                Button("重试接收语音") { call.retryAudio() }
                    .chirpBorderedButtons()
                    .accessibilityIdentifier("retry-room-audio")
            }
        }
        if let interruption = call.audioInterruption {
            MessageText(interruption.status).foregroundStyle(ChirpTheme.warning.foreground)
            if call.canResumeAudio {
                Button("恢复音频", action: call.resumeAudio).chirpPrimaryAction()
            }
        }
        if let error = call.error { ChirpFailureNotice(error, dismiss: call.dismissError) }
    }
}

struct WaitingExpiry: View {
    let request: WaitingRequest
    @Environment(\.locale) private var locale

    var body: some View {
        if request.expiring {
            VStack(alignment: .leading, spacing: 6) {
                Label("入房申请即将到期，到期后可重新申请。", systemImage: "clock.badge.exclamationmark")
                    .fixedSize(horizontal: false, vertical: true)
                DeadlineLabel(deadline: request.expires, purpose: .join)
            }
            .foregroundStyle(ChirpTheme.warning.foreground)
            .accessibilityIdentifier("room-join-expiring")
            .onAppear {
                let warning: LocalizedMessage = "入房申请即将到期，到期后可重新申请。"
                AccessibilityNotification.Announcement(warning.localized(in: locale)).post()
            }
        }
    }
}

struct ApplicantWaitingView: View {
    @ObservedObject var call: CallController
    let title: String
    let app: ApplicationSession
    @Environment(\.locale) private var locale

    private func progress(_ request: WaitingRequest) -> LocalizedMessage {
        let names = request.pairs.filter(\.needsVerification).map { pair in
            app.profileName(pair.member.account) ?? String(pair.member.account.hexString.prefix(12))
        }
        let remaining = names.formatted(.list(type: .and, width: .short).locale(locale))
        return "\(request.progress)，还需与 \(remaining) 核验"
    }

    var body: some View {
        ScrollView {
            if let request = call.ownRequest {
                VStack(alignment: .leading, spacing: 16) {
                    Text(verbatim: title).font(.title.bold()).accessibilityAddTraits(.isHeader)
                    Text("候场时听不到房内声音。与所有成员核验后，你会自动静音加入。")
                        .foregroundStyle(ChirpTheme.secondary)
                    ProgressView(value: Double(request.pairs.filter(\.complete).count),
                                 total: Double(max(request.pairs.count, 1)))
                        .accessibilityHidden(true)
                    MessageLabel(progress(request), systemImage: "checkmark.shield")
                        .font(.headline).foregroundStyle(ChirpTheme.accent)
                        .privacySensitive()
                        .accessibilityIdentifier("waiting-progress")
                    WaitingExpiry(request: request)
                    VerificationHint()
                    ForEach(request.pairs.sorted { $0.needsVerification && !$1.needsVerification }, id: \.member.entry) { pair in
                        WaitingPairView(call: call, app: app, request: request, pair: pair, applicant: true)
                    }
                }
                .frame(maxWidth: 540, alignment: .leading).padding(20).frame(maxWidth: .infinity)
                .onChange(of: progress(request), initial: true) { _, progress in
                    let message: LocalizedMessage = "候场 · \(progress)"
                    AccessibilityNotification.Announcement(message.localized(in: locale)).post()
                }
            }
        }
        .background(ChirpTheme.canvas)
        .navigationTitle("候场")
        .accessibilityIdentifier("applicant-waiting")
        .safeAreaInset(edge: .bottom, spacing: 0) {
            #if os(iOS)
            CancelJoinButton { call.leave() }.phoneFooter()
            #else
            HStack { Spacer(); CancelJoinButton { call.leave() } }.macSheetFooter()
            #endif
        }
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        #endif
        .onChange(of: call.verificationStatus(in: app)) { _, status in
            if status == .invitation {
                AccessibilityNotification.Announcement(RoomVerificationStatus.invitation.title.localized(in: locale)).post()
            }
        }
    }
}

private struct VerificationHint: View {
    var body: some View {
        Text("服务器昵称仅供参考。请当面或通过可信的通话方式，与对方逐组核对安全码。")
            .font(.callout).foregroundStyle(ChirpTheme.secondary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// The same control stays reachable above the transcript and the roster.
struct WaitingDisclosure: View {
    let count: Int
    let status: RoomVerificationStatus?
    @Binding var expanded: Bool

    static func summary(count: Int, status: RoomVerificationStatus?) -> LocalizedMessage {
        if let status { return "候场 · \(count) 人 · \(status.title)" }
        return "候场 · \(count) 人"
    }

    var body: some View {
        let tone = status?.tone ?? ChirpTheme.info
        let summary = Self.summary(count: count, status: status)
        Button { expanded.toggle() } label: {
            HStack(spacing: 10) {
                Image(systemName: status?.symbol ?? "person.2")
                MessageText(summary).font(.callout.weight(.semibold))
                    .multilineTextAlignment(.leading).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                Image(systemName: expanded ? "chevron.up" : "chevron.down")
            }
            .foregroundStyle(tone.foreground)
            .padding(.horizontal, 14).padding(.vertical, 6)
            #if os(macOS)
            .frame(minHeight: 40)
            #else
            .frame(minHeight: 44)
            .background(tone.background, in: .rect(cornerRadius: 12))
            .contentShape(.rect)
            #endif
        }
        #if os(macOS)
        .buttonStyle(MacCardButtonStyle(surface: .notice(tone)))
        #else
        .buttonStyle(.plain).chirpPlainHover(padding: 2)
        #endif
        .messageAccessibilityLabel(summary)
        .messageAccessibilityValue(expanded ? "已展开" : "已收起")
        .accessibilityIdentifier("room-waiting-toggle")
    }
}

struct MemberWaitingList: View {
    @ObservedObject var call: CallController
    let app: ApplicationSession

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                if call.needsVerification { VerificationHint() }
                ForEach(call.requests) { request in
                    if let pair = request.pairs.first {
                        WaitingPairView(call: call, app: app, request: request, pair: pair, applicant: false)
                    }
                }
            }
            .padding(.vertical, 8)
        }
        .scrollBounceBehavior(.basedOnSize)
    }
}

private struct WaitingPairView: View {
    @ObservedObject var call: CallController
    let app: ApplicationSession
    let request: WaitingRequest
    let pair: WaitingRequest.Pair
    let applicant: Bool

    private var peer: RoomMember { applicant ? pair.member : request.applicant }
    private var actions: [VerificationOptions.Request] {
        call.verificationOptions(in: app).requests.filter { $0.room?.peerEntry == peer.entry }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            let options = actions
            let detail = !applicant && request.status == .queued ? request.delayReason : pair.detail(forApplicant: applicant)
            if pair.needsVerification && !options.isEmpty && app.pairing?.request?.room != options.first?.room {
                ForEach(options, id: \.self) { option in
                    VerificationRow(request: option, name: app.profileName(peer.account), context: .room,
                                    detail: detail, decline: { app.verify(option, decline: true) }) {
                        app.verify(option)
                    }
                    .disabled(app.busy || app.pairing != nil)
                }
            } else {
                FriendProfileHint(app: app, account: peer.account)
                if let detail {
                    MessageLabel(detail, systemImage: pair.complete ? "checkmark.circle.fill" : "clock")
                        .foregroundStyle(pair.complete ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                }
                if pair.needsVerification && options.isEmpty {
                    Text("此设备的当前授权不可用")
                } else if let pairing = app.pairing, let target = pairing.request?.room, target == options.first?.room {
                    OngoingRoomVerification(app: app, pairing: pairing)
                }
            }
            if !applicant {
                WaitingExpiry(request: request)
                if request.status == .verification {
                    let muted = call.mutedReminders.contains(request.id)
                    Button { call.muteReminder(request.id) } label: {
                        MessageLabel(muted ? "本次提醒已静音" : "静音本次提醒", systemImage: "bell.slash")
                            .frame(minHeight: 32)
                    }
                    #if os(iOS)
                    .phoneAction(.neutral, expand: true)
                    #else
                    .chirpBorderedButtons()
                    #endif
                    .disabled(muted)
                    .messageAccessibilityHint("只关闭本机对此申请的提示音，候场仍然可见。")
                    .accessibilityIdentifier("mute-waiting-reminder")
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        #if os(iOS)
        .phonePanel()
        #else
        .background(ChirpTheme.surface, in: .rect(cornerRadius: 16))
        .overlay { RoundedRectangle(cornerRadius: 16).strokeBorder(ChirpTheme.separator).allowsHitTesting(false) }
        #endif
        .privacySensitive()
        .accessibilityElement(children: .contain)
    }
}

struct OngoingRoomVerification: View {
    let app: ApplicationSession
    let pairing: DevicePairingSession

    var body: some View {
        MessageText(pairing.roomProgress).font(.callout)
        Button("继续核验") { app.pairingCollapsed = false }.chirpPrimaryAction()
            .accessibilityIdentifier("resume-verification")
        Button("取消核验") { app.stopPairing(pairing) }.chirpBorderedButtons()
            .accessibilityIdentifier("cancel-verification")
    }
}

extension DevicePairingSession {
    var roomProgress: LocalizedMessage {
        switch phase {
        case .waiting: request?.invitationID == nil ? "已发邀请，等待对方回应" : "已接受，等待对方设备"
        case .comparing: "请核对三组安全码"
        case .confirming: "已确认，等待对方确认和保存"
        case .finished: "正在保存核验结果"
        case .cancelled: "核验已取消，可重新发起"
        }
    }
}

#Preview("Waiting") {
    VStack {
        WaitingDisclosure(count: 2, status: .invitation, expanded: .constant(true))
        WaitingDisclosure(count: 1, status: .waiting, expanded: .constant(false))
        RoomJoinControls(call: nil, cancelling: false) {}
    }
    .padding().background(ChirpTheme.canvas)
}

import Accessibility
import SwiftUI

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
        if call.isAdmitted && call.wantsMicrophone {
            Button("取消开麦", action: call.muteIfNeeded).chirpBorderedButtons()
                .accessibilityIdentifier("cancel-entry-microphone")
        }
        if call.audioStartDelayed {
            let names = call.delayedAudioMembers.compactMap(\.identity.label)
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

/// The same control stays reachable above the transcript and the roster.
struct WaitingDisclosure: View {
    let count: Int
    @Binding var expanded: Bool

    static func summary(count: Int) -> LocalizedMessage {
        return "候场 · \(count) 人"
    }

    var body: some View {
        let tone = ChirpTheme.info
        let summary = Self.summary(count: count)
        Button { expanded.toggle() } label: {
            HStack(spacing: 10) {
                Image(systemName: "person.2")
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
                Text("正在自动检查加入资格。候场者听不到通话，也收不到消息和文件。有人正在加入，请暂停敏感交流。")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                ForEach(call.requests) { request in
                    HStack {
                        FriendProfileHint(app: app, account: request.applicant.account)
                        Spacer(minLength: 0)
                        switch request.status {
                        case .checking: Text("检查设备中")
                        case .queued: Text("排队中")
                        case .preparing: Text("正在建立密钥")
                        }
                    }
                    WaitingExpiry(request: request)
                }
            }.padding(.vertical, 8)
        }
        .scrollBounceBehavior(.basedOnSize)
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

extension RoomSecurity {
    var otherPairSummary: LocalizedMessage {
        let missing = others.count { $0.status != .complete && $0.status != .pending }
        let pending = others.count { $0.status == .pending }
        switch (missing, pending) {
        case (0, 0): return "已全部核验"
        case (0, _): return "\(pending) 对等待确认"
        case (_, 0): return "\(missing) 对未完成"
        default: return "\(missing) 对未完成 · \(pending) 对等待确认"
        }
    }

    var title: LocalizedMessage {
        switch level {
        case .connecting: "正在建立安全连接"
        case .solo: "仅你一人"
        case .pending: rosterChanged ? "名单已变，正在确认" : "正在确认核验状态"
        case .limited: "安全等级受限"
        case .verified: "安全等级已就绪"
        case .unsafe: "安全异常"
        }
    }

    var explanation: LocalizedMessage {
        switch level {
        case .solo: "朋友加入后，就能核验彼此的设备。"
        case .connecting, .pending:
            rosterChanged ? "成员名单已变化。请先检查收件人，等核验状态确认后再谈敏感话题。"
                          : "部分核验信息还没到达或已过期。请等状态确认后再谈敏感话题。"
        case .limited: "还有设备未完成双向核验。当前成员都能收到语音、消息和文件，请先暂停敏感交流。"
        case .verified: "本次通话中，每一对设备都已互相核验。有人加入时，请重新检查名单和进度。"
        case .unsafe: "请停止发送并离开房间，核对设备和授权。保留本机记录，必要时联系管理员。"
        }
    }

    var tone: ChirpTheme.Status {
        switch level {
        case .unsafe: ChirpTheme.danger
        case .limited: ChirpTheme.warning
        case .pending:
            rosterChanged ? ChirpTheme.warning : .init(foreground: ChirpTheme.secondary,
                                                      background: ChirpTheme.surfaceSubtle, border: ChirpTheme.border)
        case .verified: ChirpTheme.success
        case .solo, .connecting: ChirpTheme.info
        }
    }

    var symbol: String {
        switch level {
        case .unsafe, .limited: "exclamationmark.shield.fill"
        case .verified: "checkmark.shield.fill"
        case .pending: rosterChanged ? "exclamationmark.shield.fill" : "clock"
        case .connecting: "clock"
        case .solo: "person.fill"
        }
    }
}

extension RoomSecurity.Pair.Status {
    var title: LocalizedMessage {
        switch self {
        case .checkDevice: "你还没有核验这台设备"
        case .waiting: "等待对方核验本机"
        case .pending: "等待确认"
        case .complete: "已双向核验"
        case .incomplete: "未完成"
        }
    }
}

struct RoomSecurityBar: View {
    let security: RoomSecurity
    let invitation: Bool
    let resume: Bool
    let open: () -> Void

    var body: some View {
        Button(action: open) {
            HStack(spacing: 9) {
                Image(systemName: security.symbol)
                MessageText(security.title).multilineTextAlignment(.leading).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if resume {
                    Text("继续核验")
                } else if invitation {
                    Label("查看邀请", systemImage: "envelope.fill")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                        .padding(.horizontal, 9).padding(.vertical, 4)
                        .background(ChirpTheme.warning.background, in: .capsule)
                } else {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 4) {
                            Text("查看安全状态")
                            Image(systemName: "chevron.forward").imageScale(.small)
                        }.fixedSize()
                        Image(systemName: "chevron.forward")
                    }
                }
            }
            .font(.callout.weight(.semibold))
            .foregroundStyle(security.tone.foreground)
            .padding(.horizontal, 12).padding(.vertical, 7)
            #if os(iOS)
            .frame(minHeight: 44)
            #else
            .frame(minHeight: 38)
            #endif
            .chirpNotice(security.tone, radius: 14)
            .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .messageAccessibilityHint(resume ? "继续核验" : invitation ? "查看邀请" : "查看安全状态")
        .accessibilityIdentifier("room-security")
    }
}

enum RoomDetail: Identifiable {
    case security
    case member(String)
    var id: String {
        switch self {
        case .security: "security"
        case .member(let entry): entry
        }
    }

    enum Next {
        case start(VerificationOptions.Request)
        case decline(VerificationOptions.Request)
        case resume
        case leave
    }
}

/// Finish closing the status sheet before presenting the live SAS comparison.
/// The session checks the exact login, entries and invitation again on action.
struct RoomSecurityPanel: View {
    let app: ApplicationSession
    @ObservedObject var call: CallController
    let detail: RoomDetail
    let perform: (RoomDetail.Next) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var leaving = false
    @State private var review: VerificationOptions.Request?

    init(app: ApplicationSession, call: CallController, detail: RoomDetail, perform: @escaping (RoomDetail.Next) -> Void) {
        self.app = app
        self.call = call
        self.detail = detail
        self.perform = perform
        // Show the exact invitation for review, never accept it here. With
        // multiple invitations, start on the list and let the user choose.
        if case .security = detail, app.pairing == nil, call.canVerify, call.security.level != .unsafe,
           let request = call.verificationOptions(in: app).singleInvitation {
            _review = State(initialValue: request)
        }
    }

    private var title: LocalizedStringKey {
        switch detail {
        case .security: "安全状态"
        case .member: "成员详情"
        }
    }

    var body: some View {
        #if os(macOS)
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                if review != nil {
                    Button("返回") { review = nil }.macStandardAction()
                }
                Text(review == nil ? title : "核验邀请")
                    .font(.title2.bold()).accessibilityAddTraits(.isHeader)
                Spacer(minLength: 8)
                CallMuteButton(call: call)
                Button("完成") { dismiss() }.macStandardAction().keyboardShortcut(.cancelAction)
            }
            .padding(.horizontal, 22).padding(.vertical, 12)
            .background(ChirpTheme.raised)
            Divider()
            if let review { invitationReview(review) }
            else { content }
        }
        .privacySensitive()
        .frame(minWidth: 420, idealWidth: 520, maxWidth: 680, minHeight: 360, idealHeight: 580)
        #else
        NavigationStack {
            content
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { CallMuteButton(call: call) }
                    ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
                }
                .navigationDestination(item: $review) { request in
                    invitationReview(request)
                        .navigationTitle("核验邀请")
                        .navigationBarTitleDisplayMode(.inline)
                        .toolbar {
                            ToolbarItem(placement: .topBarTrailing) { CallMuteButton(call: call) }
                            ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
                        }
                }
        }
        .privacySensitive()
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
    }

    private var content: some View {
        ChirpForm {
            switch detail {
            case .security: overview
            case .member(let id):
                if let member = call.members.first(where: { $0.id == id }) {
                    let row = MemberRow(member, security: call.security, options: call.verificationOptions(in: app),
                                        active: app.pairing?.request?.room.peerEntry)
                    Section { memberRow(row, details: true) }
                    Section { MemberPlaybackPanel(call: call, entryID: id) }
                } else {
                    Section { Text("这位成员已离开房间。") }
                }
            }
        }
    }

    @ViewBuilder private var overview: some View {
        let view = call.security
        Section {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 12) {
                    Image(systemName: view.symbol)
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(view.tone.foreground)
                        .frame(width: 40, height: 40)
                        .background(view.tone.background, in: .circle)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 3) {
                        MessageText(view.title)
                            .font(.title3.bold())
                            .foregroundStyle(view.tone.foreground)
                            .accessibilityAddTraits(.isHeader)
                        if view.level == .limited && call.encryptedHere {
                            Label("当前通话仍受端到端加密保护。", systemImage: "lock.fill")
                                .font(.caption.weight(.medium))
                                .foregroundStyle(ChirpTheme.success.foreground)
                        }
                    }
                }
                MessageText(view.explanation)
                    .font(.callout)
                    .foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                if view.level == .unsafe {
                    ChirpDestructiveButton("离开房间") { leaving = true }
                        .chirpConfirmation("离开房间", isPresented: $leaving) {
                            Button("离开房间", role: .destructive) { perform(.leave) }
                            Button("取消", role: .cancel) {}
                        } message: { Text("离开会清空本机的聊天记录、草稿和附件缓存，并停止传输。已另存的文件会保留。") }
                } else if view.total > 0 {
                    ProgressView(value: Double(view.done), total: Double(view.total)) {
                        Text("双向核验进度").font(.subheadline.weight(.medium))
                    } currentValueLabel: {
                        Text(verbatim: "\(view.done)/\(view.total)").font(.subheadline.weight(.semibold)).monospacedDigit()
                    }
                    .tint(view.level == .verified ? ChirpTheme.success.foreground : ChirpTheme.accent)
                }
            }
            .padding(.vertical, 4)
        }
        if view.level != .unsafe { progress(view) }
    }

    // Capture one set of reports and invitations for the whole list. A
    // deadline can pass while sorting or before a DisclosureGroup renders.
    private struct MemberRow: Identifiable {
        let member: CallMember
        let status: RoomSecurity.Pair.Status?
        let requests: [VerificationOptions.Request]
        let priority: Int
        var id: String { member.id }

        init(_ member: CallMember, security: RoomSecurity, options: VerificationOptions, active: Data?) {
            self.member = member
            status = security.mine.first { $0.second == member.entry }?.status
            requests = options.requests.filter { $0.room.peerEntry == member.entry }
            if active == member.entry { priority = 0 }
            else if requests.contains(where: { $0.invitationID != nil }) { priority = 1 }
            else { priority = status == .complete ? 3 : 2 }
        }
    }

    @ViewBuilder private func progress(_ view: RoomSecurity) -> some View {
        let options = call.verificationOptions(in: app)
        let active = app.pairing?.request?.room.peerEntry
        let rows = call.members.filter { $0.identity.isPeer }.map {
            MemberRow($0, security: view, options: options, active: active)
        }
        let tasks = rows.filter { $0.priority < 3 }.sorted { $0.priority < $1.priority }
        let completed = rows.filter { $0.priority == 3 }
        if !tasks.isEmpty {
            Section("我的核验") {
                ForEach(tasks) { row in memberRow(row) }
            }
        } else if !completed.isEmpty && !view.others.isEmpty && view.level != .verified {
            Section { Text("你已完成自己的核验。其他成员需要互相核验，或等待最新状态送达。") }
        }
        if !completed.isEmpty {
            Section {
                DisclosureGroup("已核验成员（\(completed.count)）") {
                    ForEach(completed) { row in memberRow(row) }
                }
            }
        }
        if !view.others.isEmpty {
            Section {
                DisclosureGroup {
                    ForEach(view.others.sorted { $0.status != .complete && $1.status == .complete }) { pair in
                        HStack(spacing: 8) {
                            Text(verbatim: name(pair.first) + " ↔ " + name(pair.second))
                            Spacer(minLength: 0)
                            MessageText(pair.status.title)
                                .foregroundStyle(pair.status == .complete ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                        }
                        .padding(.vertical, 4).accessibilityElement(children: .combine)
                    }
                } label: {
                    VStack(alignment: .leading) {
                        Text("其他成员之间的核验")
                        MessageText(view.otherPairSummary).font(.footnote)
                            .foregroundStyle(ChirpTheme.secondary)
                    }
                }
            } footer: { Text("仅供查看。只有当事人能确认彼此的设备。") }
        }
    }

    private func name(_ entry: Data) -> String {
        guard let member = call.members.first(where: { $0.entry == entry }) else { return String(entry.hexString.prefix(12)) }
        let id = member.identity.fingerprint?.prefix(6).hexString ?? String(entry.hexString.prefix(12))
        guard let name = member.identity.label else { return id }
        return call.members.count(where: { $0.identity.label == name }) > 1 ? "\(name) · \(id)" : name
    }

    @ViewBuilder private func memberRow(_ row: MemberRow, details: Bool = false) -> some View {
        let member = row.member, status = row.status, requests = row.requests
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                IdentityAvatar(identity: member.identity, size: details ? 52 : 42, isSpeaking: member.isSpeaking, showVerifiedBadge: true)
                VStack(alignment: .leading, spacing: 5) {
                    Text(verbatim: name(member.entry)).font(.headline).lineLimit(3)
                    HStack(spacing: 6) {
                        ChirpStatusPill(message: status?.title ?? "等待确认",
                                        tone: status == .complete ? ChirpTheme.success : ChirpTheme.warning)
                        PlatformBadge(platform: member.platform)
                    }
                }
                Spacer(minLength: 0)
            }
            if member.identity.isNewDevice {
                Label("这个账号还有其他设备。请与对方单独核验这台新设备。", systemImage: "exclamationmark.shield")
                    .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let request = requests.first {
                if details {
                    DisclosureGroup("设备指纹与账号") {
                        DeviceReferences(peer: request.room.peer).padding(.top, 10)
                    }
                }
                if app.pairing?.request?.room == request.room {
                    Button("继续核验") { perform(.resume) }.chirpPrimaryAction()
                } else if app.pairing != nil {
                    Text("正在核验另一台设备。").font(.callout)
                } else {
                    ForEach(requests, id: \.self) { selection in
                        verificationButton(selection, status: status)
                    }
                }
            }
        }
        .padding(.vertical, 6)
    }

    @ViewBuilder private func verificationButton(_ request: VerificationOptions.Request, status: RoomSecurity.Pair.Status?) -> some View {
        let enabled = !app.busy && call.canVerify
        if let id = request.invitationID {
            Button { review = request } label: {
                HStack {
                    Label("查看邀请", systemImage: "envelope.fill")
                    MessageText("邀请编号 \(String(id.hexString.prefix(12)))").font(.footnote.monospaced())
                }
                .foregroundStyle(ChirpTheme.warning.foreground)
                .padding(10).chirpNotice(ChirpTheme.warning)
            }
            .buttonStyle(.plain)
            .disabled(!enabled)
            .accessibilityIdentifier("review-verification")
        } else if status == .checkDevice {
            Button("发起核验") { perform(.start(request)) }
                .chirpPrimaryAction().disabled(!enabled).accessibilityIdentifier("invite-verification")
        } else if status == .complete || status == .waiting {
            Button("重新发起核验") { perform(.start(request)) }
                .chirpBorderedButtons().disabled(!enabled).accessibilityIdentifier("repeat-verification")
        }
    }

    private func invitationReview(_ request: VerificationOptions.Request) -> some View {
        ChirpForm {
            if call.verificationOptions(in: app).incoming.contains(request), let id = request.invitationID {
                Section {
                    FriendProfileHint(app: app, account: request.account)
                    PlatformBadge(platform: call.platform(request.room.peerEntry) ?? "")
                    MessageText("邀请编号 \(String(id.hexString.prefix(12)))").font(.callout.monospaced())
                    Text("请先核对邀请人和设备。昵称、头像和平台仅供参考。接受后，双方还需要逐组核对数字。")
                    DisclosureGroup("设备信息与指纹") {
                        DeviceReferences(peer: request.room.peer).padding(.top, 10)
                    }
                }
                Section {
                    Button("接受邀请") { perform(.start(request)) }
                        .chirpPrimaryAction().disabled(!call.canVerify).accessibilityIdentifier("accept-verification")
                    Button("拒绝邀请", role: .destructive) { perform(.decline(request)) }
                        .chirpBorderedButtons().accessibilityIdentifier("decline-verification")
                }.disabled(app.busy || app.pairing != nil)
            } else {
                Section { Text("邀请已失效，请返回查看当前房间。") }
            }
        }
    }
}

import SwiftUI

struct RoomOccupancy: View {
    let room: LobbyRoom
    var active = false

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { items }.fixedSize(horizontal: true, vertical: false)
            VStack(alignment: .leading, spacing: 6) { items }
        }
        #if os(macOS)
        .font(.callout.weight(.medium))
        #else
        .font(.subheadline.weight(.medium))
        #endif
    }

    @ViewBuilder private var items: some View {
        Label {
            Text(verbatim: "\(room.occupiedCount) / \(LobbyRoom.capacity)").monospacedDigit()
        } icon: { Image(systemName: "person.2") }
        .messageAccessibilityLabel(room.occupancyLabel)
        #if os(iOS)
        .foregroundStyle(room.occupiedCount == 0 ? ChirpTheme.secondary : ChirpTheme.accent)
        #endif
        if room.waitingCount > 0 { MessageText(room.occupancyDetails) }
        if room.isFull {
            MessageText(room.fullLabel)
                #if os(iOS)
                .foregroundStyle(room.hasPlace ? ChirpTheme.accent : ChirpTheme.warning.foreground)
                #endif
        }
        if active {
            Label("返回通话", systemImage: "phone.fill").foregroundStyle(ChirpTheme.accent)
        } else if room.passwordRequired {
            Label("需要密码", systemImage: "lock.fill")
        }
    }
}

#if os(macOS)

struct ActiveRoomSidebarRow: View {
    let room: LobbyRoom
    @ObservedObject var call: CallController

    var body: some View {
        RoomSidebarRow(room: room, active: true, unreadCount: call.chat.unreadCount,
                       memberCount: call.members.count, speaking: call.members.contains { call.showsSpeech(for: $0) })
    }
}

struct RoomSidebarRow: View {
    let room: LobbyRoom
    let active: Bool
    var unreadCount = 0
    var memberCount = 0
    var speaking = false
    @Environment(\.locale) private var locale

    private var names: String {
        room.members.map(\.name).joined(separator: locale.language.languageCode == "zh" ? "、" : ", ")
    }

    @ViewBuilder private var subtitle: some View {
        if active {
            if unreadCount > 0 { MessageText("\(unreadCount) 条新消息") }
            else {
                ViewThatFits(in: .horizontal) {
                    Text("成员 · \(memberCount)").fixedSize()
                    HStack(spacing: 4) {
                        Image(systemName: "person.2")
                        Text(verbatim: memberCount.formatted()).monospacedDigit()
                    }
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel("成员 · \(memberCount)")
                }
            }
        } else if room.occupiedCount == 0 {
            Text("暂无成员")
        } else {
            HStack(spacing: 6) {
                if room.waitingCount > 0 { MessageText("\(room.waitingCount) 人候场").fixedSize() }
                if !room.members.isEmpty { Text(verbatim: names).privacySensitive() }
            }
        }
    }

    var body: some View {
        Label {
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: room.name).font(.body.weight(.medium))
                    subtitle.font(.callout).foregroundStyle(.secondary)
                }.lineLimit(1)
                Spacer(minLength: 0)
                if active {
                    if unreadCount > 0 {
                        ChirpStatusPill(verbatim: "\(unreadCount)", symbol: "bubble.left.fill", tone: ChirpTheme.info)
                    } else {
                        ChirpStatusPill("当前", tone: ChirpTheme.success)
                    }
                } else if !room.canRequestPlace {
                    ChirpStatusPill(message: room.fullLabel, tone: ChirpTheme.warning).fixedSize()
                } else if room.occupiedCount > 0 {
                    Text(verbatim: room.occupiedCount.formatted())
                        .font(.caption.monospacedDigit().weight(.semibold))
                        .foregroundStyle(ChirpTheme.selectedForeground)
                        .padding(.horizontal, 7).padding(.vertical, 2)
                        .background(ChirpTheme.accentSubtle, in: .capsule)
                        .messageAccessibilityLabel(room.occupancyLabel)
                }
            }.frame(minHeight: 46)
        } icon: {
            RoomThumbnail(room: room.configuration, active: active, size: 36, speaking: speaking)
        }
        .labelStyle(MacSidebarLabel(iconWidth: 36))
        .help(Text(verbatim: room.name + (active || names.isEmpty ? "" : "\n" + names)))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("voice-room-\(room.id)")
    }
}

#endif

/// Give long names and descriptions the full width instead of squeezing them
/// next to the illustration. Measure the actual localized text at this width.
struct RoomHeadingLayout: Layout {
    #if os(iOS)
    var allowsArtwork = true
    #endif

    private func widths(_ width: CGFloat, text: LayoutSubview) -> (text: CGFloat, art: CGFloat) {
        let column = width * 0.61
        #if os(iOS)
        guard allowsArtwork, width >= 268 else { return (width, 0) }
        #else
        guard width >= 360 else { return (width, 0) }
        #endif
        guard text.sizeThatFits(.init(width: column, height: nil)).height <= 208 else { return (width, 0) }
        return (column, width)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = min(proposal.width ?? 600, 820)
        let columns = widths(width, text: subviews[0])
        let text = subviews[0].sizeThatFits(.init(width: columns.text, height: nil))
        return CGSize(width: width, height: max(text.height, columns.art == 0 ? 0 : min(208, width * 0.32)))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let columns = widths(bounds.width, text: subviews[0])
        subviews[0].place(at: CGPoint(x: bounds.minX, y: bounds.midY), anchor: .leading,
                          proposal: .init(width: columns.text, height: nil))
        subviews[1].place(at: CGPoint(x: bounds.maxX, y: bounds.maxY), anchor: .bottomTrailing,
                          proposal: .init(width: columns.art, height: bounds.height))
    }
}

#if os(macOS)
struct RoomOverview: View {
    let room: LobbyRoom
    let progress: RoomJoinControls?
    let inAnotherRoom: Bool
    let canSwitch: Bool
    let maintenance: Bool
    let busy: Bool
    let join: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                VStack(spacing: 0) {
                    roomBanner
                    joinActions
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .foregroundStyle(ChirpTheme.secondary)
                        .padding(.horizontal, 20).padding(.vertical, 16)
                }
                .background(ChirpTheme.surface)
                .clipShape(.rect(cornerRadius: 18, style: .continuous))
                .shadow(color: ChirpTheme.shadow.opacity(0.46), radius: 10, y: 4)
                directory
            }
            .frame(maxWidth: 820).padding(24).frame(maxWidth: .infinity)
        }
    }

    private var roomBanner: some View {
        RoomHeadingLayout {
            VStack(alignment: .leading, spacing: 12) {
                ChirpCoverBadge(room.isDefault ? "默认房间" : "语音房间",
                                symbol: room.isDefault ? "house.fill" : "waveform")
                Text(verbatim: room.name)
                    .font(.system(size: 29, weight: .semibold, design: .rounded))
                    .accessibilityAddTraits(.isHeader)
                if !room.description.isEmpty {
                    Text(verbatim: room.description).font(.body).lineSpacing(3)
                }
                RoomOccupancy(room: room)
            }
            .foregroundStyle(.white).textSelection(.enabled)
            .fixedSize(horizontal: false, vertical: true)
            .padding(24)
            RoomArtwork(roomID: room.id)
                .zIndex(-1)
        }
        .background(ChirpTheme.sea)
    }

    @ViewBuilder private var joinActions: some View {
        VStack(alignment: .leading, spacing: 14) {
            if progress == nil {
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text("房间容量").font(.caption.weight(.semibold)).foregroundStyle(ChirpTheme.secondary)
                        Spacer(minLength: 0)
                        Text(verbatim: "\(room.occupiedCount) / \(LobbyRoom.capacity)")
                            .font(.caption.weight(.semibold)).monospacedDigit()
                            .foregroundStyle(room.isFull ? ChirpTheme.warning.foreground : ChirpTheme.ink)
                    }
                    RoomOccupancyBar(room: room)
                }
            }
            if let progress {
                progress
            } else if maintenance {
                Label("维护中，暂停加入房间。", systemImage: "wrench.and.screwdriver")
            } else if inAnotherRoom && !canSwitch {
                Label("请先退出当前房间或取消入房申请。", systemImage: "phone.fill")
            } else if !room.canRequestPlace {
                Label("房间已满，有空位后即可加入。", systemImage: "person.2.fill")
                    .foregroundStyle(ChirpTheme.warning.foreground)
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 14) {
                        joinHint.fixedSize()
                        Spacer(minLength: 0)
                        joinButton
                    }
                    VStack(alignment: .leading, spacing: 12) {
                        joinHint
                        joinButton.frame(maxWidth: .infinity, alignment: .trailing)
                    }
                }
            }
        }
    }

    private var joinHint: some View {
        Label("接通后默认开麦，候场时不会采集声音。", systemImage: "mic")
            .font(.body).foregroundStyle(ChirpTheme.secondary)
        .fixedSize(horizontal: false, vertical: true)
    }

    private var joinButton: some View {
        Button(action: join) {
            Group {
                if room.passwordRequired { Label("输入房间密码", systemImage: "lock") }
                else if canSwitch { Label("切换到此房间", systemImage: "arrow.left.arrow.right") }
                else { Label("加入房间", systemImage: "phone.fill") }
            }
            .frame(minWidth: 108, minHeight: 24)
        }
        .chirpPrimaryAction().controlSize(.large)
        .disabled(busy)
        .fixedSize(horizontal: true, vertical: false)
        .accessibilityIdentifier("room-join")
    }

    private var directory: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("房间成员").font(.title3.weight(.semibold)).accessibilityAddTraits(.isHeader)
            if room.members.isEmpty {
                VStack(spacing: 10) {
                    GullArtwork(pose: .friends, size: 126)
                    Text("暂无已加入的成员").font(.headline)
                    if !maintenance && !inAnotherRoom && progress == nil && room.waitingCount == 0 {
                        Text("你可以先加入，等朋友进来。").foregroundStyle(ChirpTheme.secondary)
                    }
                }
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity).padding(.vertical, 38)
            } else {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 164), spacing: 12, alignment: .top)], spacing: 12) {
                    ForEach(room.members) { member in
                        HStack(spacing: 12) {
                            ProfileAvatar(name: member.name, account: member.account, size: 40)
                            Text(verbatim: member.name).font(.body.weight(.medium))
                                .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
                        }
                        .padding(14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .macPanel()
                    }
                }.privacySensitive()
            }
        }.foregroundStyle(ChirpTheme.ink)
    }
}

struct RoomPasswordView: View {
    let room: LobbyRoom
    let busy: Bool
    let canSwitch: Bool
    let maintenance: Bool
    @Binding var failure: ClientFailure?
    let progress: RoomJoinControls?
    let join: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var password = ""
    @FocusState private var focused: Bool

    private var canJoin: Bool { !password.isEmpty && !busy && !maintenance && room.canRequestPlace }

    private func submit() {
        guard canJoin else { return }
        focused = false
        join(password)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Label { Text(verbatim: room.name).font(.title2.bold()) } icon: { Image(systemName: "lock.fill") }
                        .labelStyle(MacSectionIcon())
                    VStack(alignment: .leading, spacing: 6) {
                        Text("房间密码").font(.subheadline.weight(.medium))
                        SecureField("房间密码", text: $password, prompt: Text("输入房间密码").foregroundColor(ChirpTheme.muted))
                            .chirpInput(isFocused: focused, invalid: failure?.code == ClientErrorCode.denied.rawValue) { focused = true }
                            .focused($focused).disabled(busy || progress != nil)
                            .submitLabel(.join).onSubmit(submit)
                            .privacySensitive()
                            .accessibilityIdentifier("room-password")
                            .onChange(of: password) { failure = nil }
                    }
                    if maintenance { Label("维护中，暂停加入房间。", systemImage: "wrench.and.screwdriver") }
                    if !busy && !room.canRequestPlace { Text("房间已满").foregroundStyle(ChirpTheme.warning.foreground) }
                    if let failure {
                        if failure.code == ClientErrorCode.denied.rawValue {
                            ChirpFailureNotice(failure, explanation: "无法加入。请检查房间密码，或联系管理员确认加入权限。")
                                .onAppear { focused = true }
                        } else {
                            ChirpFailureNotice(failure)
                        }
                    }
                }
                .padding(24)
            }
            .background(ChirpTheme.canvas)
            .navigationTitle("加入房间")
            .safeAreaInset(edge: .bottom, spacing: 0) {
                Group {
                    if let progress { progress }
                    else {
                        HStack(spacing: 12) {
                            Button("取消", role: .cancel) { dismiss() }.disabled(busy)
                            joinButton
                        }
                    }
                }.macSheetFooter()
            }
        }
        .interactiveDismissDisabled(busy)
        .onAppear { focused = true }
        .frame(minWidth: 400, idealWidth: 440, minHeight: 260, idealHeight: failure == nil ? 260 : 320)
    }

    private var joinButton: some View {
        Button(action: submit) {
            if canSwitch { Label("切换到此房间", systemImage: "arrow.left.arrow.right") }
            else { Label("加入房间", systemImage: "phone.fill") }
        }
        .chirpPrimaryAction().controlSize(.large)
        .disabled(!canJoin)
    }
}

struct MacCallReturnButton: View {
    let title: String
    let status: CallShortcutStatus
    var unreadCount = 0
    var joining = false
    let action: () -> Void

    private var isAttention: Bool {
        if case .attention = status { return true }
        return false
    }

    var body: some View {
        Button(action: action) {
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 5) {
                    heading
                        .font(.subheadline.weight(.semibold))
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    HStack(spacing: 6) {
                        Text(verbatim: title).lineLimit(1).foregroundStyle(ChirpTheme.secondary)
                        if unreadCount > 0 {
                            Text(verbatim: "\(unreadCount)").monospacedDigit().bold()
                                .foregroundStyle(ChirpTheme.onAccent)
                                .padding(.horizontal, 6).padding(.vertical, 1)
                                .background(ChirpTheme.accent, in: .capsule).fixedSize()
                        }
                    }
                    .font(.caption)
                }
                Spacer(minLength: 0)
                Image(systemName: "arrow.uturn.backward").font(.body.weight(.semibold))
            }
            .padding(.horizontal, 12).padding(.vertical, 10)
            .foregroundStyle(isAttention ? ChirpTheme.warning.foreground : ChirpTheme.accent)
        }
        .buttonStyle(MacCardButtonStyle(surface: isAttention ? .notice(ChirpTheme.warning) : .callShortcut))
        .messageHelp(joining ? "返回入房进度" : "返回通话")
        .messageAccessibilityLabel(joining ? "返回入房进度" : "返回通话")
        .messageAccessibilityValue(unreadCount > 0
            ? "\(title)，\(status.message)，\(unreadCount) 条新消息" : "\(title)，\(status.message)")
        .accessibilityIdentifier("return-to-call")
        .privacySensitive()
    }

    @ViewBuilder private var heading: some View {
        switch status {
        case .connected(let muted):
            HStack(spacing: 6) {
                Circle().fill(ChirpTheme.accent).frame(width: 6, height: 6)
                Text("已加入语音")
                Image(systemName: muted ? "mic.slash.fill" : "mic.fill")
            }
        case .connecting(let message):
            HStack(spacing: 6) {
                ProgressView().controlSize(.mini)
                MessageText(message)
            }
        case .attention(let message):
            MessageLabel(message, systemImage: "exclamationmark.triangle.fill")
                .labelStyle(.titleAndIcon).foregroundStyle(ChirpTheme.warning.foreground)
        }
    }
}
#endif

enum CallShortcutStatus {
    case connecting(LocalizedMessage)
    case attention(LocalizedMessage)
    case connected(muted: Bool)

    var message: LocalizedMessage {
        switch self {
        case .connecting(let message), .attention(let message): message
        case .connected(let muted): muted ? "麦克风已静音" : "麦克风已开启"
        }
    }
}

struct ReturnToCall: View {
    @ObservedObject var call: CallController
    let app: ApplicationSession
    let title: String
    let action: () -> Void

    private var callStatus: CallShortcutStatus {
        if call.entry.screen == .connecting { return .connecting("已加入，正在连接语音") }
        if call.entry.screen == .negotiating { return .connecting(RoomJoinControls.negotiatingTitle) }
        if !call.isMuted && !call.isConnected { return .attention("麦克风已开启，正在等待语音恢复") }
        if !call.isMuted && !call.listening { return .attention("已暂停收听，麦克风仍开启。") }
        if let interruption = call.audioInterruption {
            return call.canResumeAudio ? .attention(interruption.status) : .connecting(interruption.status)
        }
        if app.pairing?.request != nil { return .attention("继续核验") }
        if !call.verificationOptions(in: app).incoming.isEmpty { return .attention("收到核验邀请") }
        if [.limited, .pending, .unsafe].contains(call.security.level) { return .attention(call.security.title) }
        if call.openingOnEntry { return .connecting("正在准备开麦") }
        if !call.isConnected { return .connecting(call.status) }
        return .connected(muted: call.isMuted)
    }

    #if os(macOS)
    var body: some View {
        MacCallReturnButton(title: title, status: callStatus, unreadCount: call.chat.unreadCount,
                            joining: call.entry.screen != .call, action: action)
    }
    #else
    private func indicator(for status: CallShortcutStatus) -> (symbol: String, ink: Color, fill: Color) {
        switch status {
        case .attention:
            ("exclamationmark.triangle.fill", ChirpTheme.warning.foreground, ChirpTheme.warning.background)
        case .connecting:
            ("waveform", ChirpTheme.accent, ChirpTheme.accentSubtle)
        case .connected(let muted):
            muted ? ("mic.slash.fill", ChirpTheme.secondary, ChirpTheme.controlFill)
                  : ("mic.fill", ChirpTheme.success.foreground, ChirpTheme.success.background)
        }
    }

    var body: some View {
        HStack(spacing: 0) {
            returnButton
            if call.wantsMicrophone {
                Divider().frame(height: 24).accessibilityHidden(true)
                // Keep this independent of navigation. A late tap may only mute.
                CallMuteButton(call: call)
                    .buttonStyle(.plain)
                    .padding(.leading, 10).padding(.trailing, 18)
                    .layoutPriority(1)
                    .accessibilityValue("麦克风已开启")
                    .accessibilityIdentifier("mute-from-other-tab")
            }
        }
    }

    private var returnButton: some View {
        let state = callStatus
        let status = state.message
        let badge = indicator(for: state)
        return Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: badge.symbol)
                    .font(.subheadline.weight(.medium)).foregroundStyle(badge.ink)
                    .frame(width: 32, height: 32).background(badge.fill, in: .circle)
                VStack(alignment: .leading, spacing: 1) {
                    Text(verbatim: title).font(.subheadline.weight(.semibold))
                        .foregroundStyle(ChirpTheme.ink).lineLimit(1)
                    MessageText(status).font(.caption).foregroundStyle(badge.ink).lineLimit(1)
                }
                Spacer(minLength: 0)
                if call.chat.unreadCount > 0 {
                    Text(verbatim: "\(call.chat.unreadCount)").font(.caption.bold().monospacedDigit())
                        .foregroundStyle(ChirpTheme.onAccent).padding(.horizontal, 7).frame(minHeight: 22)
                        .background(ChirpTheme.accent, in: .capsule).fixedSize()
                }
                Image(systemName: "chevron.up").font(.subheadline.bold())
                    .foregroundStyle(ChirpTheme.accent).frame(width: 24)
            }
            .padding(.horizontal, 12)
            .frame(minHeight: 44).contentShape(.capsule)
        }
        .buttonStyle(.plain)
        .messageAccessibilityLabel(call.entry.screen == .call ? "返回通话" : "返回入房进度")
        .messageHelp(call.entry.screen == .call ? "返回通话" : "返回入房进度")
        .messageAccessibilityValue(call.chat.unreadCount > 0
            ? "\(title)，\(status)，\(call.chat.unreadCount) 条新消息" : "\(title)，\(status)")
        .accessibilityIdentifier("return-to-call")
        .dynamicTypeSize(...DynamicTypeSize.xLarge)
        .accessibilityShowsLargeContentViewer {
            VStack {
                Text(verbatim: title)
                MessageText(status)
                if call.chat.unreadCount > 0 { MessageText("\(call.chat.unreadCount) 条新消息") }
            }
        }
    }
    #endif
}

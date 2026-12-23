import SwiftUI

/// The room can change again while the review is presented. Check both
/// the exact text and the roster again at the point of sealing.
struct ReviewDraftSheet: View {
    @ObservedObject var call: CallController
    let review: DraftReview
    @Environment(\.dismiss) private var dismiss

    private var current: Bool { review.matches(call.chat.draft, audience: call.chatAudience) }
    private var send: some View {
        Button("发送") {
            if call.sendChat(to: review.audience, review: review) { dismiss() }
        }
        .chirpPrimaryAction()
        .disabled(!current || !call.canSendChat)
        .accessibilityIdentifier("room-chat-confirm-recipients")
    }

    var body: some View {
        NavigationStack {
            List {
                #if os(macOS)
                MacPageHeading(title: "核对房间成员", symbol: "person.2").listRowSeparator(.hidden)
                #endif
                Section {
                    Label("写草稿后房间成员有变动，请核对后再发送。", systemImage: "person.2.badge.gearshape")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                    Text(verbatim: review.text).textSelection(.enabled)
                }
                Section("消息接收人") {
                    if !current {
                        Text("草稿或接收人已变化，请返回重新核对。")
                    } else if call.recipients.isEmpty {
                        Text("消息仅自己可见")
                    } else {
                        ForEach(call.recipients) { member in
                            HStack {
                                PlatformBadge(platform: member.platform, compact: true)
                                RoomIdentityLabel(identity: member.identity)
                            }
                        }
                    }
                }
            }
            .chirpForm().privacySensitive()
            #if os(macOS)
            .listStyle(.inset)
            .safeAreaInset(edge: .bottom) {
                HStack {
                    CallMuteButton(call: call)
                    Spacer()
                    Button("取消", role: .cancel) { dismiss() }
                    send
                }.macSheetFooter()
            }
            .frame(minWidth: 460, idealWidth: 500, minHeight: 360, idealHeight: 460)
            #else
            .navigationTitle("核对房间成员")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消", role: .cancel) { dismiss() } }
                ToolbarItem(placement: .primaryAction) { CallMuteButton(call: call) }
            }
            .safeAreaInset(edge: .bottom) { send.phoneFooter() }
            #endif
        }
    }
}

struct ChatDetails: View {
    @ObservedObject var call: CallController
    let message: ChatMessage
    let scope: ChatScope
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                #if os(macOS)
                MacPageHeading(title: "消息详情", symbol: "info.circle").listRowSeparator(.hidden)
                #endif
                Section {
                    Text(message.time, format: .dateTime.year().month().day().hour().minute().second())
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    person(scope.author)
                    DeviceReference(title: "完整指纹", value: scope.author.fingerprint.hexString)
                    if scope.author.identity.isPeer {
                        if let member = call.currentAuthor(of: message) {
                            MemberPlaybackPanel(call: call, entryID: member.id)
                        } else {
                            Text("发送这条消息的设备已离开或暂时无法确认。")
                                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                        }
                    }
                } header: { Text("发送设备") }
                Section {
                    if scope.recipients.isEmpty { Text("消息仅自己可见") }
                    ForEach(scope.recipients) { person($0) }
                } header: { Text("当时的接收设备") } footer: {
                    Text("这里保留消息收发时的成员和核验状态。接收名单不代表对方已读。")
                }
            }
            .chirpForm().privacySensitive()
            #if os(macOS)
            .listStyle(.inset)
            .safeAreaInset(edge: .bottom) {
                HStack {
                    CallMuteButton(call: call)
                    Spacer()
                    Button("完成") { dismiss() }.keyboardShortcut(.defaultAction)
                }.macSheetFooter()
            }
            .frame(minWidth: 470, idealWidth: 520, minHeight: 390, idealHeight: 540)
            #else
            .navigationTitle("消息详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { CallMuteButton(call: call) }
                ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
            }
            #endif
        }
    }

    private func person(_ person: ChatParticipant) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                PlatformBadge(platform: person.platform)
                switch person.identity {
                case .friend:
                    ChirpStatusPill("已核验", symbol: "checkmark.shield.fill", tone: ChirpTheme.success)
                case .guest where !person.identity.isNewDevice:
                    ChirpStatusPill("未核验", symbol: "exclamationmark.shield", tone: ChirpTheme.warning)
                default: EmptyView()
                }
            }
            RoomIdentityLabel(identity: person.identity)
            if person.identity == .own && person.entry != scope.author.entry {
                DeviceReference(title: "完整指纹", value: person.fingerprint.hexString)
            }
        }
    }
}

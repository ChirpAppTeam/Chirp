import Accessibility
import SwiftUI

struct SASDecimalGroups: View {
    let decimals: [String]
    var roomStyle = false
    @ScaledMetric(relativeTo: .title) private var digitSize: CGFloat = 28

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: roomStyle ? 12 : 8) { groups(inRow: true) }
            VStack(spacing: 12) { groups(inRow: false) }
        }
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityIdentifier("sas-decimal-groups")
    }

    private func groups(inRow: Bool) -> some View {
        ForEach(Array(decimals.enumerated()), id: \.offset) { index, value in
            VStack(spacing: 6) {
                MessageText("第 \(index + 1) 组")
                    .font(roomStyle ? .callout.weight(.medium) : .caption)
                    .foregroundStyle(ChirpTheme.secondary)
                Text(verbatim: value)
                    .font(.system(size: roomStyle ? digitSize * 1.1 : digitSize, weight: .semibold, design: .monospaced))
                    .foregroundStyle(roomStyle ? ChirpTheme.teal.ink : ChirpTheme.accent).textSelection(.enabled)
                    .lineLimit(1).minimumScaleFactor(0.65)
                    // Stack the groups before reducing the size of a security code.
                    .fixedSize(horizontal: inRow, vertical: true)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 12)
            .padding(.horizontal, 8)
            .background(roomStyle ? ChirpTheme.surface : ChirpTheme.hero, in: .rect(cornerRadius: 14, style: .continuous))
            .overlay {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(ChirpTheme.separator, lineWidth: 0.75)
                    .allowsHitTesting(false)
            }
            .accessibilityElement(children: .ignore)
            .messageAccessibilityLabel("第 \(index + 1) 组安全码")
            .accessibilityValue(Text(verbatim: value.map(String.init).joined(separator: " ")))
        }
    }
}

#if os(macOS)
extension View {
    func macVerificationSheet() -> some View {
        presentationSizing(.fitted)
            .interactiveDismissDisabled()
            .background { GeometryReader { MacVerificationSheetSize(size: $0.size) } }
    }
}

/// A presented Mac sheet keeps the initial invitation's height. Fit the existing
/// sheet to SwiftUI's new layout without dismissing the active verification.
private struct MacVerificationSheetSize: NSViewRepresentable {
    let size: CGSize

    func makeNSView(context: Context) -> NSView { NSView() }

    func updateNSView(_ view: NSView, context: Context) {
        Task { @MainActor [weak view] in
            guard let sheet = view?.window, sheet.isSheet, sheet.isVisible,
                  let content = sheet.contentView, size.width > 0, size.height > 0,
                  content.bounds.size != size else { return }
            sheet.setContentSize(size)
        }
    }
}

extension DevicePairingSession.Phase {
    var canCancelRoomVerification: Bool {
        switch self {
        case .waiting, .comparing, .confirming: true
        case .finalizing, .finished, .cancelled: false
        }
    }
}

struct MacRoomVerification: View {
    let phase: DevicePairingSession.Phase
    let incoming: Bool
    let invitationID: Data
    let code: String?
    let deadline: ContinuousClock.Instant
    let peer: TrustedDevice
    let nickname: String?
    let platform: String
    @Binding var label: String
    let busy: Bool
    let confirm: (String) -> Void
    let reject: () -> Void
    let collapse: () -> Void
    let cancel: () -> Void
    @Environment(\.locale) private var locale

    private var title: LocalizedMessage {
        switch phase {
        case .waiting: incoming ? "正在连接对方设备" : "等待对方接受邀请"
        case .comparing: "核对三组安全码"
        case .confirming: "等待对方确认"
        case .finalizing, .finished: "正在保存核验结果"
        case .cancelled: "核验已取消，可重新发起"
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            header
            ViewThatFits(in: .vertical) {
                details.fixedSize(horizontal: false, vertical: true)
                ScrollView { details }
            }
            .frame(maxHeight: 400)
            footer
        }
        .frame(width: 470)
        .fixedSize(horizontal: false, vertical: true)
        .foregroundStyle(ChirpTheme.ink)
        .background(ChirpTheme.canvas)
        .privacySensitive()
        .onChange(of: title) { _, value in
            AccessibilityNotification.Announcement(value.localized(in: locale)).post()
        }
    }

    private var details: some View {
        VStack(spacing: 18) {
            if phase == .comparing, let code {
                SASDecimalGroups(decimals: code.split(separator: "-").map(String.init), roomStyle: true)
            }
            peerPanel
            if phase == .comparing, code != nil { decisions }
        }
        .padding(22)
        .frame(maxWidth: .infinity)
    }

    private var header: some View {
        HStack(spacing: 12) {
            if phase != .comparing {
                GullArtwork(pose: phase == .waiting ? .mail : .friends, size: 78)
            }
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 10) {
                    MessageText(title)
                        .font(.system(size: 21, weight: .bold, design: .rounded))
                        .accessibilityAddTraits(.isHeader)
                    if phase != .comparing && phase != .cancelled {
                        ProgressView().controlSize(.small).accessibilityHidden(true)
                    }
                }
                if phase == .comparing {
                    Text("请读出每一位数字，包括开头的 0。\n建议当面或通过其他可信渠道核对。")
                        .font(.body).lineSpacing(3).foregroundStyle(ChirpTheme.secondary)
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(.leading, 22).padding(.trailing, 116).padding(.vertical, 18)
        .frame(maxWidth: .infinity, minHeight: 110, alignment: .leading)
        .background { MacCoastalCover(daylight: .sail, textWidth: 295) }
    }

    private var peerPanel: some View {
        VStack(spacing: 14) {
            MacVerificationPeer(peer: peer, nickname: nickname, platform: platform)
            if phase == .waiting {
                Divider()
                HStack {
                    Text("邀请编号").foregroundStyle(ChirpTheme.secondary)
                    Spacer()
                    Text(verbatim: invitationID.prefix(6).hexString).font(.body.monospaced())
                        .textSelection(.enabled)
                }
            } else if phase == .comparing {
                Divider()
                FriendLabelField(text: $label, brief: true)
            }
        }
        .padding(14)
        .macPanel()
    }

    private var decisions: some View {
        let name = FriendDevice.normalizedLabel(label)
        return HStack(spacing: 12) {
            Button(role: .destructive, action: reject) {
                Label("数字不一致", systemImage: "xmark").frame(maxWidth: .infinity, minHeight: 36)
            }
            .macDestructiveAction()
            .accessibilityIdentifier("reject-verification")
            Button {
                if let name { confirm(name) }
            } label: {
                Label("三组数字一致", systemImage: "checkmark").frame(maxWidth: .infinity, minHeight: 36)
            }
            .macAction(.teal)
            .disabled(busy || name == nil)
            .accessibilityIdentifier("confirm-verification")
        }
    }

    private var footer: some View {
        HStack(spacing: 14) {
            if phase.canCancelRoomVerification {
                DeadlineLabel(deadline: deadline, purpose: .verification)
            }
            Spacer(minLength: 0)
            if phase.canCancelRoomVerification {
                Button(action: cancel) {
                    Text("取消核验").foregroundStyle(ChirpTheme.secondary)
                        .padding(.horizontal, 6).frame(minHeight: 30).contentShape(.rect)
                }
                .buttonStyle(.plain).chirpPlainHover()
                .messageHelp(phase == .waiting && !incoming ? "取消后可核验其他设备。" : "取消核验")
                .accessibilityIdentifier("cancel-verification")
            }
            Button("收起核验", systemImage: "chevron.down", action: collapse)
                .macAction(.neutral, compact: true)
                .keyboardShortcut(.cancelAction)
                .help("保留本次核验，可从房间继续。")
                .accessibilityHint("保留本次核验，可从房间继续。")
                .accessibilityIdentifier("collapse-verification")
        }
        .padding(.horizontal, 22).padding(.vertical, 12)
        .background(ChirpTheme.raised)
        .overlay(alignment: .top) { Divider().overlay(ChirpTheme.separator) }
    }
}

private struct MacVerificationPeer: View {
    let peer: TrustedDevice
    let nickname: String?
    let platform: String
    @State private var showingDetails = false

    var body: some View {
        let account = peer.account.prefix(6).hexString
        HStack(spacing: 12) {
            ProfileAvatar(name: nickname ?? "?", account: peer.account, size: 44)
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 8) {
                    if let nickname {
                        Text(verbatim: nickname).lineLimit(1).truncationMode(.middle)
                            .help(Text(verbatim: nickname))
                    } else {
                        MessageText("账号 \(account)").lineLimit(1)
                    }
                    PlatformBadge(platform: platform)
                }
                .font(.system(size: 15, weight: .semibold))
                if nickname != nil {
                    MessageText("账号 \(account) · 昵称仅供参考")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
            }
            Spacer(minLength: 0)
            Button { showingDetails = true } label: {
                Image(systemName: "info.circle")
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(ChirpTheme.secondary)
                    .frame(width: 30, height: 30)
                    .background { MacHoverHighlight(shape: Circle()) }
                    .contentShape(.circle)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("设备信息与指纹").help("设备信息与指纹")
            .accessibilityIdentifier("verification-device-info")
            .popover(isPresented: $showingDetails, arrowEdge: .trailing) {
                DeviceReferences(peer: peer)
                    .padding(18).frame(width: 392)
                    .foregroundStyle(ChirpTheme.ink)
                    .background(ChirpTheme.raised)
            }
        }
    }
}
#endif

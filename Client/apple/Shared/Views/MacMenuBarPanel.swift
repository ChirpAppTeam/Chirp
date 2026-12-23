#if os(macOS)
import SwiftUI

struct MacMenuBarPanel: View {
    let app: ApplicationSession
    let perform: (MacMenuAction) -> Void

    private var status: LocalizedMessage {
        if app.cancellingJoin { return "正在取消申请…" }
        if app.call?.entry.screen == .call { return "通话中" }
        if app.call != nil || app.roomJoin != nil { return "正在加入房间" }
        if app.reconnecting || app.resumingLaunch { return "正在连接" }
        if app.maintenance?.active == true { return "维护进行中" }
        return app.signedIn ? "已登录" : "未登录"
    }

    var body: some View {
        let primary = MacMenuAction.primary(in: app)
        VStack(spacing: 0) {
            header
            if let call = app.call, call.entry.screen == .call {
                MacMenuCallSummary(call: call, app: app)
                    .padding(.horizontal, 16).padding(.top, 14)
            }
            Button { perform(primary) } label: {
                MessageLabel(primary.title, systemImage: primary.symbol)
                    .labelStyle(.titleAndIcon)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .primary, fullSize: true))
            .accessibilityIdentifier("menu-bar-open")
            .padding(.horizontal, 14).padding(.top, 14)
            HStack(spacing: 3) {
                shortcut(.settings, title: "设置")
                separator
                shortcut(.about, title: "关于")
                separator
                shortcut(.quit, title: "退出")
            }
            .padding(8)
        }
        .frame(width: 308)
        .fixedSize(horizontal: false, vertical: true)
        .background(ChirpTheme.raised)
        .tint(ChirpTheme.accent)
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("Chirp")
                .font(.system(size: 27, weight: .bold, design: .rounded))
                .tracking(-0.8)
            HStack(spacing: 6) {
                Circle().fill(app.signedIn ? Color.mint : Color.white.opacity(0.76))
                    .frame(width: 6, height: 6)
                MessageText(status).font(.callout.weight(.medium))
            }
        }
        .foregroundStyle(.white)
        .frame(width: 125, alignment: .leading)
        .padding(.leading, 20)
        .frame(maxWidth: .infinity, minHeight: 96, alignment: .leading)
        .accessibilityElement(children: .combine)
        .background {
            TidePanorama(placement: .menuBar)
                .background(ChirpTheme.sea)
                .ignoresSafeArea(.container, edges: .top)
        }
    }

    private var separator: some View {
        Rectangle().fill(ChirpTheme.separator).frame(width: 1, height: 14)
    }

    private func shortcut(_ action: MacMenuAction, title: LocalizedMessage) -> some View {
        Button {
            perform(action)
        } label: {
            HStack(spacing: 6) {
                Image(systemName: action.symbol)
                MessageText(title)
            }
            .font(.callout.weight(.medium))
            .foregroundStyle(ChirpTheme.secondary)
            .frame(maxWidth: .infinity, minHeight: 32)
        }
        .buttonStyle(MacCardButtonStyle(surface: .navigation(selected: false)))
        .messageAccessibilityLabel(action.title)
        .messageHelp(action.title)
    }
}

/// This row observes the live call, without giving a background panel a way to open the mic.
struct MacMenuCallSummary: View {
    @ObservedObject var call: CallController
    let app: ApplicationSession

    var body: some View {
        let roomID = call.chat.admission?.roomID
        let room = app.rooms.first { $0.id == roomID }
        HStack(spacing: 10) {
            RoomArtwork(roomID: roomID ?? "", thumbnail: true)
                .frame(width: 38, height: 38)
                .clipShape(.rect(cornerRadius: 11))
            VStack(alignment: .leading, spacing: 4) {
                if let room { Text(verbatim: room.name).font(.headline).lineLimit(1) }
                else { Text("当前通话").font(.headline) }
                HStack(spacing: 5) {
                    if call.isChangingMicrophone && !call.isMuted {
                        MessageLabel("正在准备开麦", systemImage: "mic")
                    } else {
                        MessageLabel(call.microphoneDescription, systemImage: call.isMuted ? "mic.slash.fill" : "mic.fill")
                    }
                    if !call.listening {
                        Image(systemName: "speaker.slash.fill").accessibilityLabel("已暂停收听")
                    }
                }
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
            }
            Spacer(minLength: 0)
            if call.chat.unreadCount > 0 {
                Text(verbatim: String(call.chat.unreadCount))
                    .font(.caption.bold()).monospacedDigit()
                    .padding(.horizontal, 7).padding(.vertical, 3)
                    .foregroundStyle(ChirpTheme.onAccent)
                    .background(ChirpTheme.accent, in: .capsule)
                    .messageAccessibilityLabel("\(call.chat.unreadCount) 条新消息")
            }
        }
        .foregroundStyle(ChirpTheme.ink)
        .accessibilityElement(children: .combine)
        .privacySensitive()
    }
}
#endif

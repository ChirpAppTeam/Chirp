#if os(iOS)
import SwiftUI

/// Keep the title in the dark half of the painting. Room details can wrap
/// the entire name, even when the shorter directory label doesn't fit.
private struct PhoneRoomCover: View {
    let room: LobbyRoom
    var active = false
    var preview = false
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass

    var body: some View {
        let art = !typeSize.isAccessibilitySize && heightClass != .compact
        HStack(spacing: 0) {
            VStack(alignment: .leading, spacing: 10) {
                if active {
                    Label("当前通话", systemImage: "waveform")
                } else if room.isDefault {
                    Label("默认房间", systemImage: "house.fill")
                } else {
                    Label("语音房间", systemImage: "waveform")
                }
                Text(verbatim: room.name)
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .lineLimit(preview ? nil : 2)
                    .minimumScaleFactor(preview ? 1 : 0.86)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) { occupancy }.fixedSize()
                    VStack(alignment: .leading, spacing: 6) { occupancy }
                }
            }
            .font(.subheadline.weight(.medium))
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.leading, 20).padding(.vertical, 20)
            if art { Color.clear.frame(maxWidth: .infinity).frame(height: 0) }
        }
        .padding(.trailing, art ? 0 : 20)
        .frame(minHeight: art ? 136 : 0)
        .foregroundStyle(.white)
        .background {
            if art {
                TidePanorama(placement: .roomCover).opacity(contrast == .increased ? 0.67 : 1)
            }
        }
        .background(ChirpTheme.sea)
    }

    @ViewBuilder private var occupancy: some View {
        PhoneRoomCount(room: room)
        if room.passwordRequired {
            Label("需要密码", systemImage: "lock.fill")
                .labelStyle(.iconOnly)
        }
    }
}

private struct PhoneRoomCount: View {
    let room: LobbyRoom

    var body: some View {
        Label {
            Text(verbatim: "\(room.occupiedCount)/\(LobbyRoom.capacity)").monospacedDigit()
        } icon: {
            Image(systemName: "person.2.fill").imageScale(.small)
        }
        .messageAccessibilityLabel(room.occupancyLabel)
    }
}

struct PhoneRoomEmptyState: View {
    @Binding var search: String
    let hasRooms: Bool
    let isAdmin: Bool
    let manage: () -> Void
    @Environment(\.dismissSearch) private var dismissSearch

    var body: some View {
        ContentUnavailableView {
            VStack(spacing: 15) {
                Image(systemName: hasRooms ? "magnifyingglass" : "waveform")
                    .font(.title).foregroundStyle(ChirpTheme.accent)
                    .frame(width: 68, height: 68).background(ChirpTheme.accentSubtle, in: .circle)
                    .accessibilityHidden(true)
                Text(hasRooms ? "未找到房间" : "暂无房间")
                    .font(.title3.bold()).foregroundStyle(ChirpTheme.ink)
            }
        } description: {
            Group {
                if hasRooms { Text("试试其他房间名或成员名。") }
                else if isAdmin { Text("在「管理」中创建房间后，就可以开始通话。") }
                else { Text("管理员创建房间后，房间会自动显示在这里。") }
            }
            .font(.callout).foregroundStyle(ChirpTheme.secondary)
        } actions: {
            if hasRooms {
                Button("清除搜索") {
                    search = ""
                    dismissSearch()
                }
                .phoneAction()
            } else if isAdmin {
                Button("前往管理", action: manage).phoneAction(.primary)
            }
        }
    }
}

private struct PhoneDirectoryNotice: View {
    var body: some View {
        Label("昵称和头像由服务器提供。请核对安全码确认身份。", systemImage: "info.circle")
            .font(.footnote).foregroundStyle(ChirpTheme.secondary)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 4)
    }
}

/// The whole row opens the room. Only the explicit action in its preview joins a call.
struct PhoneRoomDirectory: View {
    let rooms: [LobbyRoom]
    let activeID: String?
    let search: String
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass

    private var query: String { search.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var featured: LobbyRoom? {
        guard query.isEmpty, !typeSize.isAccessibilitySize, heightClass != .compact else { return nil }
        return rooms.first { $0.id == activeID } ?? rooms.first(where: \.isDefault) ?? rooms.first
    }

    var body: some View {
        let first = featured
        let remaining = rooms.filter { $0.id != first?.id }
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 14) {
                if let first { link(first, featured: true) }
                if !remaining.isEmpty {
                    if first != nil {
                        Text("其他房间")
                            .font(.headline).foregroundStyle(ChirpTheme.ink)
                            .padding(.leading, 4).padding(.top, 6).accessibilityAddTraits(.isHeader)
                    }
                    LazyVStack(spacing: 0) {
                        ForEach(remaining) { room in
                            if room.id != remaining.first?.id {
                                Divider().overlay(ChirpTheme.separator).padding(.leading, typeSize.isAccessibilitySize ? 16 : 70)
                            }
                            link(room, featured: false)
                        }
                    }
                    .phonePanel()
                }
                if rooms.contains(where: { !$0.members.isEmpty }) { PhoneDirectoryNotice() }
            }
            .frame(maxWidth: 720).padding(.horizontal, 18).padding(.vertical, 12)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(ChirpTheme.canvas)
    }

    private func link(_ room: LobbyRoom, featured: Bool) -> some View {
        let active = room.id == activeID
        return NavigationLink(value: room.id) {
            PhoneRoomRow(room: room, active: active, featured: featured, query: query)
        }
        .buttonStyle(ChirpInteractiveCardStyle(radius: 20))
        .accessibilityElement(children: .combine)
        .accessibilityHint(active ? Text("返回通话") : Text("查看房间和成员"))
        .accessibilityIdentifier("voice-room-\(room.id)")
    }
}

struct PhoneRoomRow: View {
    let room: LobbyRoom
    let active: Bool
    let featured: Bool
    let query: String
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.locale) private var locale

    var body: some View {
        VStack(spacing: 0) {
            if featured { PhoneRoomCover(room: room, active: active) }
            HStack(spacing: 12) {
                if !featured && !typeSize.isAccessibilitySize { symbol }
                VStack(alignment: .leading, spacing: 5) {
                    if !featured { title }
                    if active {
                        Label("返回通话", systemImage: "phone.fill")
                            .font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.accent)
                    } else {
                        summary
                    }
                    if room.waitingCount > 0 { MessageText(room.occupancyDetails).font(.footnote) }
                    if featured && room.isFull { full }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold)).foregroundStyle(ChirpTheme.icon)
                    .frame(width: featured ? 30 : 12, height: 30)
                    .background(featured ? ChirpTheme.controlFill : .clear, in: .circle)
                    .accessibilityHidden(true)
            }
            .multilineTextAlignment(.leading)
            .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
            .padding(.horizontal, featured ? 18 : 16).padding(.vertical, 14)
        }
        .background(active ? ChirpTheme.accentSubtle : ChirpTheme.surface)
        .clipShape(.rect(cornerRadius: 20))
        .overlay {
            if active {
                RoundedRectangle(cornerRadius: 20)
                    .strokeBorder(ChirpTheme.accent, lineWidth: 2).allowsHitTesting(false)
            }
        }
        .shadow(color: featured ? ChirpTheme.shadow : .clear, radius: 10, y: 4)
        .contentShape(.rect(cornerRadius: 20))
    }

    private var symbol: some View {
        let quiet = room.occupiedCount == 0
        return Image(systemName: active ? "phone.fill" : room.passwordRequired ? "lock.fill" : room.isDefault ? "house.fill" : "waveform")
            .font(.title3.weight(.medium))
            .foregroundStyle(quiet ? ChirpTheme.icon : ChirpTheme.accent)
            .frame(width: 42, height: 42)
            .background(quiet ? ChirpTheme.controlFill : ChirpTheme.accentSubtle, in: .circle)
            .accessibilityLabel("需要密码")
            .accessibilityHidden(!room.passwordRequired || active)
    }

    @ViewBuilder private var title: some View {
        let name = Text(verbatim: room.name).font(.headline).foregroundStyle(ChirpTheme.ink)
        if typeSize.isAccessibilitySize {
            name.fixedSize(horizontal: false, vertical: true)
            count
            if room.passwordRequired { Label("需要密码", systemImage: "lock.fill") }
        } else if room.isFull {
            ViewThatFits(in: .horizontal) {
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    name.fixedSize()
                    Spacer(minLength: 0)
                    count.fixedSize()
                }
                VStack(alignment: .leading, spacing: 5) {
                    name.lineLimit(2)
                    count
                }
            }
        } else {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                name.lineLimit(2)
                Spacer(minLength: 0)
                count.fixedSize()
            }
        }
        if room.isDefault { Text("默认房间").font(.footnote.weight(.medium)).foregroundStyle(ChirpTheme.accent) }
    }

    @ViewBuilder private var count: some View {
        if room.isFull {
            full.messageAccessibilityValue(room.occupancyLabel)
        } else {
            PhoneRoomCount(room: room)
                .font(.footnote.weight(.medium))
                .foregroundStyle(room.occupiedCount == 0 ? ChirpTheme.muted : ChirpTheme.accent)
        }
    }

    private var full: some View {
        MessageText(room.fullLabel).font(.footnote.weight(.semibold))
            .foregroundStyle(ChirpTheme.warning.foreground)
    }

    @ViewBuilder private var summary: some View {
        let matching = query.isEmpty ? [] : room.members.filter { $0.name.localizedStandardContains(query) }
        let descriptionMatch = !query.isEmpty && room.description.localizedStandardContains(query)
        if matching.isEmpty && (descriptionMatch || (room.members.isEmpty && !room.description.isEmpty)) {
            Text(verbatim: room.description).lineLimit(featured || descriptionMatch ? 2 : 1)
        } else if !room.members.isEmpty {
            let people = matching.isEmpty ? room.members : matching
            HStack(spacing: 10) {
                if featured {
                    HStack(spacing: -7) {
                        ForEach(people.prefix(3)) { member in
                            ProfileAvatar(name: member.name, account: member.account, size: 32)
                                .overlay { Circle().strokeBorder(ChirpTheme.surface, lineWidth: 2) }
                        }
                    }
                }
                Text(verbatim: people.map(\.name).joined(separator: locale.language.languageCode == "zh" ? "、" : ", "))
                    .lineLimit(typeSize.isAccessibilitySize ? 3 : featured ? 2 : 1)
            }
            .privacySensitive()
        } else if room.waitingCount == 0 {
            Text("暂无成员")
        }
    }
}

private struct PhoneRoomHeading: View {
    let room: LobbyRoom

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            PhoneRoomCover(room: room, preview: true)
            VStack(alignment: .leading, spacing: 8) {
                if !room.description.isEmpty {
                    Text(verbatim: room.description).lineSpacing(3)
                        .foregroundStyle(ChirpTheme.ink).padding(.bottom, 4)
                }
                if room.waitingCount > 0 { MessageText(room.occupancyDetails) }
                Label("语音和消息端到端加密", systemImage: "lock.shield")
            }
            .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
            .padding(18).frame(maxWidth: .infinity, alignment: .leading)
        }
        .textSelection(.enabled)
        .background(ChirpTheme.surface)
        .clipShape(.rect(cornerRadius: 20))
        .shadow(color: ChirpTheme.shadow, radius: 10, y: 4)
    }
}

/// The room name can be truncated in the navigation bar. Keep its full server
/// description separate from the verified device labels on the call stage.
struct PhoneCallInfo: View {
    let call: CallController
    let title: String
    let server: String?
    let room: LobbyRoom?
    @Environment(\.dismiss) private var dismiss
    @State private var detent: PresentationDetent = .large
    @State private var showingTips = false

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    heading
                    RoomRotationPanel(call: call)
                        .clipShape(.rect(cornerRadius: 20)).phonePanel()
                    if let room, !room.description.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("房间说明").font(.headline)
                            Text(verbatim: room.description).textSelection(.enabled)
                                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        }
                    }
                    tips
                }
                .foregroundStyle(ChirpTheme.ink).frame(maxWidth: 560, alignment: .leading)
                .padding(20).frame(maxWidth: .infinity)
            }
            .background(ChirpTheme.canvas).privacySensitive()
            .navigationTitle("房间详情").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { PhoneSheetMute() }
                ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
            }
        }
        .chirpSheet()
        .presentationDetents([.medium, .large], selection: $detent).presentationDragIndicator(.visible)
    }

    private var heading: some View {
        let name = Text(verbatim: room?.name ?? title)
            .font(.system(.title2, design: .rounded, weight: .bold))
            .accessibilityAddTraits(.isHeader)
        return VStack(alignment: .leading, spacing: 8) {
            if let room {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) {
                        name.fixedSize()
                        Spacer(minLength: 0)
                        RoomOccupancy(room: room).fixedSize()
                    }
                    VStack(alignment: .leading, spacing: 8) {
                        name
                        RoomOccupancy(room: room)
                    }
                }
            } else {
                name
            }
            if let server {
                Label { Text(verbatim: server) } icon: { Image(systemName: "server.rack") }
                    .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
            }
        }
        .textSelection(.enabled)
    }

    private var tips: some View {
        DisclosureGroup("通话提示", isExpanded: $showingTips) {
            VStack(alignment: .leading, spacing: 14) {
                Label("返回列表后，通话仍会继续。要结束通话，请点「离开」。", systemImage: "phone")
                Label("离开后，本机会清空聊天记录。", systemImage: "bubble.left.and.bubble.right")
                Label("点好友的成员卡片，可以核对设备的完整指纹。", systemImage: "checkmark.shield")
            }
            .font(.callout).foregroundStyle(ChirpTheme.secondary)
            .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 12)
        }
        .font(.headline).padding(16).phonePanel()
    }
}

struct PhoneRoomPreview: View {
    let room: LobbyRoom
    let progress: RoomJoinControls?
    private var joining: Bool { progress != nil }
    let inAnotherRoom: Bool
    let canSwitch: Bool
    let maintenance: Bool
    let busy: Bool
    @Binding var failure: ClientFailure?
    let join: (String) -> Void
    @State private var password = ""
    @FocusState private var focused: Bool

    private var available: Bool { !maintenance && (!inAnotherRoom || canSwitch) && (joining || room.canRequestPlace) }
    private var canJoin: Bool { available && !busy && !joining && (!room.passwordRequired || !password.isEmpty) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                PhoneRoomHeading(room: room)
                if room.passwordRequired && available && !joining { passwordEntry }
                VStack(alignment: .leading, spacing: 12) {
                    Text("房间成员").font(.headline).accessibilityAddTraits(.isHeader)
                    if room.members.isEmpty {
                        VStack(spacing: 10) {
                            Image(systemName: "person.2").font(.title2).foregroundStyle(ChirpTheme.accent)
                                .frame(width: 56, height: 56).background(ChirpTheme.accentSubtle, in: .circle)
                                .accessibilityHidden(true)
                            Text("还没有人加入").font(.headline)
                            if available && !joining && room.waitingCount == 0 {
                                Text("你可以先加入，等朋友进来。").foregroundStyle(ChirpTheme.secondary)
                            }
                        }
                        .multilineTextAlignment(.center).padding(24).frame(maxWidth: .infinity).phonePanel()
                    } else {
                        VStack(spacing: 0) {
                            ForEach(room.members) { member in
                                if member.id != room.members.first?.id { Divider().padding(.leading, 66) }
                                HStack(spacing: 12) {
                                    ProfileAvatar(name: member.name, account: member.account, size: 38)
                                    Text(verbatim: member.name).font(.body.weight(.medium))
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.horizontal, 16).padding(.vertical, 12)
                            }
                        }.phonePanel().privacySensitive()
                        PhoneDirectoryNotice()
                    }
                }
            }
            .foregroundStyle(ChirpTheme.ink)
            .frame(maxWidth: 600, alignment: .leading).padding(20).frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(ChirpTheme.canvas)
        .navigationTitle("房间详情").navigationBarTitleDisplayMode(.inline)
        .toolbar(inAnotherRoom ? .automatic : .hidden, for: .tabBar)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            VStack(spacing: 0) {
                if let failure {
                    let denied = room.passwordRequired && failure.code == ClientErrorCode.denied.rawValue
                    PhoneFailureTray(failure: failure, explanation: denied ? "无法加入。请检查房间密码，或联系管理员确认加入权限。" : nil) {
                        self.failure = nil
                    }
                }
                joinAction.phoneFooter()
            }
        }
        .onChange(of: room.passwordRequired) { password = ""; failure = nil }
        .onChange(of: room.name) { password = ""; failure = nil }
        .onChange(of: available) { if !available { focused = false; password = ""; failure = nil } }
    }

    @ViewBuilder private var joinAction: some View {
        if let progress {
            progress
        } else if maintenance {
            joinNotice("维护中，暂停加入房间。", symbol: "wrench.and.screwdriver")
        } else if inAnotherRoom && !canSwitch {
            joinNotice("请先退出当前房间或取消入房申请。", symbol: "phone.fill")
        } else if !available {
            joinNotice("房间已满，有空位后即可加入。", symbol: "person.2.fill")
        } else {
            Button(action: submit) {
                if canSwitch { Label("切换到此房间", systemImage: "arrow.left.arrow.right") }
                else { Label("静音加入", systemImage: "mic.slash.fill") }
            }
            .chirpPrimaryAction().disabled(!canJoin)
            .accessibilityIdentifier("room-join")
            .accessibilityValue(Text(verbatim: room.name))
            .accessibilityHint("加入时麦克风关闭，可随时开麦。")
        }
    }

    private func joinNotice(_ message: LocalizedStringKey, symbol: String) -> some View {
        Label(message, systemImage: symbol)
            .font(.callout.weight(.medium))
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 14).padding(.vertical, 10)
            .frame(maxWidth: .infinity, minHeight: 48)
            .chirpNotice(ChirpTheme.warning, radius: 16)
    }

    private var passwordEntry: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("房间密码").font(.headline)
            SecureField("房间密码", text: $password, prompt: Text("输入房间密码").foregroundColor(ChirpTheme.muted))
                .focused($focused).textContentType(.password)
                .keyboardType(.asciiCapable).textInputAutocapitalization(.never).autocorrectionDisabled()
                .chirpInput(isFocused: focused, invalid: failure?.code == ClientErrorCode.denied.rawValue) { focused = true }
                .submitLabel(.join).onSubmit(submit)
                .disabled(busy).privacySensitive()
                .accessibilityLabel("房间密码")
                .accessibilityIdentifier("room-password")
                .onChange(of: password) { failure = nil }
        }
    }

    private func submit() {
        guard canJoin else { return }
        focused = false
        join(room.passwordRequired ? password : "")
    }
}
#endif

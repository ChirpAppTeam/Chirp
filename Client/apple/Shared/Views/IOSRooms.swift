#if os(iOS)
import SwiftUI

/// Keep the title on the shaded side of the painting. Room details can wrap
/// the entire name, even when the shorter directory label doesn't fit.
struct PhoneRoomBanner<Caption: View>: View {
    let room: RoomConfiguration
    var active = false
    var fullTitle = false
    @ViewBuilder let caption: () -> Caption
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass

    var body: some View {
        let art = !typeSize.isAccessibilitySize && heightClass != .compact
        RoomHeadingLayout(allowsArtwork: art) {
            VStack(alignment: .leading, spacing: 10) {
                if active {
                    ChirpCoverBadge("当前通话", symbol: "waveform")
                } else if room.isDefault {
                    ChirpCoverBadge("默认房间", symbol: "house.fill")
                } else {
                    ChirpCoverBadge("语音房间", symbol: "waveform")
                }
                Text(verbatim: room.name)
                    .font(.system(.title, design: .rounded, weight: .bold))
                    .lineLimit(fullTitle ? nil : 2)
                    .minimumScaleFactor(fullTitle ? 1 : 0.86)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                caption()
            }
            .font(.subheadline.weight(.medium))
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 18).padding(.vertical, 16)
            .frame(minHeight: art ? 136 : 0)
            .foregroundStyle(.white)
            RoomArtwork(roomID: room.id)
                .opacity(contrast == .increased ? 0.67 : 1)
                .zIndex(-1)
        }
        .background(ChirpTheme.sea)
    }
}

private struct PhoneRoomCover: View {
    let room: LobbyRoom
    var active = false
    var preview = false

    var body: some View {
        PhoneRoomBanner(room: room.configuration, active: active, fullTitle: preview) {
            if !preview && !room.description.isEmpty {
                Text(verbatim: room.description)
                    .font(.footnote).lineSpacing(2)
                    .lineLimit(3).fixedSize(horizontal: false, vertical: true)
            }
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { occupancy }.fixedSize()
                VStack(alignment: .leading, spacing: 6) { occupancy }
            }
        }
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
            Text(verbatim: "\(room.occupiedCount) / \(LobbyRoom.capacity)").monospacedDigit()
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
                GullArtwork(pose: hasRooms ? .search : .friends, size: 148)
                Text(hasRooms ? "未找到房间" : "暂无房间")
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .foregroundStyle(ChirpTheme.ink)
            }
        } description: {
            Group {
                if hasRooms { Text("试试其他房间名或成员名。") }
                else if isAdmin { Text("在「管理」中创建房间后，就可以开始通话。") }
                else { Text("管理员创建房间后，房间会自动显示在这里。") }
            }
            .font(.callout).lineSpacing(4).foregroundStyle(ChirpTheme.secondary)
                .frame(maxWidth: 330)
        } actions: {
            if hasRooms {
                Button("清除搜索") {
                    search = ""
                    dismissSearch()
                }
                .phoneAction()
            } else if isAdmin {
                Button(action: manage) { Label("前往管理", systemImage: "slider.horizontal.3") }
                    .phoneAction(.primary)
            }
        }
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
                            .font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.accent)
                            .padding(.leading, 18).padding(.top, 6).accessibilityAddTraits(.isHeader)
                    }
                    LazyVStack(spacing: 0) {
                        ForEach(remaining) { room in
                            if room.id != remaining.first?.id {
                                Divider().overlay(ChirpTheme.separator)
                                    .padding(.leading, typeSize.isAccessibilitySize ? 16 : 82)
                                    .padding(.trailing, 16)
                            }
                            link(room, featured: false)
                        }
                    }
                    .phonePanel()
                }
            }
            .frame(maxWidth: 720).padding(.horizontal, 20).padding(.vertical, 12)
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
            if featured {
                PhoneRoomCover(room: room, active: active)
                RoomOccupancyBar(room: room)
                    .padding(.horizontal, 18).padding(.top, 16)
            }
            HStack(spacing: 14) {
                if !featured && !typeSize.isAccessibilitySize {
                    RoomThumbnail(room: room.configuration, active: active, size: 52)
                }
                VStack(alignment: .leading, spacing: 5) {
                    if !featured { title }
                    if active {
                        Label("返回通话", systemImage: "phone.fill")
                            .font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.accent)
                    } else {
                        summary
                    }
                    if room.waitingCount > 0 || (featured && room.isFull) {
                        ViewThatFits(in: .horizontal) {
                            HStack(spacing: 8) { availability }.fixedSize()
                            VStack(alignment: .leading, spacing: 5) { availability }
                        }
                    }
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
        .shadow(color: featured ? ChirpTheme.shadow.opacity(0.5) : .clear, radius: 10, y: 4)
        .contentShape(.rect(cornerRadius: 20))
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
        if active {
            ChirpStatusPill("当前", tone: ChirpTheme.success)
        } else if room.isFull {
            ChirpStatusPill(message: room.fullLabel, tone: ChirpTheme.warning)
                .messageAccessibilityValue(room.occupancyLabel)
        } else if room.occupiedCount > 0 {
            ChirpStatusPill(verbatim: room.occupiedCount.formatted(), symbol: "person.2.fill")
                .messageAccessibilityLabel(room.occupancyLabel)
        }
    }

    @ViewBuilder private var availability: some View {
        if featured && room.isFull {
            ChirpStatusPill(message: room.fullLabel, tone: ChirpTheme.warning)
        }
        if room.waitingCount > 0 { MessageText(room.occupancyDetails).font(.footnote) }
    }

    @ViewBuilder private var summary: some View {
        let matching = query.isEmpty ? [] : room.members.filter { $0.name.localizedStandardContains(query) }
        let descriptionMatch = !query.isEmpty && room.description.localizedStandardContains(query)
        if !featured && matching.isEmpty && (descriptionMatch || (room.members.isEmpty && !room.description.isEmpty)) {
            Text(verbatim: room.description).lineLimit(descriptionMatch ? 2 : 1)
        } else if !room.members.isEmpty {
            let people = matching.isEmpty ? room.members : matching
            HStack(spacing: 10) {
                if featured {
                    AvatarStack(members: people, avatarSize: 30, limit: 3)
                }
                Text(verbatim: people.map(\.name).joined(separator: locale.language.languageCode == "zh" ? "、" : ", "))
                    .font(featured ? .footnote : .subheadline)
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
            VStack(alignment: .leading, spacing: 10) {
                if !room.description.isEmpty {
                    Text(verbatim: room.description).lineSpacing(3)
                        .foregroundStyle(ChirpTheme.ink).padding(.bottom, 2)
                }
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
                if room.waitingCount > 0 { MessageText(room.occupancyDetails) }
                Label("语音和消息端到端加密", systemImage: "lock.shield")
                    .font(.footnote)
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
                            GullArtwork(pose: .friends)
                            Text("还没有人加入").font(.headline)
                            if available && !joining && room.waitingCount == 0 {
                                Text("你可以先加入，等朋友进来。").foregroundStyle(ChirpTheme.secondary)
                            }
                        }
                        .multilineTextAlignment(.center).padding(24).frame(maxWidth: .infinity).phonePanel()
                    } else {
                        PhoneGridLayout(columns: .adaptive(minimum: 156, limit: 3), spacing: 12) {
                            ForEach(room.members) { member in
                                HStack(spacing: 10) {
                                    ProfileAvatar(name: member.name, account: member.account, size: 38)
                                    Text(verbatim: member.name).font(.body.weight(.medium))
                                        .fixedSize(horizontal: false, vertical: true)
                                }
                                .padding(14)
                                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
                                .phonePanel(radius: 16)
                            }
                        }
                        .privacySensitive()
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
            Text("接通后默认开麦，候场时不会采集声音。")
                .font(.footnote).foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
            Button(action: submit) {
                if canSwitch { Label("切换到此房间", systemImage: "arrow.left.arrow.right") }
                else { Label("加入房间", systemImage: "phone.fill") }
            }
            .chirpPrimaryAction().disabled(!canJoin)
            .accessibilityIdentifier("room-join")
            .accessibilityValue(Text(verbatim: room.name))
            .accessibilityHint("接通后默认开麦，候场时不会采集声音。")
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

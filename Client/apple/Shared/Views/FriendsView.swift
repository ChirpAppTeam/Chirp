import SwiftUI

#if os(macOS)
typealias DeviceReference = MacReferenceValue
#else
typealias DeviceReference = PhoneReferenceValue
#endif

struct DeviceReferences: View {
    let peer: TrustedDevice

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            DeviceReference(title: "账号编号", value: peer.account.hexString)
            DeviceReference(title: "设备编号", value: peer.id.hexString)
            DeviceReference(title: "设备指纹", value: peer.fingerprint.hexString)
        }
        .privacySensitive()
    }
}

struct FriendsView: View {
    let app: ApplicationSession
    let browseRooms: () -> Void
    @State private var blacklist = false
    @State private var managingSeen = false
    #if os(macOS)
    @State private var showingStorage = false
    #endif

    private var accounts: [[FriendDevice]] {
        Dictionary(grouping: app.trust.devices, by: \.device.account).values.sorted { a, b in
            let order = a[0].label.localizedStandardCompare(b[0].label)
            return order == .orderedSame ? a[0].id.lexicographicallyPrecedes(b[0].id) : order == .orderedAscending
        }
    }

    var body: some View {
        NavigationStack {
            directory
                #if os(macOS)
                .messageNavigationTitle("好友")
                .toolbar {
                    if !blacklist {
                        MacToolbarIconItem {
                            Button("管理未核验设备", systemImage: "externaldrive") {
                                if app.cleanupCandidates.isEmpty { showingStorage = true }
                                else { managingSeen = true }
                            }
                            .help("管理未核验设备")
                            .accessibilityIdentifier("manage-unverified-devices")
                        }
                    }
                }
                .alert("个人信任库", isPresented: $showingStorage) {
                    Button("好", role: .cancel) {}
                } message: {
                    let used = app.book.encoded.count
                    Text("已用 \(used) 字节，共 \(TrustBook.limit) 字节。\n当前没有可清理的数据。")
                }
                #else
                .navigationTitle("好友")
                .toolbar {
                    if !blacklist {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button { managingSeen = true } label: {
                                Label("管理未核验设备", systemImage: "externaldrive")
                            }
                        }
                    }
                }
                #endif
                .navigationDestination(isPresented: $managingSeen) {
                    ManageSeenDevices(app: app)
                }
                .navigationDestination(for: Data.self) { fingerprint in
                    FriendDeviceDetails(app: app, fingerprint: fingerprint)
                }
                .privacySensitive()
        }
        #if os(iOS)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if app.busy && app.pairing == nil { ChirpProgressNotice() }
        }
        #endif
    }

    private var denied: [TrustedDevice] {
        app.blacklisted.sorted { $0.id.lexicographicallyPrecedes($1.id) }
    }

    #if os(macOS)
    private var directory: some View {
        VStack(spacing: 0) {
            MacFriendCategories(blacklist: $blacklist)
                .padding(.horizontal, 22).padding(.vertical, 16)
            if blacklist ? app.blacklisted.isEmpty : app.trust.devices.isEmpty {
                MacFriendsEmptyState(blacklist: blacklist, inRoom: app.call != nil, browseRooms: browseRooms)
            } else {
                ChirpForm {
                    if blacklist { blocked } else { friends }
                }
                .id(blacklist)
            }
        }
        .foregroundStyle(ChirpTheme.ink)
        .background(ChirpTheme.canvas.ignoresSafeArea())
    }
    #else
    private var directory: some View {
        ChirpForm {
            Section {
                Picker("好友列表", selection: $blacklist) {
                    Text("已核验设备").tag(false)
                    Text("黑名单").tag(true)
                }
                .pickerStyle(.segmented).labelsHidden()
            }
            if blacklist { blocked } else { friends }
        }
    }
    #endif

    @ViewBuilder private var friends: some View {
        let groups = accounts
        #if os(iOS)
        if groups.isEmpty {
            Section {
                ContentUnavailableView {
                    VStack { GullArtwork(pose: .friends); Text("还没有核验过的好友").font(.title3.bold()) }
                } description: {
                    Text("加入同一个房间，就能和朋友通话。点成员卡上的信息按钮，核验对方正在用的设备。")
                } actions: {
                    Button(app.call == nil ? "查看房间" : "返回房间", action: browseRooms)
                        .chirpPrimaryAction()
                }
            }
        }
        #endif
        if !groups.isEmpty {
            Section {
                ForEach(groups, id: \.first?.device.account) { devices in
                    FriendAccountCard(app: app, peer: devices[0], devices: devices)
                }
            } header: {
                MessageText("\(groups.count) 位好友 · \(app.trust.devices.count) 台设备")
            } footer: {
                Text("同一账号共用私人备注，每台新设备需要单独核验。平台由设备上报，以最近一次核验的记录为准。")
            }
        }
    }

    @ViewBuilder private var blocked: some View {
        Section {
            #if os(iOS)
            if denied.isEmpty {
                ContentUnavailableView("黑名单为空", systemImage: "checkmark.shield",
                                       description: Text("服务器没有列出被封禁或撤销的设备。"))
            }
            #endif
            ForEach(denied) { device in
                DisclosureGroup {
                    DeviceReferences(peer: device).padding(.vertical, 8)
                } label: {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 8) {
                            Text(verbatim: app.profileName(device.account) ?? String(device.account.hexString.prefix(16)))
                                .font(.headline)
                            Spacer(minLength: 0)
                            if app.isBanned(device) {
                                ChirpStatusPill("账号已封禁", tone: ChirpTheme.danger)
                            }
                            if app.isRevoked(device) {
                                ChirpStatusPill("设备已撤销", tone: ChirpTheme.danger)
                            }
                        }
                        MessageText("设备编号 \(String(device.id.hexString.prefix(16)))")
                            .font(.caption.monospaced())
                            .foregroundStyle(ChirpTheme.secondary)
                    }
                    .padding(.vertical, 3)
                }
            }
        } footer: {
            Text("由服务器提供，仅供查看。移除信任或核验失败不会将设备加入黑名单。")
        }
    }
}

#if os(macOS)
struct MacFriendCategories: View {
    @Binding var blacklist: Bool

    var body: some View {
        MacCategoryPicker(selection: $blacklist, options: [
            .init(id: false, title: "已核验设备", icon: "person.2", identifier: "friends-verified"),
            .init(id: true, title: "黑名单", icon: "shield.slash", identifier: "friends-blocked")
        ])
        .frame(maxWidth: 336)
        .accessibilityLabel("好友列表")
    }
}

struct MacFriendsEmptyState: View {
    let blacklist: Bool
    let inRoom: Bool
    let browseRooms: () -> Void

    var body: some View {
        ScrollView {
            content.padding(24).frame(maxWidth: .infinity)
        }
        .defaultScrollAnchor(.center, for: .alignment)
        .scrollBounceBehavior(.basedOnSize)
    }

    private var content: some View {
        VStack(spacing: 0) {
            GullArtwork(pose: .friends, size: 148)
                .overlay(alignment: .bottomTrailing) {
                    if blacklist {
                        Image(systemName: "checkmark.shield.fill")
                            .font(.system(size: 26))
                            .foregroundStyle(ChirpTheme.success.foreground)
                            .frame(width: 48, height: 48)
                            .background(ChirpTheme.success.background, in: .circle)
                            .padding(4).background(ChirpTheme.canvas, in: .circle)
                            .accessibilityHidden(true)
                    }
                }
            Text(blacklist ? "黑名单为空" : "还没有核验过的好友")
                .font(.system(.title, design: .rounded, weight: .semibold))
                .accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("friends-empty-title")
                .padding(.top, 14)
            Group {
                if blacklist {
                    Text("服务器没有列出被封禁或撤销的设备。")
                } else {
                    Text("和好友加入同一房间，打开对方的「成员详情」，选择「发起核验」。")
                }
            }
            .font(.body).lineSpacing(4)
            .foregroundStyle(ChirpTheme.secondary)
            .frame(maxWidth: 330)
            .padding(.top, 9)
            if !blacklist {
                Button(action: browseRooms) {
                    Label(inRoom ? "返回房间" : "查看房间", systemImage: "waveform")
                }
                .chirpPrimaryAction()
                .accessibilityIdentifier("friends-browse-rooms")
                .padding(.top, 22)
            }
        }
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
    }
}
#endif

private struct FriendAccountCard: View {
    let app: ApplicationSession
    let peer: FriendDevice
    let devices: [FriendDevice]
    @State private var editing: FriendDevice?
    @State private var draft = ""

    var body: some View {
        DisclosureGroup {
            VStack(alignment: .leading, spacing: 12) {
                if editing == peer {
                    FriendLabelField(text: $draft, focusOnAppear: true)
                    let label = FriendDevice.normalizedLabel(draft)
                    HStack {
                        Button("取消", role: .cancel) { editing = nil }
                        Button("保存备注") {
                            guard let label else { return }
                            app.run {
                                try await app.rename(peer, to: label)
                                editing = nil
                            }
                        }
                        .chirpPrimaryAction()
                        .disabled(label == nil || label == peer.label)
                    }.disabled(app.busy)
                } else {
                    Button {
                        draft = peer.label
                        editing = peer
                    } label: { Label("编辑备注", systemImage: "pencil") }
                    .chirpBorderedButtons()
                }
                ForEach(devices) { device in
                    Divider()
                    NavigationLink(value: device.device.fingerprint) {
                        HStack {
                            DeviceSummary(app: app, friend: device)
                            Spacer(minLength: 0)
                            Image(systemName: "info.circle").accessibilityLabel("查看设备和指纹")
                        }
                        .contentShape(.rect)
                    }
                    .chirpNavigationRow()
                }
            }
            .padding(.vertical, 8)
        } label: {
            HStack(spacing: 12) {
                ProfileAvatar(name: peer.label, account: peer.device.account, size: 44)
                VStack(alignment: .leading, spacing: 3) {
                    Text(verbatim: peer.label).font(.headline).lineLimit(2)
                    if let siteName = app.profileName(peer.device.account), siteName != peer.label {
                        Text(verbatim: siteName)
                            .font(.footnote)
                            .foregroundStyle(ChirpTheme.secondary)
                            .lineLimit(1)
                    }
                    #if os(macOS)
                    MessageText("账号 \(String(peer.device.account.hexString.prefix(12)))")
                        .font(.caption.monospaced()).foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
                Spacer(minLength: 0)
                ChirpStatusPill(message: "\(devices.count) 台设备", tone: ChirpTheme.success)
            }
            .padding(.vertical, 4)
        }
        .onChange(of: peer) { editing = nil }
    }
}

private struct DeviceSummary: View {
    let app: ApplicationSession
    let friend: FriendDevice

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            let allowed = app.authorizationCurrent && !app.revoked.contains(friend.id)
            HStack(spacing: 6) {
                PlatformBadge(platform: friend.platform)
                ChirpStatusPill(allowed ? "授权有效" : "授权不可用",
                                symbol: allowed ? "checkmark.circle.fill" : "exclamationmark.triangle.fill",
                                tone: allowed ? ChirpTheme.success : ChirpTheme.warning)
            }
            MessageText("设备指纹 \(friend.device.shortFingerprint)")
                .font(.footnote.monospaced()).foregroundStyle(ChirpTheme.secondary)
        }
    }
}

private struct FriendDeviceDetails: View {
    let app: ApplicationSession
    let fingerprint: Data
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingRemoval = false

    private var peer: FriendDevice? { app.trust.devices.first { $0.device.fingerprint == fingerprint } }

    var body: some View {
        ChirpForm {
            if let peer {
                Section {
                    Text(verbatim: peer.label).font(.headline)
                    DeviceSummary(app: app, friend: peer)
                    FriendProfileHint(app: app, account: peer.device.account).foregroundStyle(ChirpTheme.secondary)
                }
                Section { DeviceReferences(peer: peer.device) }
                Section {
                    ChirpDestructiveButton("移除信任") { confirmingRemoval = true }
                        .chirpConfirmation("移除此设备的信任？", isPresented: $confirmingRemoval) {
                            Button("移除信任", role: .destructive) { app.run { try await app.forget(peer.device) } }
                            Button("取消", role: .cancel) {}
                        } message: {
                            Text("只在本机取消对「\(peer.label)」（指纹 \(peer.device.shortFingerprint)）的核验并隐藏该设备的备注。其他设备不受影响。你们仍可通话，随时在房内重新核验。")
                        }
                }
            }
        }
        .navigationTitle("好友设备")
        .privacySensitive()
        .disabled(app.busy)
        .onChange(of: peer, initial: true) { _, current in if current == nil { dismiss() } }
    }
}

private struct ManageSeenDevices: View {
    let app: ApplicationSession
    @Environment(\.dismiss) private var dismiss
    @State private var selected = Set<Data>()
    @State private var preview: TrustBook.Cleanup?
    @State private var version: UInt64?
    @State private var stale = false

    var body: some View {
        let available = app.cleanupCandidates
        let used = app.book.encoded.count
        ChirpForm {
            Section {
                VStack(alignment: .leading, spacing: 12) {
                    HStack(spacing: 12) {
                        metricCard(title: "已用空间", value: "\(used) B", accent: used >= TrustBook.limit ? ChirpTheme.warning.foreground : ChirpTheme.ink)
                        metricCard(title: preview == nil ? "空间上限" : "预计释放",
                                   value: preview.map { "-\($0.released) B" } ?? "\(TrustBook.limit) B",
                                   accent: preview != nil ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                    }
                    ProgressView(value: Double(used), total: Double(TrustBook.limit))
                        .tint(used >= TrustBook.limit ? ChirpTheme.warning.foreground : ChirpTheme.accent)
                    MessageText("信任记录已用 \(used) 字节，上限 \(TrustBook.limit) 字节。")
                        .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                }
                .padding(.vertical, 4)
                if stale {
                    Label("记录已变化，请返回后重新选择。", systemImage: "exclamationmark.triangle")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                }
            }
            if !stale {
                if let preview { review(preview) } else { choices(available) }
            }
        }
        .navigationTitle("管理未核验设备")
        .safeAreaInset(edge: .bottom) {
            if !stale && !available.isEmpty {
                GlassEffectContainer(spacing: 10) {
                    HStack(spacing: 10) {
                        if let preview {
                            Button("返回选择") { self.preview = nil }
                                .buttonStyle(ChirpGlassCapsuleStyle())
                            ChirpDestructiveButton("确认遗忘") {
                                app.run {
                                    try await app.forgetSeen(preview)
                                    dismiss()
                                }
                            }
                        } else {
                            Button {
                                let peers = available.filter { selected.contains($0.id) }
                                guard peers.count == selected.count, version == app.book.version,
                                      let review = app.previewCleanup(peers) else { stale = true; return }
                                preview = review
                            } label: { MessageText("检查所选设备（\(selected.count)）") }
                            .chirpPrimaryAction().disabled(selected.isEmpty)
                        }
                    }
                }
                .padding(.horizontal, 16).padding(.vertical, 12)
                .frame(maxWidth: .infinity)
                .background(ChirpTheme.canvas.opacity(0.92))
            }
        }
        .onChange(of: app.book.version, initial: true) { _, current in
            if let version, version != current { stale = true }
            version = current
        }
        .onChange(of: available.map(\.id)) { _, ids in
            if !selected.isSubset(of: ids) { stale = true }
        }
        .privacySensitive()
        .disabled(app.busy)
    }

    private func metricCard(title: LocalizedStringKey, value: String, accent: Color) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.caption).foregroundStyle(ChirpTheme.secondary)
            Text(verbatim: value)
                .font(.system(.title3, design: .rounded, weight: .semibold))
                .monospacedDigit()
                .foregroundStyle(accent)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(12)
        .background(ChirpTheme.surfaceSubtle, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    @ViewBuilder private func choices(_ peers: [TrustedDevice]) -> some View {
        Section {
            if peers.isEmpty {
                Text("没有可清理的设备。空间不足时，可尝试缩短私人备注。")
            } else {
                ForEach(peers) { peer in
                    Toggle(isOn: Binding(get: { selected.contains(peer.id) }, set: { enabled in
                        if enabled { selected.insert(peer.id) } else { selected.remove(peer.id) }
                    })) {
                        VStack(alignment: .leading, spacing: 4) {
                            FriendProfileHint(app: app, account: peer.account)
                            MessageText("设备指纹 \(String(peer.fingerprint.hexString.prefix(24)))")
                                .font(.caption.monospaced())
                        }
                    }
                    #if os(macOS)
                    .toggleStyle(.checkbox)
                    #endif
                }
            }
        } header: {
            Text("只列出空闲、身份一致且从未核验的设备。")
        }
    }

    @ViewBuilder private func review(_ preview: TrustBook.Cleanup) -> some View {
        Section {
            MessageText("预计释放 \(preview.released) 字节").font(.headline)
            Text("遗忘会同步到你的其他设备。下次相遇时，将重新记录该设备的身份。")
            if !preview.lostRoots.isEmpty {
                MessageText("有 \(preview.lostRoots.count) 个账号将失去最后一条记录，之后无法据此检查账号根密钥是否变化。")
                    .foregroundStyle(ChirpTheme.warning.foreground)
            }
        }
        ForEach(preview.peers) { peer in
            Section {
                FriendProfileHint(app: app, account: peer.account)
                if preview.lostRoots.contains(peer.account) {
                    Label("将删除该账号的根密钥记录", systemImage: "exclamationmark.triangle")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                }
                DeviceReferences(peer: peer)
            }
        }
    }
}

extension ApplicationSession {
    func profileName(_ account: Data) -> String? {
        profiles.first(where: { $0.id == account })?.name
    }

    func verify(_ request: VerificationOptions.Request, decline: Bool = false) {
        run { try await self.verifyFriend(request, decline: decline) }
    }
}

struct FriendProfileHint: View {
    let app: ApplicationSession
    let account: Data

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let name = app.profileName(account) {
                MessageText("服务器昵称 \(name)（仅供参考）").lineLimit(2)
            }
            MessageText("账号 \(String(account.hexString.prefix(12)))").font(.caption.monospaced())
        }
    }
}

struct FriendLabelField: View {
    @Binding var text: String
    @FocusState private var focused: Bool
    var focusOnAppear = false
    var brief = false

    var body: some View {
        let invalid = !text.isEmpty && FriendDevice.normalizedLabel(text) == nil
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                Text("私人备注").font(.subheadline.weight(.medium))
                if brief {
                    if invalid {
                        Text("请输入 1～80 个字符，不要换行。")
                            .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
                    } else if text.isEmpty {
                        Text("请填写备注").font(.callout).foregroundStyle(ChirpTheme.secondary)
                    } else {
                        Text("仅自己可见").font(.callout).foregroundStyle(ChirpTheme.secondary)
                    }
                }
            }
            TextField("私人备注", text: $text, prompt: Text("例如，小林").foregroundColor(ChirpTheme.muted))
                .focused($focused)
                .autocorrectionDisabled().privacySensitive()
                .submitLabel(.done)
                .accessibilityIdentifier("friend-device-label")
                .onAppear { if focusOnAppear { focused = true } }
                .chirpInput(isFocused: focused, invalid: invalid) { focused = true }
            if !brief {
                Text("该账号共用此备注，仅自己可见。请输入 1～80 个字符，不能换行。")
                    .font(.footnote).foregroundStyle(invalid ? ChirpTheme.danger.foreground : ChirpTheme.secondary)
            }
        }
    }
}

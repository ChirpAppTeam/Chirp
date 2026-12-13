import ChirpMLS
import Observation
import SwiftUI

#if os(macOS)
private struct MacRefreshItem: ToolbarContent {
    let busy: Bool
    let refresh: () -> Void

    var body: some ToolbarContent {
        MacToolbarIconItem {
            Button("刷新", systemImage: "arrow.clockwise", action: refresh)
                .fontWeight(.regular)
                .help("刷新").disabled(busy)
        }
    }
}
#endif

struct AdminDevice: Identifiable {
    let account: Data, id: Data, fingerprint: Data
    let name: String, blocked: Bool
    init(_ row: CBOR) throws {
        account = try row.field("account").blob; id = try row.field("device").blob; fingerprint = try row.field("fingerprint").blob
        name = try row.field("name").string
        let banned = try row.field("banned").flag, revoked = try row.field("revoked").flag
        blocked = banned || revoked
        guard account.count == 32, id.count == 32, fingerprint.count == 48 else { throw MLSError.invalid }
    }
}
struct OwnDevicesView: View {
    let api: APIClient, own: LocalDevice
    let pairingActive: Bool
    @State private var rows = [AdminDevice]()
    @State private var reviews = [Data]()
    @State private var failure: ClientFailure?
    @State private var target: AdminDevice?
    @State private var reminderToRemove: Data?
    @State private var refreshing = false
    @State private var localID: Data?
    @State private var revoking = false
    private func refresh() async {
        guard !refreshing else { return }
        refreshing = true
        defer { refreshing = false }
        failure = nil
        do { localID = try api.native.verify(own.bundle).id }
        catch { localID = nil; failure = .capture(error) }
        do { reviews = try DeviceIdentityStore.issuedFingerprints(api.site, account: own.bundle.account) }
        catch { failure = .capture(error) }
        do { rows = try await api.post("/devices").items.map(AdminDevice.init) }
        catch { failure = .capture(error) }
    }
    private func dismissReview(_ fingerprint: Data) -> some View {
        Button("仅移除本机提醒") { reminderToRemove = fingerprint }
            #if os(macOS)
            .macStandardAction()
            #endif
            .chirpConfirmation("移除此配对提醒？", isPresented: Binding(
                get: { reminderToRemove == fingerprint },
                set: { if !$0 { reminderToRemove = nil } }
            )) {
                Button("仅移除本机提醒") {
                    do {
                        try DeviceIdentityStore.reviewPairing(api.site, account: own.bundle.account, fingerprint: fingerprint, keep: false)
                        reviews.removeAll { $0 == fingerprint }
                    } catch { failure = .capture(error) }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("请先核对新设备。移除提醒不会撤销设备的登录权限。")
            }
    }
    var body: some View {
        NavigationLink {
            devices
        } label: {
            #if os(iOS)
            HStack(spacing: 8) {
                SettingLinkLabel(title: "个人设备", detail: "查看已授权的设备和登录权限", symbol: "laptopcomputer.and.iphone",
                                 colors: ChirpTheme.teal)
                if !reviews.isEmpty {
                    MessageText("\(reviews.count) 台待核对")
                        .font(.footnote.weight(.semibold)).foregroundStyle(ChirpTheme.warning.foreground)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            #else
            SettingLinkLabel(title: "个人设备", detail: "核对本机和其他设备，撤销不再使用的设备", symbol: "laptopcomputer.and.iphone")
            if !reviews.isEmpty {
                Text(verbatim: reviews.count.formatted()).font(.callout.monospacedDigit().bold())
                    .padding(.horizontal, 8).padding(.vertical, 3)
                    .chirpNotice(ChirpTheme.warning)
            }
            #endif
        }
        .chirpNavigationRow()
        .task(id: pairingActive) {
            guard !pairingActive else { return }
            do { reviews = try DeviceIdentityStore.issuedFingerprints(api.site, account: own.bundle.account) }
            catch { failure = .capture(error) }
        }
    }

    private var orderedDevices: [AdminDevice] {
        func priority(_ row: AdminDevice) -> Int {
            if reviews.contains(row.fingerprint) { return 0 }
            if row.id == localID { return 1 }
            return row.blocked ? 3 : 2
        }
        return rows.sorted { priority($0) < priority($1) }
    }

    private var devices: some View {
        ChirpForm {
            #if os(macOS)
            Section {
                MacPageHeading(title: "个人设备", symbol: "laptopcomputer.and.iphone")
                Text("展开设备可核对编号和完整指纹。撤销其他设备后，它将无法再登录。")
                    .foregroundStyle(ChirpTheme.secondary).containerValue(\.macFormRole, .plain)
            }
            #else
            Section {
                Label("展开设备可核对编号和完整指纹。撤销其他设备后，它将无法再登录。", systemImage: "info.circle")
                    .foregroundStyle(ChirpTheme.secondary).font(.subheadline)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.vertical, 6)
            }
            .listRowBackground(ChirpTheme.hero)
            #endif
            if let failure { ChirpFailureNotice(failure) }
            if rows.isEmpty && !refreshing && failure == nil {
                #if os(iOS)
                Label("暂无设备", systemImage: "laptopcomputer.and.iphone")
                    .foregroundStyle(ChirpTheme.secondary).frame(maxWidth: .infinity, minHeight: 64)
                #else
                Text("暂无设备").foregroundStyle(ChirpTheme.secondary)
                #endif
            }
            if !reviews.isEmpty {
                Section {
                    Label("请先在新设备上核对编号。若身份已保存，先尝试登录。", systemImage: "exclamationmark.triangle")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                    Text("只有确认身份未保存且无法继续时，才需要核对完整指纹、永久撤销对应设备并重新配对。")
                    Text("请勿仅因超时撤销设备。请保留一台能登录的管理设备。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
                ForEach(reviews.filter { fp in !rows.contains { $0.fingerprint == fp } }, id: \.self) { fp in
                    VStack(alignment: .leading) {
                        Text("登记结果待核对。请稍后刷新，查找此证书指纹。")
                        AdminField("完整指纹", fp.hexString, identifier: true)
                        dismissReview(fp)
                    }
                }
            }
            ForEach(orderedDevices) { row in
                let review = reviews.contains(row.fingerprint)
                DisclosureGroup {
                    AdminField("设备编号", row.id.hexString, identifier: true)
                    AdminField("完整指纹", row.fingerprint.hexString, identifier: true)
                    if !row.blocked, let localID, row.id != localID {
                        ChirpDestructiveButton("永久撤销设备") { target = row }
                    }
                    if review { dismissReview(row.fingerprint) }
                } label: {
                    VStack(alignment: .leading, spacing: 6) {
                        #if os(iOS)
                        Label {
                            VStack(alignment: .leading, spacing: 4) {
                                if row.blocked { Text("已封禁或撤销").foregroundStyle(ChirpTheme.warning.foreground) }
                                else if row.id == localID { Text("本机") }
                                else { Text("其他设备") }
                                Text(verbatim: row.id.prefix(6).hexString)
                                    .font(.subheadline.monospaced()).foregroundStyle(ChirpTheme.secondary)
                            }
                        } icon: {
                            Image(systemName: row.blocked ? "xmark.shield" : row.id == localID ? "iphone" : "display")
                        }
                        .font(.headline)
                        .labelStyle(PhoneSectionIcon(colors: row.blocked ? ChirpTheme.sand : ChirpTheme.teal))
                        #else
                        if row.blocked { Label("已封禁或撤销", systemImage: "xmark.shield") }
                        else if row.id == localID { Label("本机", systemImage: "person.crop.circle") }
                        else { Label("其他设备", systemImage: "display") }
                        Text(verbatim: row.id.prefix(6).hexString).font(.subheadline.monospaced()).foregroundStyle(ChirpTheme.secondary)
                        #endif
                        if review && !row.blocked {
                            Text("已登记，请核对新设备是否已保存").foregroundStyle(ChirpTheme.warning.foreground)
                        }
                    }.padding(.vertical, 4)
                }.privacySensitive()
            }
        }
        .navigationTitle("个人设备")
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .refreshable { if !revoking { await refresh() } }
        .toolbar {
            #if os(macOS)
            if refreshing || revoking {
                ToolbarItem(placement: .primaryAction) { ProgressView().controlSize(.small) }
            }
            MacRefreshItem(busy: refreshing || revoking) { Task { await refresh() } }
            #else
            if refreshing || revoking { ProgressView().controlSize(.small) }
            Button { Task { await refresh() } } label: { Label("刷新", systemImage: "arrow.clockwise") }
                .help("刷新").disabled(refreshing || revoking)
            #endif
        }
        .task { await refresh() }
        .disabled(revoking || refreshing)
        .sheet(item: $target) { row in
            NavigationStack {
                ChirpForm {
                    #if os(macOS)
                    MacPageHeading(title: "永久撤销设备", symbol: "xmark.shield")
                    #endif
                    Label { Text(verbatim: api.site.authority).textSelection(.enabled) } icon: { Image(systemName: "server.rack") }
                    Label("撤销后，这台设备的身份将永久失效。请核对设备编号和完整指纹。", systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                    AdminField("设备编号", row.id.hexString, identifier: true)
                    AdminField("完整指纹", row.fingerprint.hexString, identifier: true)
                }
                #if os(macOS)
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    HStack(spacing: 12) {
                        MacSheetMute()
                        Spacer(minLength: 0)
                        Button("取消", role: .cancel) { target = nil }
                        revokeButton(row)
                    }.macSheetFooter()
                }
                #else
                .safeAreaInset(edge: .bottom, spacing: 0) { revokeButton(row).phoneFooter() }
                .navigationTitle("永久撤销设备")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .primaryAction) { PhoneSheetMute() }
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消", role: .cancel) { target = nil }
                    }
                }
                #endif
            }
            #if os(macOS)
            .frame(minWidth: 440, idealWidth: 500, minHeight: 400, idealHeight: 510)
            #endif
            .chirpSheet()
        }
    }

    private func revokeButton(_ row: AdminDevice) -> some View {
        Button("确认撤销", role: .destructive) { revoke(row) }
            .chirpPrimaryAction(destructive: true).controlSize(.large)
    }

    private func revoke(_ row: AdminDevice) {
        guard !revoking, let localID, row.id != localID, target?.id == row.id else { return }
        target = nil
        revoking = true
        Task {
            defer { revoking = false }
            do {
                let auth = try await DeviceIdentityStore.authorize()
                defer { auth.invalidate() }
                let issuer = try DeviceIdentityStore.load(api.site, account: own.bundle.account, context: auth)
                guard issuer.bundle == own.bundle, row.account == own.bundle.account else { throw MLSError.rejected }
                let status = try await api.requireCurrent(account: row.account, device: row.id,
                                                          root: own.bundle.root, fingerprint: row.fingerprint)
                let statement = try api.native.revoke(signer: issuer.bundle, keys: issuer.keys, target: status.bundle)
                try await api.post("/revoke", ["device": .bytes(row.id), "statement": .bytes(statement)])
                try api.recordAuthorization(account: row.account, device: row.id, revision: nil, banned: false, revoked: true)
                await refresh()
            } catch { failure = .capture(error) }
        }
    }
}

struct NativeAdminView: View {
    let api: APIClient
    let lobby: [LobbyRoom]
    let certificateReminder: OnlineCertificateReminder?
    let own: LocalDevice?
    @Environment(\.locale) private var locale
    @Environment(\.timeZone) private var timeZone
    @State private var path = [Page]()
    @State private var loaded = false
    @State private var busy = false
    @State private var completed = false
    @State private var failure: ClientFailure?
    @State private var review: AdminReview?
    @State private var open = false
    @State private var maintenance = false
    @State private var revision: UInt64 = 0
    @State private var duration = "30"
    @State private var pending = [RequestRow]()
    @State private var members = [AdminDevice]()
    @State private var rooms = [RoomRow]()
    @State private var newRoom = ""
    @State private var memberSearch = ""
    @State private var localID: Data?
    @State private var descriptionSave: UUID?

    private enum Page: Hashable {
        case requests, rooms, room(String), members, maintenance
    }

    struct RequestRow: Identifiable {
        let id: String, name: String, fingerprint: String, kind: String
        init(_ v: CBOR) throws {
            id = try v.field("request").string; name = try v.field("name").string; fingerprint = try v.field("fingerprint").string
            kind = try v.field("kind").string
            guard ["register", "recover"].contains(kind) else { throw MLSError.invalid }
            _ = try Data(hex: id, count: 32)
            _ = try Data(hex: fingerprint, count: 48)
        }
    }
    struct RoomRow: Identifiable {
        let id: String, name: String, description: String, isDefault: Bool, hasPassword: Bool
        init(_ v: CBOR) throws {
            id = try v.field("room_id").string; name = try v.field("display_name").string
            description = try v.field("description").string; isDefault = try v.field("is_default").flag; hasPassword = try v.field("password_required").flag
        }
    }

    var body: some View {
        NavigationStack(path: $path) {
            page("管理", root: true) {
                #if os(macOS)
                MacSpaceHeader(title: Text("空间管理"), server: api.site.authority) {
                    Image(systemName: "slider.horizontal.3").font(.title2.weight(.medium))
                        .foregroundStyle(ChirpTheme.accent)
                        .frame(width: 48, height: 48).background(ChirpTheme.accentSubtle, in: .rect(cornerRadius: 14))
                }
                .containerValue(\.macFormRole, .heading)
                #else
                Section {
                    Label {
                        VStack(alignment: .leading, spacing: 6) {
                            Text("当前空间").font(.footnote).foregroundStyle(ChirpTheme.secondary)
                            Text(verbatim: api.site.authority)
                                .font(.system(.title3, design: .rounded, weight: .semibold))
                                .textSelection(.enabled)
                        }
                    } icon: { Image(systemName: "server.rack") }
                    .labelStyle(PhoneSectionIcon(colors: (ChirpTheme.surface, ChirpTheme.accent)))
                    .padding(.vertical, 10)
                    .privacySensitive()
                }
                .listRowBackground(ChirpTheme.hero)
                #endif
                if let certificateReminder {
                    MessageLabel(certificateReminder.message(locale: locale, timeZone: timeZone), systemImage: "exclamationmark.triangle")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if !loaded, let failure {
                    // Keep the first failure and its retry action in the scrollable form.
                    Section {
                        ChirpFailureNotice(failure)
                        Button { Task { await reload() } } label: {
                            Label("刷新", systemImage: "arrow.clockwise")
                        }
                        .chirpPrimaryAction().controlSize(.large)
                        .accessibilityIdentifier("retry-admin-load")
                    }
                } else if loaded {
                    #if os(macOS)
                    Section {
                        NavigationLink(value: Page.requests) {
                            LabeledContent {
                                if pending.isEmpty { Text("暂无待审批申请").foregroundStyle(ChirpTheme.secondary) }
                                else { MessageText("\(pending.count) 项待审批").foregroundStyle(ChirpTheme.warning.foreground) }
                            } label: {
                                SettingLinkLabel(title: "注册与审批", detail: open ? "已开放注册" : "已关闭注册", symbol: "person.badge.plus")
                            }
                        }
                        .chirpNavigationRow()
                        NavigationLink(value: Page.rooms) {
                            LabeledContent {
                                MessageText("\(rooms.count) 个房间").foregroundStyle(ChirpTheme.secondary)
                            } label: {
                                SettingLinkLabel(title: "房间管理", detail: "创建房间，编辑说明或设置密码", symbol: "waveform")
                            }
                        }
                        .chirpNavigationRow()
                        NavigationLink(value: Page.members) {
                            LabeledContent {
                                MessageText("\(members.count) 台设备").foregroundStyle(ChirpTheme.secondary)
                            } label: {
                                SettingLinkLabel(title: "成员与设备", detail: "核对设备，重置昵称或管理访问权限", symbol: "person.2")
                            }
                        }
                        .chirpNavigationRow()
                        NavigationLink(value: Page.maintenance) {
                            LabeledContent {
                                Text(maintenance ? "维护进行中" : "未开启维护")
                                    .foregroundStyle(maintenance ? ChirpTheme.warning.foreground : ChirpTheme.secondary)
                            } label: {
                                SettingLinkLabel(title: "维护窗口", detail: "设置预计时长，手动开始和结束维护", symbol: "wrench.and.screwdriver")
                            }
                        }
                        .chirpNavigationRow()
                    }
                    .labeledContentStyle(MacNavigationValueStyle())
                    #else
                    Section {
                        NavigationLink(value: Page.requests) {
                            adminLink("注册与审批", "person.badge.plus") {
                                Text(open ? "已开放注册" : "已关闭注册")
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            if !pending.isEmpty {
                                MessageText("\(pending.count) 项待审批")
                                    .font(.footnote.weight(.semibold))
                                    .fixedSize(horizontal: false, vertical: true)
                                    .padding(.horizontal, 10).padding(.vertical, 6)
                                    .chirpNotice(ChirpTheme.warning)
                            }
                        }
                        NavigationLink(value: Page.rooms) {
                            adminLink("房间管理", "waveform", colors: ChirpTheme.teal) { MessageText("\(rooms.count) 个房间") }
                        }
                        NavigationLink(value: Page.members) {
                            adminLink("成员与设备", "person.2", colors: ChirpTheme.violet) { MessageText("\(members.count) 台设备") }
                        }
                        NavigationLink(value: Page.maintenance) {
                            adminLink("维护窗口", "wrench.and.screwdriver", colors: ChirpTheme.sand) {
                                Text(maintenance ? "维护进行中" : "未开启维护")
                                    .foregroundStyle(maintenance ? ChirpTheme.warning.foreground : ChirpTheme.secondary)
                            }
                        }
                    }
                    #endif
                }
            }
            .navigationDestination(for: Page.self) { destination in
                switch destination {
                case .requests: page("注册与审批") { approvals }
                case .rooms: page("房间管理") { roomList }
                case .room(let id):
                    page("编辑房间") {
                        if let room = rooms.first(where: { $0.id == id }) {
                            AdminRoomEditor(room: room, members: lobby.first { $0.id == id }?.members ?? [],
                                            descriptionSave: descriptionSave, change: change)
                                .id(id)
                        }
                    }
                case .members:
                    page("成员与设备") { memberList }
                        #if os(iOS)
                        .searchable(text: $memberSearch, placement: .navigationBarDrawer(displayMode: .always),
                                    prompt: "搜索成员或设备")
                        #else
                        .searchable(text: $memberSearch, prompt: "搜索成员或设备")
                        #endif
                case .maintenance: page("维护窗口") { maintenanceControls }
                }
            }
        }
        .task { await reload() }
        .sheet(item: $review) { item in
            AdminReviewView(item: item, server: api.site.authority, cancel: { review = nil }, confirm: { confirm(item) }).chirpSheet()
        }
    }

    #if os(iOS)
    private func adminLink<Detail: View>(_ title: LocalizedStringKey, _ symbol: String,
                                         colors: ChirpTheme.Swatch = (ChirpTheme.accentSubtle, ChirpTheme.accent),
                                         @ViewBuilder detail: () -> Detail) -> some View {
        Label {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.body.weight(.medium))
                detail().font(.subheadline).foregroundStyle(ChirpTheme.secondary)
            }
        } icon: { Image(systemName: symbol) }
        .labelStyle(PhoneSectionIcon(colors: colors)).padding(.vertical, 5)
    }
    #endif

    private func page<Content: View>(_ title: LocalizedStringKey, root: Bool = false,
                                     @ViewBuilder content: () -> Content) -> some View {
        ChirpForm(content: content)
            #if os(iOS)
            .navigationTitle(root ? "空间管理" : title)
            .navigationBarTitleDisplayMode(.inline)
            #else
            .navigationTitle(title)
            #endif
            .scrollDismissesKeyboard(.interactively)
            .disabled(busy)
            .refreshable { await reload() }
            .toolbar {
                #if os(macOS)
                MacRefreshItem(busy: busy) { Task { await reload() } }
                #else
                Button { Task { await reload() } } label: { Label("刷新", systemImage: "arrow.clockwise") }
                    .help("刷新").disabled(busy)
                    .keyboardShortcut("r", modifiers: .command)
                #endif
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if busy {
                    ChirpProgressNotice()
                } else if loaded, let failure {
                    #if os(iOS)
                    PhoneNoticeTray { retryNotice(failure).padding(12) }
                    #else
                    MacNoticeTray { retryNotice(failure) }
                    #endif
                } else if completed {
                    HStack(spacing: 16) {
                        Label("管理操作已完成", systemImage: "checkmark.circle")
                        Button { completed = false } label: {
                            #if os(iOS)
                            Text("关闭").frame(minWidth: 44, minHeight: 44)
                            #else
                            Label("关闭", systemImage: "xmark").labelStyle(.iconOnly)
                                .frame(width: 28, height: 28).contentShape(.rect)
                            #endif
                        }
                        #if os(macOS)
                        .buttonStyle(.plain).chirpPlainHover().help("关闭")
                        #endif
                    }
                    .padding(.horizontal, 18).padding(.vertical, 10)
                    .chirpNotice(ChirpTheme.success, radius: 18)
                    .shadow(color: ChirpTheme.shadow, radius: 6, y: 2).padding(10)
                    .onAppear { AccessibilityNotification.Announcement(LocalizedMessage("管理操作已完成").localized(in: locale)).post() }
                }
            }
            .task(id: completed && failure == nil && !busy) {
                guard completed, failure == nil, !busy else { return }
                do { try await Task.sleep(for: .seconds(3)) } catch { return }
                completed = false
            }
    }

    private func retryNotice(_ failure: ClientFailure) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            if completed { Text("操作已生效，但列表未更新。请刷新查看。").font(.headline) }
            ChirpFailureNotice(failure)
            HStack {
                Button("刷新") { Task { await reload() } }
                Button("关闭") { completed = false; self.failure = nil }
            }
            .chirpBorderedButtons()
            .controlSize(.large)
        }
    }

    private var approvals: some View {
        Group {
            Section {
                #if os(macOS)
                MacPageHeading(title: "注册与审批", symbol: "person.badge.plus")
                #endif
                #if os(iOS)
                LabeledContent {
                    Text(open ? "已开放注册" : "已关闭注册")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(open ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                } label: {
                    Label("新账号注册", systemImage: "person.badge.plus").chirpSectionIcon()
                }
                .listRowSeparator(.hidden)
                #endif
                let title: LocalizedStringKey = open ? "关闭新注册" : "开放新注册"
                Button(title) {
                    change(AdminAction("registration", ["open": .bool(!open)], title, destructive: open,
                                       consequence: open ? "关闭后，新用户将无法提交注册申请。" : "开放后，新用户可以提交注册申请，仍需管理员批准。"))
                }
                #if os(macOS)
                .macAction(open ? .quietDanger : .secondary)
                .macActionRow {
                    Label(open ? "已开放注册" : "已关闭注册", systemImage: open ? "person.badge.plus" : "person.badge.minus")
                        .chirpSectionIcon()
                }
                #else
                .phoneAction(open ? .quietDanger : .secondary, expand: true)
                #endif
            }
            Section(header: Text("待审批申请").foregroundStyle(ChirpTheme.secondary)) {
                if pending.isEmpty {
                    Label("暂无待审批申请", systemImage: "tray").foregroundStyle(ChirpTheme.secondary)
                } else {
                    #if os(iOS)
                    Label("批准前，请通过可信渠道与申请人核对申请编号和完整指纹。", systemImage: "exclamationmark.shield")
                        .font(.subheadline).foregroundStyle(ChirpTheme.warning.foreground)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.vertical, 6)
                        .listRowBackground(ChirpTheme.warning.background)
                    #else
                    Text("批准前，请通过可信渠道与申请人核对申请编号和完整指纹。")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                    #endif
                }
                ForEach(pending) { request in
                    requestRow(request)
                }
            }
        }
    }

    private var approvalLayout: AnyLayout {
        #if os(iOS)
        AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
        #else
        AnyLayout(HStackLayout(spacing: 12))
        #endif
    }

    private func requestRow(_ request: RequestRow) -> some View {
        let kind: LocalizedStringKey = request.kind == "register" ? "注册账号" : "恢复账号"
        let fields = [
            AdminField(kind, request.name),
            AdminField("申请编号", request.id, identifier: true),
            AdminField("完整指纹", request.fingerprint, identifier: true)
        ]
        let body: [String: CBOR] = ["request": .text(request.id), "fingerprint": .text(request.fingerprint)]
        return DisclosureGroup {
            #if os(macOS)
            // The disclosure label already shows the applicant's name and request type.
            ForEach(fields.indices.dropFirst(), id: \.self) { fields[$0] }
            #else
            ForEach(fields.indices, id: \.self) { fields[$0] }
            #endif
            approvalLayout {
                Button("批准申请") {
                    change(AdminAction("approve", body, "批准申请", fields: fields,
                                       consequence: "批准前，请通过可信渠道与申请人核对申请编号和完整指纹。"))
                }
                .chirpPrimaryAction()
                ChirpDestructiveButton("拒绝申请") {
                    change(AdminAction("reject", body, "拒绝申请", fields: fields, destructive: true,
                                       consequence: "拒绝后，申请人需要重新提交申请。"))
                }
            }
        } label: {
            HStack(spacing: 12) {
                ChirpInitial(name: request.name, key: request.id)
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: request.name).font(.headline)
                    #if os(iOS)
                    Text(kind).font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                    PhoneIdentifierPrefix(value: String(request.id.prefix(12)))
                        .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                    #else
                    Text(kind)
                    Text(verbatim: String(request.id.prefix(12))).font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
            }.padding(.vertical, 4)
        }
        #if os(iOS)
        .chirpBorderedButtons()
        .controlSize(.large)
        #endif
    }

    private var roomList: some View {
        Group {
            Section {
                let name = AdminRoomInput.name(newRoom)
                #if os(macOS)
                MacPageHeading(title: "房间管理", symbol: "waveform")
                #endif
                AdminEditLine {
                    ChirpFormField(label: "新房间名称", invalid: !newRoom.isEmpty && name == nil) {
                        TextField("新房间名称", text: $newRoom, prompt: adminPrompt("新房间名称", hint: "例如，周末读书会"))
                            .accessibilityIdentifier("admin-new-room-name")
                    }
                } hint: {
                    if !newRoom.isEmpty && name == nil { RoomNameHint() }
                } action: {
                    Button {
                        guard let name else { return }
                        change(AdminAction("room/create", ["name": .text(name)], "创建房间",
                                           fields: [AdminField("房间名称", name)],
                                           consequence: "新房间初始没有密码。创建后可在房间管理中设置。"))
                    } label: {
                        Label("创建房间", systemImage: "plus")
                    }
                    .chirpPrimaryAction()
                    .disabled(name == nil)
                }
            }
            Section(header: Text("房间").foregroundStyle(ChirpTheme.secondary)) {
                if rooms.isEmpty { Text("暂无房间").foregroundStyle(ChirpTheme.secondary) }
                ForEach(rooms) { room in
                    NavigationLink(value: Page.room(room.id)) {
                        Label {
                            VStack(alignment: .leading, spacing: 3) {
                                #if os(macOS)
                                HStack(spacing: 8) {
                                    Text(verbatim: room.name).font(.body.weight(.medium))
                                    if room.isDefault {
                                        Text("默认房间").font(.callout).foregroundStyle(ChirpTheme.accent).fixedSize()
                                    }
                                }
                                #else
                                Text(verbatim: room.name).font(.body.weight(.medium))
                                if room.isDefault {
                                    Text("默认房间").font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.accent)
                                }
                                #endif
                                Text(room.hasPassword ? "已设置密码" : "未设置密码").font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                            }
                        } icon: {
                            #if os(iOS)
                            Image(systemName: room.isDefault ? "house.fill" : room.hasPassword ? "lock.fill" : "waveform")
                            #else
                            Image(systemName: room.hasPassword ? "lock.fill" : "waveform")
                            #endif
                        }
                        .chirpSectionIcon()
                    }
                    .chirpNavigationRow()
                }
            }
        }
    }

    @ViewBuilder private var memberList: some View {
        let query = memberSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        let filtered = members.filter {
            query.isEmpty || $0.name.localizedStandardContains(query) || $0.account.hexString.localizedStandardContains(query)
                || $0.id.hexString.localizedStandardContains(query) || $0.fingerprint.hexString.localizedStandardContains(query)
        }
        #if os(macOS)
        MacPageHeading(title: "成员与设备", symbol: "person.2")
        #endif
        if filtered.isEmpty && !query.isEmpty { ContentUnavailableView.search(text: query) }
        else if filtered.isEmpty { Text("暂无设备").foregroundStyle(ChirpTheme.secondary) }
        ForEach(filtered) { member in
            let ownAccount = member.account == own?.bundle.account
            let thisDevice = ownAccount && member.id == localID
            let account = [AdminField("昵称", member.name), AdminField("账号编号", member.account.hexString, identifier: true)]
            let device = account + [AdminField("设备编号", member.id.hexString, identifier: true),
                                    AdminField("完整指纹", member.fingerprint.hexString, identifier: true)]
            DisclosureGroup {
                ForEach(device.indices, id: \.self) { device[$0] }
                ChirpDestructiveButton("重置昵称") {
                    change(AdminAction("reset-name", ["account": .bytes(member.account)], "重置昵称",
                                       fields: account, destructive: true,
                                       consequence: "服务器会为这个账号随机生成由字母和数字组成的 8 位昵称。成员之后可以自行修改。"))
                }
                .accessibilityIdentifier("admin-reset-name")
                if !member.blocked {
                    ChirpDestructiveButton("封禁设备") {
                        change(AdminAction("ban-device", ["account": .bytes(member.account), "device": .bytes(member.id)],
                                           "封禁设备", fields: device, destructive: true,
                                           consequence: thisDevice ? "这是你正在使用的设备。封禁后你将退出登录，本机将永久失去此身份的登录权限。"
                                               : "这台设备将永久失去登录权限。请核对完整指纹。"))
                    }
                    ChirpDestructiveButton("封禁账号") {
                        change(AdminAction("ban-account", ["account": .bytes(member.account)], "封禁账号",
                                           fields: account, destructive: true,
                                           consequence: ownAccount ? "这是你的账号。封禁后你将退出登录，所有设备都将失去此账号的登录权限。"
                                               : "此账号的所有设备都将失去登录权限。请核对账号编号。"))
                    }
                }
            } label: {
                HStack(spacing: 12) {
                    ProfileAvatar(name: member.name, account: member.account)
                    memberSummary(member, thisDevice: thisDevice, ownAccount: ownAccount)
                }
                .padding(.vertical, 5).privacySensitive()
            }
            #if os(iOS)
            .chirpBorderedButtons()
            .controlSize(.large)
            #endif
        }
    }

    private func memberSummary(_ member: AdminDevice, thisDevice: Bool, ownAccount: Bool) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(verbatim: member.name).font(.headline)
            if thisDevice { Label("本机", systemImage: "person.crop.circle") }
            else if ownAccount { Label("我的账号", systemImage: "person.crop.circle") }
            MessageText("设备指纹 \(member.fingerprint.prefix(6).hexString)")
                #if os(iOS)
                .font(.footnote.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #else
                .font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #endif
            if member.blocked { Label("已封禁或撤销", systemImage: "xmark.shield").foregroundStyle(ChirpTheme.warning.foreground) }
        }
    }

    private var maintenanceControls: some View {
        Section {
            #if os(macOS)
            MacPageHeading(title: "维护窗口", symbol: "wrench.and.screwdriver")
            Label(maintenance ? "维护进行中" : "未开启维护", systemImage: maintenance ? "clock.fill" : "clock")
                .font(.headline).foregroundStyle(maintenance ? ChirpTheme.warning.foreground : ChirpTheme.ink)
            Text("维护期间暂停新入房和新附件。计划时长仅供参考，需手动结束维护。")
            #else
            VStack(alignment: .leading, spacing: 12) {
                Label(maintenance ? "维护进行中" : "未开启维护", systemImage: "wrench.and.screwdriver")
                    .font(.headline).labelStyle(PhoneSectionIcon(colors: ChirpTheme.sand))
                Text("维护期间，成员无法加入房间或发送新附件。预计时长到了仍需手动结束维护。")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.vertical, 6)
            .listRowBackground(maintenance ? ChirpTheme.warning.background : ChirpTheme.surface)
            #endif
            if maintenance {
                Button("结束维护") {
                    change(AdminAction("maintenance", ["revision": .uint(revision), "minutes": .uint(0)], "结束维护"))
                }
                #if os(macOS)
                .macSecondaryAction()
                #else
                .chirpPrimaryAction()
                #endif
            } else {
                let minutes = UInt64(duration)
                let valid = minutes.map { (1...1440).contains($0) } ?? false
                ChirpFormField(label: "维护时长（分钟）", needsDoneKey: true, invalid: !valid) {
                    TextField("维护时长（分钟）", text: $duration, prompt: adminPrompt("维护时长（分钟）", hint: "1 到 1440"))
                        #if os(iOS)
                        .keyboardType(.numberPad)
                        #endif
                }
                #if os(macOS)
                .frame(maxWidth: 224, alignment: .leading)
                #endif
                if !valid { Text("请输入 1 到 1440 分钟。").foregroundStyle(ChirpTheme.danger.foreground) }
                Button("开始维护", role: .destructive) {
                    guard let minutes, valid else { return }
                    change(AdminAction("maintenance", ["revision": .uint(revision), "minutes": .uint(minutes)],
                                       "开始维护", fields: [AdminField("维护时长（分钟）", String(minutes))], destructive: true,
                                       consequence: "维护期间暂停新入房和新附件。计划时长仅供参考，需手动结束维护。"))
                }.chirpPrimaryAction(destructive: true).disabled(!valid)
            }
        }
    }

    private func reload() async {
        guard !busy, review == nil else { return }
        busy = true
        completed = false
        failure = nil
        defer { busy = false }
        do { try await refresh() }
        catch { failure = .capture(error) }
    }

    private func refresh() async throws {
        let settings = try await api.post("/admin/settings")
        let window = try settings.field("maintenance")
        let registration = try settings.field("registration").flag
        let revision = try window.field("revision").number
        let maintenance = try window.field("active").flag
        let requests = try await api.post("/admin/requests").items.map(RequestRow.init)
        let devices = try await api.post("/admin/members").items.map(AdminDevice.init)
        let listed = try await api.post("/admin/rooms").items.map(RoomRow.init)
        localID = try own.map { try api.native.verify($0.bundle).id }
        open = registration
        self.revision = revision
        self.maintenance = maintenance
        pending = requests
        members = devices
        rooms = listed
        loaded = true
        if case let .room(id)? = path.last, !listed.contains(where: { $0.id == id }) { path.removeLast() }
    }

    private func change(_ action: AdminAction) {
        guard !busy, review == nil else { return }
        busy = true
        completed = false
        failure = nil
        Task {
            defer { busy = false }
            do {
                let intent = try await api.prepareAdmin("/admin/" + action.path, action.body)
                review = AdminReview(intent: intent, action: action)
            } catch { failure = .capture(error) }
        }
    }

    private func confirm(_ item: AdminReview) {
        guard !busy, review?.id == item.id else { return }
        review = nil
        busy = true
        Task {
            defer { busy = false }
            do {
                try await api.confirmAdmin(item.intent)
                item.action.onConfirmed?()
                completed = true
                if item.action.path == "room/create" { newRoom = "" }
                try await refresh()
                if item.action.path == "room/description" { descriptionSave = UUID() }
            } catch { failure = .capture(error) }
        }
    }
}

private struct AdminAction {
    let path: String
    let body: [String: CBOR]
    let title: LocalizedStringKey
    let fields: [AdminField]
    let destructive: Bool
    let consequence: LocalizedStringKey?
    let onConfirmed: (@MainActor () -> Void)?

    init(_ path: String, _ body: [String: CBOR], _ title: LocalizedStringKey,
         fields: [AdminField] = [], destructive: Bool = false, consequence: LocalizedStringKey? = nil,
         onConfirmed: (@MainActor () -> Void)? = nil) {
        self.path = path
        self.body = body
        self.title = title
        self.fields = fields
        self.destructive = destructive
        self.consequence = consequence
        self.onConfirmed = onConfirmed
    }
}

private struct AdminReview: Identifiable {
    let intent: AdminIntent
    let action: AdminAction
    var id: String { intent.challenge }
}

private struct AdminReviewView: View {
    let item: AdminReview
    let server: String
    let cancel: () -> Void
    let confirm: () -> Void
    @State private var expired = false

    var body: some View {
        NavigationStack {
            ChirpForm {
                Section {
                    #if os(macOS)
                    MacPageHeading(title: item.action.title, symbol: item.action.destructive ? "exclamationmark.shield" : "checkmark.shield")
                    Label { Text(verbatim: server) } icon: { Image(systemName: "server.rack") }
                        .foregroundStyle(ChirpTheme.secondary)
                    #else
                    VStack(alignment: .leading, spacing: 8) {
                        Text(item.action.title).font(.title2.bold()).foregroundStyle(ChirpTheme.ink)
                        Label { Text(verbatim: server) } icon: { Image(systemName: "server.rack") }
                            .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                    }
                    .padding(.vertical, 6)
                    #endif
                    if let consequence = item.action.consequence {
                        Label(consequence, systemImage: item.action.destructive ? "exclamationmark.triangle.fill" : "info.circle")
                            .foregroundStyle(item.action.destructive ? ChirpTheme.danger.foreground : ChirpTheme.ink)
                            .fixedSize(horizontal: false, vertical: true)
                            #if os(iOS)
                            .font(.callout).padding(.vertical, 6)
                            .listRowBackground(item.action.destructive ? ChirpTheme.danger.background : ChirpTheme.accentSubtle)
                            #endif
                    }
                }
                if !item.action.fields.isEmpty {
                    Section {
                        ForEach(item.action.fields.indices, id: \.self) { item.action.fields[$0] }
                    }
                }
            }
            .navigationTitle("核对管理操作")
            #if os(macOS)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) {
                        confirmationStatus
                        Spacer(minLength: 0)
                        confirmationButtons
                    }
                    VStack(alignment: .trailing, spacing: 12) {
                        HStack { confirmationStatus }
                        HStack(spacing: 12) { confirmationButtons }
                    }
                }.macSheetFooter()
            }
            #else
            .navigationBarTitleDisplayMode(.inline)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                VStack(spacing: 12) {
                    if !expired { DeadlineLabel(deadline: item.intent.expires, purpose: .confirmation) }
                    actions
                }
                .phoneFooter()
            }
            .toolbar {
                ToolbarItem(placement: .primaryAction) { PhoneSheetMute() }
                ToolbarItem(placement: .cancellationAction) { Button("取消", role: .cancel, action: cancel) }
            }
            #endif
        }
        .task(id: item.id) {
            do { try await Task.sleep(until: item.intent.expires, clock: .continuous) } catch { return }
            expired = true
        }
        #if os(macOS)
        .frame(minWidth: 440, idealWidth: 480, minHeight: 380, idealHeight: 520)
        #endif
    }

    #if os(macOS)
    @ViewBuilder private var confirmationStatus: some View {
        MacSheetMute()
        if !expired { DeadlineLabel(deadline: item.intent.expires, purpose: .confirmation) }
    }

    @ViewBuilder private var confirmationButtons: some View {
        if !expired { Button("取消", role: .cancel, action: cancel) }
        actions
    }
    #endif

    @ViewBuilder private var actions: some View {
        if expired {
            Label("确认已过期。请返回后重新发起操作。", systemImage: "clock.badge.exclamationmark")
                .foregroundStyle(ChirpTheme.warning.foreground)
                #if os(iOS)
                .fixedSize(horizontal: false, vertical: true)
                .listRowSeparator(.hidden)
                #endif
            Button("返回", action: cancel)
                #if os(iOS)
                .keyboardShortcut(.cancelAction)
                .chirpPrimaryAction().controlSize(.large)
                #endif
        } else {
            Button(role: item.action.destructive ? .destructive : nil) {
                guard ContinuousClock.now < item.intent.expires else { expired = true; return }
                confirm()
            } label: {
                Text(item.action.title)
                    #if os(iOS)
                    .frame(maxWidth: .infinity)
                    #endif
            }
            .chirpPrimaryAction(destructive: item.action.destructive).controlSize(.large)
            .accessibilityIdentifier("confirm-admin-action")
        }
    }
}

private func adminPrompt(_ title: LocalizedStringKey, hint: LocalizedStringKey) -> Text {
    #if os(iOS)
    Text(hint).foregroundColor(ChirpTheme.muted)
    #else
    Text(title).foregroundColor(ChirpTheme.muted)
    #endif
}

private struct AdminEditLine<Field: View, Hint: View, Action: View>: View {
    @ViewBuilder let field: () -> Field
    @ViewBuilder let hint: () -> Hint
    @ViewBuilder let action: () -> Action

    var body: some View {
        #if os(macOS)
        HStack(alignment: .bottom, spacing: 12) {
            field()
            action().fixedSize().padding(.bottom, 6)
        }
        hint()
        #else
        VStack(alignment: .leading, spacing: 12) {
            field()
            hint().font(.footnote).fixedSize(horizontal: false, vertical: true)
            action()
        }
        .padding(.vertical, 6)
        #endif
    }
}

private struct RoomNameHint: View {
    var body: some View {
        Text("请输入 1 至 80 个字符，不能包含换行或控制字符。")
            .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
    }
}

private struct AdminField: View {
    let title: LocalizedStringKey
    let value: String
    let identifier: Bool

    init(_ title: LocalizedStringKey, _ value: String, identifier: Bool = false) {
        self.title = title
        self.value = value
        self.identifier = identifier
    }

    var body: some View {
        #if os(macOS)
        if identifier { MacReferenceValue(title: title, value: value) }
        else { field.frame(maxWidth: .infinity, alignment: .leading) }
        #else
        if identifier { PhoneReferenceValue(title: title, value: value) }
        else { field }
        #endif
    }

    private var field: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.callout.weight(.medium)).foregroundStyle(ChirpTheme.secondary)
            Text(verbatim: value)
                .font(.body)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
        }.padding(.vertical, 4).privacySensitive()
    }
}

// The editor owns the draft. A delayed server confirmation may only clear
// this instance, never a new editor opened for this or another room.
@MainActor @Observable private final class RoomPasswordDraft {
    var password = ""
    var repeated = ""

    func clear() {
        password = ""
        repeated = ""
    }
}

private struct AdminRoomEditor: View {
    let room: NativeAdminView.RoomRow
    let members: [LobbyRoom.Member]
    let descriptionSave: UUID?
    let change: (AdminAction) -> Void
    @State private var name: String
    @State private var description: String
    @State private var passwords = RoomPasswordDraft()

    init(room: NativeAdminView.RoomRow, members: [LobbyRoom.Member], descriptionSave: UUID?, change: @escaping (AdminAction) -> Void) {
        self.room = room
        self.members = members
        self.descriptionSave = descriptionSave
        self.change = change
        _name = State(initialValue: room.name)
        _description = State(initialValue: room.description)
    }

    private func edit(_ path: String, _ body: [String: CBOR], _ title: LocalizedStringKey,
                      fields: [AdminField] = [], destructive: Bool = false, consequence: LocalizedStringKey? = nil,
                      onConfirmed: (@MainActor () -> Void)? = nil) {
        var payload = body
        payload["room"] = .text(room.id)
        let roomFields = [AdminField("房间名称", room.name), AdminField("房间编号", room.id, identifier: true)]
        change(AdminAction("room/" + path, payload, title, fields: roomFields + fields,
                           destructive: destructive, consequence: consequence, onConfirmed: onConfirmed))
    }

    var body: some View {
        #if os(macOS)
        Label {
            VStack(alignment: .leading, spacing: 5) {
                Text(verbatim: room.name).font(.title2.weight(.semibold)).accessibilityAddTraits(.isHeader)
                HStack(spacing: 12) {
                    if room.isDefault { Text("默认房间").foregroundStyle(ChirpTheme.accent) }
                    Text(room.hasPassword ? "已设置密码" : "未设置密码").foregroundStyle(ChirpTheme.secondary)
                }.font(.callout)
            }.padding(.vertical, 4)
        } icon: { Image(systemName: room.isDefault ? "house.fill" : "waveform") }
        .labelStyle(MacSectionIcon())
        .containerValue(\.macFormRole, .heading)
        #else
        Label {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: room.name).font(.headline)
                if room.isDefault { Text("默认房间").font(.subheadline).foregroundStyle(ChirpTheme.accent) }
            }
        } icon: { Image(systemName: room.isDefault ? "house.fill" : "waveform") }
            .chirpSectionIcon().accessibilityAddTraits(.isHeader)
            .listRowBackground(ChirpTheme.hero)
        #endif
        Section {
            let value = AdminRoomInput.name(name)
            AdminEditLine {
                ChirpFormField(label: "房间名称", invalid: value == nil) { TextField("房间名称", text: $name, prompt: adminPrompt("房间名称", hint: "例如，周末读书会")) }
            } hint: {
                if value == nil { RoomNameHint() }
            } action: {
                Button("保存名称") {
                    guard let value else { return }
                    name = value
                    edit("rename", ["name": .text(value)], "保存名称", fields: [AdminField("新房间名称", value)])
                }.chirpPrimaryAction().disabled(value == nil || value == room.name)
            }
        }
        .onChange(of: room.name) { old, new in if name == old { name = new } }

        Section {
            let value = AdminRoomInput.description(description)
            AdminEditLine {
                ChirpFormField(label: "房间说明", needsDoneKey: true, invalid: value == nil) {
                    TextField("房间说明", text: $description, prompt: adminPrompt("房间说明", hint: "介绍这个房间，或留空使用默认说明"), axis: .vertical).lineLimit(2...6)
                }
            } hint: {
                if value == nil {
                    Text("说明最多 280 个字符，可以换行，不能包含其他控制字符。")
                        .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
                } else if value == "" {
                    Text("留空将恢复默认房间说明。").foregroundStyle(ChirpTheme.secondary)
                }
            } action: {
                Button("保存说明") {
                    guard let value else { return }
                    description = value
                    edit("description", ["description": .text(value)], "保存说明",
                         fields: value.isEmpty ? [] : [AdminField("房间说明", value)],
                         consequence: value.isEmpty ? "留空将恢复默认房间说明。" : nil)
                }.chirpPrimaryAction().disabled(value == nil || value == room.description)
            }
        }
        .onChange(of: room.description) { old, new in if description == old { description = new } }
        // An intentionally empty draft is valid. Replace it with the server
        // default only after a confirmed save, never on an unrelated refresh.
        .onChange(of: descriptionSave) { description = room.description }

        passwordSection
        Section(header: Text("房间成员").foregroundStyle(ChirpTheme.secondary)) {
            if members.isEmpty { Text("房间内暂无成员").foregroundStyle(ChirpTheme.secondary) }
            ForEach(members) { member in
                VStack(alignment: .leading, spacing: 8) {
                    #if os(iOS)
                    Text(verbatim: member.name).font(.headline)
                    Text(verbatim: String(member.id.prefix(12))).font(.caption.monospaced()).foregroundStyle(ChirpTheme.secondary)
                    #endif
                    ChirpDestructiveButton("移出房间") {
                        edit("kick", ["entry_id": .text(member.id)], "移出房间",
                             fields: [AdminField("昵称", member.name), AdminField("入房编号", member.id, identifier: true)],
                             destructive: true, consequence: "这会结束该成员本次通话。对方之后仍可重新加入。")
                    }
                    #if os(macOS)
                    .controlSize(.small)
                    .macActionRow {
                        HStack(spacing: 12) {
                            ProfileAvatar(name: member.name, account: member.account)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(verbatim: member.name).font(.headline)
                                Text(verbatim: String(member.id.prefix(12))).font(.callout.monospaced())
                                    .foregroundStyle(ChirpTheme.secondary)
                            }
                        }
                    }
                    #endif
                }
            }
        }
        Section {
            AdminField("房间编号", room.id, identifier: true)
            if !room.isDefault {
                ChirpDestructiveButton("删除房间") {
                    edit("delete", [:], "删除房间", destructive: true,
                         consequence: "删除后，所有成员都将离开此房间。此操作无法撤销。")
                }
            }
        }
    }

    private var passwordSection: some View {
        Section(header: Text("房间密码").foregroundStyle(ChirpTheme.secondary)) {
            Label(room.hasPassword ? "已设置密码" : "未设置密码", systemImage: room.hasPassword ? "lock.fill" : "lock.open")
            #if os(macOS)
            DisclosureGroup {
                passwordEditor
            } label: {
                Text(room.hasPassword ? "管理房间密码" : "设置密码").fontWeight(.medium)
            }
            #else
            passwordEditor
            #endif
        }
    }

    private var clearPasswords: @MainActor () -> Void {
        { [weak passwords] in passwords?.clear() }
    }

    @ViewBuilder private var passwordEditor: some View {
        @Bindable var draft = passwords
        let password = draft.password
        let valid = AdminRoomInput.validPassword(password)
        // Swift String equality treats some byte-distinct passwords as equal.
        let matches = password.utf8.elementsEqual(draft.repeated.utf8)
        ChirpFormField(label: "新房间密码", invalid: !password.isEmpty && !valid) {
            SecureField("新房间密码", text: $draft.password, prompt: adminPrompt("新房间密码", hint: "输入 8 至 128 位密码")).privacySensitive()
                #if os(iOS)
                .textContentType(.newPassword).autocorrectionDisabled()
                #endif
        }
        ChirpFormField(label: "再次输入房间密码", invalid: !draft.repeated.isEmpty && !matches) {
            SecureField("再次输入房间密码", text: $draft.repeated, prompt: adminPrompt("再次输入房间密码", hint: "再次输入新密码")).privacySensitive()
                #if os(iOS)
                .textContentType(.newPassword).autocorrectionDisabled()
                #endif
        }
        Text("请使用 8 至 128 位密码，避免换行和控制字符。部分表情和组合字符会占多位。")
            .font(.footnote)
            .foregroundStyle(password.isEmpty || valid ? ChirpTheme.secondary : ChirpTheme.danger.foreground)
        if !draft.repeated.isEmpty && !matches {
            Text("两次输入的房间密码不同。").font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
        }
        Button("设置密码") {
            guard valid, matches else { return }
            edit("password", ["password": .text(password)], "设置密码",
                 consequence: "之后加入此房间需要输入新密码。", onConfirmed: clearPasswords)
        }.chirpPrimaryAction().disabled(!valid || !matches)
        if room.hasPassword {
            ChirpDestructiveButton("清除密码") {
                edit("clear-password", [:], "清除密码", destructive: true,
                     consequence: "清除后，成员无需密码即可加入此房间。", onConfirmed: clearPasswords)
            }
        }
    }
}

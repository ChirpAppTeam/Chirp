import ChirpMLS
import LocalAuthentication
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

struct OwnDevicesView: View {
    let app: ApplicationSession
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
        do { reviews = try DeviceIdentityStore.issuedFingerprints(api.site, account: own.bundle.account) }
        catch { failure = .capture(error) }
        do {
            let current = try TrustedDevice(own.bundle, api.native.verify(own.bundle))
            localID = current.id
            rows = try await api.listedDevices(own: current, all: false)
        } catch {
            localID = nil
            rows = []
            failure = .capture(error)
        }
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
                                 colors: (ChirpTheme.hero, ChirpTheme.accent), artwork: .laptop)
                if !reviews.isEmpty {
                    MessageText("\(reviews.count) 台待核对")
                        .font(.footnote.weight(.semibold)).foregroundStyle(ChirpTheme.warning.foreground)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            #else
            SettingLinkLabel(title: "个人设备", detail: "核对本机和其他设备，撤销不再使用的设备", symbol: "laptopcomputer.and.iphone",
                             artwork: .laptop)
            if !reviews.isEmpty {
                Text(verbatim: reviews.count.formatted()).font(.callout.monospacedDigit().bold())
                    .padding(.horizontal, 8).padding(.vertical, 3)
                    .chirpNotice(ChirpTheme.warning)
            }
            #endif
        }
        .chirpNavigationRow()
        .accessibilityIdentifier("account-devices")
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
                        HStack(spacing: 8) {
                            #if os(iOS)
                            Image(systemName: row.blocked ? "xmark.shield" : row.id == localID ? "iphone" : "display")
                                .font(.body.weight(.semibold))
                                .foregroundStyle(row.blocked ? ChirpTheme.danger.foreground : ChirpTheme.accent)
                            #else
                            Image(systemName: row.blocked ? "xmark.shield" : row.id == localID ? "laptopcomputer" : "display")
                                .font(.body.weight(.semibold))
                                .foregroundStyle(row.blocked ? ChirpTheme.danger.foreground : ChirpTheme.accent)
                            #endif
                            Text(row.blocked ? (row.banned ? "账号已封禁" : "设备已撤销") : row.id == localID ? "本机" : "其他设备")
                                .font(.headline)
                            Spacer(minLength: 0)
                            if row.blocked {
                                ChirpStatusPill(row.banned ? "账号已封禁" : "设备已撤销", tone: ChirpTheme.danger)
                            } else if row.id == localID {
                                ChirpStatusPill("当前设备", tone: ChirpTheme.success)
                            } else if review {
                                ChirpStatusPill("待核对", tone: ChirpTheme.warning)
                            }
                        }
                        Text(verbatim: row.id.prefix(6).hexString)
                            .font(.footnote.monospaced())
                            .foregroundStyle(ChirpTheme.secondary)
                        if review && !row.blocked {
                            Text("已登记，请核对新设备是否已保存")
                                .font(.footnote)
                                .foregroundStyle(ChirpTheme.warning.foreground)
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
        guard !revoking, let localID, row.id != localID, target == row, rows.contains(row) else { return }
        target = nil
        revoking = true
        Task {
            defer { revoking = false }
            do {
                try await app.revokeDevice(row, from: own.bundle, on: api)
                await refresh()
            } catch { failure = .capture(error) }
        }
    }
}

enum AdminTab: Hashable {
    case requests, rooms, members, maintenance
}

struct AdminCategories: View {
    @Binding var tab: AdminTab
    let pendingCount: Int

    var body: some View {
        ChirpCategoryPicker(selection: $tab, options: [
            .init(id: .requests, title: "审批", icon: "tray", identifier: "admin-requests", count: pendingCount),
            .init(id: .rooms, title: "房间", icon: "waveform", identifier: "admin-rooms"),
            .init(id: .members, title: "成员", icon: "person.2", identifier: "admin-members"),
            .init(id: .maintenance, title: "维护", icon: "wrench.and.screwdriver", identifier: "admin-maintenance")
        ])
        .accessibilityLabel("空间管理分区")
    }
}

struct AdminHeader: View {
    let server: String
    #if os(iOS)
    let summary: LocalizedMessage?
    #endif

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            #if os(macOS)
            Text("空间管理")
                .font(.system(.title, design: .rounded, weight: .bold))
                .accessibilityAddTraits(.isHeader)
            #else
            if let summary {
                MessageText(summary)
                    .font(.system(.title3, design: .rounded, weight: .bold))
                    .foregroundStyle(ChirpTheme.ink)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("admin-summary")
            }
            #endif
            Label { Text(verbatim: server).textSelection(.enabled) } icon: {
                Image(systemName: "server.rack")
            }
            .labelStyle(.titleAndIcon)
            .foregroundStyle(ChirpTheme.secondary)
            #if os(iOS)
            .font(.subheadline)
            #endif
        }
        .fixedSize(horizontal: false, vertical: true)
        #if os(macOS)
        .frame(maxWidth: 270, alignment: .leading)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(22)
        .background { CoastalCover(daylight: .beacon, textWidth: 292) }
        #else
        .frame(maxWidth: 224, alignment: .leading)
        .padding(.leading, 18).padding(.trailing, 94).padding(.vertical, 18)
        .frame(maxWidth: .infinity, minHeight: 96, alignment: .leading)
        .background { CoastalCover(daylight: .beacon, textWidth: 185) }
        #endif
        .clipShape(.rect(cornerRadius: 18, style: .continuous))
        .privacySensitive()
    }
}

private struct AdminEmptyState: View {
    let title: LocalizedStringKey
    let pose: GullArtwork.Pose

    var body: some View {
        VStack(spacing: 10) {
            GullArtwork(pose: pose, size: 108)
            Text(title).font(.title3.weight(.semibold))
        }
        .padding(.vertical, 24)
        .frame(maxWidth: .infinity)
        #if os(macOS)
        .containerValue(\.macFormRole, .plain)
        #else
        .foregroundStyle(ChirpTheme.ink)
        .listRowBackground(Color.clear)
        #endif
    }
}

struct NativeAdminView: View {
    let api: APIClient
    let app: ApplicationSession
    #if os(iOS)
    let showsNotices: Bool
    #endif
    private var lobby: [LobbyRoom] { app.rooms }
    private var certificateReminder: OnlineCertificateReminder? { app.certificateReminder }
    private var own: LocalDevice? { app.device }
    @Environment(\.locale) private var locale
    @Environment(\.timeZone) private var timeZone
    @State private var tab = AdminTab.requests
    @State private var path = [Page]()
    @State private var loaded = false
    @State private var busy = false
    @State private var completed = false
    @State private var failure: ClientFailure?
    @State private var review: AdminReview?
    @State private var open = false
    @State private var reviewedWindow: LobbyMaintenance?
    @State private var duration = "30"
    @State private var pending = [RequestRow]()
    @State private var members = [AdminDevice]()
    @State private var rooms = [RoomRow]()
    @State private var newRoom = ""
    #if os(iOS)
    @State private var memberSearch = ""
    @State private var requestSearch = ""
    @State private var roomSearch = ""
    @State private var searching = false
    #else
    private let searching = false
    #endif
    @State private var localID: Data?
    @State private var descriptionSave: UUID?

    private enum Page: Hashable {
        case room(String)
    }

    typealias RequestRow = AdminApplication
    typealias RoomRow = RoomConfiguration

    var body: some View {
        NavigationStack(path: $path) {
            page("管理", root: true) {
                Section {
                    #if os(macOS)
                    AdminHeader(server: api.site.authority)
                        .containerValue(\.macFormRole, .heading)
                    AdminCategories(tab: $tab, pendingCount: pending.count)
                        .padding(.top, 7)
                        .containerValue(\.macFormRole, .plain)
                    #else
                    VStack(spacing: 14) {
                        if !searching {
                            AdminHeader(server: api.site.authority,
                                        summary: loaded ? "\(rooms.count) 个房间 · \(members.count) 台设备" : nil)
                        }
                        AdminCategories(tab: $tab, pendingCount: pending.count)
                    }
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                    #endif
                }
                if let certificateReminder {
                    Section {
                        MessageLabel(certificateReminder.message(locale: locale, timeZone: timeZone), systemImage: "exclamationmark.triangle")
                            .foregroundStyle(ChirpTheme.warning.foreground)
                            .fixedSize(horizontal: false, vertical: true)
                            #if os(iOS)
                            .font(.subheadline.weight(.medium))
                            .padding(14).frame(maxWidth: .infinity, alignment: .leading)
                            .chirpNotice(ChirpTheme.warning, radius: 18)
                            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
                            #endif
                    }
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
                    switch tab {
                    case .requests: approvals
                    case .rooms: roomList
                    case .members: memberList
                    case .maintenance: maintenanceControls
                    }
                }
            }
            .navigationDestination(for: Page.self) { destination in
                switch destination {
                case .room(let id):
                    page("编辑房间") {
                        if let room = rooms.first(where: { $0.id == id }) {
                            AdminRoomEditor(room: room, members: lobby.first { $0.id == id }?.members ?? [],
                                            descriptionSave: descriptionSave, change: change)
                                .id(id)
                        }
                    }
                }
            }
            #if os(iOS)
            .modifier(AdminTabSearch(tab: tab, presented: $searching, requests: $requestSearch,
                                     rooms: $roomSearch, members: $memberSearch))
            .onChange(of: tab) { searching = false }
            .searchToolbarBehavior(.minimize)
            #endif
        }
        .task { await reload() }
        .sheet(item: $review) { item in
            AdminReviewView(item: item, server: api.site.authority, cancel: {
                api.dismissAdmin(item.intent)
                review = nil
            }, confirm: { confirm(item) }).chirpSheet()
        }
    }

    #if os(iOS)
    private struct AdminTabSearch: ViewModifier {
        let tab: AdminTab
        @Binding var presented: Bool
        @Binding var requests: String
        @Binding var rooms: String
        @Binding var members: String

        @ViewBuilder func body(content: Content) -> some View {
            switch tab {
            case .requests:
                content.searchable(text: $requests, isPresented: $presented, placement: .toolbar, prompt: "搜索昵称、申请编号或指纹")
            case .rooms:
                content.searchable(text: $rooms, isPresented: $presented, placement: .toolbar, prompt: "搜索房间名称、编号或说明")
            case .members:
                content.searchable(text: $members, isPresented: $presented, placement: .toolbar, prompt: "搜索成员或设备")
            case .maintenance:
                content
            }
        }
    }
    #endif

    private func page<Content: View>(_ title: LocalizedMessage, root: Bool = false,
                                     @ViewBuilder content: () -> Content) -> some View {
        ChirpForm(content: content)
            #if os(iOS)
            // Inset the notice inside the stack so the toolbar and Back stay reachable during maintenance.
            .sessionNotice(app, visible: showsNotices)
            .messageNavigationTitle(root ? "空间管理" : title)
            .navigationBarTitleDisplayMode(.inline)
            #else
            .messageNavigationTitle(title)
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
                    .accessibilityIdentifier("admin-refresh")
                    .keyboardShortcut("r", modifiers: .command)
                #endif
            }
            #if os(macOS)
            .safeAreaInset(edge: .top, spacing: 0) {
                if !busy, loaded, let failure {
                    MacInlineNotice { retryNotice(failure) }
                }
            }
            .overlay(alignment: .topTrailing) {
                if completed && failure == nil && !busy { completionNotice }
            }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if busy {
                    ChirpProgressNotice()
                } else if loaded, let failure {
                    PhoneNoticeTray { retryNotice(failure).padding(12) }
                } else if completed {
                    completionNotice
                }
            }
            #endif
            .task(id: completed && failure == nil && !busy) {
                guard completed, failure == nil, !busy else { return }
                do { try await Task.sleep(for: .seconds(3)) } catch { return }
                completed = false
            }
    }

    private var completionNotice: some View {
        HStack(spacing: 12) {
            Label("管理操作已完成", systemImage: "checkmark.circle.fill")
                .font(.callout.weight(.semibold))
                .foregroundStyle(ChirpTheme.success.foreground)
            Button { completed = false } label: {
                Label("关闭", systemImage: "xmark").labelStyle(.iconOnly)
                    .font(.caption.weight(.bold))
                    .foregroundStyle(ChirpTheme.success.foreground)
                    .frame(width: 26, height: 26).contentShape(Circle())
            }
            .buttonStyle(.plain)
            #if os(macOS)
            .help("关闭")
            #endif
        }
        .padding(.horizontal, 16).padding(.vertical, 10)
        .glassEffect(.regular.tint(ChirpTheme.success.background.opacity(0.92)), in: .capsule)
        .padding(12)
        .onAppear { AccessibilityNotification.Announcement(LocalizedMessage("管理操作已完成").localized(in: locale)).post() }
    }

    private func retryNotice(_ failure: ClientFailure) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            if completed { Text("操作已生效，但列表未更新。请刷新查看。").font(.headline) }
            #if os(macOS)
            ChirpFailureNotice(failure, refresh: { Task { await reload() } }) {
                completed = false
                self.failure = nil
            }
            #else
            ChirpFailureNotice(failure)
            HStack {
                Button("刷新") { Task { await reload() } }
                Button("关闭") { completed = false; self.failure = nil }
            }
            .chirpBorderedButtons()
            .controlSize(.large)
            #endif
        }
    }

    private var registrationSettings: some View {
        Section {
            let status: LocalizedStringKey = open ? "已开放注册" : "已关闭注册"
            let detail: LocalizedStringKey = open ? "新用户提交注册申请后，需管理员批准。" : "已提交的申请仍可审批，恢复和设备配对不受影响。"
            let title: LocalizedStringKey = open ? "关闭新注册" : "开放新注册"
            let registration = Button(title) {
                change(AdminAction("registration", ["open": .bool(!open)], title, target: .registration(open: open), destructive: open,
                                   consequence: open ? "关闭后暂停接收新注册。已提交的申请仍可审批，恢复和设备配对不受影响。" : "开放后，新用户可以提交注册申请，仍需管理员批准。"))
            }
            .accessibilityIdentifier("admin-registration")
            #if os(macOS)
            HStack(spacing: 14) {
                SettingLinkLabel(title: status, detail: detail,
                                 symbol: "person.badge.plus", colors: open ? ChirpTheme.teal : (ChirpTheme.hero, ChirpTheme.accent),
                                 artwork: .identity)
                Spacer(minLength: 0)
                registration.macAction(open ? .quietDanger : .secondary).fixedSize()
            }
            .padding(.vertical, 5)
            #else
            VStack(alignment: .leading, spacing: 8) {
                registration.phoneAction(open ? .quietDanger : .secondary).adaptiveActionRow {
                    Label(status, systemImage: "person.badge.plus")
                        .labelStyle(SettingsLabel(pose: .identity, tint: open ? ChirpTheme.teal.fill : ChirpTheme.hero))
                }
                Text(detail).font(.footnote).lineSpacing(2)
                    .foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(.vertical, 4)
            #endif
        }
    }

    private var approvals: some View {
        Group {
            if !searching { registrationSettings }
            Section {
                #if os(iOS)
                let query = requestSearch.trimmingCharacters(in: .whitespacesAndNewlines)
                let matches = pending.filter {
                    query.isEmpty || $0.name.localizedStandardContains(query) || $0.id.localizedStandardContains(query)
                    || $0.account.hexString.localizedStandardContains(query) || $0.fingerprint.localizedStandardContains(query)
                }
                #else
                let matches = pending
                #endif
                if matches.isEmpty {
                    #if os(iOS)
                    if !query.isEmpty { ContentUnavailableView.search(text: query) }
                    else { AdminEmptyState(title: "暂无待审批申请", pose: .mail) }
                    #else
                    AdminEmptyState(title: "暂无待审批申请", pose: .mail)
                    #endif
                } else {
                    Label("批准前，请通过可信渠道与申请人核对申请编号和完整指纹。", systemImage: "exclamationmark.shield")
                        .labelStyle(.titleAndIcon)
                        #if os(iOS)
                        .font(.footnote.weight(.medium))
                        .listRowSeparator(.hidden)
                        #else
                        .font(.callout.weight(.medium))
                        #endif
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(12).chirpNotice(ChirpTheme.warning)
                }
                ForEach(matches) { request in
                    requestRow(request)
                }
            } header: {
                if !pending.isEmpty { adminHeading("待审批申请") }
            }
        }
    }

    private func adminHeading(_ title: LocalizedMessage) -> some View {
        MessageText(title)
            #if os(iOS)
            .font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.accent).textCase(nil)
            #endif
    }

    private var approvalLayout: AnyLayout {
        #if os(iOS)
        AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
        #else
        AnyLayout(HStackLayout(spacing: 12))
        #endif
    }

    private var avatarSize: CGFloat {
        #if os(iOS)
        44
        #else
        36
        #endif
    }

    private func requestRow(_ request: RequestRow) -> some View {
        let kind: LocalizedStringKey = request.kind == "register" ? "注册账号" : "恢复账号"
        let fields = [
            AdminField(kind, request.name),
            AdminField("账号编号", request.account.hexString, identifier: true),
            AdminField("申请编号", request.id, identifier: true),
            AdminField("完整指纹", request.fingerprint, identifier: true)
        ]
        let body: [String: CBOR] = ["request": .text(request.id), "fingerprint": .text(request.fingerprint)]
        return DisclosureGroup {
            // The disclosure label already shows the applicant's name and request type.
            ForEach(fields.indices.dropFirst(), id: \.self) { fields[$0] }
            approvalLayout {
                Button("批准申请") {
                    change(AdminAction("approve", body, "批准申请", target: .application(request), fields: fields,
                                       consequence: request.kind == "recover"
                                           ? "批准恢复会新增一台设备，原设备仍可登录。请先核对申请编号和完整指纹。"
                                           : "批准前，请通过可信渠道与申请人核对申请编号和完整指纹。"))
                }
                .chirpPrimaryAction()
                .accessibilityIdentifier("admin-approve-request")
                ChirpDestructiveButton("拒绝申请") {
                    change(AdminAction("reject", body, "拒绝申请", target: .application(request), fields: fields, destructive: true,
                                       consequence: "拒绝后，申请人需要重新提交申请。"))
                }
            }
        } label: {
            HStack(spacing: 12) {
                ChirpInitial(name: request.name, key: request.id, size: avatarSize)
                ChirpStatusPill(kind, tone: request.kind == "recover" ? ChirpTheme.warning : ChirpTheme.info)
                    .adaptiveActionRow {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(verbatim: request.name).font(.headline)
                            #if os(iOS)
                            PhoneIdentifierPrefix(value: String(request.id.prefix(12)))
                                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                            #else
                            Text(verbatim: String(request.id.prefix(12))).font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
                            #endif
                        }
                    }
            }.padding(.vertical, 4)
        }
        #if os(iOS)
        .chirpBorderedButtons()
        .controlSize(.large)
        #endif
    }

    private var creationForm: some View {
        Section {
            let name = AdminRoomInput.name(newRoom)
            AdminEditLine {
                ChirpFormField(label: "新房间名称", invalid: !newRoom.isEmpty && name == nil) {
                    TextField("新房间名称", text: $newRoom, prompt: Text("例如，周末读书会").foregroundColor(ChirpTheme.muted))
                        .accessibilityIdentifier("admin-new-room-name")
                }
            } hint: {
                if !newRoom.isEmpty && name == nil { RoomNameHint() }
            } action: {
                Button {
                    guard let name else { return }
                    change(AdminAction("room/create", ["name": .text(name)], "创建房间", target: .createRoom,
                                       fields: [AdminField("房间名称", name)],
                                       consequence: "新房间创建后立即可见，初始没有密码。可在房间管理中设置。"))
                } label: {
                    #if os(iOS)
                    HStack(spacing: 6) {
                        Image(systemName: "plus").accessibilityHidden(true)
                        Text("创建房间")
                    }
                    #else
                    Label("创建房间", systemImage: "plus")
                    #endif
                }
                .chirpPrimaryAction()
                .disabled(name == nil)
                .accessibilityIdentifier("admin-create-room")
            }
        }
    }

    private var roomList: some View {
        Group {
            if !searching { creationForm }
            Section {
                #if os(iOS)
                let query = roomSearch.trimmingCharacters(in: .whitespacesAndNewlines)
                let matches = rooms.filter {
                    query.isEmpty || $0.name.localizedStandardContains(query) || $0.id.localizedStandardContains(query)
                    || $0.description.localizedStandardContains(query)
                }
                if matches.isEmpty && !query.isEmpty { ContentUnavailableView.search(text: query) }
                else if matches.isEmpty { AdminEmptyState(title: "暂无房间", pose: .music) }
                #else
                let matches = rooms
                if rooms.isEmpty { AdminEmptyState(title: "暂无房间", pose: .music) }
                #endif
                ForEach(matches) { room in
                    NavigationLink(value: Page.room(room.id)) {
                        HStack(spacing: 12) {
                            #if os(iOS)
                            RoomThumbnail(room: room, active: false, size: 46)
                                .accessibilityHidden(true)
                            #else
                            RoomThumbnail(room: room, active: false, size: 38)
                            #endif
                            let description = VStack(alignment: .leading, spacing: 4) {
                                Text(verbatim: room.name).font(.headline).foregroundStyle(ChirpTheme.ink)
                                Text(room.hasPassword ? "已设置密码" : "未设置密码")
                                    #if os(iOS)
                                    .font(.subheadline)
                                    #else
                                    .font(.callout)
                                    #endif
                                    .foregroundStyle(ChirpTheme.secondary)
                            }
                            if room.isDefault {
                                ChirpStatusPill("默认房间", tone: ChirpTheme.info)
                                    .adaptiveActionRow { description }
                            } else {
                                description
                                Spacer(minLength: 0)
                            }
                        }
                        .padding(.vertical, 3)
                    }
                    .chirpNavigationRow()
                    .accessibilityIdentifier("admin-room-\(room.id)")
                }
            } header: {
                if !rooms.isEmpty { adminHeading("房间") }
            }
        }
    }

    @ViewBuilder private var memberList: some View {
        #if os(iOS)
        let query = memberSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        let filtered = members.filter {
            query.isEmpty || $0.name.localizedStandardContains(query) || $0.account.hexString.localizedStandardContains(query)
                || $0.id.hexString.localizedStandardContains(query) || $0.fingerprint.hexString.localizedStandardContains(query)
        }
        #else
        let filtered = members
        #endif
        Section {
            if filtered.isEmpty {
                #if os(iOS)
                if !query.isEmpty { ContentUnavailableView.search(text: query) }
                else { AdminEmptyState(title: "暂无设备", pose: .laptop) }
                #else
                AdminEmptyState(title: "暂无设备", pose: .laptop)
                #endif
            }
            memberRows(filtered)
        } header: {
            if !filtered.isEmpty { adminHeading("\(filtered.count) 台设备") }
        }
    }

    private func memberRows(_ filtered: [AdminDevice]) -> some View {
        ForEach(filtered) { member in
            let ownAccount = member.account == own?.bundle.account
            let thisDevice = ownAccount && member.id == localID
            let account = [AdminField("昵称", member.name), AdminField("账号编号", member.account.hexString, identifier: true)]
            let device = account + [AdminField("设备编号", member.id.hexString, identifier: true),
                                    AdminField("完整指纹", member.fingerprint.hexString, identifier: true)]
            DisclosureGroup {
                ForEach(device.indices.dropFirst(), id: \.self) { device[$0] }
                adminActions {
                    Button("重置昵称") {
                        change(AdminAction("reset-name", ["account": .bytes(member.account)], "重置昵称", target: .member(member),
                                           fields: account, destructive: false,
                                           consequence: "服务器会为这个账号随机生成由字母和数字组成的 8 位昵称。成员之后可以自行修改。"))
                    }
                    #if os(macOS)
                    .macSecondaryAction()
                    #else
                    .phoneAction(.neutral, expand: true)
                    #endif
                    .accessibilityIdentifier("admin-reset-name")
                    if !member.blocked {
                        ChirpDestructiveButton("封禁设备") {
                            change(AdminAction("ban-device", ["account": .bytes(member.account), "device": .bytes(member.id)],
                                               "封禁设备", target: .member(member), fields: device, destructive: true,
                                               consequence: thisDevice ? "这是你正在使用的设备。封禁后你将退出登录，本机将永久失去此身份的登录权限。"
                                                   : "这台设备将永久失去登录权限。请核对完整指纹。"))
                        }
                        .accessibilityIdentifier("admin-ban-device")
                    }
                    if member.canBanAccount {
                        ChirpDestructiveButton("封禁账号") {
                            change(AdminAction("ban-account", ["account": .bytes(member.account)], "封禁账号", target: .member(member),
                                               fields: account, destructive: true,
                                               consequence: ownAccount ? "这是你的账号。封禁后会退出登录，所有设备都将永久失去访问权限，且无法恢复账号。"
                                                   : "封禁后，所有设备都将永久失去访问权限，且无法恢复账号。请核对账号编号。"))
                        }
                        .accessibilityIdentifier("admin-ban-account")
                    }
                }
            } label: {
                HStack(spacing: 12) {
                    ProfileAvatar(name: member.name, account: member.account, size: avatarSize)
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

    @ViewBuilder private func adminActions<Actions: View>(@ViewBuilder actions: () -> Actions) -> some View {
        #if os(macOS)
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { actions() }.fixedSize()
            VStack(alignment: .leading, spacing: 10) { actions() }
        }
        #else
        actions()
        #endif
    }

    private func memberSummary(_ member: AdminDevice, thisDevice: Bool, ownAccount: Bool) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            let name = Text(verbatim: member.name).font(.headline)
            let status = HStack(spacing: 6) {
                if thisDevice {
                    ChirpStatusPill("本机", tone: ChirpTheme.success)
                } else if ownAccount {
                    ChirpStatusPill("我的账号", tone: ChirpTheme.info)
                }
                if member.blocked {
                    ChirpStatusPill(member.banned ? "账号已封禁" : "设备已撤销", tone: ChirpTheme.danger)
                }
            }
            if ownAccount || member.blocked {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 6) { name; status }.fixedSize()
                    VStack(alignment: .leading, spacing: 5) { name; status }
                }
            } else {
                name
            }
            MessageText("设备指纹 \(member.fingerprint.prefix(6).hexString)")
                #if os(iOS)
                .font(.footnote.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #else
                .font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #endif
        }
    }

    private func localTime(_ date: Date) -> String {
        date.formatted(Date.FormatStyle(date: .abbreviated, time: .standard, locale: locale, timeZone: timeZone))
    }

    @ViewBuilder private var maintenanceControls: some View {
        Section {
            if let window = reviewedWindow, window == app.maintenance {
                maintenanceEditor(window)
            } else {
                Label("维护状态已变化，请刷新后再操作。", systemImage: "arrow.clockwise")
                    .foregroundStyle(ChirpTheme.warning.foreground)
                Button("刷新") { Task { await reload() } }.chirpBorderedButtons()
            }
        }
        if let expiry = app.certificateExpiry {
            Section {
                HStack(spacing: 14) {
                    SettingsArt(pose: .license, tint: ChirpTheme.teal.fill)
                    VStack(alignment: .leading, spacing: 5) {
                        Text("服务器在线证书").font(.headline)
                        LabeledContent("有效至") {
                            Text(verbatim: localTime(expiry)).monospacedDigit().textSelection(.enabled)
                        }
                        .foregroundStyle(ChirpTheme.secondary)
                        #if os(iOS)
                        if certificateReminder == nil {
                            Text("证书由服务器维护者负责续期。").font(.footnote).foregroundStyle(ChirpTheme.secondary)
                        }
                        #endif
                    }
                }
                #if os(iOS)
                .font(.subheadline).fixedSize(horizontal: false, vertical: true)
                .padding(.vertical, 6)
                #endif
                #if os(macOS)
                if certificateReminder == nil {
                    Text("证书由服务器维护者负责续期。").font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
                #endif
            }
        }
    }

    @ViewBuilder private func maintenanceEditor(_ window: LobbyMaintenance) -> some View {
        let active = window.active
        let target = AdminTarget.maintenance(revision: window.revision, active: active)
        let effect: LocalizedStringKey = active
            ? "从现在起重新计算预计结束时间。入房和新附件预留仍会暂停，需手动结束维护。"
            : "维护会取消候场，暂停新入房和新附件预留。到时仍需手动结束。"
        let status: LocalizedStringKey = active ? "维护进行中" : "未开启维护"
        let end = Button("结束维护") {
            change(AdminAction("maintenance", ["revision": .uint(window.revision), "minutes": .uint(0)], "结束维护",
                               target: target, consequence: "结束后成员可再次申请入房和预留新附件。"))
        }
        .accessibilityIdentifier("admin-maintenance-end")
        #if os(macOS)
        HStack(spacing: 16) {
            VStack(alignment: .leading, spacing: 6) {
                Label(status, systemImage: active ? "clock.fill" : "clock")
                    .font(.headline).foregroundStyle(active ? ChirpTheme.warning.foreground : ChirpTheme.ink)
                Text(effect).font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if active {
                Spacer(minLength: 0)
                end.macSecondaryAction().fixedSize()
            }
        }
        .padding(.vertical, 6)
        if let start = window.started, let deadline = window.deadline {
            HStack(spacing: 16) {
                AdminField("开始时间", localTime(start))
                AdminField("预计结束时间", localTime(deadline))
            }
        }
        #else
        VStack(alignment: .leading, spacing: 12) {
            SettingLinkLabel(title: status, detail: effect, symbol: "clock",
                             colors: active ? (ChirpTheme.warning.background, ChirpTheme.warning.foreground) : ChirpTheme.violet,
                             artwork: .chime)
            if let start = window.started, let deadline = window.deadline {
                VStack(spacing: 8) {
                    LabeledContent("开始时间") { Text(verbatim: localTime(start)) }
                    LabeledContent("预计结束时间") { Text(verbatim: localTime(deadline)) }
                }
                .font(.subheadline).monospacedDigit().foregroundStyle(ChirpTheme.secondary)
            }
            if active { end.phoneAction(.secondary, expand: true) }
        }
        .padding(.vertical, 4)
        #endif
        let minutes = UInt64(duration)
        let valid = minutes.map { (1...1440).contains($0) } ?? false
        let field = ChirpFormField(label: "预计时长（分钟）", needsDoneKey: true, invalid: !valid) {
            TextField("预计时长（分钟）", text: $duration, prompt: Text("1 到 1440").foregroundColor(ChirpTheme.muted))
                .accessibilityIdentifier("admin-maintenance-duration")
                #if os(iOS)
                .keyboardType(.numberPad)
                #endif
        }
        let hint = Text("请输入 1 到 1440 分钟。").foregroundStyle(ChirpTheme.danger.foreground)
        let title: LocalizedStringKey = active ? "更新维护时长" : "开始维护"
        let schedule = Button(title, role: active ? nil : .destructive) {
            guard let minutes, valid else { return }
            change(AdminAction("maintenance", ["revision": .uint(window.revision), "minutes": .uint(minutes)],
                               title, target: target, fields: [AdminField("预计时长（分钟）", String(minutes))],
                               destructive: !active, consequence: effect))
        }
        .chirpPrimaryAction(destructive: !active).disabled(!valid)
        .accessibilityIdentifier("admin-maintenance-schedule")
        AdminEditLine {
            #if os(macOS)
            field.frame(maxWidth: 224)
            #else
            field
            #endif
        } hint: {
            if !valid { hint }
        } action: {
            schedule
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
        let window = try LobbyMaintenance(settings.field("maintenance"))
        let registration = try settings.field("registration").flag
        let current = try app.administrator(on: api)
        let requests = try await api.adminList("/admin/requests", parse: RequestRow.init)
        let devices = try await api.listedDevices(own: current, all: true)
        let listed = try await api.listedRooms()
        guard try app.administrator(on: api) == current else { throw ClientFailure(.adminTargetChanged) }
        localID = current.id
        open = registration
        if reviewedWindow != window { duration = "30" }
        reviewedWindow = window
        pending = requests
        members = devices
        rooms = listed
        loaded = true
        if case let .room(id)? = path.last, !listed.contains(where: { $0.id == id }) { path.removeLast() }
    }

    private func check(_ action: AdminAction) throws {
        _ = try app.administrator(on: api)
        guard action.target.matches(rooms: app.rooms, maintenance: app.maintenance)
        else { throw ClientFailure(.adminTargetChanged) }
    }

    private func change(_ action: AdminAction) {
        guard !busy, review == nil else { return }
        busy = true
        completed = false
        failure = nil
        Task {
            defer { busy = false }
            do {
                try check(action)
                let intent = try await api.prepareAdmin("/admin/" + action.path, action.body)
                do { try check(action) }
                catch { api.dismissAdmin(intent); throw error }
                review = AdminReview(intent: intent, action: action)
            } catch { failure = .capture(error) }
        }
    }

    private func confirm(_ item: AdminReview) {
        guard !busy, review?.id == item.id else { return }
        review = nil
        busy = true
        Task {
            defer {
                busy = false
                api.dismissAdmin(item.intent)
            }
            do {
                try check(item.action)
                if item.intent.requiresPresence {
                    let context = try await DeviceIdentityStore.authorize(purpose: "验证身份以确认管理操作")
                    context.invalidate()
                }
                try check(item.action)
                try await api.recheckAdmin(item.action.target, own: app.administrator(on: api))
                try check(item.action)
                try await api.confirmAdmin(item.intent)
                item.action.onConfirmed?()
                completed = true
                if item.action.path == "room/create" {
                    newRoom = ""
                    #if os(iOS)
                    roomSearch = ""
                    #endif
                }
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
    let target: AdminTarget
    let fields: [AdminField]
    let destructive: Bool
    let consequence: LocalizedStringKey?
    let onConfirmed: (@MainActor () -> Void)?

    init(_ path: String, _ body: [String: CBOR], _ title: LocalizedStringKey, target: AdminTarget,
         fields: [AdminField] = [], destructive: Bool = false, consequence: LocalizedStringKey? = nil,
         onConfirmed: (@MainActor () -> Void)? = nil) {
        self.path = path
        self.body = body
        self.title = title
        self.target = target
        self.fields = fields
        self.destructive = destructive
        self.consequence = consequence
        self.onConfirmed = onConfirmed
    }
}

private struct AdminReview: Identifiable {
    let intent: AdminIntent
    let action: AdminAction
    var id: UUID { intent.id }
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
                    if item.intent.requiresPresence {
                        Label("确认后，需要在本机验证身份。", systemImage: "person.badge.key")
                            .foregroundStyle(ChirpTheme.secondary)
                    }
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
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消", role: .cancel, action: cancel)
                        .accessibilityIdentifier("cancel-admin-action")
                }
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
    var multiline = false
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
        VStack(alignment: .leading, spacing: 8) {
            if multiline {
                field()
                hint().font(.footnote).fixedSize(horizontal: false, vertical: true)
                action()
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .bottom, spacing: 12) {
                        field().frame(idealWidth: 168)
                        action().fixedSize().padding(.bottom, 2)
                    }
                    VStack(alignment: .leading, spacing: 10) {
                        field()
                        action()
                    }
                }
                hint().font(.footnote).fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.vertical, 4)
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
                      removing: LobbyRoom.Member? = nil,
                      fields: [AdminField] = [], destructive: Bool = false, consequence: LocalizedStringKey? = nil,
                      onConfirmed: (@MainActor () -> Void)? = nil) {
        var payload = body
        payload["room"] = .text(room.id)
        let roomFields = [AdminField("房间名称", room.name), AdminField("房间编号", room.id, identifier: true)]
        change(AdminAction("room/" + path, payload, title, target: .room(room, removing: removing),
                           fields: roomFields + fields,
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
        PhoneRoomBanner(room: room, fullTitle: true) {
            Label(room.hasPassword ? "已设置密码" : "未设置密码",
                  systemImage: room.hasPassword ? "lock.fill" : "lock.open")
                .labelStyle(.titleAndIcon)
        }
        .clipShape(.rect(cornerRadius: 18))
        .listRowInsets(EdgeInsets())
        .listRowBackground(Color.clear)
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
            AdminEditLine(multiline: true) {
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
        Section {
            if members.isEmpty { Text("房间内暂无成员").foregroundStyle(ChirpTheme.secondary) }
            ForEach(members) { member in
                ChirpDestructiveButton("移出房间") {
                    edit("kick", ["entry_id": .text(member.id)], "移出房间", removing: member,
                         fields: [AdminField("昵称", member.name), AdminField("入房编号", member.id, identifier: true)],
                         destructive: true, consequence: "这会结束该成员本次通话。对方之后仍可重新加入。")
                }
                .controlSize(.small)
                .adaptiveActionRow {
                    HStack(spacing: 12) {
                        ProfileAvatar(name: member.name, account: member.account)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(verbatim: member.name).font(.headline)
                            Text(verbatim: String(member.id.prefix(12))).font(.callout.monospaced())
                                .foregroundStyle(ChirpTheme.secondary)
                        }
                    }
                }
            }
        } header: {
            Text("房间成员")
                #if os(iOS)
                .font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.accent).textCase(nil)
                #else
                .foregroundStyle(ChirpTheme.secondary)
                #endif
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
        Section {
            #if os(macOS)
            Label(room.hasPassword ? "已设置密码" : "未设置密码", systemImage: room.hasPassword ? "lock.fill" : "lock.open")
            #endif
            DisclosureGroup {
                passwordEditor
            } label: {
                #if os(macOS)
                Text(room.hasPassword ? "管理房间密码" : "设置密码").fontWeight(.medium)
                #else
                Label(room.hasPassword ? "管理房间密码" : "设置密码", systemImage: "key.fill")
                    .labelStyle(SettingsLabel(pose: .key, tint: ChirpTheme.hero))
                    .padding(.vertical, 4)
                #endif
            }
            .accessibilityIdentifier("admin-room-password-controls")
        } header: {
            #if os(macOS)
            Text("房间密码").foregroundStyle(ChirpTheme.secondary)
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

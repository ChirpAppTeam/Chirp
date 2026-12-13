import ChirpMLS
import SwiftUI

struct FriendsView: View {
    let app: ApplicationSession
    @State private var search = ""
    @State private var showCode = false
    @State private var scanning = false
    @State private var requestCamera = false

    var body: some View {
        NavigationStack {
            ChirpForm {
                if let api = app.api, let own = app.device {
                    #if os(macOS)
                    Section {
                        ViewThatFits(in: .horizontal) {
                            HStack(spacing: 12) {
                                friendsHeading
                                Spacer(minLength: 0)
                                codeButtons
                            }
                            VStack(alignment: .leading, spacing: 12) {
                                friendsHeading
                                ViewThatFits(in: .horizontal) {
                                    HStack(spacing: 10) { codeButtons }
                                    VStack(alignment: .leading, spacing: 8) { codeButtons }
                                }
                            }
                        }
                        .containerValue(\.macFormRole, .heading)
                        Text("和好友逐组核对安全码。核验后，房间里会显示你设置的设备备注。")
                            .foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
                            .containerValue(\.macFormRole, .plain)
                        if scanning {
                            scan(api)
                        } else if showCode {
                            myCode(api, own: own)
                        }
                    }
                    #endif
                    if let pairing = app.pairing, let request = pairing.request, request.room != nil {
                        Section(header: Text("当前房间待核验").foregroundStyle(ChirpTheme.secondary)) {
                            FriendProfileHint(app: app, account: request.account)
                            OngoingRoomVerification(app: app, pairing: pairing)
                        }
                    } else if let call = app.call {
                        RoomVerificationRequests(app: app, call: call)
                    } else {
                        VerificationRequests(app: app, targets: [])
                    }
                    directory(api, own: own)
                }
            }
            .navigationTitle("好友")
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: app.pairing != nil) { if app.pairing != nil { showCode = false; scanning = false } }
            #if os(iOS)
            .onChange(of: search) { if !search.isEmpty { showCode = false; scanning = false } }
            .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always),
                        prompt: "搜索好友或设备")
            #else
            .searchable(text: $search, placement: .toolbar, prompt: "搜索好友或设备")
            #endif
            .navigationDestination(for: Data.self) { fingerprint in
                FriendDeviceDetails(app: app, fingerprint: fingerprint)
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if app.busy && app.pairing == nil { ChirpProgressNotice() }
        }
    }

    #if os(macOS)
    private var friendsHeading: some View {
        MacPageHeading(title: "核验好友设备", symbol: "person.2.fill").fixedSize()
    }

    @ViewBuilder private var codeButtons: some View {
        Button {
            scanning.toggle()
            showCode = false
        } label: {
            Label(scanning ? "收起扫码" : "扫码核验", systemImage: scanning ? "chevron.up" : "qrcode.viewfinder")
        }
        .macAction(scanning ? .primary : .secondary).fixedSize()
        .disabled(!scanning && (app.busy || app.pairing != nil))
        .accessibilityAddTraits(scanning ? .isSelected : []).accessibilityIdentifier("friend-scan")
        Button {
            showCode.toggle()
            scanning = false
        } label: {
            Label(showCode ? "隐藏核验码" : "我的核验码", systemImage: showCode ? "chevron.up" : "qrcode")
        }
        .macAction(showCode ? .primary : .neutral).fixedSize()
        .accessibilityAddTraits(showCode ? .isSelected : []).accessibilityIdentifier("friend-code")
    }
    #endif

    @ViewBuilder
    private func directory(_ api: APIClient, own: LocalDevice) -> some View {
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let members = app.profiles.filter {
            $0.id != own.bundle.account && (query.isEmpty || $0.name.localizedStandardContains(query)
                || $0.id.hexString.localizedStandardContains(query))
        }.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
        let matchingAccounts = Set(members.map(\.id))
        let devices = app.trust.devices.filter {
            query.isEmpty || matchingAccounts.contains($0.device.account) || $0.label.localizedStandardContains(query)
                || $0.device.account.hexString.localizedStandardContains(query)
                || $0.device.fingerprint.hexString.localizedStandardContains(query)
        }.sorted { $0.label.localizedStandardCompare($1.label) == .orderedAscending }

        #if os(iOS)
        if query.isEmpty {
            Section {
                PhoneGridLayout { verificationTools }
                    .padding(.horizontal, 6).padding(.vertical, 10)
                    .listRowInsets(EdgeInsets())
                    .listRowSeparator(.hidden)
                    .listRowBackground(Color.clear)
                if scanning { scan(api).padding(.vertical, 6) }
                else if showCode { myCode(api, own: own) }
            } footer: {
                if !scanning && !showCode && devices.isEmpty && !members.isEmpty {
                    Text("核验后，房间里会显示你为好友设备设置的备注。")
                        .foregroundStyle(ChirpTheme.secondary)
                }
            }
        }
        #endif

        deviceSection("已核验的设备", devices.filter { !app.revoked.contains($0.id) })
        deviceSection("授权不可用的设备", devices.filter { app.revoked.contains($0.id) })

        if query.isEmpty && devices.isEmpty && members.isEmpty {
            Label("还没有核验过的设备。扫码或出示核验码，添加第一位好友。", systemImage: "person.badge.plus")
                .foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.vertical, 12)
        }

        if !members.isEmpty {
            Section {
                ForEach(members) { member in
                    let request = VerificationOptions.Request(account: member.id, invitationID: nil)
                    VerificationRow(request: request, name: member.name, context: .directory) {
                        app.verify(request)
                    }
                }
            } header: {
                VStack(alignment: .leading, spacing: 4) {
                    Text("空间成员")
                    #if os(macOS)
                    Text("昵称和头像由服务器提供。下方显示账号前 12 位，请与本人核对安全码。")
                        .font(.callout).fontWeight(.regular).textCase(nil)
                        .fixedSize(horizontal: false, vertical: true)
                    #else
                    Text("昵称下方是账号前 12 位。昵称和头像仅供参考，请与本人核对安全码。")
                        .font(.footnote).fontWeight(.regular).textCase(nil)
                        .fixedSize(horizontal: false, vertical: true)
                    #endif
                }.foregroundStyle(ChirpTheme.secondary)
            }.disabled(app.busy || app.pairing != nil)
        } else if !query.isEmpty && devices.isEmpty {
            ContentUnavailableView.search(text: query)
        }
    }

    @ViewBuilder private func deviceSection(_ title: LocalizedStringKey, _ devices: [FriendDevice]) -> some View {
        if !devices.isEmpty {
            Section(header: Text(title).foregroundStyle(ChirpTheme.secondary)) {
                ForEach(devices) { peer in
                    NavigationLink(value: peer.device.fingerprint) {
                        FriendSummary(peer: peer, unavailable: app.revoked.contains(peer.id))
                    }
                    .chirpNavigationRow()
                }
            }
        }
    }

    #if os(iOS)
    @ViewBuilder private var verificationTools: some View {
        tool(scanning ? "收起扫码" : "扫码核验", icon: "qrcode.viewfinder", selected: scanning, primary: !showCode, enabled: !app.busy) {
            showCode = false
            scanning.toggle()
            requestCamera = scanning
        }.accessibilityIdentifier("friend-scan")
        tool(showCode ? "隐藏核验码" : "出示核验码", icon: "qrcode", selected: showCode, primary: showCode) {
            scanning = false
            showCode.toggle()
        }.accessibilityIdentifier("friend-code")
    }

    private func tool(_ title: LocalizedStringKey, icon: String, selected: Bool, primary: Bool,
                      enabled: Bool = true, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 8) {
                Image(systemName: selected ? "chevron.up" : icon).accessibilityHidden(true)
                Text(title)
            }
            .frame(minHeight: 34)
        }
        .phoneAction(primary ? .primary : .secondary, expand: true)
        .disabled(!enabled)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
    #endif

    private func scan(_ api: APIClient) -> some View {
        CodeInput(purpose: .verification, requestCamera: $requestCamera) { input in
            app.run {
                let pin = try FriendCode(input, site: api.site)
                try await app.verifyFriend(.init(account: pin.account, pin: pin))
            }
        }
        .disabled(app.busy || app.pairing != nil)
        .frame(maxWidth: .infinity)
    }

    @ViewBuilder private func myCode(_ api: APIClient, own: LocalDevice) -> some View {
        if let code = try? FriendCode(own, core: api.native).string(api.site) {
            VStack(spacing: 12) {
                VerificationQR(value: code).accessibilityLabel("我的核验码")
                Text("让好友扫描此码，然后在这里接受核验邀请。")
                    .multilineTextAlignment(.center)
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
            }
            .frame(maxWidth: .infinity).padding(.vertical, 8).privacySensitive()
        } else {
            FailureText(ClientFailure(.qrGenerationFailed)).foregroundStyle(ChirpTheme.danger.foreground)
        }
    }
}

private struct RoomVerificationRequests: View {
    let app: ApplicationSession
    @ObservedObject var call: CallController

    var body: some View {
        VerificationRequests(app: app, targets: call.verificationTargets)
    }
}

extension ApplicationSession {
    func verify(_ request: VerificationOptions.Request, decline: Bool = false) {
        run { try await self.verifyFriend(request, decline: decline) }
    }
}

private struct VerificationRequests: View {
    let app: ApplicationSession
    let targets: [RoomVerification]

    var body: some View {
        let options = VerificationOptions(targets: targets, invitations: app.invitations, roomOnly: false)
        section("核验邀请", options.incoming)
        section("当前房间待核验", options.outgoing)
    }

    @ViewBuilder private func section(_ title: LocalizedStringKey, _ requests: [VerificationOptions.Request]) -> some View {
        if !requests.isEmpty {
            Section(header: Text(title).foregroundStyle(ChirpTheme.secondary)) {
                ForEach(requests, id: \.self) { request in
                    VerificationRow(request: request, name: app.profileName(request.account), decline: { app.verify(request, decline: true) }) {
                        app.verify(request)
                    }
                }
            }.disabled(app.busy)
        }
    }
}

struct VerificationRow: View {
    enum Context { case friends, directory, room }
    let request: VerificationOptions.Request
    let name: String?
    private var account: Data { request.account }
    private var actionTitle: LocalizedStringKey { request.invitationID == nil ? "发起核验" : "接受邀请" }
    var context: Context = .friends
    var detail: LocalizedMessage?
    var decline: (() -> Void)? = nil
    let action: () -> Void
    #if os(iOS)
    @Environment(\.dynamicTypeSize) private var typeSize
    #endif

    var body: some View {
        #if os(iOS)
        let stacked = typeSize >= .xxLarge || context != .directory
        let layout = stacked ? AnyLayout(VStackLayout(alignment: .leading, spacing: 10))
                             : AnyLayout(HStackLayout(spacing: 8))
        layout {
            profile.frame(maxWidth: .infinity, alignment: .leading)
            button
                .fixedSize(horizontal: !stacked, vertical: true)
        }
        .padding(.vertical, 6).privacySensitive()
        .accessibilityElement(children: .contain)
        #else
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                profile
                Spacer(minLength: 0)
                button.fixedSize()
            }
            VStack(alignment: .leading, spacing: 10) {
                profile
                button
            }
        }
        .padding(.vertical, 4)
        .privacySensitive()
        .accessibilityElement(children: .contain)
        #endif
    }

    private var profile: some View {
        HStack(spacing: 12) {
            if let name, context != .room {
                ProfileAvatar(name: name, account: account, size: 40)
            } else {
                IdentityAvatar(identity: .pending(account: account, needsVerification: true))
            }
            profileText
        }
    }

    private var profileText: some View {
        VStack(alignment: .leading, spacing: 4) {
            if let name {
                Text(verbatim: name).font(.headline).lineLimit(2)
                    .messageAccessibilityLabel("服务器昵称 \(name)（仅供参考）")
                if context == .friends {
                    Text("服务器昵称和头像仅供参考").font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
            }
            if let pin = request.pin {
                MessageText("设备指纹 \(String(pin.fingerprint.hexString.prefix(12)))").font(.caption.monospaced())
            }
            if let id = request.invitationID {
                MessageText("邀请编号 \(String(id.hexString.prefix(12)))").font(.caption.monospaced())
            }
            if let detail { MessageText(detail).font(.callout).fixedSize(horizontal: false, vertical: true) }
            let prefix = String(account.hexString.prefix(12))
            #if os(iOS)
            if context == .directory {
                PhoneIdentifierPrefix(value: prefix).font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                    .messageAccessibilityLabel("账号 \(prefix)")
            } else {
                PhoneAccountPrefix(value: prefix).font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
            }
            #else
            MessageText("账号 \(prefix)").font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
            #endif
        }
    }

    @ViewBuilder private var button: some View {
        let button = Button(actionTitle, action: action)
            .accessibilityHint(Text(verbatim: name ?? account.hexString))
            .accessibilityIdentifier(request.invitationID == nil ? "invite-verification" : "accept-verification")
            .controlSize(.large)
        VStack(spacing: 8) {
            #if os(macOS)
            if context == .directory { button.macAction(.secondary, compact: true) }
            else { button.chirpPrimaryAction() }
            #else
            if context == .room { button.chirpPrimaryAction() }
            else {
                button.phoneAction(context == .friends ? .primary : .secondary, expand: context == .friends)
            }
            #endif
            if request.invitationID != nil, let decline {
                Button("拒绝邀请", action: decline)
                    .accessibilityIdentifier("decline-verification")
                    .accessibilityHint(Text(verbatim: name ?? account.hexString))
                    #if os(iOS)
                    .phoneAction(.quietDanger, expand: true)
                    #else
                    .chirpBorderedButtons()
                    #endif
            }
        }
    }
}

private struct FriendSummary: View {
    let peer: FriendDevice
    let unavailable: Bool

    var body: some View {
        HStack(spacing: 12) {
            IdentityAvatar(identity: .friend(label: peer.label, fingerprint: peer.device.fingerprint, account: peer.device.account))
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: peer.label).font(.headline)
                #if os(iOS)
                ViewThatFits(in: .horizontal) {
                    MessageText("设备指纹 \(peer.device.shortFingerprint)").fixedSize()
                    VStack(alignment: .leading, spacing: 3) {
                        Text("设备指纹")
                        PhoneIdentifierPrefix(value: peer.device.shortFingerprint)
                    }
                }
                .font(.footnote.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #else
                MessageText("设备指纹 \(peer.device.shortFingerprint)").font(.callout.monospaced()).foregroundStyle(ChirpTheme.secondary)
                #endif
                if unavailable {
                    Label("此设备的当前授权不可用", systemImage: "exclamationmark.shield")
                        .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                }
            }
        }
        .padding(.vertical, 4)
        .privacySensitive()
    }
}

private struct FriendDeviceDetails: View {
    let app: ApplicationSession
    let fingerprint: Data
    @Environment(\.dismiss) private var dismiss
    @State private var editing: FriendDevice?
    @State private var draft = ""
    @State private var confirmingRemoval = false

    @ViewBuilder private func editActions(peer: FriendDevice, label: String?) -> some View {
        Button("保存备注") {
            guard let label else { return }
            app.run {
                try await app.rename(peer, to: label)
                editing = nil
            }
        }
        #if os(iOS)
        .phoneAction(.primary, expand: true)
        #else
        .chirpPrimaryAction().controlSize(.large)
        #endif
        .disabled(label == nil || label == peer.label)
        Button("取消", role: .cancel) { editing = nil }
            #if os(iOS)
            .phoneAction(.neutral, expand: true)
            #endif
    }

    private var peer: FriendDevice? {
        app.trust.devices.first { $0.device.fingerprint == fingerprint }
    }

    var body: some View {
        ChirpForm {
            if let peer {
                Section {
                    FriendSummary(peer: peer, unavailable: app.revoked.contains(peer.id))
                    if editing == peer {
                        FriendLabelField(text: $draft, focusOnAppear: true)
                        Text("请根据核验时确认的身份填写备注。如果不确定，请重新核验。")
                            .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        let label = FriendDevice.normalizedLabel(draft)
                        #if os(macOS)
                        HStack(spacing: 12) { editActions(peer: peer, label: label) }.chirpBorderedButtons()
                        #else
                        PhoneGridLayout { editActions(peer: peer, label: label) }
                            .padding(.vertical, 4)
                        #endif
                    } else {
                        Button { draft = peer.label; editing = peer } label: {
                            Label("编辑备注", systemImage: "pencil")
                        }
                        #if os(macOS)
                        .macSecondaryAction()
                        #endif
                    }
                }
                #if os(macOS)
                Section {
                    MacReferenceValue(title: "完整指纹", value: fingerprint.hexString)
                    FriendProfileHint(app: app, account: peer.device.account).foregroundStyle(ChirpTheme.secondary)
                }
                #else
                Section {
                    PhoneReferenceValue(title: "完整指纹", value: fingerprint.hexString)
                    FriendProfileHint(app: app, account: peer.device.account).foregroundStyle(ChirpTheme.secondary)
                }
                #endif
                Section {
                    ChirpDestructiveButton("移除信任") { confirmingRemoval = true }
                        #if os(macOS)
                        .containerValue(\.macFormRole, .plain)
                        #endif
                        .chirpConfirmation("移除此设备的信任？", isPresented: $confirmingRemoval) {
                            Button("移除信任", role: .destructive) {
                                app.run { try await app.forget(peer.device) }
                            }
                            Button("取消", role: .cancel) {}
                        } message: {
                            Text("将从你的所有设备移除对「\(peer.label)」（指纹 \(peer.device.shortFingerprint)）的信任。再次信任时需要重新核验。")
                        }
                }
            }
        }
        .navigationTitle("好友设备")
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .privacySensitive()
        .disabled(app.busy)
        .onChange(of: peer, initial: true) { _, current in
            if current == nil { dismiss() }
            if editing != current { editing = nil }
        }
    }
}

extension ApplicationSession {
    func profileName(_ account: Data) -> String? {
        profiles.first(where: { $0.id == account })?.name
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

    var body: some View {
        let invalid = !text.isEmpty && FriendDevice.normalizedLabel(text) == nil
        VStack(alignment: .leading, spacing: 6) {
            Text("设备备注").font(.subheadline.weight(.medium))
            TextField("设备备注", text: $text, prompt: Text("例如，小林的手机").foregroundColor(ChirpTheme.muted))
                .focused($focused)
                .autocorrectionDisabled().privacySensitive()
                .submitLabel(.done)
                .accessibilityLabel("设备备注")
                .accessibilityIdentifier("friend-device-label")
                .onAppear { if focusOnAppear { focused = true } }
                .chirpInput(isFocused: focused, invalid: invalid) { focused = true }
            if invalid {
                Text("请输入单行备注，最多 64 个 UTF-8 字节。").font(.footnote).foregroundStyle(ChirpTheme.danger.foreground)
            }
        }
    }
}

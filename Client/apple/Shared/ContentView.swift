import SwiftUI

struct ContentView: View {
    @Bindable var app: ApplicationSession
    @Environment(\.scenePhase) private var phase
    #if os(macOS)
    @ObservedObject var audio: CallAudioController
    #else
    @StateObject private var audio = CallAudioController(hardware: LiveKitAudioHardware())
    #endif
    private var monitorLoginTime: Bool {
        phase == .active && (!app.signedIn || app.pairing?.isDevicePairing == true)
    }
    #if os(iOS)
    // Retain navigation across a validated recovery, never across sign-out.
    @State private var selection = PhoneDestination.rooms
    @State private var roomPath: [String] = []
    @State private var search = ""
    #endif

    var body: some View {
        Group {
            #if os(iOS)
            ZStack {
                if app.signedIn {
                    SignedInView(app: app, audio: audio, search: $search, selection: $selection, roomPath: $roomPath)
                        .allowsHitTesting(!app.checkingOnWake)
                        .accessibilityHidden(app.checkingOnWake)
                } else if !app.reconnecting && !app.resumingLaunch {
                    LoginView(app: app).sessionNotice(app)
                }
                if app.checkingOnWake || app.reconnecting || app.resumingLaunch {
                    PhoneWelcomeView { app.signInManually() }
                }
            }
            .onChange(of: app.signedIn || app.reconnecting) { _, hasSession in
                if !hasSession { selection = .rooms; roomPath = []; search = "" }
            }
            #else
            if app.signedIn {
                SignedInView(app: app, audio: audio)
            } else {
                LoginView(app: app)
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 720, minHeight: 500)
        .macWindowSurface()
        .accountDeletionFeedback(app)
        #endif
        .environment(app)
        .background(ChirpTheme.canvas)
        .alert("核验邀请", isPresented: Binding(get: { app.busyInvitation != nil }, set: {
            if !$0 { app.busyInvitation = nil }
        }), presenting: app.busyInvitation) { conflict in
            if let existing = conflict.continuation {
                Button("接受邀请") { app.verify(existing) }
            } else {
                Button("重新邀请") { app.verify(conflict.original) }
            }
            Button("返回", role: .cancel) {}
        } message: { conflict in
            if let existing = conflict.continuation, let id = existing.invitationID {
                let pin = existing.pin
                Text("对方也发来了邀请。接受后，请通过独立渠道核对三组安全码。\n设备指纹 \(String(pin.fingerprint.hexString.prefix(12)))\n邀请编号 \(String(id.hexString.prefix(12)))")
            } else if conflict.matches.isEmpty {
                Text("对方正忙，没有找到匹配的邀请。请稍后重试。")
            } else {
                Text("有多份匹配的邀请。请返回核对邀请编号，或稍后重试。")
            }
        }
        .sheet(isPresented: Binding(get: { app.showingPairing }, set: {
            if !$0 && !app.pairingCollapsed { app.stopPairing() }
        })) {
            if let pairing = app.pairing { SASVerificationView(app: app, pairing: pairing).chirpSheet() }
        }
        .task {
            ClientLog.shared.startRetention()
        }
        .task(id: phase) {
            if phase == .active { app.resumeOnLaunch() }
        }
        .task(id: monitorLoginTime) {
            if monitorLoginTime { await app.networkClock.monitor() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AttachmentCache.didClear)) { _ in
            app.call?.attachments.cacheWasCleared()
        }
        #if os(iOS)
        // A socket can fail during the switch animation, several seconds
        // before SwiftUI renders a background scene.
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            app.becameInactive()
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
            app.enteredBackground()
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
            ClientLog.shared.maintain()
            app.checkOnWake()
        }
        #else
        .onChange(of: phase) { _, p in
            if p == .active {
                ClientLog.shared.maintain()
                app.checkOnWake()
            }
        }
        #endif
        .onOpenURL { url in
            // Only the disconnected link form may accept a URL. Never discard an in-progress
            // registration, recovery or connected identity in response to an external link.
            guard (try? ServerConnection(invite: url.absoluteString)) != nil, !app.signedIn,
                  !app.reconnecting, app.pairing == nil, app.draft == nil else { return }
            if app.resumingLaunch { app.signInManually() }
            guard app.api == nil, !app.busy else { return }
            app.failure = nil
            app.invite = url.absoluteString
        }
    }
}

#if os(iOS)
private enum PhoneDestination: Hashable { case rooms, friends, account, admin }

/// Static artwork shared by launch and the app switcher. No session, timers
/// or sign-in controls are attached to the privacy cover.
struct PhoneWelcomeArtwork: View {
    let locked: Bool

    var body: some View {
        VStack(spacing: 16) {
            Image(.chirpWelcomeMark)
                .resizable().interpolation(.high).scaledToFit()
                .frame(width: 76, height: 76)
                .background(ChirpTheme.markBackground)
                .clipShape(.rect(cornerRadius: 22))
                .overlay(alignment: .bottomTrailing) {
                    if locked {
                        Image(systemName: "lock.fill")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(ChirpTheme.onAccent)
                            .frame(width: 30, height: 30)
                            .background(ChirpTheme.accent.gradient, in: .circle)
                            .padding(3)
                            .background(ChirpTheme.canvas, in: .circle)
                            .offset(x: 7, y: 6)
                    }
                }
                .accessibilityHidden(true)
            Text("Chirp")
                .font(.system(size: 36, weight: .bold, design: .rounded))
                .tracking(-1)
                .foregroundStyle(ChirpTheme.ink)
                .accessibilityLabel("正在打开 Chirp")
                .accessibilityIdentifier("phone-welcome")
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background {
            LinearGradient(colors: [ChirpTheme.hero, ChirpTheme.canvas, ChirpTheme.canvas],
                           startPoint: .topLeading, endPoint: .bottomTrailing)
                .ignoresSafeArea()
        }
        .accessibilityHidden(locked)
    }
}

struct PhoneWelcomeView: View {
    let signInManually: () -> Void
    @Environment(\.scenePhase) private var phase
    @State private var showOptions = false

    var body: some View {
        PhoneWelcomeArtwork(locked: false)
            .overlay(alignment: .bottom) {
                if showOptions && phase == .active {
                    VStack(spacing: 18) {
                        ProgressView().tint(ChirpTheme.accent).accessibilityHidden(true)
                        Button("手动登录", action: signInManually)
                            .buttonStyle(.glass)
                            .controlSize(.large)
                            .accessibilityIdentifier("manual-sign-in")
                    }.padding(.bottom, 20)
                }
            }
            .task(id: phase) {
                // Count only time the user spends looking at the welcome screen.
                showOptions = false
                guard phase == .active else { return }
                do { try await Task.sleep(for: .seconds(2)) } catch { return }
                showOptions = true
            }
    }
}

#Preview("Welcome") { PhoneWelcomeView {} }
#Preview("App switcher") { PhoneWelcomeArtwork(locked: true) }
#Preview("App switcher · Dark") { PhoneWelcomeArtwork(locked: true).preferredColorScheme(.dark) }
#endif

#if os(iOS)
// Keep feedback inside the selected tab so it never covers the tab bar or the call shortcut.
extension View {
    func sessionNotice(_ app: ApplicationSession, visible: Bool = true) -> some View {
        safeAreaInset(edge: .top, spacing: 0) {
            if visible, let deadline = app.maintenance?.deadline {
                MaintenanceNotice(deadline: deadline)
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if visible, let failure = app.bannerFailure, !app.showingPairing {
                PhoneFailureTray(failure: failure) { app.failure = nil }
            }
        }
    }
}
#else
struct MacSessionNotices: View {
    let app: ApplicationSession

    var body: some View {
        let deadline = app.maintenance?.deadline
        let failure = app.showingPairing ? nil : app.bannerFailure
        if deadline != nil || failure != nil {
            let messages = VStack(spacing: 8) {
                if let deadline { MaintenanceNotice(deadline: deadline) }
                if let failure { ChirpFailureNotice(failure) { app.failure = nil } }
            }
            if app.signedIn {
                MacInlineNotice { messages }
            } else {
                messages
            }
        }
    }
}
#endif

struct MaintenanceNotice: View {
    let deadline: Date
    #if os(iOS)
    @Environment(\.verticalSizeClass) private var heightClass
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var showingDetails = false
    #endif

    var body: some View {
        #if os(iOS)
        if heightClass == .compact || typeSize.isAccessibilitySize {
            Button { showingDetails = true } label: {
                Label("维护进行中", systemImage: "wrench.and.screwdriver")
                    .font(.callout.weight(.semibold))
                    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    .frame(maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.plain)
            .foregroundStyle(ChirpTheme.warning.foreground)
            .background(ChirpTheme.warning.background)
            .accessibilityHint("查看维护时间和受限操作")
            .accessibilityIdentifier("maintenance-notice")
            .alert("维护进行中", isPresented: $showingDetails) {
                Button("完成") {}
            } message: {
                if Date.now < deadline {
                    Text("维护中，暂停新入房和发送新附件。计划结束时间 \(deadline, format: .dateTime.month().day().hour().minute())")
                } else {
                    Text("维护中，暂停新入房和发送新附件。已到计划结束时间，等待管理员结束维护。")
                }
            }
        } else { details }
        #else
        details
        #endif
    }

    private var details: some View {
        TimelineView(.periodic(from: .now, by: 30)) { context in
            VStack(alignment: .leading, spacing: 3) {
                Label("维护中，暂停新入房和发送新附件。", systemImage: "wrench.and.screwdriver")
                    .fontWeight(.semibold)
                if context.date < deadline {
                    Text("计划结束时间 \(deadline, format: .dateTime.month().day().hour().minute())")
                } else {
                    Text("已到计划结束时间，等待管理员结束维护。")
                }
            }
            .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
            .padding(.horizontal, 16).padding(.vertical, 6)
            .frame(maxWidth: .infinity, alignment: .leading)
            #if os(macOS)
            .chirpNotice(ChirpTheme.warning)
            #else
            .background(ChirpTheme.warning.background)
            #endif
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("maintenance-notice")
        }
    }
}

private struct RoomSwitchConfirmation: ViewModifier {
    @Environment(\.locale) private var locale
    @Binding var request: RoomSwitchRequest?
    let confirm: (RoomSwitchRequest) -> Void

    func body(content: Content) -> some View {
        content.alert("切换房间？", isPresented: Binding(get: { request != nil }, set: { if !$0 { request = nil } }),
                      presenting: request) { choice in
            Button("离开并申请加入", role: .destructive) { confirm(choice) }
            Button("取消", role: .cancel) {}
        } message: { choice in
            Text(verbatim: choice.confirmationMessage.localized(in: locale))
        }
    }
}

private struct SignedInView: View {
    let app: ApplicationSession
    let audio: CallAudioController
    #if os(macOS)
    @State private var lockedRoom: LobbyRoom?
    @Environment(MacWindowNavigation.self) private var navigation
    #endif
    @State private var passwordFailure: ClientFailure?
    @State private var roomSwitch = RoomSwitchPreview()
    #if os(iOS)
    @Binding var search: String
    @Binding var selection: PhoneDestination
    @Binding var roomPath: [String]
    private var matches: [LobbyRoom] { LobbyRoom.matching(search, in: app.rooms) }
    #endif

    private var activeID: String? { app.call?.chat.admission?.roomID }
    private var callID: String? { app.call?.entry.screen == .call ? activeID : nil }
    private var returnRoomID: String? { activeID ?? app.roomJoin?.roomID }
    private var activeTitle: String { app.rooms.first { $0.id == returnRoomID }?.name ?? app.api?.site.authority ?? "Chirp" }

    var body: some View {
        workspace
            #if os(macOS)
            .modifier(RoomSwitchConfirmation(request: switchBinding(inPasswordSheet: false), confirm: confirmSwitch))
            .sheet(item: $lockedRoom, onDismiss: abandonSwitchPreview) { room in
                if let current = app.rooms.first(where: { $0.id == room.id && $0.passwordRequired }) {
                    RoomPasswordView(room: current, busy: app.busy, canSwitch: callID != nil,
                                     maintenance: app.maintenance?.active == true, failure: $passwordFailure,
                                     progress: progress(for: room.id)) {
                        requestJoin(current, password: $0)
                    }
                    .modifier(RoomSwitchConfirmation(request: switchBinding(inPasswordSheet: true), confirm: confirmSwitch))
                    .chirpSheet()
                }
            }
            .onChange(of: app.call?.chat.admission, initial: true) { _, admission in
                let id = admission?.roomID
                roomSwitch.cancel()
                if id != nil || lockedRoom?.id != app.roomJoin?.roomID { lockedRoom = nil }
                if id != nil { returnToCall() }
                else { selectAvailableRoom() }
            }
            .onChange(of: app.rooms) {
                if let room = lockedRoom, !app.rooms.contains(where: { $0.id == room.id && $0.passwordRequired }) {
                    lockedRoom = nil
                }
            }
            .onChange(of: navigation.pending, initial: true) { _, requested in
                guard let requested else { return }
                navigation.pending = nil
                if case .room(let id) = requested, id != returnRoomID { return }
                selection = requested
            }
            .onChange(of: selection) {
                // The sidebar's Join action selects its target and starts
                // the read-only check during the very same update.
                if let request = roomSwitch.checking ?? roomSwitch.confirmation,
                   selection == .room(request.target.id) { return }
                abandonSwitchPreview()
            }
            #else
            .modifier(RoomSwitchConfirmation(request: $roomSwitch.confirmation, confirm: confirmSwitch))
            .onChange(of: app.call?.chat.admission, initial: true) { _, admission in
                let id = admission?.roomID
                roomSwitch.cancel()
                if id != nil { returnToCall() }
            }
            .onChange(of: callID) { previous, id in
                if id == nil && roomPath.last == previous { roomPath = [] }
            }
            .onChange(of: app.rooms, initial: true) {
                if let id = roomPath.last, id != activeID, !app.rooms.contains(where: { $0.id == id }) {
                    roomPath = []
                }
            }
            .onChange(of: roomPath) { passwordFailure = nil; abandonSwitchPreview() }
            .onChange(of: selection) { abandonSwitchPreview() }
            .onChange(of: app.isAdmin, initial: true) {
                if !app.isAdmin && selection == .admin { selection = .rooms }
            }
            #endif
            .onChange(of: app.maintenance?.active) { if app.maintenance?.active == true { abandonSwitchPreview() } }
            .onChange(of: app.rooms) {
                guard let request = roomSwitch.checking ?? roomSwitch.confirmation else { return }
                do {
                    try request.validate(current: app.call?.chat.admission,
                                         destination: app.rooms.first { $0.id == request.target.id },
                                         maintenance: app.maintenance?.active == true)
                } catch { roomSwitch.cancel() }
            }
            .onChange(of: app.busy) { if app.busy { roomSwitch.cancel() } }
            .onChange(of: app.showingPairing) { if app.showingPairing { abandonSwitchPreview() } }
            .onDisappear { abandonSwitchPreview() }
    }

    private func abandonSwitchPreview() {
        roomSwitch.cancel()
        // The user may also leave the page during the final password/capacity
        // check. Once the old place is released, normal join navigation applies.
        if let activeID, let attempt = app.roomJoin, activeID != attempt.roomID { app.cancelJoin(attempt) }
    }

    private func progress(for id: String) -> RoomJoinControls? {
        if roomSwitch.checking?.target.id == id {
            return RoomJoinControls(call: nil, cancelling: false, checkingTarget: true, cancel: roomSwitch.cancel)
        }
        if let attempt = app.roomJoin, attempt.roomID == id, let activeID, activeID != id {
            return RoomJoinControls(call: nil, cancelling: app.cancellingJoin, checkingTarget: true) { app.cancelJoin(attempt) }
        }
        guard id == returnRoomID, callID == nil else { return nil }
        let call = app.call, attempt = app.roomJoin
        return RoomJoinControls(call: call, cancelling: app.cancellingJoin) {
            if let call { call.leave() }
            else if let attempt { app.cancelJoin(attempt) }
        }
    }

    @ViewBuilder private func roomDestination(_ id: String) -> some View {
        if id == callID, let call = app.call {
            #if os(macOS)
            RoomStageView(call: call, title: activeTitle, app: app, sidebarHidden: columns == .detailOnly)
                .id(ObjectIdentifier(call))
            #else
            RoomStageView(call: call, title: activeTitle, app: app).id(ObjectIdentifier(call))
                .environment(\.phoneChatVisible, selection == .rooms && showingCall && !app.showingPairing)
            #endif
        } else if let room = app.rooms.first(where: { $0.id == id }) {
            let elsewhere = returnRoomID != nil && returnRoomID != id
            #if os(macOS)
            RoomOverview(room: room, progress: progress(for: id), inAnotherRoom: elsewhere, canSwitch: elsewhere && callID != nil,
                         maintenance: app.maintenance?.active == true, busy: app.busy,
                         join: { requestJoin(room) })
                .id(id).navigationTitle("语音房间")
            #else
            PhoneRoomPreview(room: room, progress: progress(for: id), inAnotherRoom: elsewhere, canSwitch: elsewhere && callID != nil,
                             maintenance: app.maintenance?.active == true,
                             busy: app.busy, failure: $passwordFailure) { requestJoin(room, password: $0) }.id(id)
            #endif
        } else if let progress = progress(for: id) {
            progress.padding()
        }
    }

    @ViewBuilder private var administration: some View {
        if app.isAdmin, let api = app.api {
            #if os(iOS)
            NativeAdminView(api: api, app: app, showsNotices: selection == .admin)
            #else
            NativeAdminView(api: api, app: app)
            #endif
        }
    }

    #if os(macOS)
    private func switchBinding(inPasswordSheet: Bool) -> Binding<RoomSwitchRequest?> {
        Binding(get: { (lockedRoom != nil) == inPasswordSheet ? roomSwitch.confirmation : nil }, set: { value in
            if (lockedRoom != nil) == inPasswordSheet { roomSwitch.confirmation = value }
        })
    }

    private func quickJoin(_ room: LobbyRoom) {
        if room.id == returnRoomID { returnToCall(); return }
        guard lockedRoom == nil, roomSwitch.confirmation == nil, !app.busy,
              app.call == nil || app.call?.canSwitchRooms == true,
              app.rooms.first(where: { $0.id == room.id }) == room else { return }
        if let pending = roomSwitch.checking {
            guard pending.target.id != room.id else { return }
            roomSwitch.cancel()
        }
        selection = .room(room.id)
        requestJoin(room)
    }

    private func requestJoin(_ room: LobbyRoom) {
        guard !app.busy, app.maintenance?.active != true, room.canRequestPlace else { return }
        if room.passwordRequired {
            passwordFailure = nil
            lockedRoom = room
        } else {
            requestJoin(room, password: "")
        }
    }

    #endif

    private func requestJoin(_ room: LobbyRoom, password: String) {
        guard !app.busy, app.maintenance?.active != true, room.canRequestPlace else { return }
        guard let call = app.call else { join(room, password: password); return }
        guard call.entry.screen == .call, let source = call.chat.admission else { return }
        let request = RoomSwitchRequest(source: source, target: room, password: password)
        passwordFailure = nil
        roomSwitch.start(request) {
            try await app.preflightSwitch(request)
        } failed: { error in
            do { try reportJoinError(error, room: room) }
            catch { app.failure = .capture(error) }
        }
    }

    private func confirmSwitch(_ request: RoomSwitchRequest) {
        join(request.target, password: request.password, replacing: request)
    }

    private func join(_ room: LobbyRoom, password: String, replacing request: RoomSwitchRequest? = nil) {
        guard !app.busy else { return }
        passwordFailure = nil
        app.run(joiningRoom: room.id) {
            do {
                try await audio.prepareForCall()
                try Task.checkCancellation()
                try await app.join(room, password: password, replacing: request?.source) {
                    let media = LiveKitCallMedia(preset: .load())
                    let controller = CallController(media: media, audio: audio)
                    media.event = { [weak controller] event in controller?.event(event) }
                    return controller
                }
            } catch { try reportJoinError(error, room: room) }
        }
    }

    private func reportJoinError(_ error: Error, room: LobbyRoom) throws {
        if Task.isCancelled && error is CancellationError { return }
        #if os(macOS)
        guard lockedRoom?.id == room.id else { throw error }
        #else
        guard room.passwordRequired, roomPath.last == room.id, selection == .rooms else { throw error }
        #endif
        passwordFailure = .capture(error)
    }

    #if os(macOS)
    private typealias Destination = MacDestination
    @State private var selection: Destination?
    @State private var columns: NavigationSplitViewVisibility = .automatic

    private var shortcutPlacement: MacCallShortcutPlacement {
        .init(roomID: returnRoomID, selection: selection, columns: columns)
    }

    private func returnToCall() {
        guard let returnRoomID else { return }
        selection = .room(returnRoomID)
    }

    private func selectAvailableRoom() {
        if let selection {
            guard case .room(let id) = selection, id != activeID, !app.rooms.contains(where: { $0.id == id }) else { return }
        }
        let preferred = activeID ?? app.rooms.first(where: \.isDefault)?.id ?? app.rooms.first?.id
        selection = preferred.map(Destination.room)
    }

    private var sidebar: some View {
        VStack(spacing: 0) {
            ChirpWordmark(server: app.api?.site.authority)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 20).padding(.top, 14).padding(.bottom, 10)
            List(selection: $selection) {
                Section {
                    Label("好友", systemImage: "person.2")
                        .font(.body.weight(.medium)).padding(.vertical, 6)
                        .help("好友")
                        .macSidebarItem(.friends, selection: selection)
                        .accessibilityIdentifier("main-friends")
                    if app.isAdmin {
                        Label("空间管理", systemImage: "slider.horizontal.3")
                            .font(.body.weight(.medium)).padding(.vertical, 6)
                            .badge(app.certificateReminder == nil ? 0 : 1)
                            .macSidebarItem(.admin, selection: selection)
                    }
                }
                Section(header: Text("语音房间").font(.callout.weight(.semibold)).foregroundStyle(ChirpTheme.secondary)) {
                    ForEach(app.rooms) { room in
                        Group {
                            if callID == room.id, let call = app.call {
                                ActiveRoomSidebarRow(room: room, call: call)
                            } else {
                                RoomSidebarRow(room: room, active: false)
                            }
                        }
                        .macSidebarItem(.room(room.id), selection: selection)
                        .simultaneousGesture(TapGesture(count: 2).onEnded { quickJoin(room) })
                        .contextMenu {
                            if room.id == returnRoomID {
                                Button("返回房间", action: returnToCall)
                            } else {
                                Button("加入房间") { quickJoin(room) }
                                    .disabled(app.busy || !room.canRequestPlace || app.maintenance?.active == true ||
                                              (app.call != nil && app.call?.canSwitchRooms != true))
                            }
                        }
                    }
                    if app.rooms.isEmpty {
                        Text("暂无房间").foregroundStyle(ChirpTheme.secondary)
                    }
                }
            }
            .listStyle(.sidebar)
            .labelStyle(MacSidebarLabel())
            Divider().padding(.horizontal, 18)
            VStack(spacing: 10) {
                if shortcutPlacement == .sidebar { callShortcut }
                profileButton
            }
            .padding(10)
        }
        // Cap restored divider positions too. macOS prefers the saved width over the ideal.
        .navigationSplitViewColumnWidth(min: 194, ideal: 226, max: 226)
    }

    private var workspace: some View {
        NavigationSplitView(columnVisibility: $columns) {
            sidebar
        } detail: {
            let inRoom = callID.map { selection == .room($0) } ?? false
            VStack(spacing: 0) {
                if !inRoom { MacSessionNotices(app: app) }
                detail.frame(maxWidth: .infinity, maxHeight: .infinity).clipped()
                // Reserve space outside nested navigation stacks when the sidebar is hidden.
                if shortcutPlacement == .detail {
                    Divider()
                    callShortcut.frame(maxWidth: 360).padding(12)
                }
            }
            // The active room owns its cover and places notices below it.
            .ignoresSafeArea(.container, edges: inRoom ? .top : [])
            .background(ChirpTheme.canvas.ignoresSafeArea())
        }
        .navigationSplitViewStyle(.balanced)
        .focusedSceneValue(\.chirpDestination, $selection)
        .focusedSceneValue(\.chirpReturnRoomID, shortcutPlacement == .hidden ? nil : returnRoomID)
        .onChange(of: app.rooms.map(\.id), initial: true) { selectAvailableRoom() }
        .onChange(of: app.isAdmin) { _, allowed in
            if !allowed && selection == .admin { selection = nil; selectAvailableRoom() }
        }
    }

    @ViewBuilder private var callShortcut: some View {
        if let call = app.call, activeID != nil {
            ReturnToCall(call: call, app: app, title: activeTitle, action: returnToCall)
        } else if app.roomJoin != nil {
            MacCallReturnButton(title: activeTitle, status: .connecting(RoomJoinControls.negotiatingTitle), joining: true, action: returnToCall)
        }
    }

    private var profileButton: some View {
        Button { selection = .account } label: {
            HStack(spacing: 10) {
                ProfileAvatar(name: app.name, account: app.device?.bundle.account)
                VStack(alignment: .leading, spacing: 3) {
                    Text(verbatim: app.name).font(.headline)
                    ViewThatFits(in: .horizontal) {
                        Text("账号与设置")
                        Text("设置")
                    }
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
                .lineLimit(1)
                Spacer(minLength: 0)
                Image(systemName: "gearshape").foregroundStyle(selection == .account ? ChirpTheme.selectedForeground : ChirpTheme.icon)
            }
            .padding(10).frame(maxWidth: .infinity)
            .foregroundStyle(selection == .account ? ChirpTheme.selectedForeground : ChirpTheme.ink)
        }
        .buttonStyle(MacCardButtonStyle(surface: .navigation(selected: selection == .account)))
        .help("账号与设置")
        .accessibilityLabel("账号与设置")
        .accessibilityValue(Text(verbatim: app.name))
        .accessibilityAddTraits(selection == .account ? .isSelected : [])
        .accessibilityIdentifier("client-settings")
        .privacySensitive()
    }

    @ViewBuilder private var detail: some View {
        switch selection {
        case .friends: FriendsView(app: app) { selection = nil; selectAvailableRoom() }
        case .account: AccountView(app: app, audio: audio)
        case .admin: administration
        case .room(let id): roomDestination(id)
        case nil: emptyDirectory
        }
    }
    #else
    private var showingCall: Bool { returnRoomID != nil && roomPath.last == returnRoomID }

    private func returnToCall() {
        guard let returnRoomID else { return }
        selection = .rooms
        roomPath = [returnRoomID]
    }

    private var workspace: some View {
        TabView(selection: $selection) {
            Tab("房间", systemImage: "waveform", value: .rooms) {
                NavigationStack(path: $roomPath) {
                    directory
                        .navigationTitle("房间").navigationBarTitleDisplayMode(.inline)
                        .navigationSubtitle(Text(verbatim: app.api?.site.authority ?? ""))
                        .navigationDestination(for: String.self, destination: roomDestination)
                }
                .sessionNotice(app, visible: selection == .rooms)
            }.badge(app.activeInvitations.count)
            Tab("好友", systemImage: "person.2", value: .friends) {
                FriendsView(app: app) {
                    selection = .rooms
                    roomPath = returnRoomID.map { [$0] } ?? []
                }.sessionNotice(app, visible: selection == .friends)
            }
            Tab("我的", systemImage: "person.crop.circle", value: .account) {
                AccountView(app: app, audio: audio).sessionNotice(app, visible: selection == .account)
            }
            if app.isAdmin {
                Tab("管理标签", systemImage: "slider.horizontal.3", value: .admin) {
                    administration
                }
                    .badge(app.certificateReminder == nil ? 0 : 1)
            }
        }
        .tint(ChirpTheme.accent)
        .tabViewBottomAccessory(isEnabled: returnRoomID != nil && (selection != .rooms || !showingCall)) {
            if let call = app.call {
                ReturnToCall(call: call, app: app, title: activeTitle, action: returnToCall)
            } else if app.roomJoin != nil {
                Button(action: returnToCall) {
                    Label("返回入房进度", systemImage: "arrow.uturn.backward")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity, minHeight: 44).contentShape(.capsule)
                }
            }
        }
        .environment(\.phoneActiveCall, app.call)
    }

    private var directory: some View {
        PhoneRoomDirectory(rooms: matches, activeID: callID, search: search)
            .overlay {
                if matches.isEmpty {
                    PhoneRoomEmptyState(search: $search, hasRooms: !app.rooms.isEmpty,
                                        isAdmin: app.isAdmin) { selection = .admin }
                }
            }
    }
    #endif

    #if os(macOS)
    @ViewBuilder private var emptyDirectory: some View {
        if app.rooms.isEmpty {
            ContentUnavailableView {
                VStack { GullArtwork(pose: .friends); Text("暂无房间").font(.title3.bold()) }
            } description: {
                if app.isAdmin {
                    Text("在「空间管理」中创建第一个房间，邀请朋友加入通话。")
                } else { Text("管理员创建房间后，房间会自动显示在这里。") }
            } actions: {
                if app.isAdmin { Button("空间管理") { selection = .admin }.chirpPrimaryAction() }
            }
        } else {
            ContentUnavailableView("选择房间", systemImage: "waveform")
        }
    }
    #endif
}

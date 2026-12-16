#if os(macOS) && !SWIFT_PACKAGE
import AppKit
import let Carbon.HIToolbox.kVK_ANSI_KeypadEnter
import let Carbon.HIToolbox.kVK_Return
import SwiftUI
import Testing
@testable import Chirp

/// These checks need the hosted application, which owns the SwiftUI views.
@MainActor struct MacInterfaceTests {
    @Test(arguments: [true, false])
    func quitCancelsPendingRoomWorkAndRepliesOnce(evenIfServerStalls: Bool) async throws {
        let delegate = ChirpAppDelegate()
        let session = ApplicationSession(savedInvite: "")
        delegate.session = session
        var replies = 0
        #expect(delegate.prepareToQuit { replies += 1 } == .terminateNow)

        var release: CheckedContinuation<Void, Never>?
        var cancelled = false
        session.run(joiningRoom: "lobby") {
            await withCheckedContinuation { release = $0 }
            cancelled = Task.isCancelled
        }
        try await wait { release != nil }
        defer { release?.resume() }
        #expect(delegate.prepareToQuit(within: evenIfServerStalls ? .milliseconds(50) : .seconds(5)) {
            replies += 1
        } == .terminateLater)
        #expect(delegate.prepareToQuit { replies += 1 } == .terminateLater)
        if evenIfServerStalls {
            try await wait { replies == 1 }
            #expect(session.busy)
        }
        release?.resume()
        release = nil
        try await wait { !session.busy && replies == 1 }
        #expect(cancelled && session.roomJoin == nil)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func lobbyOccupancyWrapsInTheRoomHeading(language: String) throws {
        let room = try LobbyRoom(.map(lobbyRoomFields(admitted: 8, waiting: 2, mine: true)))
        let view = RoomOccupancy(room: room).environment(\.locale, Locale(identifier: language))
        let wide = NSHostingView(rootView: view.frame(width: 700)).fittingSize
        let narrow = NSHostingView(rootView: view.frame(width: 196)).fittingSize
        #expect(wide.height > 0 && narrow.height > wide.height)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func memberVolumeActionsUseTheDisplayedLevel(language: String) throws {
        var volume = MemberVolume()
        for level in [175.0, 0] {
            volume.set(level)
            var changes = [Double]()
            let controls = MemberVolumeControls(volume: volume, listening: level > 0) { changes.append($0) }
                .environment(\.locale, Locale(identifier: language))
            let host = NSHostingView(rootView: controls.frame(width: 300))
            let window = showWindow(host, size: host.fittingSize)
            defer { window.orderOut(nil) }
            // Exercise the two actions in the 300 pt popover content area.
            let y = host.bounds.height - 80
            try click(CGPoint(x: 36, y: y), in: window)
            try click(CGPoint(x: 165, y: y), in: window)
            #expect(changes == [level == 0 ? 175 : 0, 100])
        }
    }

    @Test(arguments: ["zh-Hans", "en"])
    func rotationDetailsWrapInThePopover(language: String) throws {
        let info = try confirmingRotationFixture()
        let panel = RoomRotationDetails(status: .current(info, seconds: 0))
            .environment(\.locale, Locale(identifier: language))
        let wide = NSHostingView(rootView: panel.frame(width: 384)).fittingSize
        let narrow = NSHostingView(rootView: panel.frame(width: 196)).fittingSize
        let scheduled = try scheduledRotationFixture()
        let next = RoomRotationDetails(status: .current(scheduled, seconds: 38))
            .environment(\.locale, Locale(identifier: language))
        let resting = NSHostingView(rootView: next.frame(width: 384)).fittingSize
        for (sample, expected) in [(scheduled, resting), (info, wide)] {
            for state in [RoomRotationStatus.updating(sample, seconds: 1), .updating(sample, seconds: nil)] {
                let during = RoomRotationDetails(status: state).environment(\.locale, Locale(identifier: language))
                #expect(NSHostingView(rootView: during.frame(width: 384)).fittingSize == expected)
            }
        }
        #expect(resting.height > 0 && resting.height < wide.height)
        #expect(wide.height <= 540 && narrow.height > wide.height)
    }

    @Test func callShortcutOnlyAppearsOutsideItsRoom() {
        typealias Placement = MacCallShortcutPlacement
        for columns: NavigationSplitViewVisibility in [.automatic, .all, .detailOnly] {
            #expect(Placement(roomID: nil, selection: .friends, columns: columns) == .hidden)
            #expect(Placement(roomID: "a", selection: .room("a"), columns: columns) == .hidden)
            for selection: MacDestination in [.friends, .account, .admin, .room("b")] {
                let expected: Placement = columns == .detailOnly ? .detail : .sidebar
                #expect(Placement(roomID: "a", selection: selection, columns: columns) == expected)
            }
        }
    }

    @Test func callShortcutWrapsWarningsButKeepsLongRoomNamesOnOneLine() {
        func height(_ title: String, _ status: CallShortcutStatus) -> CGFloat {
            let button = MacCallReturnButton(title: title, status: status, unreadCount: 12) {}
            return NSHostingView(rootView: button.frame(width: 196)).fittingSize.height
        }
        let joined = CallShortcutStatus.connected(muted: false)
        let longName = String(repeating: "Reading group ", count: 8)
        #expect(height(longName, joined) == height("Lobby", joined))
        #expect(height(longName, .attention("Listening is paused. Your microphone is still on.")) > height(longName, joined))
    }

    @Test func fieldsAndActionsHaveRoomForKeyboardAndPointerUse() {
        let field = NSHostingView(rootView: SecureField("Password", text: .constant(""))
            .chirpInput(isFocused: false) {}.frame(width: 240))
        let button = NSHostingView(rootView: Button("Join") {}.chirpPrimaryAction())
        #expect(field.fittingSize.height >= 38)
        let secondary = NSHostingView(rootView: Button("Edit") {}.macSecondaryAction())
        let destructive = NSHostingView(rootView: Button("Clear") {}.macDestructiveAction())
        let cancel = NSHostingView(rootView: Button("Cancel", role: .cancel) {}.macStandardAction())
        let compact = NSHostingView(rootView: Button("Copy") {}.macAction(.neutral, compact: true))
        let disabled = NSHostingView(rootView: Button("Save") {}.chirpPrimaryAction().disabled(true))
        #expect(button.fittingSize.height >= 36)
        for height in [cancel.fittingSize.height, secondary.fittingSize.height,
                       destructive.fittingSize.height, disabled.fittingSize.height] {
            #expect(height == button.fittingSize.height)
        }
        #expect(compact.fittingSize.height >= 28)
        #expect(compact.fittingSize.height < button.fittingSize.height)
    }

    @Test(arguments: ["gearshape", "arrow.clockwise", "info.circle"])
    func toolbarIconsKeepOneSquareAndACircularTarget(symbol: String) throws {
        var presses = 0
        let button = Button("Settings", systemImage: symbol) { presses += 1 }
            .buttonStyle(MacToolbarIconStyle())
        let host = NSHostingView(rootView: button)
        let size = host.fittingSize
        #expect(size == CGSize(width: 36, height: 36))
        let window = showWindow(host, size: size)
        defer { window.orderOut(nil) }
        for x in [1, size.width - 1] {
            for y in [1, size.height - 1] {
                try click(CGPoint(x: x, y: y), in: window)
                #expect(presses == 0)
            }
        }
        try click(CGPoint(x: size.width / 2, y: size.height / 2), in: window)
        #expect(presses == 1)
    }

    @Test(arguments: [true, false])
    func formDisclosureTracksTheEntireHeaderAndRespectsDisabledState(enabled: Bool) throws {
        var expanded = false
        var invoked = false
        let host = NSHostingView(rootView: ChirpForm {
            Section {
                DisclosureGroup("Account ID", isExpanded: Binding(get: { expanded }, set: { expanded = $0 })) {
                    Button("Remove", role: .destructive) { invoked = true }.macDestructiveAction()
                }
            }
        }.disabled(!enabled))
        let window = showWindow(host, size: CGSize(width: 400, height: 250))
        defer { window.orderOut(nil) }
        for x in [65, 220, 355] {
            let before = expanded
            try click(CGPoint(x: x, y: 201), in: window)
            #expect(expanded == (enabled ? !before : before))
            #expect(!invoked)
        }
    }

    @Test func invitePasteOnlyAcceptsAnEntireConnectionCode() {
        let invite = v6Invite()
        #expect(MacConnectionEditor.pastedInvite(" \n\(invite)\t") == invite)
        #expect(MacConnectionEditor.pastedInvite(nil) == nil)
        #expect(MacConnectionEditor.pastedInvite("https://example.org") == nil)
        #expect(MacConnectionEditor.pastedInvite("\(invite)\n\(invite)") == nil)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func projectLinkOpensChirpOnGitHub(language: String) throws {
        var opened = [URL]()
        let host = NSHostingView(rootView: ChirpForm { AboutChirpSection() }
            .environment(\.locale, Locale(identifier: language))
            .environment(\.openURL, OpenURLAction { url in
                opened.append(url)
                return .handled
            }))
        let window = showWindow(host, size: CGSize(width: 400, height: 200))
        defer { window.orderOut(nil) }
        // The space between the label and GitHub mark should activate the link too.
        try click(CGPoint(x: 200, y: 80), in: window)
        #expect(opened.map(\.absoluteString) == ["https://github.com/YouZiFeiLe/Chirp"])
    }

    @Test(arguments: ["zh-Hans", "en"])
    func joiningKeepsTheCancelActionBelowProgressAtNarrowWidths(language: String) {
        let joining = RoomJoinControls(call: nil, cancelling: false, cancel: {})
            .environment(\.locale, Locale(identifier: language))
        let wide = NSHostingView(rootView: joining.frame(width: 580))
        let narrow = NSHostingView(rootView: joining.frame(width: 202))
        #expect(narrow.fittingSize.height > wide.fittingSize.height + 15)
    }

    @Test(arguments: [kVK_Return, kVK_ANSI_KeypadEnter])
    func chatReturnSendsOnceAndLeavesCompositionToTheInputMethod(keyCode: Int) throws {
        let event = try #require(CGEvent(keyboardEventSource: nil, virtualKey: CGKeyCode(keyCode), keyDown: true))
        let character = try #require(NSEvent(cgEvent: event)?.charactersIgnoringModifiers?.first)
        try #require(RoomChatComposer.returnKeys.contains(KeyEquivalent(character)))
        let keyModifiers: EventModifiers = event.flags.contains(.maskNumericPad) ? .numericPad : []

        let editor = NSTextView()
        editor.string = "等你"
        var sent = [String]()
        func press(_ modifiers: EventModifiers = []) {
            _ = RoomChatComposer.handleReturn(modifiers: keyModifiers.union(modifiers), editor: editor) {
                sent.append(editor.string)
            }
        }

        editor.setMarkedText("lai", selectedRange: NSRange(location: 3, length: 0),
                             replacementRange: NSRange(location: 2, length: 0))
        try #require(editor.hasMarkedText())
        press()
        press(.shift)
        #expect(sent.isEmpty && editor.hasMarkedText() && editor.string == "等你lai")
        editor.insertText("来", replacementRange: editor.markedRange())
        try #require(!editor.hasMarkedText())
        press(.command)
        press(.option)
        press(.control)
        #expect(sent.isEmpty && editor.string == "等你来")
        press(.shift)
        #expect(sent.isEmpty && editor.string == "等你来\n")
        press()
        #expect(sent == ["等你来\n"])
    }

    #if DEBUG
    private func findEditor(in view: NSView) -> NSView? {
        if let text = view as? NSTextView, text.isEditable { return text }
        if let field = view as? NSTextField, field.isEditable { return field }
        for child in view.subviews {
            if let editor = findEditor(in: child) { return editor }
        }
        return nil
    }

    @Test func reopeningRegistrationAsksForThePasswordOnlyAfterExport() async throws {
        let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { _, _, _ in throw URLError(.badURL) }
        defer { api.close() }
        let app = ApplicationSession(savedInvite: "")
        app.draft = try await Enrollment.register(api.native, name: "Robin", password: Data("test registration password".utf8))
        let request = try #require(app.draft?.device.pendingRequest)
        for saved in [false, true] {
            if saved { app.draft?.didExportBackup(for: request) }
            // A new window has the same draft but no password in its view state.
            let form = IdentitySetupView(app: app, api: api, mode: .register) {}
            let host = NSHostingView(rootView: form.frame(width: 420))
            let window = showWindow(host, size: host.fittingSize)
            defer { window.orderOut(nil) }
            if saved { try await wait { findEditor(in: host) != nil } }
            else { #expect(findEditor(in: host) == nil) }
        }
    }

    @Test func rotatingKeysKeepsTheChatEditorAndMarkedText() async throws {
        try await withRotatingChatRoom { call, rotate in
            let app = ApplicationSession(savedInvite: "")
            let host = NSHostingView(rootView: RoomStageView(call: call, title: "Room", app: app).environment(app))
            let window = showWindow(host, size: CGSize(width: 920, height: 720))
            defer { window.orderOut(nil) }
            let input = try #require(findEditor(in: host))
            try #require(window.makeFirstResponder(input))
            let editor = try #require(window.firstResponder as? NSTextView)
            editor.insertText("等你", replacementRange: editor.selectedRange())
            try await wait { call.chat.draft == "等你" }
            editor.setMarkedText("lai", selectedRange: NSRange(location: 3, length: 0),
                                 replacementRange: editor.selectedRange())
            host.layoutSubtreeIfNeeded()
            let original = editor.convert(editor.bounds, to: nil)
            try await rotate {
                try await Task.sleep(for: .milliseconds(250))
                host.layoutSubtreeIfNeeded()
                try #require(window.firstResponder === editor && editor.isEditable && editor.hasMarkedText())
                #expect(editor.convert(editor.bounds, to: nil) == original)
                editor.insertText("来", replacementRange: editor.markedRange())
                try await wait { call.chat.draft == "等你来" }
                #expect(!call.canSendChat)
            }
            host.layoutSubtreeIfNeeded()
            #expect(window.firstResponder === editor && editor.string == "等你来")
            #expect(editor.convert(editor.bounds, to: nil) == original)
            #expect(call.canSendChat && call.chat.messages.isEmpty)
        }
    }
    #endif

    @Test func roomFilePickerOpensAndCanBeCancelledBeforeAnotherMemberJoins() async throws {
        struct Composer: View {
            let call: CallController
            @FocusState var focused: Bool
            var body: some View {
                RoomChatComposer(call: call, compact: false, draftFocused: $focused)
            }
        }
        try await withSoloChatRoom { call in
            try #require(!call.canSendAttachment)
            let host = NSHostingView(rootView: Composer(call: call).frame(width: 480))
            let window = showWindow(host, size: host.fittingSize)
            defer { window.orderOut(nil) }
            for _ in 0..<2 {
                // Click the paperclip above the solo-room notice.
                try click(CGPoint(x: 22, y: 43), in: window)
                try await wait { window.attachedSheet != nil }
                let picker = try #require(window.attachedSheet as? NSOpenPanel)
                picker.cancel(nil)
                try await wait { window.attachedSheet == nil }
            }
            #expect(call.chat.messages.isEmpty)
        }
    }

    @Test func waitingActionsRemainReachableAlongsideChat() async throws {
        try await withWaitingRoom { member, visitor in
            let app = ApplicationSession(savedInvite: "")
            let size = CGSize(width: 920, height: 980)
            @MainActor func show(_ view: some View) -> NSWindow {
                let host = NSHostingView(rootView: view.environment(app).environment(\.locale, Locale(identifier: "en")))
                return showWindow(host, size: size)
            }
            let call = show(RoomStageView(call: member, title: "Room", app: app))
            defer { call.orderOut(nil) }
            let request = try #require(visitor.ownRequest)
            try #require(request.progress.localized(in: Locale(identifier: "en")) == "Verified 2/3")
            // At this width the transcript and roster share the window.
            // Open Waiting, silence just this request, then use the call footer.
            try click(CGPoint(x: 240, y: size.height - 100), in: call)
            try await Task.sleep(for: .milliseconds(100))
            call.contentView?.layoutSubtreeIfNeeded()
            try click(CGPoint(x: 96, y: size.height - 259), in: call)
            #expect(member.mutedReminders == [request.id])
            try click(CGPoint(x: 180, y: 32), in: call)
            #expect(!member.listening && member.isConnected && member.canToggleMicrophone)
            try click(CGPoint(x: 180, y: 32), in: call)
            #expect(member.listening && member.chat.isReady && member.canSendAttachment)

            let waiting = show(ApplicantWaitingView(call: visitor, title: "Room", app: app))
            defer { waiting.orderOut(nil) }
            try click(CGPoint(x: size.width - 80, y: 32), in: waiting)
            #expect(visitor.phase == .idle && member.isConnected)
        }
    }

    @Test func waitingOpensAndClosesAcrossTheWholeRow() throws {
        for status in [RoomVerificationStatus.devices(2), .invitation, .waiting] {
            var expanded = false
            let notice = WaitingDisclosure(count: 2, status: status, expanded: Binding(get: { expanded }, set: { expanded = $0 }))
            let host = NSHostingView(rootView: notice.frame(width: 760, alignment: .leading))
            let size = host.fittingSize
            let window = showWindow(host, size: size)
            defer { window.orderOut(nil) }
            for x in [95, size.width / 2, size.width - 60] {
                let before = expanded
                try click(CGPoint(x: x, y: size.height / 2), in: window)
                #expect(expanded != before)
            }
        }
    }

    @Test(arguments: ["zh-Hans", "en"])
    func waitingSummaryWrapsWhenSpaceIsTight(language: String) {
        let notice = WaitingDisclosure(count: 9, status: .devices(9), expanded: .constant(false))
            .environment(\.locale, Locale(identifier: language))
        let wide = NSHostingView(rootView: notice.frame(width: 760, alignment: .leading)).fittingSize
        let narrow = NSHostingView(rootView: notice.frame(width: 145, alignment: .leading)).fittingSize
        #expect(narrow.height > wide.height)
    }

    @Test func aLongRoomHeadingGetsTheEntireColumn() {
        let text = Text(verbatim: String(repeating: "Reading group ", count: 8))
            .font(.system(size: 30, weight: .bold, design: .rounded))
            .fixedSize(horizontal: false, vertical: true).padding(24)
        let full = NSHostingView(rootView: text.frame(width: 348))
        let banner = NSHostingView(rootView: MacRoomHeadingLayout {
            text
            TidePanorama(placement: .roomCover)
        }.frame(width: 348))
        #expect(abs(full.fittingSize.height - banner.fittingSize.height) < 1)
    }

    @Test func securityCodeGroupsStackWhenDigitsWouldBeSqueezed() {
        let groups = SASDecimalGroups(decimals: ["00017", "23456", "78901"])
        let wide = NSHostingView(rootView: groups.frame(width: 480))
        let narrow = NSHostingView(rootView: groups.frame(width: 220))
        #expect(narrow.fittingSize.height > 2 * wide.fittingSize.height)
    }

    @Test func spacingPreservesTheExactIdentifierForSelection() {
        let fingerprint = String(repeating: "0123abcd", count: 12)
        let grouped = MacReferenceValue(title: "完整指纹", value: fingerprint).displayValue
        #expect(String(grouped.characters) == fingerprint)
        #expect(grouped.runs.count > 1)
        let pin = String(repeating: "_Az-0123", count: 8)
        #expect(MacReferenceValue(title: "服务器根指纹", value: pin).displayValue == AttributedString(pin))
    }

    @Test func longIdentifiersWrapAndNoticesLeaveRoomForControls() {
        let value = MacReferenceValue(title: "完整指纹", value: String(repeating: "0a", count: 48), share: true)
            .environment(\.locale, Locale(identifier: "en"))
        let narrow = NSHostingView(rootView: value.frame(width: 300))
        let wide = NSHostingView(rootView: value.frame(width: 540))
        #expect(narrow.fittingSize.height > wide.fittingSize.height)
        let notice = NSHostingView(rootView: MacNoticeTray {
            Text(verbatim: String(repeating: "Long recoverable error\n", count: 60))
        }.frame(width: 380))
        #expect(notice.fittingSize.height <= 168)
    }

    private func incoming(_ text: String) -> ChatMessage {
        ChatMessage(messageID: UUID(), sender: "peer", identity: .friend(label: "Alex", fingerprint: Data(count: 48), account: Data(count: 32)),
                    text: text, time: .now, delivery: .received)
    }

    private func showWindow(_ host: NSView, size: CGSize = CGSize(width: 360, height: 280)) -> NSWindow {
        let window = NSWindow(contentRect: NSRect(origin: CGPoint(x: -4000, y: -4000), size: size),
                              styleMask: [.borderless], backing: .buffered, defer: false)
        window.contentView = host
        window.orderFront(nil)
        host.layoutSubtreeIfNeeded()
        return window
    }

    private func click(_ point: CGPoint, in window: NSWindow) throws {
        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            let event = try #require(NSEvent.mouseEvent(with: type, location: point, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: window.windowNumber,
                context: nil, eventNumber: 1, clickCount: 1, pressure: 1))
            window.sendEvent(event)
        }
    }

    @Test func sidebarSelectionShowsTheFormWithItsNavigationLink() async throws {
        struct Directory: View {
            @State private var selection: MacDestination? = .room("a")
            let shown: () -> Void

            var body: some View {
                HStack {
                    List(selection: $selection) {
                        Label("Friends", systemImage: "person.2").badge(2)
                            .macSidebarItem(.friends, selection: selection)
                        Text("Room").macSidebarItem(.room("a"), selection: selection)
                    }
                    .listStyle(.sidebar).frame(width: 200)
                    if selection == .friends {
                        NavigationStack {
                            ChirpForm {
                                NavigationLink("Device") { Text("Details") }
                                    .chirpNavigationRow().onAppear(perform: shown)
                            }
                        }
                    } else {
                        Spacer()
                    }
                }
            }
        }
        func sidebar(in view: NSView) -> NSTableView? {
            if let table = view as? NSTableView { return table }
            return view.subviews.lazy.compactMap(sidebar).first
        }
        var shown = false
        let view = Directory { shown = true }
        let host = NSHostingView(rootView: view)
        let window = showWindow(host, size: CGSize(width: 600, height: 300))
        defer { window.orderOut(nil) }
        let table = try #require(sidebar(in: host))
        table.selectRowIndexes(IndexSet(integer: 0), byExtendingSelection: false)
        for _ in 0..<40 where !shown { try await Task.sleep(for: .milliseconds(25)) }
        #expect(shown)
    }

    @Test(arguments: [true, false])
    func hoverDecorationPreservesButtonActivation(enabled: Bool) throws {
        var presses = 0
        let button = Button { presses += 1 } label: {
            Text("Copy").frame(width: 120, height: 36).contentShape(.rect)
        }
        .buttonStyle(.plain).chirpPlainHover()
        .disabled(!enabled)
        let window = showWindow(NSHostingView(rootView: button), size: CGSize(width: 120, height: 36))
        defer { window.orderOut(nil) }
        try click(CGPoint(x: 60, y: 18), in: window)
        #expect(presses == (enabled ? 1 : 0))
    }

    @Test func navigationCardHitAreaFollowsItsRoundedCorners() throws {
        var selected = false
        let button = Button { selected = true } label: {
            Text("Account").frame(width: 200, height: 56)
        }
        .buttonStyle(MacCardButtonStyle(surface: .navigation(selected: false)))
        let window = showWindow(NSHostingView(rootView: button), size: CGSize(width: 200, height: 56))
        defer { window.orderOut(nil) }
        try click(CGPoint(x: 1, y: 1), in: window)
        #expect(!selected)
        try click(CGPoint(x: 8, y: 28), in: window)
        #expect(selected)
    }

    @Test func thumbnailOnlyOpensInsideTheFittedImage() throws {
        for (width, height, margin) in [(100, 100, CGPoint(x: 16, y: 92)),
                                        (50, 100, CGPoint(x: 48, y: 92)),
                                        (300, 100, CGPoint(x: 128, y: 16))] {
            let context = try #require(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                               bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                               bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
            let image = try #require(context.makeImage())
            var opened = false
            let button = AttachmentThumbnailButton(image: image, canOpen: true) { opened = true }
            let window = showWindow(NSHostingView(rootView: button), size: CGSize(width: 256, height: 184))
            defer { window.orderOut(nil) }
            try click(margin, in: window)
            #expect(!opened)
            try click(CGPoint(x: 128, y: 92), in: window)
            #expect(opened)
        }
    }

    @Test func inactiveChatStaysUnreadUntilItsEndIsVisibleInTheActiveWindow() async throws {
        let first = incoming("Hello"), next = incoming("Hello again")
        var readID: String?
        func transcript(_ messages: [ChatMessage], active: Bool) -> some View {
            RoomChatTranscript(messages: messages, localIdentity: "me", markRead: { readID = $0 })
                .frame(width: 360, height: 280).environment(\.appearsActive, active)
        }
        let host = NSHostingView(rootView: transcript([first], active: false))
        let window = showWindow(host)
        defer { window.orderOut(nil) }
        try await Task.sleep(for: .milliseconds(150))
        #expect(readID == nil)
        host.rootView = transcript([first], active: true)
        for _ in 0..<40 where readID == nil { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == first.id)
        host.rootView = transcript([first, next], active: true)
        for _ in 0..<40 where readID != next.id { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == next.id)
    }

    @Test func chatFollowsNewMessagesWhileReadingAtTheBottom() async throws {
        let first = incoming("Hello"), next = incoming(String(repeating: "Another line\n", count: 60))
        var readID: String?
        func transcript(_ messages: [ChatMessage]) -> some View {
            RoomChatTranscript(messages: messages, localIdentity: "me", markRead: { readID = $0 })
                .frame(width: 360, height: 280).environment(\.appearsActive, true)
        }
        let host = NSHostingView(rootView: transcript([first]))
        let window = showWindow(host)
        defer { window.orderOut(nil) }
        for _ in 0..<40 where readID == nil { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == first.id)
        host.rootView = transcript([first, next])
        for _ in 0..<40 where readID != next.id { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == next.id)
    }

    private func scrollView(in view: NSView) -> NSScrollView? {
        if let scroll = view as? NSScrollView { return scroll }
        for child in view.subviews {
            if let scroll = scrollView(in: child) { return scroll }
        }
        return nil
    }

    @Test(arguments: [0, 3])
    func latestActionPreservesTheReadingPositionUntilClicked(unread: Int) async throws {
        let messages = (1...15).map { incoming("Message \($0)") }
        let host = NSHostingView(rootView: RoomChatTranscript(messages: messages, localIdentity: "me", unreadCount: unread))
        let window = showWindow(host)
        defer { window.orderOut(nil) }
        let scroll = try #require(scrollView(in: host))
        let document = try #require(scroll.documentView)
        // Allow the initial scroll to finish before simulating a user gesture.
        try await Task.sleep(for: .milliseconds(200))
        try await wait {
            scroll.contentSize.height == 280 && document.bounds.height > 280 &&
                document.bounds.maxY - document.visibleRect.maxY <= 18
        }
        let fullHeight = scroll.contentSize.height
        scroll.contentView.scroll(to: .zero)
        scroll.reflectScrolledClipView(scroll.contentView)
        try await wait { scroll.contentSize.height <= fullHeight - 30 }
        try await Task.sleep(for: .milliseconds(150))
        #expect(document.visibleRect.minY == 0)
        scroll.contentView.scroll(to: CGPoint(x: 0, y: 160))
        scroll.reflectScrolledClipView(scroll.contentView)
        try await Task.sleep(for: .milliseconds(150))
        #expect(abs(document.visibleRect.minY - 160) < 2)
        try click(CGPoint(x: 180, y: 21), in: window)
        try await wait { scroll.contentSize.height == fullHeight && document.bounds.maxY - document.visibleRect.maxY <= 18 }
    }

    @Test func shrinkingChatFollowsTheEndOnlyWhenAlreadyThere() async throws {
        let message = incoming(String(repeating: "Long message\n", count: 50))
        let host = NSHostingView(rootView: RoomChatTranscript(messages: [message], localIdentity: "me"))
        let window = showWindow(host, size: CGSize(width: 420, height: 460))
        defer { window.orderOut(nil) }
        let scroll = try #require(scrollView(in: host))
        let document = try #require(scroll.documentView)
        try await wait { document.bounds.height > 460 && document.bounds.maxY - document.visibleRect.maxY <= 18 }
        window.setContentSize(CGSize(width: 420, height: 320))
        try await wait { scroll.contentSize.height <= 320 && document.bounds.maxY - document.visibleRect.maxY <= 18 }
        scroll.contentView.scroll(to: .zero)
        scroll.reflectScrolledClipView(scroll.contentView)
        try await Task.sleep(for: .milliseconds(150))
        window.setContentSize(CGSize(width: 420, height: 220))
        try await Task.sleep(for: .milliseconds(150))
        #expect(scroll.contentSize.height <= 220)
        #expect(document.visibleRect.minY == 0)
    }

    @Test func seeingOnlyTheStartOfALongMessageKeepsItUnread() async throws {
        let message = incoming(String(repeating: "Long message\n", count: 80))
        var readID: String?
        let transcript = RoomChatTranscript(messages: [message], localIdentity: "me", markRead: { readID = $0 })
            .frame(width: 360, height: 280)
        let host = NSHostingView(rootView: transcript.environment(\.appearsActive, false))
        let window = showWindow(host)
        defer { window.orderOut(nil) }
        try await Task.sleep(for: .milliseconds(150))
        let scroll = try #require(scrollView(in: host))
        let document = try #require(scroll.documentView)
        #expect(document.bounds.height > scroll.contentSize.height)
        #expect(document.bounds.maxY - document.visibleRect.maxY <= 18)
        func scrollTo(bottom: Bool) {
            let y = bottom == document.isFlipped ? document.bounds.height - scroll.contentSize.height : 0
            scroll.contentView.scroll(to: NSPoint(x: 0, y: y))
            scroll.reflectScrolledClipView(scroll.contentView)
        }
        scrollTo(bottom: false)
        try await Task.sleep(for: .milliseconds(150))
        host.rootView = transcript.environment(\.appearsActive, true)
        try await Task.sleep(for: .milliseconds(150))
        #expect(readID == nil)
        #expect(document.visibleRect.maxY < document.bounds.maxY)
        let next = incoming("Still here?")
        host.rootView = RoomChatTranscript(messages: [message, next], localIdentity: "me", markRead: { readID = $0 })
            .frame(width: 360, height: 280).environment(\.appearsActive, true)
        try await Task.sleep(for: .milliseconds(150))
        #expect(document.visibleRect.minY == 0)
        #expect(readID == nil)
        scrollTo(bottom: true)
        for _ in 0..<40 where readID == nil { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == next.id)
    }
}
#endif

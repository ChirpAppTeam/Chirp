#if os(iOS) && !SWIFT_PACKAGE
import CoreImage
import QuickLookThumbnailing
import SwiftUI
import Testing
import UIKit
@testable import Chirp

@Test(arguments: ["chirplog", "chirpkey"], [32, 96])
func filesAppShowsChirpThumbnailsWithoutAccountData(_ suffix: String, _ side: Int) async throws {
    // Quick Look registers extensions asynchronously when XCTest reinstalls the app.
    // Use a fresh URL so a cached failure cannot hide registration.
    let deadline = ContinuousClock.now + .seconds(20)
    while true {
        let file = URL.temporaryDirectory.appending(path: UUID().uuidString).appendingPathExtension(suffix)
        try Data("placeholder".utf8).write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let request = QLThumbnailGenerator.Request(fileAt: file, size: CGSize(width: side, height: side),
                                                   scale: 2, representationTypes: .thumbnail)
        do {
            let image = try await QLThumbnailGenerator.shared.generateBestRepresentation(for: request)
            #expect(image.type == .thumbnail)
            // Files frames the whole bitmap. A square canvas or transparent padding
            // would leave a second outline around the page.
            let page = CIImage(cgImage: image.cgImage)
            #expect(page.extent.width * 4 == page.extent.height * 3)
            let minimum = page.applyingFilter("CIAreaMinimum", parameters: [
                kCIInputExtentKey: CIVector(cgRect: page.extent)
            ])
            var rgba = [UInt8](repeating: 0, count: 4)
            CIContext().render(minimum, toBitmap: &rgba, rowBytes: 4, bounds: minimum.extent,
                               format: .RGBA8, colorSpace: nil)
            #expect(rgba[3] == 255)
            return
        } catch where ContinuousClock.now < deadline {
            try await Task.sleep(for: .seconds(1))
        }
    }
}

@MainActor @Suite(.serialized) struct IOSInterfaceTests {
    // SwiftUI rounds text and grid edges to device pixels when measuring a proposed width.
    private var pixel: CGFloat {
        let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene
        return 1 / (scene?.screen.scale ?? 1)
    }

    private func measure(_ view: some View, width: CGFloat) -> CGSize {
        UIHostingController(rootView: view).sizeThatFits(in: CGSize(width: width, height: 4000))
    }

    @Test func switchingAwayCoversPresentedContentAndRestoresTheSameWindow() throws {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let root = UIViewController()
        window.overrideUserInterfaceStyle = .light
        window.rootViewController = root
        window.isHidden = false
        defer { window.isHidden = true }
        let second = UIWindow(windowScene: scene)
        second.overrideUserInterfaceStyle = .dark
        second.rootViewController = UIViewController()
        second.isHidden = false
        defer { second.isHidden = true }
        let sheet = UIViewController()
        root.present(sheet, animated: false)

        let notifications = NotificationCenter.default
        defer { notifications.post(name: UIScene.didActivateNotification, object: scene) }
        notifications.post(name: UIScene.willDeactivateNotification, object: scene)
        let cover = try #require(window.subviews.last)
        let secondCover = try #require(second.subviews.last)
        for (view, owner) in [(cover, window), (secondCover, second)] {
            #expect(view.frame == owner.bounds)
            #expect(view.isOpaque && view.backgroundColor?.cgColor.alpha == 1)
            #expect(view.accessibilityElementsHidden && !view.isUserInteractionEnabled)
            #expect(view is any UIContentView)
            let image = UIGraphicsImageRenderer(bounds: view.bounds).image { _ in
                view.drawHierarchy(in: view.bounds, afterScreenUpdates: true)
            }
            let appearance = owner.overrideUserInterfaceStyle == .dark ? "dark" : "light"
            Attachment.record(try #require(image.pngData()), named: "switcher-\(appearance).png")
        }
        notifications.post(name: UIScene.didEnterBackgroundNotification, object: scene)
        #expect(window.subviews.last === cover)
        #expect(second.subviews.last === secondCover)
        notifications.post(name: UIScene.didActivateNotification, object: scene)
        #expect(cover.superview == nil && secondCover.superview == nil)
        #expect(root.presentedViewController === sheet)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func maintenanceLeavesRoomForControlsInLandscapeAndAtAccessibilitySizes(language: String) {
        let notice = MaintenanceNotice(deadline: .now).environment(\.locale, Locale(identifier: language))
        let landscape = measure(notice.environment(\.verticalSizeClass, .compact), width: 320)
        let large = measure(notice.dynamicTypeSize(.accessibility4), width: 250)
        for size in [landscape, large] {
            #expect(size.height >= 44 && size.height <= 52)
        }
    }

    @Test(arguments: ["zh-Hans", "en"])
    func lobbyOccupancyFitsNarrowCards(language: String) throws {
        let room = try LobbyRoom(.map(lobbyRoomFields(admitted: 8, waiting: 2, mine: true)))
        let view = RoomOccupancy(room: room).environment(\.locale, Locale(identifier: language))
        let wide = measure(view, width: 700)
        let narrow = measure(view, width: 180)
        let large = measure(view.dynamicTypeSize(.accessibility2), width: 180)
        #expect(wide.height > 0 && narrow.height > wide.height && large.height > narrow.height)
        #expect(narrow.width <= 180 + pixel && large.width <= 180 + pixel)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func chatRecipientsFitBesideLongNames(language: String) throws {
        let recipients = try (1...9).map { n -> CallMember in
            let id = Data(repeating: UInt8(n), count: 32)
            let member = try RoomMember(.map(["entry_id": .text(id.hexString), "account": .text(id.hexString),
                                              "device": .bytes(id), "admitted": .bool(true)]))
            return CallMember(member, identity: .friend(label: String(repeating: "Member ", count: 8),
                                                        fingerprint: Data(count: 48), account: id), participants: [])
        }
        let view = ChatRecipients(recipients: recipients, showsRecipients: .constant(false))
            .environment(\.locale, Locale(identifier: language))
        for size in [DynamicTypeSize.large, .accessibility2] {
            let bounds = measure(view.dynamicTypeSize(size), width: 280)
            #expect(bounds.width <= 280 + pixel && bounds.height >= 44)
        }
    }

    @Test func soloChatScopeFitsAboveTheMessageField() {
        let scope = ChatRecipients(recipients: [], showsRecipients: .constant(false))
            .dynamicTypeSize(.large)
        let chinese = measure(scope.environment(\.locale, Locale(identifier: "zh-Hans")), width: 338)
        let english = measure(scope.environment(\.locale, Locale(identifier: "en")), width: 288)
        let singleLine = measure(scope.environment(\.locale, Locale(identifier: "zh-Hans")), width: 800)
        #expect(chinese.width <= 338 + pixel && abs(chinese.height - singleLine.height) <= pixel)
        #expect(english.width <= 288 + pixel && english.height > singleLine.height)
        #expect(english.height <= singleLine.height * 3 + pixel)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func rotationTimelineFitsPhone(language: String) throws {
        let scheduled = try scheduledRotationFixture()
        let confirming = try confirmingRotationFixture()
        func size(_ status: RoomRotationStatus, width: CGFloat = 350) -> CGSize {
            measure(RoomRotationDetails(status: status).environment(\.locale, Locale(identifier: language)), width: width)
        }
        let next = size(.current(scheduled, seconds: 38))
        let pending = size(.current(confirming, seconds: 0))
        for width: CGFloat in [244, 350] {
            for info in [scheduled, confirming] {
                let regular = size(.current(info, seconds: 0), width: width)
                for state in [RoomRotationStatus.updating(info, seconds: 1), .updating(info, seconds: nil)] {
                    let during = size(state, width: width)
                    #expect(during.width <= width + pixel && abs(during.height - regular.height) <= pixel)
                }
            }
        }
        let initial = size(.current(try scheduledRotationFixture(firstRound: true), seconds: 38))
        #expect(initial.height > 0 && initial.height < next.height)
        #expect(next.width <= 350 && pending.width <= 350)
        #expect(pending.height > next.height)
        #expect(size(.current(confirming, seconds: 0), width: 244).width <= 244 + pixel)
        for state in [RoomRotationStatus.establishing, .unavailable] {
            let notice = size(state)
            #expect(notice.width <= 350 && notice.height > 0 && notice.height < next.height)
        }
    }

    @Test func fieldsAndActionsKeepTheirTouchTargets() {
        let field = SecureField("Password", text: .constant("")).chirpInput(isFocused: false) {}
        let button = Button("Join") {}.chirpPrimaryAction()
        #expect(measure(field, width: 240).height >= 48)
        #expect(measure(button, width: 240).height >= 50)
        #expect(measure(button, width: 240).width == 240)
    }

    @Test func pairedActionsWrapAsAUnitAndKeepTheirTapArea() {
        let actions = PhoneGridLayout(spacing: 10) {
            Button("From Image") {}.phoneAction(expand: true)
            Button("Enter Link") {}.phoneAction(expand: true)
        }
        .dynamicTypeSize(.large)
        let row = measure(actions, width: 340)
        let stacked = measure(actions, width: 178)
        #expect(row.width == 340 && row.height >= 44)
        #expect(stacked.width == 178 && stacked.height >= 2 * row.height + 10 - pixel)
    }

    @Test func participantRowsUseTheirTallestMemberAtEachColumnCount() {
        let grid = PhoneGridLayout(columns: .adaptive(minimum: 152, limit: 3), spacing: 12) {
            Color.clear.frame(height: 132)
            Color.clear.frame(height: 166)
            Color.clear.frame(height: 151)
        }
        let oneColumn = measure(grid, width: 315)
        let twoColumns = measure(grid, width: 316)
        let threeColumns = measure(grid, width: 600)
        #expect(abs(oneColumn.height - (132 + 166 + 151 + 24)) <= pixel, "\(oneColumn)")
        #expect(abs(twoColumns.height - (166 + 151 + 12)) <= pixel, "\(twoColumns)")
        #expect(abs(threeColumns.height - 166) <= pixel, "\(threeColumns)")
    }

    @Test(arguments: ["zh-Hans", "en"])
    func friendCategoriesFitPhoneWidths(language: String) {
        for blocked in [false, true] {
            let picker = FriendCategories(blacklist: .constant(blocked))
                .environment(\.locale, Locale(identifier: language))
            for width in [280.0, 335.0, 400.0] {
                let size = measure(picker, width: width)
                #expect(abs(size.width - width) <= pixel)
                #expect(size.height >= 52 && size.height <= 52 + pixel)
            }
        }
    }

    @Test(arguments: ["zh-Hans", "en"])
    func adminCategoriesFitPhoneWidths(language: String) {
        let locale = Locale(identifier: language)
        let header = AdminHeader(server: "long-server-name.international.cove.example:443",
                                 summary: "\(128) 个房间 · \(256) 台设备")
            .environment(\.locale, locale)
        for width in [280.0, 335.0, 400.0] {
            let cover = measure(header, width: width)
            #expect(cover.width <= width + pixel && cover.height >= 96)
            for count in [0, 3, 128] {
                let picker = AdminCategories(tab: .constant(.requests), pendingCount: count)
                    .environment(\.locale, locale)
                let size = measure(picker, width: width)
                #expect(abs(size.width - width) <= pixel)
                #expect(abs(size.height - 62) <= pixel)
            }
        }
    }

    @Test(arguments: ["zh-Hans", "en"])
    func directoryFitsFullRoomsWithWaitingMembers(language: String) throws {
        var fields = lobbyRoomFields(admitted: 8, waiting: 2, mine: true)
        fields["display_name"] = .text("International Movie Club · Saturday evening")
        let room = try LobbyRoom(.map(fields))
        let row = PhoneRoomRow(room: room, active: false, featured: false, query: "Movie")
            .environment(\.locale, Locale(identifier: language))
        let cover = PhoneRoomRow(room: room, active: true, featured: true, query: "")
            .environment(\.locale, Locale(identifier: language))
        let idle = PhoneRoomRow(room: room, active: false, featured: true, query: "")
            .environment(\.locale, Locale(identifier: language))
        for width in [280.0, 335.0, 400.0] {
            let size = measure(idle, width: width)
            #expect(size.width <= width + pixel && size.height >= 136)
        }
        let listSize = measure(row, width: 320)
        let coverSize = measure(cover, width: 354)
        #expect(listSize.width <= 320 + pixel && listSize.height >= 44)
        #expect(coverSize.width <= 354 + pixel && coverSize.height > listSize.height)
    }

    @Test func thumbnailButtonFitsTheImageAspectRatio() throws {
        let limit = CGSize(width: 256, height: 184)
        for (source, expected) in [
            (CGSize(width: 100, height: 100), CGSize(width: 184, height: 184)),
            (CGSize(width: 50, height: 100), CGSize(width: 92, height: 184)),
            (CGSize(width: 300, height: 100), CGSize(width: 256, height: 256.0 / 3)),
            (CGSize(width: 10, height: 100), CGSize(width: 44, height: 184)),
            (CGSize(width: 100, height: 10), CGSize(width: 256, height: 44))
        ] {
            let image = try #require(UIGraphicsImageRenderer(size: source).image { _ in }.cgImage)
            let button = AttachmentThumbnailButton(image: image, canOpen: true) {}
            let size = UIHostingController(rootView: button).sizeThatFits(in: limit)
            #expect(abs(size.width - expected.width) < 1)
            #expect(abs(size.height - expected.height) < 1)
        }
    }

    @Test func longActionsGrowInsteadOfTruncating() {
        let button = Button("Confirm that all three groups match") {}.chirpPrimaryAction()
        let narrow = measure(button, width: 180)
        #expect(narrow.height > measure(button, width: 380).height)
        #expect(narrow.width <= 180)
    }

    @Test func clockCorrectionInstructionsFitNarrowScreensInBothLanguages() async {
        let clock = NetworkClock(query: {
            [NetworkTimeSample(utc: Date().addingTimeInterval(15), received: .now, roundTrip: .zero)]
        })
        await clock.check()
        for language in [AppLanguage.simplifiedChinese, .english] {
            let notice = NetworkClockNotice(clock: clock).environment(\.locale, language.locale)
            let size = measure(notice, width: 240)
            #expect(size.height > 44)
            #expect(size.width <= 240 + pixel)
        }
    }

    @Test func groupsKeepLeadingZerosAndStackBeforeTheyGetCramped() {
        let groups = SASDecimalGroups(decimals: ["00017", "23456", "78901"])
        let wide = measure(groups, width: 390)
        let small = measure(groups, width: 245)
        #expect(small.height > 2 * wide.height)
        #expect(small.width <= 245)
    }

    @Test func memberCardsWrapLongNamesAndFingerprints() {
        let card = PhoneParticipantTile(identity: .friend(label: String(repeating: "Reading group ", count: 4),
                                                          fingerprint: Data(repeating: 3, count: 48), account: Data(count: 32)),
                                        speaking: true, audio: RoomAudioStatus(microphone: true, listening: true))
        #expect(measure(card, width: 156).width <= 156)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func memberVolumeFitsNarrowSheets(language: String) {
        var muted = MemberVolume()
        muted.set(175)
        muted.set(0)
        let controls = MemberVolumeControls(volume: muted, listening: false) { _ in }
            .environment(\.locale, Locale(identifier: language))
        let size = measure(controls, width: 244)
        #expect(size.width <= 244 && size.height > 0)
    }

    @Test(arguments: ["zh-Hans", "en"])
    func verificationFitsNarrowScreens(language: String) {
        let locale = Locale(identifier: language)
        for status in [RoomSecurity.Level.limited, .verified, .pending, .unsafe, .solo] {
            let notice = RoomSecurityBar(security: .init(level: status), invitation: status == .limited, resume: status == .pending) {}.environment(\.locale, locale)
            for type in [DynamicTypeSize.large, .xxxLarge] {
                let size = measure(notice.dynamicTypeSize(type), width: 288)
                #expect(size.width <= 288 + pixel, "\(status) \(type) \(size)")
                #expect(size.height >= 44)
            }
        }
        let controls = RoomJoinControls(call: nil, cancelling: false) {}
            .environment(\.locale, locale).dynamicTypeSize(.accessibility2)
        let size = measure(controls, width: 252)
        #expect(size.width <= 252 + pixel && size.height >= 94)
        let tile = PhoneParticipantTile(identity: .pending(account: Data(count: 32)),
                                        speaking: false, audio: nil)
        #expect(measure(tile, width: 156).width <= 156)
        let guest = RoomIdentity.guest(name: nil, fingerprint: Data(repeating: 9, count: 48), account: Data(count: 32), newDevice: true)
        let unverified = PhoneParticipantTile(identity: guest, speaking: false, audio: nil)
            .environment(\.locale, locale)
        #expect(measure(unverified, width: 156).width <= 156 + pixel)
        #expect(measure(unverified.dynamicTypeSize(.accessibility2), width: 220).width <= 220 + pixel)
        let row = WaitingDisclosure(count: 9, expanded: .constant(false))
            .environment(\.locale, locale)
        #expect(measure(row, width: 248).width <= 248 + pixel)
        #expect(measure(row.dynamicTypeSize(.accessibility2), width: 248).width <= 248 + pixel)
    }

    @Test func memberAudioIconsStayCompact() {
        let on = MemberAudioIndicators(audio: .init(microphone: true, listening: true))
        let off = MemberAudioIndicators(audio: .init(microphone: false, listening: false))
        let unknown = MemberAudioIndicators(audio: nil)
        let size = measure(on, width: 156)
        #expect(size.width < 100)
        #expect(measure(off, width: 156).width == size.width)
        #expect(measure(unknown, width: 156).width < 100)
    }

    @Test func lengthyErrorsLeaveSpaceToCorrectTheProblem() {
        let notice = PhoneNoticeTray {
            Text(verbatim: String(repeating: "Check the connection and try again. ", count: 24))
                .padding()
        }
        let size = measure(notice, width: 320)
        #expect(size.width <= 320)
        #expect(size.height >= 44)
        #expect(size.height <= 164)
    }

    @Test func shortFailuresFitTheirTextAndLongFailuresKeepDismissalReachable() {
        let short = measure(PhoneFailureTray(failure: ClientFailure(.denied), explanation: "无法加入。") {}, width: 320)
        let detail = String(repeating: "Check the room password or contact your administrator. ", count: 8)
        let long = measure(PhoneFailureTray(failure: ClientFailure(.denied), explanation: "\(detail)") {}, width: 320)
        #expect(short.height >= 44)
        #expect(short.height < long.height)
        #expect(long.height <= 164)
        #expect(long.width <= 320)
    }

    @Test func referenceSpacingKeepsTheExactValueAndWrapsOnNarrowScreens() {
        let raw = String(repeating: "0123abcd", count: 12)
        let displayed = ReferenceIdentifier(value: raw).displayValue
        #expect(String(displayed.characters) == raw)
        #expect(displayed.runs.count > 1)
        let opaque = String(repeating: "Aa-_0123", count: 8)
        #expect(ReferenceIdentifier(value: opaque).displayValue == AttributedString(opaque))
        let view = PhoneReferenceValue(title: "最近配对的设备编号", value: raw, share: true)
            .environment(\.locale, Locale(identifier: "en"))
        let narrow = measure(view, width: 240)
        #expect(narrow.width <= 240)
        #expect(narrow.height > measure(view, width: 360).height)
    }

    @Test func actionSymbolsAreAvailableOnTheDevice() {
        for name in ["checkmark.seal", "doc.on.doc", "mic", "mic.fill", "mic.slash.fill", "questionmark",
                     "speaker", "speaker.wave.2.fill", "speaker.slash.fill", "exclamationmark.shield.fill", "clock",
                     "text.badge.plus", "iphone", "headphones", "airplayaudio",
                     "arrow.triangle.swap", "xmark.shield", "lock.rotation", "keyboard.chevron.compact.down",
                     "arrow.down.right.and.arrow.up.left", "person.crop.circle.badge.minus", "ear",
                     "exclamationmark.shield", "lock.shield", "qrcode.viewfinder", "waveform", "wrench.and.screwdriver"] {
            #expect(UIImage(systemName: name) != nil, "Missing symbol \(name)")
        }
    }

    @Test func shortIdentifiersAndAttachmentMenuFitNarrowColumns() {
        let prefix = PhoneIdentifierPrefix(value: "0000ab12cd34")
        let narrow = measure(prefix, width: 88)
        #expect(narrow.width <= 88)
        #expect(narrow.height > measure(prefix, width: 480).height)
        let menu = RoomAttachmentMenu(choosePhoto: {}, chooseFile: {})
        let target = measure(menu, width: 88)
        #expect(target.width >= 44 && target.height >= 44)
    }

    private func incoming(_ text: String) -> ChatMessage {
        ChatMessage(messageID: UUID(), sender: "peer", identity: .friend(label: "Lin", fingerprint: Data(count: 48), account: Data(count: 32)),
                    text: text, time: .now, delivery: .received)
    }

    private func scrollView(in view: UIView) -> UIScrollView? {
        if let scroll = view as? UIScrollView { return scroll }
        for child in view.subviews {
            if let scroll = scrollView(in: child) { return scroll }
        }
        return nil
    }

    #if DEBUG
    private func find<T: UIView>(_ type: T.Type, in view: UIView, matching matches: (T) -> Bool) -> T? {
        if let match = view as? T, matches(match) { return match }
        for child in view.subviews {
            if let match = find(type, in: child, matching: matches) { return match }
        }
        return nil
    }

    @Test(arguments: [true, false])
    func rotatingKeysKeepsTheChatEditorAndMarkedText(continuous: Bool) async throws {
        try await withRotatingChatRoom(continuous: continuous) { call, rotate in
            let app = ApplicationSession(savedInvite: "")
            let host = UIHostingController(rootView: NavigationStack {
                RoomStageView(call: call, title: "Room", app: app)
            }.environment(app))
            let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
            let window = UIWindow(windowScene: scene)
            window.rootViewController = host
            window.makeKeyAndVisible()
            defer { window.isHidden = true }
            // Enter the chat through the same control the user sees on a phone.
            @MainActor func chatPicker() -> UISegmentedControl? {
                find(UISegmentedControl.self, in: host.view) { $0.numberOfSegments == 2 }
            }
            @MainActor func draftField() -> UITextView? { find(UITextView.self, in: host.view) { $0.isEditable } }
            try await wait { chatPicker() != nil || draftField() != nil }
            if let picker = chatPicker() {
                picker.selectedSegmentIndex = 1
                picker.sendActions(for: .valueChanged)
            }
            try await wait { draftField() != nil }
            let editor = try #require(draftField())
            try #require(editor.becomeFirstResponder())
            editor.insertText("等你")
            try await wait { call.chat.draft == "等你" }
            editor.setMarkedText("lai", selectedRange: NSRange(location: 3, length: 0))
            // Let the keyboard and focus animation settle before measuring.
            var original = CGRect.null
            var lastChange = ContinuousClock.now
            try await wait {
                host.view.layoutIfNeeded()
                let frame = editor.convert(editor.bounds, to: window)
                if frame != original { original = frame; lastChange = .now }
                return frame.width > 0 && window.bounds.contains(frame) && lastChange.duration(to: .now) >= .milliseconds(300)
            }
            try await rotate {
                try await Task.sleep(for: .milliseconds(250))
                host.view.layoutIfNeeded()
                try #require(editor.isFirstResponder && editor.isEditable && editor.markedTextRange != nil)
                #expect(editor.convert(editor.bounds, to: window) == original)
                editor.insertText("来")
                try await wait { call.chat.draft == "等你来" }
                #expect(call.canSendChat == continuous)
            }
            host.view.layoutIfNeeded()
            #expect(editor.isFirstResponder && editor.text == "等你来")
            #expect(editor.convert(editor.bounds, to: window) == original)
            #expect(call.canSendChat && call.chat.messages.isEmpty)
        }
    }
    #endif

    @Test func chatReadsOnlyInTheForegroundWithTheLatestMessageVisible() async throws {
        let first = incoming("Hello"), next = incoming(String(repeating: "Long message\n", count: 70))
        let last = incoming("Still reading?")
        var readID: String?
        func transcript(_ messages: [ChatMessage], visible: Bool = true, phase: ScenePhase = .active,
                        height: CGFloat = 260) -> some View {
            RoomChatTranscript(messages: messages, localIdentity: "me", markRead: { readID = $0 })
                .equatable()
                .frame(width: 320, height: height)
                .environment(\.phoneChatVisible, visible)
                .environment(\.scenePhase, phase)
        }
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let window = UIWindow(windowScene: scene)
        let host = UIHostingController(rootView: transcript([first], visible: false))
        window.rootViewController = host
        window.isHidden = false
        defer { window.isHidden = true }
        try await Task.sleep(for: .milliseconds(160))
        #expect(readID == nil)
        host.rootView = transcript([first], phase: .background)
        try await Task.sleep(for: .milliseconds(120))
        #expect(readID == nil)
        host.rootView = transcript([first])
        for _ in 0..<40 where readID == nil { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == first.id)
        // A sheet covers the transcript. The replacement has the same height,
        // so uncovering the chat must also work without a scroll event.
        let replacement = incoming("Hello")
        host.rootView = transcript([replacement], visible: false)
        try await Task.sleep(for: .milliseconds(150))
        #expect(readID == first.id)
        host.rootView = transcript([replacement])
        for _ in 0..<40 where readID != replacement.id { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == replacement.id)
        host.rootView = transcript([first, next])
        for _ in 0..<40 where readID != next.id { try await Task.sleep(for: .milliseconds(50)) }
        let scroll = try #require(scrollView(in: host.view))
        #expect(scroll.contentSize.height > scroll.bounds.height)
        #expect(scroll.contentOffset.y + scroll.bounds.height >= scroll.contentSize.height - 18)
        #expect(readID == next.id)
        // When the keyboard takes space, keep the last row in view.
        host.rootView = transcript([first, next], height: 148)
        try await Task.sleep(for: .milliseconds(200))
        #expect(scroll.bounds.height == 148)
        #expect(scroll.contentOffset.y + scroll.bounds.height >= scroll.contentSize.height - 18)
        scroll.setContentOffset(.zero, animated: false)
        try await Task.sleep(for: .milliseconds(150))
        #expect(scroll.contentOffset.y < 20)
        host.rootView = transcript([first, next, last])
        try await Task.sleep(for: .milliseconds(180))
        #expect(scroll.contentOffset.y < 20)
        #expect(readID == next.id)
        scroll.setContentOffset(CGPoint(x: 0, y: scroll.contentSize.height - scroll.bounds.height), animated: false)
        for _ in 0..<40 where readID != last.id { try await Task.sleep(for: .milliseconds(50)) }
        #expect(readID == last.id)
    }
}
#endif

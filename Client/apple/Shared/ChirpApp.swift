import LiveKit
import SwiftUI

enum ChirpProject {
    static let repositoryURL = URL(string: "https://github.com/YouZiFeiLe/Chirp")!
    static let privacyURL = repositoryURL.appending(path: "blob/main/PRIVACY.md")
}

#if os(macOS)
import AppKit
import Darwin

enum MacDestination: Hashable { case room(String), friends, account, admin }

extension FocusedValues {
    @Entry var chirpDestination: Binding<MacDestination?>?
    @Entry var chirpLoginSettings: Binding<Bool>?
    @Entry var chirpReturnRoomID: String?
    @Entry var chirpChatVisible: Binding<Bool>?
}

private struct WorkspaceCommands: Commands {
    @Environment(\.openWindow) private var openWindow
    @FocusedValue(\.chirpDestination) private var destination
    @FocusedValue(\.chirpLoginSettings) private var loginSettings
    @FocusedValue(\.chirpReturnRoomID) private var returnRoomID
    @FocusedValue(\.chirpChatVisible) private var chatVisible
    @AppStorage(AppLanguage.preferenceKey) private var language = AppLanguage.defaultLanguage

    private func title(_ message: LocalizedMessage) -> String {
        message.localized(in: language.locale)
    }

    var body: some Commands {
        CommandGroup(replacing: .appInfo) {
            Button(title("关于 Chirp")) { openWindow(id: MacAppInstance.aboutID) }
        }
        CommandGroup(replacing: .appSettings) {
            Button(title("设置…")) {
                if let destination { destination.wrappedValue = .account }
                else { loginSettings?.wrappedValue = true }
            }
            .disabled(destination == nil && loginSettings == nil)
        }
        CommandGroup(after: .sidebar) {
            Button(title("好友")) { destination?.wrappedValue = .friends }
                .disabled(destination == nil)
        }
        CommandMenu(title("通话")) {
            Button(title("返回通话")) {
                if let returnRoomID { destination?.wrappedValue = .room(returnRoomID) }
            }
            .disabled(returnRoomID == nil || destination == nil)
            Button(title(chatVisible?.wrappedValue == true ? "隐藏聊天" : "显示聊天")) {
                chatVisible?.wrappedValue.toggle()
            }
            .disabled(chatVisible == nil)
        }
        CommandGroup(replacing: .help) {
            Button(title("Chirp 帮助")) {
                NSWorkspace.shared.open(ChirpProject.repositoryURL)
            }
            .keyboardShortcut("?")
            Link(title("隐私政策与联系方式"), destination: ChirpProject.privacyURL)
        }
    }
}

/// Observe only the main window. Closing a sheet or switching pages must leave audio alone.
private struct MainWindowCloseObserver: NSViewRepresentable {
    let delegate: ChirpAppDelegate

    final class Observer: NSView {
        weak var delegate: ChirpAppDelegate?

        override func viewWillMove(toWindow next: NSWindow?) {
            NotificationCenter.default.removeObserver(self, name: NSWindow.willCloseNotification, object: nil)
            if let next {
                delegate?.mainWindow = next
                NotificationCenter.default.addObserver(self, selector: #selector(closing),
                                                       name: NSWindow.willCloseNotification, object: next)
            }
            super.viewWillMove(toWindow: next)
        }

        @objc private func closing(_ notification: Notification) {
            delegate?.session?.mainWindowClosed()
        }
    }

    func makeNSView(context: Context) -> Observer {
        let observer = Observer()
        observer.delegate = delegate
        return observer
    }
    func updateNSView(_ view: Observer, context: Context) {}
}

enum MacAppInstance {
    static let windowID = "main"
    static let aboutID = "about"
    private static let identifier = Bundle.main.bundleIdentifier ?? "cn.youzifeile.chirp"
    static let reopenNotification = Notification.Name(identifier + ".reopenMainWindow")

    // Keep the descriptor open for the lifetime of the process. Even a crash
    // releases the lock. Never unlink the file while another launch may open it.
    @MainActor static let processLock: FileHandle = {
        do {
            let directory = try FileManager.default.url(
                for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true
            )
            if let lock = try acquire(at: directory.appending(path: identifier + ".lock")) {
                return lock
            }
            reopenExistingInstance()
            exit(EXIT_SUCCESS)
        } catch {
            NSAlert(error: error).runModal()
            exit(EXIT_FAILURE)
        }
    }()

    // Launch Services normally reopens the app. A forced launch or a second
    // copy also needs to restore the window if the user previously closed it.
    @MainActor private static func reopenExistingInstance() {
        let applications = NSRunningApplication.runningApplications(withBundleIdentifier: identifier)
        if let running = applications.first(where: { $0 != .current && $0.isFinishedLaunching }) {
            NSApplication.shared.yieldActivation(to: running)
            running.activate()
        }
        DistributedNotificationCenter.default().postNotificationName(
            reopenNotification, object: nil, userInfo: nil, deliverImmediately: true
        )
    }

    static func acquire(at url: URL) throws -> FileHandle? {
        let fd = Darwin.open(url.path, O_RDWR | O_CREAT | O_EXLOCK | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW, 0o600)
        if fd >= 0 { return FileHandle(fileDescriptor: fd, closeOnDealloc: true) }
        let code = errno
        if code == EWOULDBLOCK { return nil }
        throw POSIXError(POSIXErrorCode(rawValue: code) ?? .EIO)
    }
}

@MainActor final class ChirpAppDelegate: NSObject, NSApplicationDelegate {
    let navigation = MacWindowNavigation()
    private var menuBar: MacMenuBar?
    private var openWindow: OpenWindowAction?
    weak var mainWindow: NSWindow?
    weak var session: ApplicationSession?
    weak var audio: CallAudioController?
    private var quitDeadline: Task<Void, Never>?

    func connect(session: ApplicationSession, audio: CallAudioController, openWindow: OpenWindowAction) {
        self.session = session
        self.audio = audio
        self.openWindow = openWindow
        if menuBar == nil {
            menuBar = MacMenuBar(app: session) { [weak self] action in self?.perform(action) }
        }
    }

    private func perform(_ action: MacMenuAction) {
        switch action {
        case .quit:
            NSApp.terminate(nil)
        case .about:
            openWindow?(id: MacAppInstance.aboutID)
            NSApp.activate()
        case .open:
            showMainWindow()
        case .settings:
            showMainWindow(destination: .account)
        case .call, .progress:
            let room = session?.call?.chat.admission?.roomID ?? session?.roomJoin?.roomID
            showMainWindow(destination: room.map(MacDestination.room))
        }
    }

    private func showMainWindow(destination: MacDestination? = nil) {
        // Raise an existing sheet without navigating away underneath it.
        if mainWindow?.attachedSheet == nil { navigation.pending = destination }
        if NSApp.isHidden { NSApp.unhide(nil) }
        if let window = mainWindow, window.isMiniaturized {
            window.deminiaturize(nil)
            window.makeKeyAndOrderFront(nil)
        } else {
            openWindow?(id: MacAppInstance.windowID)
        }
        NSApp.activate()
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        prepareToQuit { sender.reply(toApplicationShouldTerminate: true) }
    }

    func prepareToQuit(within limit: Duration = .seconds(3), reply: @escaping @MainActor () -> Void)
        -> NSApplication.TerminateReply {
        guard quitDeadline == nil else { return .terminateLater }
        let room = session?.leaveForTermination()
        let microphone = audio?.cancelTest()
        guard room != nil || microphone != nil else { return .terminateNow }

        // AppKit expects one reply, even when a disconnected server never
        // acknowledges a withdrawal or the user chooses Quit a second time.
        var replied = false
        func finish() {
            guard !replied else { return }
            replied = true
            quitDeadline?.cancel()
            quitDeadline = nil
            reply()
        }
        quitDeadline = Task {
            do { try await Task.sleep(for: limit) } catch { return }
            finish()
        }
        Task {
            await room?.value
            await microphone?.value
            finish()
        }
        return .terminateLater
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
    func applicationWillTerminate(_ notification: Notification) { ClientLog.shared.flushAtExit() }
    @objc private func reopenMainWindow(_ note: Notification) {
        showMainWindow()
    }
    func applicationDidFinishLaunching(_ notification: Notification) {
        DistributedNotificationCenter.default().addObserver(
            self, selector: #selector(reopenMainWindow), name: MacAppInstance.reopenNotification, object: nil
        )
    }
}
#endif

@main struct ChirpApp: App {
    @State private var application: ApplicationSession
    #if os(macOS)
    @StateObject private var audio = CallAudioController(hardware: LiveKitAudioHardware())
    @NSApplicationDelegateAdaptor(ChirpAppDelegate.self) private var delegate
    @Environment(\.openWindow) private var openWindow
    #else
    @UIApplicationDelegateAdaptor(SwitcherPrivacyCover.self) private var privacyCover
    #endif

    init() {
        #if os(macOS)
        _ = MacAppInstance.processLock
        #endif
        // LiveKit caches its first logger, even for debug calls during AudioManager setup.
        LiveKitSDK.disableLogging()
        _ = AttachmentCache.shared
        _application = State(initialValue: ApplicationSession())
    }

    var body: some Scene {
        #if os(macOS)
        Window("Chirp", id: MacAppInstance.windowID) {
            root.environment(delegate.navigation)
                .background(MainWindowCloseObserver(delegate: delegate))
                .onAppear {
                    delegate.connect(session: application, audio: audio, openWindow: openWindow)
                }
        }
            .defaultSize(width: 1120, height: 700)
            .commands { WorkspaceCommands() }
        Window("关于 Chirp", id: MacAppInstance.aboutID) {
            MacAboutView().withPresentationPreferences()
                .windowMinimizeBehavior(.disabled)
                .windowFullScreenBehavior(.disabled)
        }
        .windowStyle(.hiddenTitleBar)
        .windowResizability(.contentSize)
        .windowBackgroundDragBehavior(.enabled)
        .defaultPosition(.center)
        .defaultLaunchBehavior(.suppressed)
        .restorationBehavior(.disabled)
        .commandsRemoved()
        #else
        WindowGroup { root }
        #endif
    }
    private var root: some View {
        #if os(macOS)
        let content = ContentView(app: application, audio: audio)
        #else
        let content = ContentView(app: application)
        #endif
        return content.withPresentationPreferences()
            .tint(ChirpTheme.accent)
    }
}

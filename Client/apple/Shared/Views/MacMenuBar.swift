#if os(macOS)
import AppKit
import SwiftUI

/// The main scene may be closed when a menu command arrives. Let its next
/// content view consume the destination after the normal launch selection.
@MainActor @Observable final class MacWindowNavigation {
    var pending: MacDestination?
}

enum MacMenuAction: Int {
    case open, call, progress, settings, about, quit

    @MainActor static func primary(in app: ApplicationSession) -> Self {
        if app.call?.entry.screen == .call { return .call }
        return app.call != nil || app.roomJoin != nil ? .progress : .open
    }

    var title: LocalizedMessage {
        switch self {
        case .open: "打开主窗口"
        case .call: "返回通话"
        case .progress: "返回入房进度"
        case .settings: "设置"
        case .about: "关于 Chirp"
        case .quit: "退出 Chirp"
        }
    }

    var symbol: String {
        switch self {
        case .open: "macwindow"
        case .call: "phone.fill"
        case .progress: "arrow.uturn.backward"
        case .settings: "gearshape"
        case .about: "info.circle"
        case .quit: "power"
        }
    }
}

/// Owned by the application delegate for the lifetime of the process.
/// Only construct the SwiftUI view while the popover is in use.
@MainActor final class MacMenuBar: NSObject, NSPopoverDelegate {
    private let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    private let popover = NSPopover()
    private let app: ApplicationSession
    private let perform: (MacMenuAction) -> Void

    init(app: ApplicationSession, perform: @escaping (MacMenuAction) -> Void) {
        self.app = app
        self.perform = perform
        super.init()
        item.autosaveName = "ChirpStatus"
        if let button = item.button {
            button.image = NSImage(resource: .chirpStatusTemplate)
            button.setAccessibilityLabel("Chirp")
            // Finish tracking the button before the context menu starts tracking clicks.
            button.target = self
            button.action = #selector(clicked)
            button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        }
        popover.behavior = .transient
        popover.hasFullSizeContent = true
        popover.delegate = self
    }

    @objc private func clicked(_ button: NSStatusBarButton) {
        let event = NSApp.currentEvent
        if event?.type == .rightMouseUp || event?.modifierFlags.contains(.control) == true {
            popover.close()
            item.menu = menu()
            button.performClick(nil)
            item.menu = nil
            return
        }
        if popover.isShown { popover.close(); return }
        let panel = MacMenuBarPanel(app: app) { [weak self] action in
            self?.popover.close()
            self?.perform(action)
        }
        let content = panel.withPresentationPreferences()
            .onExitCommand { [weak self] in self?.popover.close() }
        let host = NSHostingController(rootView: content)
        // Starting with a zero frame anchors the arrow at a corner. Reanchor
        // after AppKit supplies the full-size popover's safe area.
        host.view.setFrameSize(host.view.fittingSize)
        popover.contentViewController = host
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        host.view.layoutSubtreeIfNeeded()
        popover.positioningRect = button.bounds
        host.view.window?.makeKey()
        button.state = .on
    }

    func popoverDidClose(_ notification: Notification) {
        item.button?.state = .off
        popover.contentViewController = nil
    }

    private func menu() -> NSMenu {
        let menu = NSMenu()
        let locale = AppLanguage.load().locale
        func add(_ action: MacMenuAction, key: String = "") {
            let entry = menu.addItem(withTitle: action.title.localized(in: locale),
                                     action: #selector(selectItem), keyEquivalent: key)
            entry.image = NSImage(systemSymbolName: action.symbol, accessibilityDescription: nil)
            entry.target = self
            entry.tag = action.rawValue
        }
        add(.open)
        let primary = MacMenuAction.primary(in: app)
        if primary != .open { add(primary) }
        menu.addItem(.separator())
        add(.settings, key: ",")
        add(.about)
        menu.addItem(.separator())
        add(.quit, key: "q")
        return menu
    }

    @objc private func selectItem(_ sender: NSMenuItem) {
        if let action = MacMenuAction(rawValue: sender.tag) { perform(action) }
    }
}
#endif

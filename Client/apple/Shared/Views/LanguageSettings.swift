import SwiftUI

enum AppAppearance: String, CaseIterable {
    case system, light, dark
    static let preferenceKey = "appAppearance"

    var colorScheme: ColorScheme? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }

    var title: LocalizedMessage {
        switch self {
        case .system: "跟随系统"
        case .light: "浅色"
        case .dark: "深色"
        }
    }
}

/// Resolves only presentation state. Never changes the identity of the app,
/// login session, room watcher, call controller, sheets, or authentication task.
private struct PresentationPreferences: ViewModifier {
    let systemScheme: ColorScheme?
    @AppStorage(AppAppearance.preferenceKey) private var appearance = AppAppearance.system
    @AppStorage(AppLanguage.preferenceKey) private var language = AppLanguage.defaultLanguage
    @Environment(\.scenePhase) private var scenePhase
    @State private var preferredLanguages = Locale.preferredLanguages

    func body(content: Content) -> some View {
        content
            .preferredColorScheme(appearance.colorScheme ?? systemScheme)
            .environment(\.locale, language.resolved(preferredLanguages: preferredLanguages).locale)
            .onChange(of: scenePhase) { _, phase in
                if phase == .active { preferredLanguages = Locale.preferredLanguages }
            }
            .onReceive(NotificationCenter.default.publisher(for: NSLocale.currentLocaleDidChangeNotification)) { _ in
                preferredLanguages = Locale.preferredLanguages
            }
    }
}

extension View {
    func withPresentationPreferences(systemScheme: ColorScheme? = nil) -> some View {
        modifier(PresentationPreferences(systemScheme: systemScheme))
    }
    func messageHelp(_ message: LocalizedMessage) -> some View { modifier(MessageModifier(message: message, kind: .help)) }
    func messageAccessibilityLabel(_ message: LocalizedMessage) -> some View { modifier(MessageModifier(message: message, kind: .label)) }
    func messageAccessibilityValue(_ message: LocalizedMessage) -> some View { modifier(MessageModifier(message: message, kind: .value)) }
    func messageAccessibilityHint(_ message: LocalizedMessage) -> some View { modifier(MessageModifier(message: message, kind: .hint)) }
    func messageNavigationTitle(_ message: LocalizedMessage) -> some View { modifier(MessageModifier(message: message, kind: .title)) }
}

private struct MessageModifier: ViewModifier {
    enum Kind { case help, label, value, hint, title }
    @Environment(\.locale) private var locale
    let message: LocalizedMessage
    let kind: Kind

    @ViewBuilder func body(content: Content) -> some View {
        let text = Text(verbatim: message.localized(in: locale))
        switch kind {
        case .help: content.help(text)
        case .label: content.accessibilityLabel(text)
        case .value: content.accessibilityValue(text)
        case .hint: content.accessibilityHint(text)
        case .title: content.navigationTitle(text)
        }
    }
}

struct AppearancePicker: View {
    @AppStorage(AppAppearance.preferenceKey) private var appearance = AppAppearance.system

    var body: some View {
        Picker(selection: $appearance) {
            ForEach(AppAppearance.allCases, id: \.self) { option in
                MessageText(option.title).tag(option)
            }
        } label: {
            MessageLabel("外观", systemImage: "circle.lefthalf.filled")
                #if os(iOS)
                .labelStyle(SettingsLabel(pose: .palette, tint: ChirpTheme.violet.fill))
                #endif
        }
        .pickerStyle(.menu)
        #if os(iOS)
        .frame(minHeight: 44)
        #endif
        .accessibilityIdentifier("app-appearance-picker")
    }
}

struct LanguagePicker: View {
    var title: LocalizedMessage = "语言 / Language"
    @AppStorage(AppLanguage.preferenceKey) private var language = AppLanguage.defaultLanguage
    @Environment(\.locale) private var locale
    var body: some View {
        Picker(selection: $language) {
            ForEach(AppLanguage.allCases, id: \.self) { option in name(option).tag(option) }
        } label: {
            MessageLabel(title, systemImage: "globe")
                #if os(iOS)
                .labelStyle(SettingsLabel(pose: .language, tint: ChirpTheme.hero))
                #endif
        }
        .pickerStyle(.menu)
        #if os(iOS)
        .frame(minHeight: 44)
        #endif
        .accessibilityIdentifier("app-language-picker")
    }

    private func name(_ option: AppLanguage) -> Text {
        switch option {
        case .simplifiedChinese: Text(verbatim: "简体中文")
        case .english: Text(verbatim: "English")
        case .system: Text(verbatim: LocalizedMessage("跟随系统").localized(in: locale))
        }
    }
}

struct MessageText: View {
    @Environment(\.locale) private var locale
    let message: LocalizedMessage

    init(_ message: LocalizedMessage) { self.message = message }

    var body: some View { Text(verbatim: message.localized(in: locale)) }
}

struct MessageLabel: View {
    let message: LocalizedMessage
    let systemImage: String

    init(_ message: LocalizedMessage, systemImage: String) {
        self.message = message; self.systemImage = systemImage
    }

    var body: some View { Label { MessageText(message) } icon: { Image(systemName: systemImage) } }
}

struct FailureText: View {
    @Environment(\.locale) private var locale
    let failure: ClientFailure

    init(_ failure: ClientFailure) { self.failure = failure }

    var body: some View { Text(verbatim: failure.localized(in: locale)) }
}

#if os(macOS)
import AppKit
import SwiftUI

/// macOS sizes a shared toolbar background from the item's intrinsic width.
/// Keep the glass on the button itself and reserve the toolbar inset outside it.
struct MacToolbarIconItem<Content: View>: ToolbarContent {
    @ViewBuilder let content: () -> Content

    var body: some ToolbarContent {
        ToolbarItem(placement: .primaryAction) {
            content().buttonStyle(MacToolbarIconStyle()).padding(.horizontal, 4)
        }
        .sharedBackgroundVisibility(.hidden)
    }
}

/// The symbol, glass and pointer target share one square in every state.
struct MacToolbarIconStyle: ButtonStyle {
    static let side: CGFloat = 36
    @Environment(\.isEnabled) private var enabled
    @Environment(\.appearsActive) private var active
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let highlight = enabled && active && (hovered || configuration.isPressed)
        let tint = highlight ? ChirpTheme.accent.opacity(configuration.isPressed ? 0.22 : 0.11) : nil
        configuration.label
            .labelStyle(.iconOnly)
            .font(.system(size: 17, weight: .medium))
            .imageScale(.medium)
            .foregroundStyle(enabled && active ? ChirpTheme.ink : ChirpTheme.muted)
            .frame(width: Self.side, height: Self.side, alignment: .center)
            .glassEffect(.regular.tint(tint), in: .circle)
            .overlay {
                if contrast == .increased {
                    Circle().strokeBorder(ChirpTheme.border).allowsHitTesting(false)
                }
            }
            .contentShape([.interaction, .focusEffect], Circle())
            .onHover { hovered = $0 }
    }
}

struct MacPermissionHelp: View {
    let message: LocalizedStringKey

    var body: some View {
        VStack(spacing: 12) {
            Text(message).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
            if let url = NSWorkspace.shared.urlForApplication(withBundleIdentifier: "com.apple.systempreferences") {
                Button("打开系统设置") { NSWorkspace.shared.open(url) }
                    .chirpPrimaryAction()
            }
        }
    }
}

struct MacSectionIcon: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 11) {
            configuration.icon
                .font(.system(size: 15, weight: .medium))
                .foregroundStyle(ChirpTheme.accent)
                .frame(width: 26, height: 26)
            configuration.title
                .foregroundStyle(ChirpTheme.ink)
        }
        .padding(.vertical, 2)
    }
}

enum MacCallShortcutPlacement {
    case hidden, sidebar, detail

    init(roomID: String?, selection: MacDestination?, columns: NavigationSplitViewVisibility) {
        guard let roomID, selection != .room(roomID) else {
            self = .hidden
            return
        }
        self = columns == .detailOnly ? .detail : .sidebar
    }
}

/// Keep the chat heading, transcript, input and background on the same column.
struct MacRoomLayout {
    let width: CGFloat
    let accessible: Bool

    var wide: Bool { width >= (accessible ? 920 : 660) }
    var inset: CGFloat { width < 760 ? 12 : 20 }

    var chatWidth: CGFloat {
        if wide { return min(500, max(294, (width * 0.435).rounded())) }
        // Single-pane chat still leaves room for all four controls alongside the editor.
        return max(0, width - 216)
    }

    func compactControls(chatVisible: Bool) -> Bool {
        accessible || width - (chatVisible ? chatWidth : 0) - 2 * inset < 410
    }
}

/// Follow the system selection when keyboard focus moves to a different pane.
struct MacSidebarLabel: LabelStyle {
    var iconWidth: CGFloat = 22
    @Environment(\.backgroundProminence) private var prominence

    func makeBody(configuration: Configuration) -> some View {
        let highlighted = prominence == .increased
        HStack(spacing: 11) {
            configuration.icon.font(.system(size: 16, weight: .medium)).frame(width: iconWidth)
                .foregroundStyle(highlighted ? ChirpTheme.onAccent : ChirpTheme.icon)
            configuration.title
                // The list supplies selection prominence to the label style. Resolve
                // both levels here so subtitles and counts switch with the title.
                .foregroundStyle(highlighted ? ChirpTheme.onAccent : ChirpTheme.ink,
                                 highlighted ? ChirpTheme.onAccent : ChirpTheme.secondary)
        }
        .padding(.leading, 3)
    }
}

struct MacCategoryPicker<Selection: Hashable>: View {
    struct Option: Identifiable {
        let id: Selection
        let title: LocalizedStringKey
        let icon: String
        let identifier: String
        var count = 0
    }

    @Binding var selection: Selection
    let options: [Option]
    @Environment(\.isEnabled) private var enabled
    @FocusState private var focused: Selection?

    var body: some View {
        // Keep the count and titles on one line. Drop the icons as a group.
        ViewThatFits(in: .horizontal) {
            buttons.labelStyle(.titleAndIcon)
            buttons.labelStyle(.titleOnly)
        }
        .padding(4)
        .background(ChirpTheme.surfaceSubtle, in: .capsule)
        .overlay { Capsule().strokeBorder(ChirpTheme.separator, lineWidth: 0.6).allowsHitTesting(false) }
        .accessibilityElement(children: .contain)
        .onMoveCommand { direction in
            guard enabled, direction == .left || direction == .right,
                  let index = options.firstIndex(where: { $0.id == selection }) else { return }
            let next = index + (direction == .left ? -1 : 1)
            guard options.indices.contains(next) else { return }
            selection = options[next].id
            focused = selection
        }
    }

    private var buttons: some View {
        HStack(spacing: 4) {
            ForEach(options) { option in
                let selected = selection == option.id
                Button { selection = option.id } label: {
                    HStack(spacing: 6) {
                        Label(option.title, systemImage: option.icon)
                            .symbolVariant(selected ? .fill : .none)
                        if option.count > 0 {
                            Text(option.count, format: .number)
                                .font(.caption.bold()).monospacedDigit()
                                .foregroundStyle(ChirpTheme.onAccent)
                                .padding(.horizontal, 6).frame(minWidth: 19, minHeight: 19)
                                .background(ChirpTheme.accent, in: .capsule)
                                .fixedSize()
                        }
                    }
                    .font(.body.weight(.semibold))
                    .fixedSize()
                    .padding(.horizontal, 9)
                    .frame(maxWidth: .infinity, minHeight: 36)
                }
                .buttonStyle(TabStyle(selected: selected))
                .focused($focused, equals: option.id)
                .accessibilityAddTraits(selected ? .isSelected : [])
                .accessibilityIdentifier(option.identifier)
            }
        }
    }

    private struct TabStyle: ButtonStyle {
        let selected: Bool
        @Environment(\.isEnabled) private var enabled
        @State private var hovered = false

        func makeBody(configuration: Configuration) -> some View {
            let highlight = enabled && (configuration.isPressed || hovered)
            configuration.label
                .foregroundStyle(selected ? ChirpTheme.accent : ChirpTheme.secondary)
                .background {
                    Capsule()
                        .fill(selected ? ChirpTheme.surface : highlight ? ChirpTheme.hover : .clear)
                        .shadow(color: selected ? ChirpTheme.shadow : .clear, radius: 3, y: 1)
                }
                .contentShape([.interaction, .focusEffect], Capsule())
                .onHover { hovered = $0 }
        }
    }
}

/// Only for public identifiers. Copy the exact bytes on explicit request and
/// keep this pasteboard write local to the Mac.
struct MacReferenceValue: View {
    let title: LocalizedStringKey
    let value: String
    var share = false
    var showsHeading = true
    @State private var copied: Bool?
    @Environment(\.locale) private var locale

    var displayValue: AttributedString { ReferenceIdentifier(value: value).displayValue }

    private var actions: some View {
        HStack(spacing: 8) {
            Button(action: copy) {
                Label(copied == true ? "已复制" : "复制", systemImage: copied == true ? "checkmark" : "doc.on.doc")
                    .labelStyle(.titleAndIcon)
            }
            .accessibilityHint(Text(title))
            .help("复制到这台 Mac")
            if share {
                ShareLink(item: value) { Label("分享", systemImage: "square.and.arrow.up") }
                    .labelStyle(.titleAndIcon).accessibilityHint(Text(title)).help("分享")
            }
        }
        .macAction(.neutral, compact: true)
    }

    private var identifier: some View {
        IdentifierLayout(groups: ReferenceIdentifier(value: value).hexGroups) {
            Text(displayValue)
                .font(.body.monospaced()).lineSpacing(5)
                .foregroundStyle(ChirpTheme.ink).textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
        .environment(\.layoutDirection, .leftToRight)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(12)
        .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 9))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if showsHeading {
                HStack(spacing: 8) {
                    Text(title).font(.body.weight(.medium))
                    Spacer(minLength: 4)
                    actions
                }
                identifier
            } else {
                HStack(alignment: .center, spacing: 10) {
                    identifier
                    actions.fixedSize()
                }
            }
            if copied == false {
                Text("复制失败，请选中文字后复制。").foregroundStyle(ChirpTheme.danger.foreground)
            }
        }
        .padding(.vertical, 4).privacySensitive()
        .onChange(of: value) { copied = nil }
        .task(id: copied) {
            guard copied == true else { return }
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            copied = nil
        }
    }

    private func copy() {
        let board = NSPasteboard.general
        board.prepareForNewContents(with: .currentHostOnly)
        let success = board.setString(value, forType: .string)
        copied = success
        let result: LocalizedMessage = success ? "已复制" : "复制失败，请选中文字后复制。"
        AccessibilityNotification.Announcement(result.localized(in: locale)).post()
    }
}

enum MacFormRole { case row, heading, link, plain }

extension ContainerValues {
    @Entry var macFormRole: MacFormRole = .row
}

/// Each section owns one surface. Let headings and action groups sit directly
/// on the canvas, without a second rounded background behind their controls.
struct MacForm<Content: View>: View {
    let content: Content
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                ForEach(sections: content) { section in
                    if !section.content.isEmpty {
                        group(section)
                    }
                }
            }
            .padding(22)
            .frame(maxWidth: 760, alignment: .leading)
            .frame(maxWidth: .infinity)
        }
        .clipped()
        .controlSize(.regular)
        .toggleStyle(.switch)
        .labeledContentStyle(MacFormValueStyle())
        .disclosureGroupStyle(MacFormDisclosureStyle())
        .foregroundStyle(ChirpTheme.ink)
        .background(ChirpTheme.canvas)
        .tint(ChirpTheme.link)
    }

    private func group(_ section: SectionConfiguration) -> some View {
        let hasHeading = section.content.first?.containerValues.macFormRole == .heading
        let rows = section.content.dropFirst(hasHeading ? 1 : 0)
        return VStack(alignment: .leading, spacing: 9) {
            if hasHeading { section.content.first }
            if !section.header.isEmpty {
                section.header.font(.headline)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
            }
            if rows.first?.containerValues.macFormRole == .plain {
                ForEach(rows) { row in row }
            } else if !rows.isEmpty {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(rows) { row in
                        let link = row.containerValues.macFormRole == .link
                        VStack(spacing: 0) {
                            if row.id != rows.first?.id {
                                Rectangle().fill(ChirpTheme.separator).frame(height: 1 / displayScale)
                                    .padding(.horizontal, 15)
                            }
                            row.frame(maxWidth: .infinity, minHeight: 28, alignment: .leading)
                                .padding(.horizontal, link ? 4 : 15).padding(.vertical, link ? 4 : 10)
                        }
                    }
                }
                .macPanel()
            }
            if !section.footer.isEmpty {
                section.footer.font(.callout).lineSpacing(2)
                    .foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

struct MacFormDisclosureStyle: DisclosureGroupStyle {
    func makeBody(configuration: Configuration) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Button { configuration.isExpanded.toggle() } label: {
                configuration.label
            }
            .buttonStyle(MacNavigationRowStyle(expanded: configuration.isExpanded))
            .accessibilityValue(configuration.isExpanded ? Text("已展开") : Text("已收起"))
            .padding(.horizontal, -10)
            .padding(.vertical, -4)
            if configuration.isExpanded {
                configuration.content
            }
        }
    }
}

struct MacFormValueStyle: LabeledContentStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 12) {
            configuration.label.layoutPriority(1)
            Spacer(minLength: 0)
            configuration.content
        }
    }
}

/// Keep the status intact when a translated description needs a second line.
struct MacNavigationValueStyle: LabeledContentStyle {
    func makeBody(configuration: Configuration) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 10) {
                configuration.label.fixedSize()
                Spacer(minLength: 0)
                configuration.content.fixedSize()
            }
            VStack(alignment: .leading, spacing: 0) {
                configuration.label
                configuration.content.padding(.leading, 37).padding(.bottom, 5)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

struct MacPageHeading: View {
    let title: LocalizedStringKey
    let symbol: String

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: symbol)
                .font(.system(size: 19, weight: .medium)).foregroundStyle(ChirpTheme.accent)
                .frame(width: 26).accessibilityHidden(true)
            Text(title).font(.title.weight(.semibold))
                .foregroundStyle(ChirpTheme.ink)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(.vertical, 5)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityAddTraits(.isHeader)
        .containerValue(\.macFormRole, .heading)
    }
}

/// Keep long notices reachable without covering the call or sheet controls.
struct MacInlineNotice<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        ViewThatFits(in: .vertical) {
            content().fixedSize(horizontal: false, vertical: true)
            ScrollView { content() }
        }
        .frame(maxWidth: 716, maxHeight: 148)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.horizontal, 22).padding(.top, 12)
        .frame(maxWidth: .infinity)
    }
}

extension View {
    func macWindowSurface() -> some View {
        toolbarBackgroundVisibility(.hidden, for: .windowToolbar)
            .scrollEdgeEffectHidden(for: .top)
    }

    /// Style content actions locally. Toolbar, menu and disclosure controls draw their own chrome.
    func macAction(_ tone: ChirpButtonStyle<RoundedRectangle>.Tone, compact: Bool = false) -> some View {
        let shape = RoundedRectangle(cornerRadius: compact ? 8 : 10, style: .continuous)
        return buttonStyle(ChirpButtonStyle(shape: shape, tone: tone, fullSize: true, compact: compact))
    }

    /// Put the action next to its subject. Long labels can use the full width.
    func macActionRow<Label: View>(@ViewBuilder label: () -> Label) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                label().fixedSize()
                Spacer(minLength: 0)
                self.fixedSize()
            }
            VStack(alignment: .leading, spacing: 10) {
                label().fixedSize(horizontal: false, vertical: true)
                self
            }
        }
    }

    func macStandardAction() -> some View { macAction(.neutral) }
    func macSecondaryAction() -> some View { macAction(.secondary) }
    func macDestructiveAction() -> some View { macAction(.quietDanger) }

    func macSidebarItem(_ destination: MacDestination, selection: MacDestination?) -> some View {
        // Track the full row, including badges, and leave selection to the native list.
        tag(destination)
            .listRowBackground(
                MacHoverHighlight(shape: RoundedRectangle(cornerRadius: 8, style: .continuous),
                                  fill: ChirpTheme.hover, selected: selection == destination)
                    .padding(.horizontal, 10)
            )
    }

    func macPanel(radius: CGFloat = 14) -> some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        return background(ChirpTheme.surface, in: shape)
            .overlay { shape.strokeBorder(ChirpTheme.separator, lineWidth: 0.6).allowsHitTesting(false) }
    }

    func macSheetFooter() -> some View {
        macStandardAction()
            .padding(.horizontal, 20).padding(.vertical, 14)
            .frame(maxWidth: .infinity, alignment: .trailing)
            .background(ChirpTheme.raised)
            .overlay(alignment: .top) { Divider().overlay(ChirpTheme.separator) }
            .controlSize(.large)
    }
}
#endif

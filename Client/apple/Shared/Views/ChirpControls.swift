import SwiftUI

extension View {
    /// Put the action next to its subject. Long labels can use the full width.
    func adaptiveActionRow<Label: View>(@ViewBuilder label: () -> Label) -> some View {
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

    func chirpBorderedButtons() -> some View {
        #if os(macOS)
        macStandardAction()
        #else
        buttonStyle(.bordered)
        #endif
    }

    func chirpNavigationRow() -> some View {
        #if os(macOS)
        buttonStyle(MacNavigationRowStyle()).containerValue(\.macFormRole, .link)
        #else
        chirpPlainHover(padding: 8)
        #endif
    }

    func chirpPlainHover(padding: CGFloat = 0) -> some View {
        #if os(macOS)
        background {
            MacHoverHighlight(shape: RoundedRectangle(cornerRadius: 7, style: .continuous))
                .padding(-padding)
        }
        #else
        self
        #endif
    }

    func chirpPrimaryAction(destructive: Bool = false) -> some View {
        #if os(macOS)
        macAction(destructive ? .danger : .primary)
        #else
        buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 16),
                                     tone: destructive ? .danger : .primary, fullSize: true))
        #endif
    }

    func chirpNotice(_ status: ChirpTheme.Status, radius: CGFloat = 12) -> some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        return foregroundStyle(status.foreground)
            .tint(status.foreground)
            .background(status.background, in: shape)
            .overlay { shape.strokeBorder(status.border.opacity(0.26)).allowsHitTesting(false) }
    }

    func chirpSheet() -> some View {
        tint(ChirpTheme.link)
            .presentationBackground(ChirpTheme.raised)
            #if os(macOS)
            .macWindowSurface()
            #endif
    }

    /// The padding focuses the native editor without intercepting text selection.
    func chirpInput(isFocused: Bool, invalid: Bool = false, focus: @escaping () -> Void) -> some View {
        modifier(ChirpInputStyle(focused: isFocused, invalid: invalid, focus: focus))
    }

    func chirpInputOutline(radius: CGFloat, focused: Bool, invalid: Bool,
                           hovered: Bool = false, showIdleBorder: Bool = true) -> some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        let outline = invalid ? ChirpTheme.danger.border : focused || hovered ? ChirpTheme.focusRing : ChirpTheme.border
        return overlay {
            if focused {
                shape.stroke(ChirpTheme.focusRing.opacity(0.17), lineWidth: 4)
                    .padding(-1).allowsHitTesting(false)
            }
            if showIdleBorder || focused || invalid || hovered {
                shape.strokeBorder(outline, lineWidth: focused ? 2 : 1).allowsHitTesting(false)
            }
            if focused && invalid {
                shape.stroke(ChirpTheme.focusRing, lineWidth: 2).padding(-3).allowsHitTesting(false)
            }
        }
    }
}

private struct ChirpInputStyle: ViewModifier {
    let focused: Bool
    let invalid: Bool
    let focus: () -> Void
    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    func body(content: Content) -> some View {
        #if os(iOS)
        let radius: CGFloat = 14
        #else
        let radius: CGFloat = 10
        #endif
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        content.textFieldStyle(.plain)
            .font(.body)
            .foregroundStyle(enabled ? ChirpTheme.ink : ChirpTheme.disabledForeground)
            .tint(ChirpTheme.accent)
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            #if os(iOS)
            .frame(minHeight: 48)
            #else
            .frame(minHeight: 38)
            #endif
            .background {
                shape.fill(enabled ? ChirpTheme.surface : ChirpTheme.disabledBackground)
                    .onTapGesture { if enabled { focus() } }
                    .accessibilityHidden(true)
            }
            .chirpInputOutline(radius: radius, focused: focused && enabled, invalid: invalid && enabled, hovered: hovered && enabled)
            .onHover { hovered = $0 }
    }
}

struct ChirpDestructiveButton: View {
    #if os(macOS)
    @Environment(\.controlSize) private var controlSize
    #endif
    let title: LocalizedStringKey
    let action: () -> Void

    init(_ title: LocalizedStringKey, action: @escaping () -> Void) {
        self.title = title
        self.action = action
    }

    var body: some View {
        #if os(macOS)
        Button(title, role: .destructive, action: action).macAction(.quietDanger, compact: controlSize == .small)
        #else
        Button(title, role: .destructive, action: action)
            .phoneAction(.quietDanger, expand: true)
        #endif
    }
}

/// Change the fill on press. Fading the entire label also fades text and focus cues.
struct ChirpButtonStyle<S: InsettableShape>: ButtonStyle {
    enum Tone {
        case primary, danger, secondary, neutral, quietDanger, teal, violet
        #if os(macOS)
        case link
        #endif
    }

    let shape: S
    let tone: Tone
    var fullSize = false
    @Environment(\.isEnabled) private var enabled
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var compact = false
    #if os(iOS)
    var outlined = false
    @Environment(\.isFocused) private var focused
    #endif
    @State private var hovered = false

    private func colors(pressed: Bool) -> (ink: Color, fill: Color, border: Color) {
        guard enabled else {
            #if os(macOS)
            return (ChirpTheme.disabledForeground, ChirpTheme.disabledBackground,
                    contrast == .increased ? ChirpTheme.border : ChirpTheme.separator)
            #else
            return (ChirpTheme.disabledForeground, ChirpTheme.disabledBackground,
                    contrast == .increased ? ChirpTheme.border : .clear)
            #endif
        }
        switch tone {
        case .teal, .violet:
            let swatch = tone == .teal ? ChirpTheme.teal : ChirpTheme.violet
            let fill = swatch.fill.opacity(pressed ? 1 : hovered ? 0.94 : 0.65)
            let outline = swatch.ink.opacity(contrast == .increased ? 1 : pressed ? 0.8 : hovered ? 0.5 : 0.18)
            return (swatch.ink, fill, outline)
        #if os(macOS)
        case .link:
            let fill = pressed ? ChirpTheme.selectedBackground : hovered ? ChirpTheme.hover : .clear
            return (ChirpTheme.accent, fill, hovered && contrast == .increased ? ChirpTheme.focusRing : .clear)
        #endif
        case .primary:
            return (ChirpTheme.onAccent, pressed ? ChirpTheme.accentActive
                    : hovered ? ChirpTheme.accentHover : ChirpTheme.accent, .clear)
        case .danger:
            return (ChirpTheme.onAccent, pressed ? ChirpTheme.destructiveActive
                    : hovered ? ChirpTheme.destructiveHover : ChirpTheme.danger.foreground, .clear)
        case .quietDanger:
            let danger = ChirpTheme.danger
            if pressed { return (ChirpTheme.onAccent, danger.foreground, .clear) }
            return (danger.foreground, danger.background,
                    hovered || contrast == .increased ? danger.border : danger.border.opacity(0.32))
        case .secondary, .neutral:
            let accented = tone == .secondary
            let idle = accented ? ChirpTheme.accentSubtle : ChirpTheme.controlFill
            let fill = pressed ? ChirpTheme.selectedBackground : hovered ? ChirpTheme.hover : idle
            #if os(macOS)
            let outline = accented ? ChirpTheme.accent.opacity(0.26) : ChirpTheme.controlBorder
            #else
            let outline = outlined ? (accented ? ChirpTheme.accent.opacity(0.26) : ChirpTheme.border.opacity(0.33)) : .clear
            #endif
            let border = pressed || hovered ? ChirpTheme.focusRing : contrast == .increased ? ChirpTheme.border : outline
            return (accented ? ChirpTheme.selectedForeground : ChirpTheme.ink, fill, border)
        }
    }

    func makeBody(configuration: Configuration) -> some View {
        let colors = colors(pressed: configuration.isPressed)
        label(configuration.label)
            .foregroundStyle(colors.ink)
            .tint(colors.ink)
            .background(colors.fill, in: shape)
            .overlay {
                shape.strokeBorder(colors.border).allowsHitTesting(false)
                #if os(iOS)
                if focused && enabled {
                    shape.stroke(ChirpTheme.focusRing, lineWidth: 2).padding(-3).allowsHitTesting(false)
                }
                #endif
            }
            #if os(macOS)
            .contentShape([.interaction, .focusEffect], shape)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.12), value: hovered)
            #else
            .contentShape(shape)
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.98 : 1)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.12), value: configuration.isPressed)
            #endif
            .onHover { hovered = $0 }
    }

    @ViewBuilder private func label(_ content: Configuration.Label) -> some View {
        if fullSize || compact {
            content.multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                #if os(macOS)
                .font(compact ? .callout.weight(.medium) : .body.weight(.semibold))
                .padding(.horizontal, compact ? 10 : 15)
                .padding(.vertical, 2)
                .frame(minWidth: compact ? 28 : 72, minHeight: compact ? 30 : 36)
                #else
                .font(compact ? .subheadline.weight(.semibold) : .headline)
                .padding(.horizontal, compact ? 12 : 16).padding(.vertical, compact ? 8 : 12)
                .frame(minWidth: 44, maxWidth: fullSize ? .infinity : nil, minHeight: compact ? 44 : 52)
                #endif
        } else {
            content
        }
    }
}

#if os(macOS)
struct MacNavigationRowStyle: ButtonStyle {
    var expanded: Bool?
    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let shape = RoundedRectangle(cornerRadius: 10, style: .continuous)
        HStack(spacing: 10) {
            configuration.label.frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: expanded.map { $0 ? "chevron.up" : "chevron.down" } ?? "chevron.forward")
                .font(.callout.weight(.semibold))
                .foregroundStyle(ChirpTheme.icon).accessibilityHidden(true)
        }
        .padding(.horizontal, 11).padding(.vertical, 3)
        .frame(minHeight: 40)
        .opacity(enabled ? 1 : 0.6)
        .background(configuration.isPressed ? ChirpTheme.selectedBackground :
                    hovered && enabled ? ChirpTheme.hover : .clear, in: shape)
        .contentShape([.interaction, .focusEffect], shape)
        .onHover { hovered = $0 }
    }
}

/// Only the colors change on hover. Keep tracking outside hit testing so clicks reach the control.
struct MacHoverHighlight<S: InsettableShape>: View {
    let shape: S
    var fill = ChirpTheme.accent.opacity(0.08)
    var selected = false
    @Environment(\.isEnabled) private var enabled
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var hovered = false

    var body: some View {
        let highlighted = enabled && hovered && !selected
        shape
            .fill(highlighted ? fill : .clear)
            .strokeBorder(highlighted && contrast == .increased ? ChirpTheme.focusRing : .clear)
            .allowsHitTesting(false)
            .onHover { hovered = $0 }
    }
}

/// Use one contour for the fill, stroke, hit testing and native keyboard focus.
struct MacCardButtonStyle: ButtonStyle {
    enum Surface {
        case navigation(selected: Bool)
        case signIn
        case notice(ChirpTheme.Status)
        case callShortcut
        case thumbnail
    }

    static let shape = RoundedRectangle(cornerRadius: 12, style: .continuous)
    let surface: Surface
    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let appearance = appearance(pressed: enabled && configuration.isPressed)
        configuration.label
            .opacity(enabled ? 1 : 0.65)
            .background(appearance.fill, in: Self.shape)
            .overlay {
                Self.shape.strokeBorder(appearance.border, lineWidth: appearance.width)
                    .allowsHitTesting(false)
            }
            .contentShape([.interaction, .focusEffect], Self.shape)
            .onHover { hovered = $0 }
    }

    private func appearance(pressed: Bool) -> (fill: Color, border: Color, width: CGFloat) {
        let hover = enabled && hovered
        let border: Color = pressed ? ChirpTheme.accent : ChirpTheme.focusRing
        switch surface {
        case .notice(let tone):
            return (tone.background, pressed || hover ? tone.border : tone.border.opacity(0.34), pressed ? 2 : 1)
        case .signIn:
            let fill = pressed ? ChirpTheme.selectedBackground : hover ? ChirpTheme.hover : ChirpTheme.surface
            return (fill, hover || pressed ? border : ChirpTheme.separator, 1)
        case .navigation(let selected):
            if pressed { return (ChirpTheme.selectedBackground, ChirpTheme.accent.opacity(0.5), 1) }
            if selected { return (ChirpTheme.selectedBackground, ChirpTheme.accent.opacity(0.24), 1) }
            return hover ? (ChirpTheme.hover, border.opacity(0.18), 1) : (.clear, .clear, 0)
        case .callShortcut:
            return (pressed ? ChirpTheme.selectedBackground : ChirpTheme.accentSubtle,
                    pressed || hover ? border : ChirpTheme.accent.opacity(0.22), pressed ? 2 : 1)
        case .thumbnail:
            return (.clear, pressed || hover ? border : ChirpTheme.separator, pressed ? 2 : hover ? 1 : 0.5)
        }
    }
}
#else
struct ChirpInteractiveCardStyle: ButtonStyle {
    var radius: CGFloat = 16
    var showsIdleBorder = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isFocused) private var focused
    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    var shape: RoundedRectangle { RoundedRectangle(cornerRadius: radius, style: .continuous) }

    func makeBody(configuration: Configuration) -> some View {
        let pressed = configuration.isPressed
        configuration.label
            .overlay {
                if enabled && (focused || pressed || hovered) {
                    shape.strokeBorder(pressed ? ChirpTheme.accent : ChirpTheme.focusRing,
                                       lineWidth: focused || pressed ? 2 : 1)
                        .allowsHitTesting(false)
                } else if showsIdleBorder {
                    shape.strokeBorder(ChirpTheme.separator, lineWidth: 0.5)
                        .allowsHitTesting(false)
                }
            }
            .scaleEffect(pressed && !reduceMotion ? 0.985 : 1)
            // Keep very narrow thumbnails tappable without stretching their outline.
            .frame(minWidth: 44, minHeight: 44)
            .contentShape(shape)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.16), value: pressed)
            .onHover { hovered = $0 }
    }
}
#endif

// MARK: - Unified Status Pills, Cover Badges & Liquid Glass Chrome

struct ChirpStatusPill: View {
    let text: Text
    var symbol: String? = nil
    let tone: ChirpTheme.Status
    @Environment(\.colorSchemeContrast) private var contrast

    init(_ title: LocalizedStringKey, symbol: String? = nil, tone: ChirpTheme.Status = ChirpTheme.info) {
        self.text = Text(title)
        self.symbol = symbol
        self.tone = tone
    }

    init(message: LocalizedMessage, symbol: String? = nil, tone: ChirpTheme.Status = ChirpTheme.info) {
        self.text = Text(verbatim: "")
        self.symbol = symbol
        self.tone = tone
        self.localizedMessage = message
    }

    init(verbatim: String, symbol: String? = nil, tone: ChirpTheme.Status = ChirpTheme.info) {
        self.text = Text(verbatim: verbatim)
        self.symbol = symbol
        self.tone = tone
    }

    private var localizedMessage: LocalizedMessage?

    var body: some View {
        HStack(spacing: 4) {
            if let symbol {
                Image(systemName: symbol)
                    .font(.caption2.weight(.semibold))
                    .accessibilityHidden(true)
            }
            Group {
                if let localizedMessage { MessageText(localizedMessage) } else { text }
            }
            .font(.caption.weight(.semibold))
            .monospacedDigit()
            .lineLimit(1)
        }
        .foregroundStyle(tone.foreground)
        .padding(.horizontal, 9).padding(.vertical, 4)
        .background(tone.background, in: .capsule)
        .overlay {
            if contrast == .increased {
                Capsule().strokeBorder(tone.border, lineWidth: 0.75).allowsHitTesting(false)
            }
        }
    }
}

struct ChirpCategoryPicker<Selection: Hashable>: View {
    struct Option: Identifiable {
        let id: Selection
        let title: LocalizedStringKey
        let icon: String
        let identifier: String
        var count = 0
    }

    @Binding var selection: Selection
    let options: [Option]
    #if os(macOS)
    @Environment(\.isEnabled) private var enabled
    @FocusState private var focused: Selection?
    #endif

    var body: some View {
        Group {
            #if os(iOS)
            if options.count > 2 {
                // Keep the four sections at a stable height even as the badge changes.
                PhoneGridLayout(columns: .singleRow, spacing: 4) {
                    ForEach(options) { option in
                        item(option) {
                            VStack(spacing: 4) {
                                HStack(spacing: 4) {
                                    Image(systemName: option.icon)
                                        .symbolVariant(selection == option.id ? .fill : .none)
                                        .accessibilityHidden(true)
                                    badge(option)
                                }
                                .frame(minHeight: 20)
                                Text(option.title).font(.footnote.weight(.semibold))
                                    .lineLimit(1).minimumScaleFactor(0.76)
                            }
                            .frame(maxWidth: .infinity, minHeight: 54)
                        }
                    }
                }
            } else {
                horizontalButtons
            }
            #else
            horizontalButtons
            #endif
        }
        .padding(4)
        .background(ChirpTheme.surfaceSubtle, in: .capsule)
        .overlay { Capsule().strokeBorder(ChirpTheme.separator, lineWidth: 0.6).allowsHitTesting(false) }
        .accessibilityElement(children: .contain)
        #if os(macOS)
        .onMoveCommand { direction in
            guard enabled, direction == .left || direction == .right,
                  let index = options.firstIndex(where: { $0.id == selection }) else { return }
            let next = index + (direction == .left ? -1 : 1)
            guard options.indices.contains(next) else { return }
            selection = options[next].id
            focused = selection
        }
        #endif
    }

    private var horizontalButtons: some View {
        ViewThatFits(in: .horizontal) {
            buttons.labelStyle(.titleAndIcon)
            buttons.labelStyle(.titleOnly)
        }
    }

    private var buttons: some View {
        #if os(macOS)
        HStack(spacing: 4) { items }
        #else
        PhoneGridLayout(columns: .singleRow, spacing: 4) { items }
        #endif
    }

    private var items: some View {
        ForEach(options) { option in
            item(option) {
                HStack(spacing: 6) {
                    Label(option.title, systemImage: option.icon)
                        .symbolVariant(selection == option.id ? .fill : .none)
                    badge(option)
                }
                #if os(macOS)
                .font(.body.weight(.semibold))
                .fixedSize()
                .padding(.horizontal, 9)
                .frame(maxWidth: .infinity, minHeight: 36)
                #else
                .font(.subheadline.weight(.semibold))
                .multilineTextAlignment(.center)
                .padding(.horizontal, 6)
                .frame(maxWidth: .infinity, minHeight: 44)
                #endif
            }
        }
    }

    private func item<Content: View>(_ option: Option, @ViewBuilder label: () -> Content) -> some View {
        let selected = selection == option.id
        return Button { selection = option.id } label: { label() }
            .buttonStyle(TabStyle(selected: selected))
            #if os(macOS)
            .focused($focused, equals: option.id)
            #endif
            .accessibilityAddTraits(selected ? .isSelected : [])
            .accessibilityIdentifier(option.identifier)
    }

    @ViewBuilder private func badge(_ option: Option) -> some View {
        if option.count > 0 {
            Text(option.count, format: .number)
                .font(.caption.bold()).monospacedDigit()
                .foregroundStyle(ChirpTheme.onAccent)
                .padding(.horizontal, 6).frame(minWidth: 19, minHeight: 19)
                .background(ChirpTheme.accent, in: .capsule)
                .fixedSize()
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
                #if os(macOS)
                .contentShape([.interaction, .focusEffect], Capsule())
                #else
                .contentShape(.capsule)
                #endif
                .onHover { hovered = $0 }
        }
    }
}

/// Translucent frosted badge worn inside dark coastal photography cards.
struct ChirpCoverBadge: View {
    let title: Text
    var symbol: String? = nil

    init(_ title: LocalizedStringKey, symbol: String? = nil) {
        self.title = Text(title)
        self.symbol = symbol
    }

    init(verbatim: String, symbol: String? = nil) {
        self.title = Text(verbatim: verbatim)
        self.symbol = symbol
    }

    var body: some View {
        HStack(spacing: 5) {
            if let symbol {
                Image(systemName: symbol)
                    .font(.caption2.weight(.semibold))
                    .accessibilityHidden(true)
            }
            title
                .font(.caption.weight(.semibold))
                .lineLimit(1)
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 10).padding(.vertical, 4.5)
        .background(.white.opacity(0.16), in: .capsule)
        .overlay {
            Capsule().strokeBorder(.white.opacity(0.28), lineWidth: 0.75).allowsHitTesting(false)
        }
    }
}

/// Circular Liquid Glass icon button shared across login, media, and overlays.
struct ChirpGlassCircleStyle: ButtonStyle {
    var side: CGFloat = 40
    var tint: Color? = nil
    var foreground: Color = ChirpTheme.ink
    @Environment(\.isEnabled) private var enabled
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let highlight = enabled && (hovered || configuration.isPressed)
        let activeTint = tint ?? (highlight ? ChirpTheme.accent.opacity(configuration.isPressed ? 0.20 : 0.10) : nil)
        configuration.label
            .labelStyle(.iconOnly)
            .foregroundStyle(enabled ? foreground : ChirpTheme.disabledForeground)
            .frame(width: side, height: side)
            .glassEffect(.regular.tint(activeTint), in: .circle)
            .overlay {
                Circle()
                    .strokeBorder(contrast == .increased ? ChirpTheme.border : ChirpTheme.separator.opacity(0.65),
                                  lineWidth: contrast == .increased ? 1 : 0.6)
                    .allowsHitTesting(false)
            }
            #if os(macOS)
            .contentShape([.interaction, .focusEffect], Circle())
            #else
            .contentShape(Circle())
            #endif
            .onHover { hovered = $0 }
    }
}

/// Liquid Glass capsule button for floating pills, pagination, and dock actions.
struct ChirpGlassCapsuleStyle: ButtonStyle {
    var tint: Color? = nil
    var foreground: Color = ChirpTheme.ink
    var horizontalPadding: CGFloat = 14
    var minHeight: CGFloat = 38
    @Environment(\.isEnabled) private var enabled
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let highlight = enabled && (hovered || configuration.isPressed)
        let activeTint = tint ?? (highlight ? ChirpTheme.accent.opacity(configuration.isPressed ? 0.20 : 0.10) : nil)
        configuration.label
            .foregroundStyle(enabled ? foreground : ChirpTheme.disabledForeground)
            .padding(.horizontal, horizontalPadding)
            .frame(minHeight: minHeight)
            .glassEffect(.regular.tint(activeTint), in: .capsule)
            .overlay {
                Capsule()
                    .strokeBorder(contrast == .increased ? ChirpTheme.border : ChirpTheme.separator.opacity(0.65),
                                  lineWidth: contrast == .increased ? 1 : 0.6)
                    .allowsHitTesting(false)
            }
            #if os(macOS)
            .contentShape([.interaction, .focusEffect], Capsule())
            #else
            .contentShape(Capsule())
            #endif
            .onHover { hovered = $0 }
    }
}

/// Translucent frosted capsule action worn inside dark coastal hero cards.
struct ChirpCoverButtonStyle: ButtonStyle {
    var prominent = false
    @Environment(\.isEnabled) private var enabled
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let fill: Color = prominent
            ? (configuration.isPressed ? ChirpTheme.accentActive : hovered ? ChirpTheme.accentHover : ChirpTheme.accent)
            : ChirpTheme.sea.opacity(configuration.isPressed ? 0.66 : hovered ? 0.56 : 0.46)
        let ink: Color = prominent ? ChirpTheme.onAccent : .white
        configuration.label
            .foregroundStyle(ink.opacity(enabled ? 1 : 0.55))
            .padding(.horizontal, 14)
            .frame(minHeight: 38)
            .background(fill, in: .capsule)
            .overlay {
                Capsule()
                    .strokeBorder(.white.opacity(prominent ? 0.24 : 0.36), lineWidth: 0.75)
                    .allowsHitTesting(false)
            }
            #if os(macOS)
            .contentShape([.interaction, .focusEffect], Capsule())
            #else
            .contentShape(Capsule())
            #endif
            .onHover { hovered = $0 }
    }
}

// MARK: - Cross-Platform Device Marks (matching Windows & Android vectors)

struct PlatformMarkShape: Shape {
    enum Platform { case windows, android, ios, macos }
    let platform: Platform

    func path(in rect: CGRect) -> Path {
        let sx = rect.width / 24
        let sy = rect.height / 24
        func p(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
            CGPoint(x: rect.minX + x * sx, y: rect.minY + y * sy)
        }
        func r(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) -> CGRect {
            CGRect(x: rect.minX + x * sx, y: rect.minY + y * sy, width: w * sx, height: h * sy)
        }
        var path = Path()
        switch platform {
        case .windows:
            // Perspective 4-pane window mark (matches Android ic_platform_windows.xml)
            path.move(to: p(3.7, 5.6))
            path.addLine(to: p(11.4, 4.5))
            path.addLine(to: p(11.4, 11.2))
            path.addLine(to: p(3.7, 11.2))
            path.closeSubpath()

            path.move(to: p(12.9, 4.2))
            path.addLine(to: p(20.3, 3.2))
            path.addLine(to: p(20.3, 11.2))
            path.addLine(to: p(12.9, 11.2))
            path.closeSubpath()

            path.move(to: p(3.7, 12.8))
            path.addLine(to: p(11.4, 12.8))
            path.addLine(to: p(11.4, 19.5))
            path.addLine(to: p(3.7, 18.4))
            path.closeSubpath()

            path.move(to: p(12.9, 12.8))
            path.addLine(to: p(20.3, 12.8))
            path.addLine(to: p(20.3, 20.8))
            path.addLine(to: p(12.9, 19.8))
            path.closeSubpath()

        case .android:
            // Android robot head with antennae and eye cutouts (matches Windows DevicePlatform.cs & Android ic_platform_android.xml)
            path.move(to: p(2, 18))
            path.addQuadCurve(to: p(6.5, 9.8), control: p(2.5, 12))
            path.addLine(to: p(4, 5.5))
            path.addLine(to: p(5.4, 4.7))
            path.addLine(to: p(8, 9))
            path.addQuadCurve(to: p(16, 9), control: p(12, 7.4))
            path.addLine(to: p(18.6, 4.7))
            path.addLine(to: p(20, 5.5))
            path.addLine(to: p(17.5, 9.8))
            path.addQuadCurve(to: p(22, 18), control: p(21.5, 12))
            path.closeSubpath()
            path.addEllipse(in: r(6.9, 12.9, 2.2, 2.2))
            path.addEllipse(in: r(14.9, 12.9, 2.2, 2.2))

        case .ios:
            // Rounded iPhone bezel with inner cutout, earpiece, and home indicator
            path.addRoundedRect(in: r(6, 2, 12, 20), cornerSize: CGSize(width: 3 * sx, height: 3 * sy))
            path.addRoundedRect(in: r(8, 4, 8, 16), cornerSize: CGSize(width: 1.2 * sx, height: 1.2 * sy))
            path.addRoundedRect(in: r(10, 5.2, 4, 1.4), cornerSize: CGSize(width: 0.7 * sx, height: 0.7 * sy))
            path.addRoundedRect(in: r(10, 17.5, 4, 1.4), cornerSize: CGSize(width: 0.7 * sx, height: 0.7 * sy))

        case .macos:
            // Desktop monitor bezel with screen cutout and tapered stand
            path.addRoundedRect(in: r(2, 2, 20, 15), cornerSize: CGSize(width: 2 * sx, height: 2 * sy))
            path.addRect(r(4, 4, 16, 9))
            path.move(to: p(10, 17))
            path.addLine(to: p(14, 17))
            path.addLine(to: p(15, 20))
            path.addLine(to: p(17, 20))
            path.addLine(to: p(17, 21))
            path.addLine(to: p(7, 21))
            path.addLine(to: p(7, 20))
            path.addLine(to: p(9, 20))
            path.closeSubpath()
        }
        return path
    }
}

struct PlatformBadge: View {
    let platform: String
    var compact = false
    var subtle = false

    private var mark: PlatformMarkShape.Platform? {
        switch platform.lowercased() {
        case "windows": .windows
        case "android": .android
        case "ios": .ios
        case "macos": .macos
        default: nil
        }
    }

    private var name: LocalizedStringKey {
        switch platform.lowercased() {
        case "android": "Android"
        case "ios": "iOS"
        case "macos": "Mac"
        case "windows": "Windows"
        default: "未知平台"
        }
    }

    var body: some View {
        if subtle && compact {
            if mark != nil || !platform.isEmpty {
                icon(size: 15)
                    .foregroundStyle(ChirpTheme.secondary.opacity(0.82))
                    .accessibilityLabel(Text(name))
                    .help(Text(name))
            }
        } else {
            HStack(spacing: 5) {
                icon(size: compact ? 14 : 13)
                if !compact {
                    Text(name)
                        .font(.caption.weight(.semibold))
                        .fixedSize()
                }
            }
            .foregroundStyle(ChirpTheme.selectedForeground)
            .padding(.horizontal, compact ? 6 : 9).padding(.vertical, 4)
            .background(ChirpTheme.accentSubtle, in: .capsule)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(name))
            .help(Text(name))
        }
    }

    @ViewBuilder private func icon(size: CGFloat) -> some View {
        if let mark {
            PlatformMarkShape(platform: mark)
                .fill(style: FillStyle(eoFill: true))
                .frame(width: size, height: size)
        } else {
            Text(verbatim: "?")
                .font(.caption2.weight(.bold))
                .frame(width: size, height: size)
        }
    }
}

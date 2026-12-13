import SwiftUI

extension View {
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
        case primary, danger, secondary, neutral, quietDanger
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
            let outline = Color.clear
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
            let fill = pressed ? ChirpTheme.selectedBackground : hover ? ChirpTheme.hover : ChirpTheme.canvas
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

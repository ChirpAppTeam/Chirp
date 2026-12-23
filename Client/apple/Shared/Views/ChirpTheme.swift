import SwiftUI
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Semantic sRGB pairs. Platform-specific surfaces keep the same hierarchy in both appearances.
enum ChirpTheme {
    struct Status {
        let foreground: Color
        let background: Color
        let border: Color
    }

    // The mark retains the artwork's original sky in both appearances.
    static let markBackground = adaptive(0xCFE7EF, 0xCFE7EF)

    static let speakingHalo = accent.opacity(0.18)
    static let link = accent

    #if os(macOS)
    static let canvas = adaptive(0xF4F7FA, 0x131A22)
    static let surface = adaptive(0xFFFFFF, 0x1E2834)
    static let raised = adaptive(0xFFFFFF, 0x222E3B)
    static let surfaceSubtle = adaptive(0xECF1F6, 0x2B3847)
    static let overlay = adaptive(0x0D1C35, 0x03050A).opacity(0.68)
    static let shadow = adaptive(0x182E50, 0x000000).opacity(0.12)
    static let ink = adaptive(0x13263B, 0xEFF5FC)
    static let secondary = adaptive(0x40566B, 0xC6D5E5)
    static let muted = adaptive(0x4F6276, 0xB1C1D4)
    static let icon = adaptive(0x4E667F, 0xB9CEE3)
    static let border = adaptive(0x748396, 0x899DB4)
    static let separator = adaptive(0xD7E1EC, 0x35475A)
    static let focusRing = adaptive(0x206ACA, 0x91C8FF)

    static let accent = adaptive(0x1559AC, 0x96CBFF)
    static let onAccent = adaptive(0xFFFFFF, 0x082443)
    static let accentHover = adaptive(0x104A92, 0xB7DDFF)
    static let accentActive = adaptive(0x103D78, 0x75B6FA)
    static let accentSubtle = adaptive(0xEAF3FF, 0x1D3855)
    static let hover = adaptive(0xE4EFFD, 0x28415B)
    static let selectedBackground = adaptive(0xD9EAFE, 0x2A4463)
    static let selectedForeground = adaptive(0x124A8C, 0xD3E9FF)
    static let disabledBackground = adaptive(0xE9EDF2, 0x2C3744)
    static let disabledForeground = adaptive(0x5A687A, 0xACBACA)
    static let controlBorder = adaptive(0xC5D1DF, 0x496078)
    static let controlFill = adaptive(0xF2F6FA, 0x2B3949)
    static let destructiveHover = adaptive(0x952435, 0xFFC3C8)
    static let destructiveActive = adaptive(0x78192C, 0xFF939D)

    static let success = Status(
        foreground: adaptive(0x10634F, 0x80DFC5),
        background: adaptive(0xE4F6EE, 0x17382F),
        border: adaptive(0x368069, 0x63BDA2)
    )
    static let warning = Status(
        foreground: adaptive(0x824709, 0xFFD089),
        background: adaptive(0xFFF4E2, 0x42311E),
        border: adaptive(0xA2641A, 0xE2AA5F)
    )
    static let danger = Status(
        foreground: adaptive(0xAC283E, 0xFFAFB7),
        background: adaptive(0xFFF0F1, 0x442731),
        border: adaptive(0xBF4255, 0xF0929A)
    )
    static let info = Status(foreground: selectedForeground, background: accentSubtle, border: focusRing)
    static let hero = adaptive(0xE2EFFB, 0x233951)
    static let welcomeSea = adaptive(0x06182E, 0x06182E)
    static let sea = adaptive(0x0D314E, 0x071B30)
    static let memberCanvas = adaptive(0xFDFEFF, 0x131A22)
    static let memberTile = adaptive(0xF3F7FC, 0x1E2B39)
    static let chatCanvas = adaptive(0xEFF5FC, 0x192433)
    static let roomDetailCanvas = adaptive(0xF0F5F9, 0x18212D)
    #else
    static let canvas = adaptive(0xF3F6FA, 0x0E151F)
    static let surface = adaptive(0xFFFFFF, 0x1A2533)
    static let raised = adaptive(0xFFFFFF, 0x202E40)
    static let surfaceSubtle = adaptive(0xEBF0F7, 0x28374A)
    static let overlay = adaptive(0x0E253A, 0x020810).opacity(0.64)
    static let shadow = adaptive(0x0A2A51, 0x000711).opacity(0.10)
    static let ink = adaptive(0x12243B, 0xF2F6FF)
    static let secondary = adaptive(0x405570, 0xC2D1E4)
    static let muted = adaptive(0x50637B, 0xAABDD4)
    static let icon = adaptive(0x4E657E, 0xB1C6DE)
    static let border = adaptive(0x73849A, 0x839CBA)
    static let separator = adaptive(0xDDE5EF, 0x344459)
    static let focusRing = adaptive(0x1870CC, 0x90C9FF)

    static let accent = adaptive(0x095EB5, 0x91CAFF)
    static let onAccent = adaptive(0xFFFFFF, 0x082542)
    static let accentHover = adaptive(0x064F9A, 0xB7DDFF)
    static let accentActive = adaptive(0x054282, 0x71B5FC)
    static let accentSubtle = adaptive(0xE6F1FF, 0x193654)
    static let hover = adaptive(0xE6F0FC, 0x233D5B)
    static let selectedBackground = adaptive(0xDCEBFF, 0x254362)
    static let selectedForeground = adaptive(0x0C4F92, 0xD1E9FF)
    static let disabledBackground = adaptive(0xE7EDF5, 0x293749)
    static let disabledForeground = adaptive(0x526279, 0xAABBD1)
    static let controlFill = adaptive(0xEFF4FA, 0x26384D)
    static let destructiveHover = adaptive(0x92243A, 0xFFC1CA)
    static let destructiveActive = adaptive(0x7B1C31, 0xFF97A7)

    static let success = Status(
        foreground: adaptive(0x10634D, 0x80E3C1),
        background: adaptive(0xE1F6EE, 0x133A32),
        border: adaptive(0x368069, 0x63BDA2)
    )
    static let warning = Status(
        foreground: adaptive(0x7F480D, 0xFFCF83),
        background: adaptive(0xFFF3DC, 0x402F1D),
        border: adaptive(0xA2641A, 0xE2AA5F)
    )
    static let danger = Status(
        foreground: adaptive(0xB0233F, 0xFFA9B5),
        background: adaptive(0xFFEDF0, 0x412333),
        border: adaptive(0xC13E56, 0xF0929A)
    )
    static let info = Status(foreground: selectedForeground, background: accentSubtle, border: focusRing)
    static let hero = adaptive(0xE1EFFC, 0x233853)
    static let sea = adaptive(0x0B3050, 0x06182D)
    static let chatCanvas = adaptive(0xF1F5FA, 0x111C2A)
    static let roomDetailCanvas = chatCanvas
    #endif

    static let chatOwnBubble = accent
    typealias Swatch = (fill: Color, ink: Color)
    static let teal: Swatch = (adaptive(0xD9F0EB, 0x21453F), adaptive(0x155D53, 0xA2E8DA))
    static let sand: Swatch = (adaptive(0xF8E6D5, 0x4A3329), adaptive(0x88411B, 0xFFCA9D))
    static let violet: Swatch = (adaptive(0xE9E4FB, 0x393153), adaptive(0x5F4793, 0xD8C9FF))
    static let avatars: [Swatch] = [
        (selectedBackground, selectedForeground),
        teal, sand, violet,
        (adaptive(0xF9E1E9, 0x4D2D40), adaptive(0x8A355F, 0xF9C1D8)),
        (adaptive(0xE5EED4, 0x323E28), adaptive(0x446127, 0xCBE8A4)),
    ]

    static func avatarColors(for identity: String) -> (fill: Color, ink: Color) {
        // Keep colors stable across launches, including IDs with the same digits in a different order.
        let hash = identity.utf8.reduce(UInt32(2_166_136_261)) { ($0 ^ UInt32($1)) &* 16_777_619 }
        return avatars[Int(hash) % avatars.count]
    }

    private static func adaptive(_ light: UInt32, _ dark: UInt32) -> Color {
        func components(_ hex: UInt32) -> (Double, Double, Double) {
            (Double((hex >> 16) & 255) / 255, Double((hex >> 8) & 255) / 255, Double(hex & 255) / 255)
        }
        let l = components(light), d = components(dark)
        #if os(macOS)
        return Color(nsColor: NSColor(name: nil) { appearance in
            let c = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? d : l
            return NSColor(srgbRed: c.0, green: c.1, blue: c.2, alpha: 1)
        })
        #else
        return Color(uiColor: UIColor { traits in
            let c = traits.userInterfaceStyle == .dark ? d : l
            return UIColor(red: c.0, green: c.1, blue: c.2, alpha: 1)
        })
        #endif
    }
}

struct ChirpWordmark: View {
    var server: String?

    var body: some View {
        HStack(spacing: 10) {
            Image(.chirpBrandMark)
                .resizable().scaledToFit()
                .frame(width: 38, height: 38)
                .background(ChirpTheme.markBackground)
                .clipShape(.rect(cornerRadius: 12))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 1) {
                Text("Chirp")
                    .font(.system(.title, design: .rounded, weight: .bold))
                    .tracking(-0.8)
                    .foregroundStyle(ChirpTheme.ink)
                if let server {
                    Text(verbatim: server)
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .truncationMode(.middle).help(Text(verbatim: server))
                        .privacySensitive()
                }
            }.lineLimit(1)
        }
        .accessibilityElement(children: .combine)
    }
}

/// Put row styling inside Form so it reaches sections and preserves per-row overrides.
struct ChirpForm<Content: View>: View {
    private let content: Content

    init(@ViewBuilder content: () -> Content) {
        self.content = content()
    }

    var body: some View {
        #if os(macOS)
        MacForm(content: content)
        #else
        Form {
            content
                .listRowBackground(ChirpTheme.surface)
                .listRowSeparatorTint(ChirpTheme.separator)
        }
        .formStyle(.grouped)
        .chirpForm()
        #endif
    }
}

extension View {
    /// A confirmation popover omits its Cancel button in landscape and on iPad.
    /// Keep a visible way out beside actions that discard data or change trust.
    func chirpConfirmation<Actions: View, Message: View>(
        _ title: LocalizedStringKey, isPresented: Binding<Bool>,
        @ViewBuilder actions: () -> Actions, @ViewBuilder message: () -> Message
    ) -> some View {
        #if os(iOS)
        alert(title, isPresented: isPresented, actions: actions, message: message)
        #else
        confirmationDialog(title, isPresented: isPresented, titleVisibility: .visible, actions: actions, message: message)
        #endif
    }

    func chirpSectionIcon() -> some View {
        #if os(macOS)
        labelStyle(MacSectionIcon())
        #else
        labelStyle(PhoneSectionIcon())
        #endif
    }

    func chirpForm() -> some View {
        scrollContentBackground(.hidden)
            #if os(macOS)
            .environment(\.defaultMinListRowHeight, 38)
            .controlSize(.large)
            .toggleStyle(.switch)
            .frame(maxWidth: 760)
            .frame(maxWidth: .infinity)
            #else
            .environment(\.defaultMinListRowHeight, 50)
            .contentMargins(.top, 12, for: .scrollContent)
            .listSectionSpacing(.compact)
            .scrollDismissesKeyboard(.interactively)
            #endif
            .background(ChirpTheme.canvas)
            .tint(ChirpTheme.link)
    }
}

struct ReferenceIdentifier {
    let value: String

    var hexGroups: Int {
        guard value.utf8.count >= 32, value.utf8.count.isMultiple(of: 8),
              value.allSatisfy({ $0.isASCII && $0.isHexDigit }) else { return 0 }
        return value.utf8.count / 8
    }

    /// Space long hexadecimal identifiers without adding characters to selections.
    var displayValue: AttributedString {
        var result = AttributedString(value)
        guard hexGroups > 0 else { return result }
        var start = result.startIndex
        while let next = result.characters.index(start, offsetBy: 8, limitedBy: result.endIndex),
              next != result.endIndex {
            let last = result.characters.index(before: next)
            result[last..<next].kern = IdentifierLayout.gap
            start = next
        }
        return result
    }
}

/// Give the selectable monospaced text whole groups per line. Measuring the
/// actual font keeps wrapping consistent at different system text sizes.
struct IdentifierLayout: Layout {
    static let gap: CGFloat = 6
    let groups: Int

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let text = subviews[0]
        guard groups > 0, let width = proposal.width, width.isFinite else {
            return text.sizeThatFits(proposal)
        }
        let full = text.sizeThatFits(.unspecified)
        if width >= full.width { return full }
        let stride = (full.width + Self.gap) / CGFloat(groups)
        let capacity = max(1, Int((width - 2) / stride))
        let rows = (groups + capacity - 1) / capacity
        let columns = (groups + rows - 1) / rows
        let line = min(width, ceil(stride * CGFloat(columns)) + 1)
        return CGSize(width: line, height: text.sizeThatFits(.init(width: line, height: nil)).height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews[0].place(at: bounds.origin, proposal: .init(width: bounds.width, height: nil))
    }
}

/// Keep recoverable failures visible until the user can act on them.
struct ChirpFailureNotice: View {
    let failure: ClientFailure
    let explanation: LocalizedMessage?
    let dismiss: (() -> Void)?
    @Environment(\.locale) private var locale

    #if os(macOS)
    private var refresh: (() -> Void)?

    init(_ failure: ClientFailure, refresh: @escaping () -> Void, dismiss: @escaping () -> Void) {
        self.init(failure, dismiss: dismiss)
        self.refresh = refresh
    }
    #endif

    init(_ failure: ClientFailure, explanation: LocalizedMessage? = nil, dismiss: (() -> Void)? = nil) {
        self.failure = failure
        self.explanation = explanation
        self.dismiss = dismiss
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Image(systemName: "exclamationmark.circle.fill")
                .accessibilityHidden(true)
            Text(verbatim: message)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
            #if os(macOS)
            if let refresh {
                Button("刷新", action: refresh)
                    .buttonStyle(.plain).fontWeight(.semibold)
                    .padding(.horizontal, 6).frame(minHeight: 30)
                    .chirpPlainHover()
            }
            #endif
            if let dismiss {
                Button(action: dismiss) {
                    Label("关闭", systemImage: "xmark")
                        .labelStyle(.iconOnly)
                        #if os(iOS)
                        .frame(width: 44, height: 44)
                        #else
                        .frame(width: 30, height: 30)
                        #endif
                        .contentShape(.rect)
                }
                .buttonStyle(.plain).chirpPlainHover().help("关闭")
            }
        }
        #if os(macOS)
        .font(.callout)
        #else
        .font(.body)
        #endif
        .padding(.leading, 14)
        .padding(.trailing, dismiss == nil ? 14 : 4)
        .padding(.vertical, dismiss == nil ? 12 : 6)
        .chirpNotice(ChirpTheme.danger, radius: 12)
        .onChange(of: message, initial: true) { AccessibilityNotification.Announcement(message).post() }
    }

    private var message: String {
        explanation?.localized(in: locale) ?? failure.localized(in: locale)
    }
}

#if os(iOS)
struct ChirpProgressNotice: View {
    var connecting = false

    var body: some View {
        HStack(spacing: 10) {
            ProgressView().controlSize(.small).accessibilityHidden(true)
            Text(connecting ? "正在连接服务器…" : "正在处理，请稍候…")
                .font(.callout.weight(.medium))
                .foregroundStyle(ChirpTheme.ink)
        }
        .padding(.horizontal, 18).padding(.vertical, 11)
        .fixedSize(horizontal: false, vertical: true)
        .glassEffect(.regular.tint(ChirpTheme.accent.opacity(0.08)), in: .capsule)
        .shadow(color: ChirpTheme.shadow, radius: 8, y: 3)
        .accessibilityElement(children: .combine)
        .padding(8)
    }
}
#endif

struct AvatarPhoto: View {
    let image: CGImage

    var body: some View {
        Image(decorative: image, scale: 1)
            .resizable().interpolation(.high)
            .privacySensitive().accessibilityHidden(true)
    }
}

/// Directory portraits are decorative. Trust indicators are drawn separately.
struct ProfileAvatar: View {
    @Environment(ApplicationSession.self) private var app: ApplicationSession?
    let name: String
    let account: Data?
    var size: CGFloat = 36

    var body: some View {
        if let account, let image = app?.avatars.image(for: account) {
            AvatarPhoto(image: image)
                .frame(width: size, height: size).clipShape(.circle)
        } else {
            ChirpInitial(name: name, key: account?.hexString ?? name, size: size)
        }
    }
}

struct ChirpInitial: View {
    let name: String
    let key: String
    var size: CGFloat = 36

    var body: some View {
        let colors = ChirpTheme.avatarColors(for: key)
        Text(verbatim: String(name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(1)).uppercased())
            .font(.system(size: size * 0.42, weight: .semibold, design: .rounded))
            .lineLimit(1).minimumScaleFactor(0.6)
            .foregroundStyle(colors.ink)
            .frame(width: size, height: size).background(colors.fill, in: .circle)
            .accessibilityHidden(true)
    }
}

/// Keep a visible label above the editor while typing.
struct ChirpFormField<Field: View>: View {
    let label: LocalizedStringKey
    var needsDoneKey = false
    var invalid = false
    @ViewBuilder let field: () -> Field
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            Text(label).font(.body.weight(.medium)).accessibilityHidden(true)
            field().labelsHidden().multilineTextAlignment(.leading)
                .accessibilityLabel(Text(label))
                .focused($focused)
                .chirpInput(isFocused: focused, invalid: invalid) { focused = true }
                #if os(iOS)
                .toolbar {
                    if needsDoneKey && focused {
                        ToolbarItemGroup(placement: .keyboard) {
                            Spacer()
                            Button("完成") { focused = false }
                        }
                    }
                }
                #endif
        }.padding(.vertical, 4)
    }
}

/// Both appearances of the panorama are 3:1. The gull is centred 68% across
/// the painting, with the breaking wave just below it. Move the crop with the
/// available space so the wings stay intact and clear of labels.
struct TidePanorama: View {
    enum Placement {
        case roomCard, welcomePanel, rotation, roomCover, menuBar

        func imageFrame(in size: CGSize) -> CGRect {
            guard size.width > 0, size.height > 0 else { return .zero }
            let preferredHeight: CGFloat
            let gullX: CGFloat
            switch self {
            case .roomCard:
                preferredHeight = size.height / 0.56
                gullX = size.width * 0.64
            case .welcomePanel:
                // In tall windows blend the water into the background above and below.
                let height = min(size.height, size.width * 1.8)
                return CGRect(x: size.width / 2 - height * 3 * 0.68, y: size.height * 0.48 - height / 2,
                              width: height * 3, height: height)
            case .rotation, .roomCover, .menuBar:
                // The round and status occupy the leading half of the banner.
                preferredHeight = min(size.height / 0.62, size.width * 0.55)
                gullX = size.width * 0.76
            }
            let height = max(preferredHeight, size.height, size.width / 3)
            let width = height * 3
            let x = min(0, max(size.width - width, gullX - width * 0.68))
            let y = (size.height - height) / 2
            return CGRect(x: x, y: y, width: width, height: height)
        }
    }

    static let roomTextOpacity = 0.26
    let placement: Placement
    private let fade = Gradient(colors: [.clear, .black.opacity(0.08), .black.opacity(0.38),
                                         .black.opacity(0.76), .black.opacity(0.96), .black])

    var body: some View {
        GeometryReader { proxy in
            let frame = placement.imageFrame(in: proxy.size)
            Image(.chirpTidePanorama)
                .resizable().interpolation(.high)
                .frame(width: frame.width, height: frame.height)
                .position(x: frame.midX, y: frame.midY)
        }
        .clipped()
        .mask {
            switch placement {
            case .roomCover:
                #if os(iOS)
                LinearGradient(stops: [
                    .init(color: .black.opacity(0.08), location: 0),
                    .init(color: .black.opacity(Self.roomTextOpacity), location: 0.56),
                    .init(color: .black.opacity(0.44), location: 0.61),
                    .init(color: .black.opacity(0.85), location: 0.7),
                    .init(color: .black, location: 0.82)
                ], startPoint: .leading, endPoint: .trailing)
                #else
                LinearGradient(stops: [
                    .init(color: .black.opacity(0.08), location: 0),
                    .init(color: .black.opacity(Self.roomTextOpacity), location: 0.59),
                    .init(color: .black, location: 0.69)
                ], startPoint: .leading, endPoint: .trailing)
                #endif
            case .roomCard:
                Rectangle()
            case .welcomePanel:
                GeometryReader { proxy in
                    let frame = placement.imageFrame(in: proxy.size)
                    LinearGradient(stops: [
                        .init(color: .clear, location: 0),
                        .init(color: .black.opacity(0.42), location: 0.12),
                        .init(color: .black, location: 0.34),
                        .init(color: .black, location: 0.58),
                        .init(color: .black.opacity(0.35), location: 0.8),
                        .init(color: .clear, location: 1)
                    ], startPoint: .top, endPoint: .bottom)
                    .frame(height: frame.height).position(x: proxy.size.width / 2, y: frame.midY)
                }
            case .rotation:
                LinearGradient(gradient: fade, startPoint: UnitPoint(x: 0.40, y: 0.5),
                               endPoint: UnitPoint(x: 0.66, y: 0.5))
            case .menuBar:
                LinearGradient(stops: [
                    .init(color: .black.opacity(0.09), location: 0),
                    .init(color: .black.opacity(Self.roomTextOpacity), location: 0.44),
                    .init(color: .black, location: 0.68)
                ], startPoint: .leading, endPoint: .trailing)
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

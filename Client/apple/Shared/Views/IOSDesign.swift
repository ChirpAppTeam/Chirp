#if os(iOS)
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// UIKit snapshots each scene's windows, including presented content, before
/// SwiftUI necessarily redraws. A full-screen presentation may detach the root view.
@MainActor final class SwitcherPrivacyCover: NSObject, UIApplicationDelegate {
    private var covers = [ObjectIdentifier: [UIView]]()

    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        let notifications = NotificationCenter.default
        notifications.addObserver(self, selector: #selector(obscure(_:)), name: UIScene.willDeactivateNotification, object: nil)
        notifications.addObserver(self, selector: #selector(obscure(_:)), name: UIScene.didEnterBackgroundNotification, object: nil)
        notifications.addObserver(self, selector: #selector(uncover(_:)), name: UIScene.didActivateNotification, object: nil)
        notifications.addObserver(self, selector: #selector(uncover(_:)), name: UIScene.didDisconnectNotification, object: nil)
        return true
    }

    @objc private func obscure(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        let key = ObjectIdentifier(scene)
        for window in scene.windows where !window.isHidden && window.windowLevel == .normal {
            if let cover = covers[key]?.first(where: { $0.superview === window }) {
                window.bringSubviewToFront(cover)
                continue
            }
            let cover = UIHostingConfiguration {
                PhoneWelcomeArtwork(locked: true)
            }
            .margins(.all, 0)
            .makeContentView()
            cover.frame = window.bounds
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            // The window is opaque immediately, even before SwiftUI has
            // laid out the artwork for this scene's snapshot.
            cover.backgroundColor = UIColor(ChirpTheme.canvas)
            cover.isOpaque = true
            cover.isUserInteractionEnabled = false
            cover.accessibilityElementsHidden = true
            window.addSubview(cover)
            cover.layoutIfNeeded()
            covers[key, default: []].append(cover)
        }
    }

    @objc private func uncover(_ notification: Notification) {
        guard let scene = notification.object as? UIWindowScene else { return }
        covers.removeValue(forKey: ObjectIdentifier(scene))?.forEach { $0.removeFromSuperview() }
    }
}

extension EnvironmentValues {
    @Entry var phoneActiveCall: CallController?
    @Entry var phoneChatVisible = true
}

/// Owned sheets can cover the return bar. They may mute an open mic, never turn it on.
struct PhoneSheetMute: View {
    @Environment(\.phoneActiveCall) private var call

    var body: some View {
        if let call { CallMuteButton(call: call) }
    }
}

/// Size each row to its tallest label. Paired actions stack before either
/// caption wraps, while the call controls always share a single row.
struct PhoneGridLayout: Layout {
    enum Columns {
        case choices
        case singleRow
        case adaptive(minimum: CGFloat, limit: Int)
    }

    var columns: Columns = .choices
    var spacing: CGFloat = 10

    private struct Metrics {
        let width: CGFloat
        let count: Int
        let cellWidth: CGFloat
        let heights: [CGFloat]
    }

    private func metrics(_ views: Subviews, width: CGFloat?) -> Metrics {
        let total = max(1, views.count)
        func idealWidth() -> CGFloat {
            let ideal = views.map { $0.sizeThatFits(.unspecified).width }.max() ?? 0
            return ideal * CGFloat(total) + spacing * CGFloat(total - 1)
        }
        let width = width.flatMap { $0.isFinite ? max(0, $0) : nil } ?? idealWidth()
        let count: Int
        switch columns {
        case .choices: count = width < idealWidth() ? 1 : total
        case .singleRow: count = total
        case let .adaptive(minimum, limit):
            let fitting = (width + spacing) / (minimum + spacing)
            count = max(1, Int(min(CGFloat(min(total, limit)), fitting)))
        }
        let cell = max(0, (width - spacing * CGFloat(count - 1)) / CGFloat(count))
        var heights = [CGFloat](repeating: 0, count: (views.count + count - 1) / count)
        for (index, view) in views.enumerated() {
            let height = view.sizeThatFits(.init(width: cell, height: nil)).height
            heights[index / count] = max(heights[index / count], height)
        }
        return Metrics(width: width, count: count, cellWidth: cell, heights: heights)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let grid = metrics(subviews, width: proposal.width)
        return CGSize(width: grid.width, height: grid.heights.reduce(0, +) + CGFloat(max(0, grid.heights.count - 1)) * spacing)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let grid = metrics(subviews, width: bounds.width)
        var y = bounds.minY
        for (index, view) in subviews.enumerated() {
            let column = index % grid.count
            let height = grid.heights[index / grid.count]
            let x = bounds.minX + CGFloat(column) * (grid.cellWidth + spacing)
            view.place(at: CGPoint(x: x, y: y), proposal: .init(width: grid.cellWidth, height: height))
            if column == grid.count - 1 { y += height + spacing }
        }
    }
}

/// Share spare width between the actions. Keep their natural labels intact,
/// and switch to full-width rows when a translation or Dynamic Type needs it.
struct PhoneActionRowLayout: Layout {
    private let spacing: CGFloat = 10

    private func frames(for subviews: Subviews, width: CGFloat?) -> [CGRect] {
        guard !subviews.isEmpty else { return [] }
        let widths = subviews.map { $0.sizeThatFits(.unspecified).width }
        let ideal = widths.reduce(0, +) + CGFloat(widths.count - 1) * spacing
        let available = width.flatMap { $0.isFinite ? $0 : nil } ?? ideal
        let stacked = available < ideal
        let extra = (available - ideal) / CGFloat(widths.count)
        var origin = CGPoint.zero
        return subviews.indices.map { index in
            let width = stacked ? available : widths[index] + extra
            let height = subviews[index].sizeThatFits(.init(width: width, height: nil)).height
            let frame = CGRect(origin: origin, size: CGSize(width: width, height: height))
            if stacked { origin.y += height + spacing }
            else { origin.x += width + spacing }
            return frame
        }
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        frames(for: subviews, width: proposal.width).reduce(CGRect.zero) { $0.union($1) }.size
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for (view, frame) in zip(subviews, frames(for: subviews, width: bounds.width)) {
            view.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY),
                       proposal: ProposedViewSize(frame.size))
        }
    }
}

struct PhoneSectionIcon: LabelStyle {
    var colors: ChirpTheme.Swatch = (ChirpTheme.accentSubtle, ChirpTheme.accent)
    var text: Color = ChirpTheme.ink
    @ScaledMetric(relativeTo: .body) private var side: CGFloat = 34

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 12) {
            configuration.icon.font(.body.weight(.medium)).foregroundStyle(colors.ink)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(width: min(side, 48), height: min(side, 48))
                .background(colors.fill, in: .rect(cornerRadius: 10))
                .accessibilityHidden(true)
            configuration.title.foregroundStyle(text)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(minHeight: 44)
    }
}

/// These prefixes identify a row. Keep the two halves together when the user's
/// text size leaves too little room for all twelve digits on one line.
struct PhoneIdentifierPrefix: View {
    let value: String

    var body: some View {
        ViewThatFits(in: .horizontal) {
            Text(verbatim: value).fixedSize()
            Text(verbatim: "\(value.prefix(6))\n\(value.dropFirst(6))")
                .fixedSize(horizontal: false, vertical: true)
        }
        .monospaced()
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityLabel(Text(verbatim: value).speechSpellsOutCharacters())
    }
}

struct PhoneAccountPrefix: View {
    let value: String
    var alignment: HorizontalAlignment = .leading

    var body: some View {
        ViewThatFits(in: .horizontal) {
            MessageText("账号 \(value)").fixedSize()
            VStack(alignment: alignment, spacing: 3) {
                Text("账号")
                PhoneIdentifierPrefix(value: value)
            }
        }
    }
}

/// Only public IDs and fingerprints belong here. Group hexadecimal for comparison,
/// but copy, share and announce the original value, including any leading zeroes.
struct PhoneReferenceValue: View {
    let title: LocalizedStringKey
    let value: String
    var share = false
    var showsHeading = true
    var valueIdentifier: String?
    @Environment(\.locale) private var locale
    @State private var copied: UUID?

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            if showsHeading {
                ViewThatFits(in: .horizontal) {
                    HStack { heading.fixedSize(); Spacer(minLength: 4); actions.fixedSize() }
                    VStack(alignment: .leading, spacing: 0) { heading; actions }
                }
            } else {
                actions
            }
            let identifier = ReferenceIdentifier(value: value)
            IdentifierLayout(groups: identifier.hexGroups) {
                Text(identifier.displayValue)
                    .font(.callout.monospaced()).lineSpacing(4)
                    .foregroundStyle(ChirpTheme.ink).textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityLabel(Text(verbatim: value).speechSpellsOutCharacters())
                    .accessibilityIdentifier(valueIdentifier ?? "", isEnabled: valueIdentifier != nil)
            }
            .environment(\.layoutDirection, .leftToRight)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(12).background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 12))
        }
        .privacySensitive()
        .onChange(of: value) { copied = nil }
        .task(id: copied) {
            guard copied != nil else { return }
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            copied = nil
        }
    }

    private var heading: some View {
        Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.ink)
    }

    private var actions: some View {
        HStack(spacing: 4) {
            Button {
                UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: value]],
                                             options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(120)])
                copied = UUID()
                AccessibilityNotification.Announcement(LocalizedMessage("已复制到本机，2 分钟后失效。").localized(in: locale)).post()
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: copied == nil ? "doc.on.doc" : "checkmark").accessibilityHidden(true)
                    Text(copied == nil ? "复制" : "已复制")
                }
                .frame(minWidth: 44, minHeight: 44).contentShape(.rect)
            }
            .accessibilityLabel(Text("复制 \(Text(title))"))
            .accessibilityHint("仅复制到本机，2 分钟后失效。")
            .accessibilityIdentifier("copy-reference")
            if share {
                ShareLink(item: value) {
                    Label("分享", systemImage: "square.and.arrow.up")
                        .labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44).contentShape(.rect)
                }
                .accessibilityHint(Text(title))
            }
        }
        .font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.accent)
        .buttonStyle(.plain)
        .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
    }
}

/// Keep dismissal in reach even when the explanation needs to scroll.
struct PhoneFailureTray: View {
    let failure: ClientFailure
    var explanation: LocalizedMessage?
    let dismiss: () -> Void
    @Environment(\.locale) private var locale
    @Environment(\.verticalSizeClass) private var heightClass

    var body: some View {
        let message = explanation?.localized(in: locale) ?? failure.localized(in: locale)
        HStack(alignment: .top, spacing: 6) {
            Image(systemName: "exclamationmark.circle.fill")
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(minHeight: 44).accessibilityHidden(true)
            ScrollView {
                Text(verbatim: message).textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, minHeight: 24, alignment: .leading)
                    .padding(.vertical, 10)
            }
            .scrollBounceBehavior(.basedOnSize)
            .frame(maxHeight: heightClass == .compact ? 84 : 140)
            .fixedSize(horizontal: false, vertical: true)
            .id(message)
            Button(action: dismiss) {
                Label("关闭", systemImage: "xmark.circle.fill")
                    .labelStyle(.iconOnly).font(.title3)
                    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    .frame(width: 44, height: 44).contentShape(.rect)
            }
            .buttonStyle(.plain).accessibilityIdentifier("dismiss-failure")
        }
        .font(.callout)
        .padding(.leading, 14).padding(.vertical, 4)
        .frame(maxWidth: 620)
        .chirpNotice(ChirpTheme.danger, radius: 16)
        .padding(.horizontal, 14).padding(.vertical, 6)
        .frame(maxWidth: .infinity)
        .onChange(of: message, initial: true) { AccessibilityNotification.Announcement(message).post() }
    }
}

/// Keep errors readable above the keyboard and tab bar. Even a long message
/// must leave room for the control that can correct it.
struct PhoneNoticeTray<Content: View>: View {
    @ViewBuilder let content: () -> Content

    var body: some View {
        ViewThatFits(in: .vertical) {
            content().fixedSize(horizontal: false, vertical: true)
            ScrollView { content() }
        }
        .frame(maxWidth: 620, maxHeight: 152)
        .fixedSize(horizontal: false, vertical: true)
        .background(ChirpTheme.raised, in: .rect(cornerRadius: 16))
        .clipShape(.rect(cornerRadius: 16))
        .padding(.horizontal, 14).padding(.vertical, 6)
        .frame(maxWidth: .infinity)
    }
}

private struct PhonePanel: ViewModifier {
    let radius: CGFloat
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.displayScale) private var scale

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        content.background(ChirpTheme.surface, in: shape)
            .overlay {
                shape.strokeBorder(contrast == .increased ? ChirpTheme.border : ChirpTheme.separator,
                                   lineWidth: contrast == .increased ? 1 : 1 / scale)
                    .allowsHitTesting(false)
            }
    }
}

extension View {
    func phoneDestructiveLabel() -> some View {
        let tone = ChirpTheme.danger
        return labelStyle(PhoneSectionIcon(colors: (tone.background, tone.foreground), text: tone.foreground))
    }

    /// Compact actions still have a full-height touch target in a list or form.
    func phoneAction(_ tone: ChirpButtonStyle<RoundedRectangle>.Tone = .secondary, expand: Bool = false,
                     outlined: Bool = false) -> some View {
        buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 13), tone: tone,
                                     fullSize: expand, compact: true, outlined: outlined))
    }

    func phonePanel(radius: CGFloat = 20) -> some View {
        modifier(PhonePanel(radius: radius))
    }

    func phoneFooter() -> some View {
        padding(.horizontal, 20).padding(.vertical, 10)
            .frame(maxWidth: 640).frame(maxWidth: .infinity)
            .background(ChirpTheme.raised)
            .overlay(alignment: .top) { Divider().overlay(ChirpTheme.separator).accessibilityHidden(true) }
    }
}

#endif

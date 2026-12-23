import SwiftUI

/// Windows and Android assign the same illustration to a room across launches.
enum CoastScene: Int, CaseIterable {
    case beacon, sail, moon, tide

    init(roomID: String) {
        let seed = roomID.utf16.reduce(UInt32.zero) { ($0 &* 31) &+ UInt32($1) }
        self = Self.allCases[Int((seed &+ 3) % 4)]
    }

    func frame(in size: CGSize, thumbnail: Bool, focusY: CGFloat? = nil) -> CGRect {
        guard size.width > 0, size.height > 0 else { return .zero }
        let width = max(size.width, size.height * 3.06)
        let height = width / 3
        let x: CGFloat = self == .tide ? 0.68 : self == .moon ? 0.84 : 0.79
        let y: CGFloat = focusY ?? (self == .tide ? 0.47 : self == .sail ? 0.5 : 0.35)
        let left = min(0, max(size.width - width, size.width * (thumbnail ? 0.5 : 0.77) - width * x))
        let top = max(height * 0.008, min(height * 0.992 - size.height, height * y - size.height / 2))
        let offset = self == .tide ? 0 : CGFloat(rawValue) * height
        return CGRect(x: left, y: -offset - top, width: width, height: self == .tide ? height : width)
    }

    fileprivate func image(in frame: CGRect) -> some View {
        Image(self == .tide ? .chirpTidePanorama : .chirpCoast)
            .resizable().interpolation(.high)
            .frame(width: frame.width, height: frame.height)
            .position(x: frame.midX, y: frame.midY)
    }
}

struct RoomArtwork: View {
    let roomID: String
    var thumbnail = false

    var body: some View {
        let scene = CoastScene(roomID: roomID)
        GeometryReader { proxy in
            scene.image(in: scene.frame(in: proxy.size, thumbnail: thumbnail))
        }
        .clipped().background(ChirpTheme.sea)
        .overlay {
            if !thumbnail {
                LinearGradient(stops: [
                    .init(color: ChirpTheme.sea.opacity(0.93), location: 0),
                    .init(color: ChirpTheme.sea.opacity(0.80), location: 0.52),
                    .init(color: ChirpTheme.sea.opacity(0.14), location: 0.75),
                    .init(color: .clear, location: 1)
                ], startPoint: .leading, endPoint: .trailing)
            }
        }
        .accessibilityHidden(true)
        .allowsHitTesting(false)
    }
}

#if os(macOS)
/// Fit the subject to the height of the banner even on an ultrawide window.
/// Only the sky and water on the left fade into the title background.
struct MacRoomCover: View {
    let roomID: String

    static func artworkSize(for scene: CoastScene, in size: CGSize) -> CGSize {
        let ratio: CGFloat = switch scene {
        case .beacon: 4.4
        case .sail: 4.8
        case .moon: 3.45
        case .tide: 4.5
        }
        return CGSize(width: min(size.width, size.height * ratio), height: size.height)
    }

    static func imageFrame(for scene: CoastScene, in size: CGSize) -> CGRect {
        // Include a little sea below the lighthouse without losing the lantern.
        scene.frame(in: size, thumbnail: false, focusY: scene == .beacon ? 0.40 : nil)
    }

    var body: some View {
        GeometryReader { proxy in
            let scene = CoastScene(roomID: roomID)
            let size = Self.artworkSize(for: scene, in: proxy.size)
            // The text extends to 65% of the window minus its inset. On narrow
            // windows hold the dark scrim behind it before revealing the subject.
            let textEdge = max(0.33, 1 - 0.39 * proxy.size.width / max(1, size.width))
            scene.image(in: Self.imageFrame(for: scene, in: size))
                .frame(width: size.width, height: size.height)
                .clipped()
                .mask {
                    LinearGradient(stops: [
                        .init(color: .clear, location: 0),
                        .init(color: .black.opacity(0.28), location: textEdge),
                        .init(color: .black, location: 0.76)
                    ], startPoint: .leading, endPoint: .trailing)
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .background(ChirpTheme.sea)
        .accessibilityHidden(true)
        .allowsHitTesting(false)
    }
}

struct MacCoastalCover: View {
    let daylight: CoastScene
    let textWidth: CGFloat
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        GeometryReader { proxy in
            let scene: CoastScene = scheme == .dark ? .moon : daylight
            let width = min(proxy.size.width, proxy.size.height * 3.4)
            let size = CGSize(width: width, height: proxy.size.height)
            let fade = max(0.1, 1 - (proxy.size.width - textWidth) / width)
            scene.image(in: MacRoomCover.imageFrame(for: scene, in: size))
                .frame(width: width, height: size.height)
                .clipped()
                .mask {
                    LinearGradient(stops: [
                        .init(color: .clear, location: min(0.72, fade - 0.1)),
                        .init(color: .black, location: min(1, fade + 0.42))
                    ], startPoint: .leading, endPoint: .trailing)
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
        }
        .background(LinearGradient(colors: [ChirpTheme.hero, ChirpTheme.accentSubtle],
                                   startPoint: .topLeading, endPoint: .bottomTrailing))
        .accessibilityHidden(true)
        .allowsHitTesting(false)
    }
}

private struct SidebarSpeechBadge: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Image(systemName: "waveform")
            .font(.system(size: 11, weight: .bold))
            .symbolEffect(.variableColor.iterative, options: .repeating, isActive: !reduceMotion)
            .foregroundStyle(ChirpTheme.success.foreground)
            .frame(width: 20, height: 20)
            .background(ChirpTheme.success.background, in: .circle)
            .overlay { Circle().strokeBorder(ChirpTheme.success.border.opacity(0.48)) }
            .padding(1.5).background(ChirpTheme.surface, in: .circle)
            .offset(x: 4, y: 4)
            .accessibilityLabel("正在说话")
    }
}
#endif

struct RoomThumbnail: View {
    let room: LobbyRoom
    let active: Bool
    var size: CGFloat = 44
    #if os(macOS)
    var speaking = false
    #endif

    var body: some View {
        RoomArtwork(roomID: room.id, thumbnail: true)
            .frame(width: size, height: size)
            .clipShape(.rect(cornerRadius: size * 0.28))
            .overlay(alignment: .bottomTrailing) {
                #if os(macOS)
                if active {
                    if speaking { SidebarSpeechBadge() }
                } else if room.passwordRequired { badge }
                #else
                if active || room.passwordRequired { badge }
                #endif
            }
    }

    private var badge: some View {
        Image(systemName: active ? "waveform" : "lock.fill")
            .font(.system(size: size * 0.29, weight: .semibold)).foregroundStyle(.white)
            .frame(width: size * 0.54, height: size * 0.54)
            .background(ChirpTheme.sea, in: .circle)
            .overlay { Circle().stroke(ChirpTheme.surface, lineWidth: 1.5) }
            .offset(x: 3, y: 3)
            .accessibilityLabel(active ? "当前通话" : "需要密码")
    }
}

struct GullArtwork: View {
    // Each line follows the reading order of a transparent 2 × 2 atlas.
    enum Pose: Int {
        case search, mail, friends, music
        case microphone, key, folder, journal
        #if os(macOS)
        case language, palette, laptop, speaker
        case identity, license, mixer, chime
        case privacy, deleteAccount, signOut, backup
        #endif

        var sheet: Image {
            switch self {
            case .search, .mail, .friends, .music: Image(.chirpGulls)
            case .microphone, .key, .folder, .journal: Image(.chirpSettingsGulls)
            #if os(macOS)
            case .language, .palette, .laptop, .speaker: Image(.chirpPreferences)
            case .identity, .license, .mixer, .chime: Image(.chirpSoundAndSafety)
            case .privacy, .deleteAccount, .signOut, .backup: Image(.chirpAccountGulls)
            #endif
            }
        }
    }
    let pose: Pose
    var size: CGFloat = 108

    var body: some View {
        let index = pose.rawValue % 4
        pose.sheet
            .resizable().interpolation(.high)
            .frame(width: size * 2, height: size * 2)
            .offset(x: index % 2 == 0 ? size / 2 : -size / 2, y: index < 2 ? size / 2 : -size / 2)
            .frame(width: size, height: size)
            .clipped().accessibilityHidden(true).allowsHitTesting(false)
    }
}

/// Leave the central bird clear of the welcome text on the side panel.
struct WelcomePainting: View {
    #if os(macOS)
    static func panelWidth(in window: CGSize) -> CGFloat {
        // Leave room for the form at the split breakpoint and the slogan in short windows.
        min(window.width / 2, window.width - 460, window.height * 1.25)
    }

    static func imageFrame(in panel: CGSize) -> CGRect {
        guard panel.width > 0, panel.height > 0 else { return .zero }
        // The tips in the 1254 px square are at x = 210 and 847. Center their span,
        // keeping enough water on the left to cover even a wide panel.
        let centerX: CGFloat = (210 + 847) / (2 * 1254)
        let fillWidth = panel.width / (2 * centerX)
        let side = max(fillWidth, min(panel.height, panel.width * 1.3))
        return CGRect(x: panel.width / 2 - side * centerX, y: (panel.height - side) * 0.42,
                      width: side, height: side)
    }

    // Only stretch the water above and below the central 60% of the painting.
    // The entire gull and breaking wave keep their original aspect ratio.
    private static let waterFraction: CGFloat = 0.2

    private func water(height: CGFloat, alignment: Alignment) -> some View {
        image.frame(height: height / Self.waterFraction)
            .frame(height: height, alignment: alignment)
            .clipped()
    }

    @ViewBuilder private func painting(in size: CGSize) -> some View {
        let frame = Self.imageFrame(in: size)
        if frame.height < size.height {
            let edge = frame.height * Self.waterFraction
            VStack(spacing: 0) {
                water(height: frame.minY + edge, alignment: .top)
                image.frame(height: frame.height)
                    .frame(height: frame.height - 2 * edge).clipped()
                water(height: size.height - frame.maxY + edge, alignment: .bottom)
            }
            .frame(width: frame.width)
            .position(x: frame.midX, y: size.height / 2)
        } else {
            image.frame(width: frame.width, height: frame.height)
                .position(x: frame.midX, y: frame.midY)
        }
    }
    #endif

    private var image: some View {
        Image(.chirpWelcome).resizable().interpolation(.high)
    }

    var body: some View {
        GeometryReader { proxy in
            #if os(macOS)
            painting(in: proxy.size)
            #else
            let side = max(proxy.size.width, proxy.size.height)
            image.frame(width: side, height: side)
                .position(x: proxy.size.width * 0.56, y: proxy.size.height * 0.49)
            #endif
        }
        .overlay {
            LinearGradient(stops: [
                .init(color: ChirpTheme.sea.opacity(0.68), location: 0),
                .init(color: .clear, location: 0.29),
                .init(color: .clear, location: 0.54),
                .init(color: ChirpTheme.sea.opacity(0.91), location: 0.88)
            ], startPoint: .top, endPoint: .bottom)
        }
        .clipped().accessibilityHidden(true).allowsHitTesting(false)
    }
}

/// Overlapping circular member avatars with a crisp cutout border and overflow pill.
struct AvatarStack: View {
    let members: [LobbyRoom.Member]
    var cutout: Color = ChirpTheme.surface
    var avatarSize: CGFloat = 26
    var limit = 4

    var body: some View {
        if !members.isEmpty {
            let visible = Array(members.prefix(limit))
            let overflow = members.count - visible.count
            HStack(spacing: -7) {
                ForEach(visible) { member in
                    ProfileAvatar(name: member.name, account: member.account, size: avatarSize)
                        .padding(1.75)
                        .background(cutout, in: .circle)
                }
                if overflow > 0 {
                    Text(verbatim: "+\(overflow)")
                        .font(.caption2.weight(.semibold)).monospacedDigit()
                        .foregroundStyle(ChirpTheme.selectedForeground)
                        .padding(.horizontal, 6)
                        .frame(minWidth: avatarSize, minHeight: avatarSize)
                        .background(ChirpTheme.accentSubtle, in: .capsule)
                        .padding(1.75)
                        .background(cutout, in: .capsule)
                }
            }
            .accessibilityHidden(true)
        }
    }
}

/// 10-seat visual occupancy meter matching Windows SeatMeter & Android RoomOccupancy.
struct RoomOccupancyBar: View {
    let room: LobbyRoom

    var body: some View {
        HStack(spacing: 4) {
            ForEach(0..<LobbyRoom.capacity, id: \.self) { index in
                let fill: Color = index < room.members.count
                    ? ChirpTheme.success.foreground
                    : index < room.occupiedCount ? ChirpTheme.warning.foreground : ChirpTheme.separator
                Capsule()
                    .fill(fill)
                    .frame(height: 6)
            }
        }
        .accessibilityHidden(true)
    }
}

/// Live countdown ring around a key glyph matching Windows StageKeys & Android RotationRing.
struct MiniRotationRing: View {
    @ObservedObject var call: CallController
    var size: CGFloat = 24
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            let fraction = ringFraction(for: call.rotationStatus)
            ZStack {
                Circle()
                    .stroke(ChirpTheme.separator.opacity(0.7), lineWidth: 2)
                if let fraction {
                    Circle()
                        .trim(from: 0, to: max(0, min(1, fraction)))
                        .stroke(ChirpTheme.accent, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                        .rotationEffect(.degrees(-90))
                        .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: fraction)
                }
                Image(systemName: "key.fill")
                    .font(.system(size: size * 0.44, weight: .semibold))
                    .foregroundStyle(fraction != nil ? ChirpTheme.accent : ChirpTheme.secondary)
            }
            .frame(width: size, height: size)
        }
    }

    private func ringFraction(for status: RoomRotationStatus) -> CGFloat? {
        switch status {
        case .current(let info, let seconds):
            guard info.intervalSeconds > 0 else { return nil }
            return CGFloat(seconds) / CGFloat(info.intervalSeconds)
        case .updating(let info, let seconds?):
            guard info.intervalSeconds > 0 else { return nil }
            return CGFloat(seconds) / CGFloat(info.intervalSeconds)
        default:
            return nil
        }
    }
}

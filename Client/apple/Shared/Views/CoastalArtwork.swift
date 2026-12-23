import SwiftUI

/// Windows and Android assign the same illustration to a room across launches.
enum CoastScene: Int, CaseIterable {
    case beacon, sail, moon, tide

    init(roomID: String) {
        let seed = roomID.utf16.reduce(UInt32.zero) { ($0 &* 31) &+ UInt32($1) }
        self = Self.allCases[Int((seed &+ 3) % 4)]
    }

    func frame(in size: CGSize, thumbnail: Bool) -> CGRect {
        guard size.width > 0, size.height > 0 else { return .zero }
        let width = max(size.width, size.height * 3.06)
        let height = width / 3
        let x: CGFloat = self == .tide ? 0.68 : self == .moon ? 0.84 : 0.79
        let y: CGFloat = self == .tide ? 0.47 : self == .sail ? 0.5 : 0.35
        let left = min(0, max(size.width - width, size.width * (thumbnail ? 0.5 : 0.77) - width * x))
        let top = max(height * 0.008, min(height * 0.992 - size.height, height * y - size.height / 2))
        let offset = self == .tide ? 0 : CGFloat(rawValue) * height
        return CGRect(x: left, y: -offset - top, width: width, height: self == .tide ? height : width)
    }
}

struct RoomArtwork: View {
    let roomID: String
    var thumbnail = false

    var body: some View {
        let scene = CoastScene(roomID: roomID)
        GeometryReader { proxy in
            let frame = scene.frame(in: proxy.size, thumbnail: thumbnail)
            Image(scene == .tide ? .chirpTidePanorama : .chirpCoast)
                .resizable().interpolation(.high)
                .frame(width: frame.width, height: frame.height)
                .position(x: frame.midX, y: frame.midY)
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

struct RoomThumbnail: View {
    let room: LobbyRoom
    let active: Bool
    var size: CGFloat = 44

    var body: some View {
        RoomArtwork(roomID: room.id, thumbnail: true)
            .frame(width: size, height: size)
            .clipShape(.rect(cornerRadius: size * 0.28))
            .overlay(alignment: .bottomTrailing) {
                if active || room.passwordRequired {
                    Image(systemName: active ? "waveform" : "lock.fill")
                        .font(.system(size: size * 0.29, weight: .semibold)).foregroundStyle(.white)
                        .frame(width: size * 0.54, height: size * 0.54)
                        .background(ChirpTheme.sea, in: .circle)
                        .overlay { Circle().stroke(ChirpTheme.surface, lineWidth: 1.5) }
                        .offset(x: 3, y: 3)
                        .accessibilityLabel(active ? "当前通话" : "需要密码")
                }
            }
    }
}

struct GullArtwork: View {
    enum Pose: Int { case search, mail, friends, music, microphone, key, folder, journal }
    let pose: Pose
    var size: CGFloat = 108

    var body: some View {
        let index = pose.rawValue % 4
        Image(pose.rawValue < 4 ? .chirpGulls : .chirpSettingsGulls)
            .resizable().interpolation(.high)
            .frame(width: size * 2, height: size * 2)
            .offset(x: index % 2 == 0 ? size / 2 : -size / 2, y: index < 2 ? size / 2 : -size / 2)
            .frame(width: size, height: size)
            .clipped().accessibilityHidden(true).allowsHitTesting(false)
    }
}

/// Leave the central bird clear of the welcome text on the side panel.
struct WelcomePainting: View {
    var body: some View {
        GeometryReader { proxy in
            let side = max(proxy.size.width, proxy.size.height)
            Image(.chirpWelcome).resizable().interpolation(.high)
                .frame(width: side, height: side)
                .position(x: proxy.size.width * 0.56, y: proxy.size.height * 0.49)
                .overlay {
                    LinearGradient(stops: [
                        .init(color: ChirpTheme.sea.opacity(0.68), location: 0),
                        .init(color: .clear, location: 0.29),
                        .init(color: .clear, location: 0.54),
                        .init(color: ChirpTheme.sea.opacity(0.91), location: 0.88)
                    ], startPoint: .top, endPoint: .bottom)
                }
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

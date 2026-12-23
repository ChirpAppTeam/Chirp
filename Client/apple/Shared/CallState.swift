import ChirpMLS
import Observation
import Foundation

enum CallPhase: Sendable {
    case idle, securing, active
}

/// The lobby observes navigation separately from frequent call and audio updates.
/// Once inside, a renewal, interruption or rebuild stays on the call screen.
@MainActor @Observable final class RoomEntry {
    enum Screen { case negotiating, connecting, call }
    private(set) var screen: Screen = .negotiating

    func update(admitted: Bool, ready: @autoclosure () -> Bool) {
        guard screen != .call else { return }
        let next: Screen
        if admitted { next = ready() ? .call : .connecting }
        else { next = .negotiating }
        if next != screen { screen = next }
    }
}

enum MicrophoneAction: Equatable {
    case mute, unmute

    static func available(isMuted: Bool, connected: Bool, interrupted: Bool,
                          changingPreset: Bool, changingMicrophone: Bool) -> Self? {
        if !isMuted { return .mute }
        return connected && !interrupted && !changingPreset && !changingMicrophone ? .unmute : nil
    }
}

struct RoomAudioStatus: Equatable, Sendable {
    let microphone: Bool
    let listening: Bool
}

extension RoomAudioStatus {
    // Zero is an encrypted "unknown" update, sent on the same schedule.
    var code: UInt8 { 1 + (listening ? 2 : 0) + (microphone ? 1 : 0) }

    init?(code: UInt8) {
        guard (1...4).contains(code) else { return nil }
        microphone = code.isMultiple(of: 2)
        listening = code >= 3
    }
}

/// Local playback is independent of the microphone and listening bits sent to the room.
struct MemberVolume: Equatable, Sendable {
    static let range = 0.0...200.0
    static let step = 5.0
    private(set) var lastAudiblePercent = 100
    private(set) var isMuted = false
    var percent: Int { isMuted ? 0 : lastAudiblePercent }
    var muteTogglePercent: Double { isMuted ? Double(lastAudiblePercent) : 0 }
    var gain: Double { Double(percent) / 100 }

    static func percent(for value: Double) -> Int? {
        guard value.isFinite else { return nil }
        let bounded = min(range.upperBound, max(range.lowerBound, value))
        return Int((bounded / step).rounded() * step)
    }

    mutating func set(_ value: Double) {
        guard let percent = Self.percent(for: value) else { return }
        isMuted = percent == 0
        if !isMuted { lastAudiblePercent = percent }
    }
}

struct CallPlayback: Equatable, Sendable {
    var listening = true
    var playbackPercent = 100
    // Keep the entry across key rotations and verification pauses, never across departures.
    private var volumes = [String: MemberVolume]()

    func volume(for member: CallMember) -> MemberVolume? {
        guard member.identity.isPeer else { return nil }
        return volumes[member.id] ?? MemberVolume()
    }

    mutating func setVolume(_ percent: Double, for id: String, in members: [CallMember]) {
        guard let member = members.first(where: { $0.id == id }), var value = volume(for: member) else { return }
        value.set(percent)
        volumes[id] = value == MemberVolume() ? nil : value
    }

    mutating func retainMembers(_ members: [CallMember]) {
        volumes = volumes.filter { id, _ in members.contains { $0.id == id } }
    }

    func gain(for entryID: String?) -> Double {
        guard listening, let entryID else { return 0 }
        return (volumes[entryID]?.gain ?? 1) * (Double(playbackPercent) / 100)
    }
}

struct CallMember: Identifiable, Equatable, Sendable {
    let id: String
    let identity: RoomIdentity
    let platform: String
    let entry: Data
    let isSpeaking: Bool
    private let report: RoomAudioStatus?
    private let reportExpiry: ContinuousClock.Instant?
    var audio: RoomAudioStatus? { audio(at: .now) }

    func audio(at now: ContinuousClock.Instant) -> RoomAudioStatus? {
        if let reportExpiry, now >= reportExpiry { return nil }
        return report
    }

    init(_ member: RoomMember, identity: RoomIdentity, participants: [CallMediaParticipant],
         audio: RoomAudioStatus? = nil, expires: ContinuousClock.Instant? = nil) {
        id = member.entry.hexString
        self.identity = identity
        entry = member.entry
        platform = member.platform
        if case .pending = identity {
            isSpeaking = false
            report = nil
            reportExpiry = nil
        } else {
            let participant = participants.first { $0.identity == member.alias }
            isSpeaking = participant?.microphoneEnabled == true && participant?.speaking == true
            // Track signaling is controlled by the relay. Never substitute it
            // for a missing or expired authenticated audio report.
            report = identity == .own || expires != nil ? audio : nil
            reportExpiry = identity == .own ? nil : expires
        }
    }
}

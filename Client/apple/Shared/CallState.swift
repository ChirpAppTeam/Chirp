import ChirpMLS
import Observation

enum CallPhase: Sendable {
    case idle, securing, verifying, active
}

/// The lobby observes navigation separately from frequent call and audio updates.
/// Once inside, a renewal, interruption or rebuild stays on the call screen.
@MainActor @Observable final class RoomEntry {
    enum Screen { case negotiating, verifying, connecting, call }
    private(set) var screen: Screen = .negotiating

    func update(needsVerification: Bool, admitted: Bool, ready: @autoclosure () -> Bool) {
        guard screen != .call else { return }
        let next: Screen
        if admitted { next = ready() ? .call : .connecting }
        else { next = needsVerification ? .verifying : .negotiating }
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

    mutating func set(_ value: Double) {
        guard value.isFinite else { return }
        let bounded = min(Self.range.upperBound, max(Self.range.lowerBound, value))
        let percent = Int((bounded / Self.step).rounded() * Self.step)
        isMuted = percent == 0
        if !isMuted { lastAudiblePercent = percent }
    }
}

struct CallPlayback: Equatable, Sendable {
    var listening = true
    // Keep the entry across key rotations and verification pauses, never across departures.
    private var volumes = [String: MemberVolume]()

    func volume(for member: CallMember) -> MemberVolume? {
        guard case .friend = member.identity else { return nil }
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
        return volumes[entryID]?.gain ?? 1
    }
}

struct CallMember: Identifiable, Equatable, Sendable {
    let id: String
    let identity: RoomIdentity
    let isSpeaking: Bool
    let audio: RoomAudioStatus?

    init(_ member: RoomMember, identity: RoomIdentity, participants: [CallMediaParticipant], audio: RoomAudioStatus? = nil) {
        id = member.entry.hexString
        self.identity = identity
        if case .pending = identity {
            isSpeaking = false
            self.audio = nil
        } else {
            let participant = participants.first { $0.identity == member.alias }
            isSpeaking = participant?.microphoneEnabled == true && participant?.speaking == true
            // Track signaling is controlled by the relay. Never substitute it
            // for a missing or expired authenticated audio report.
            self.audio = audio
        }
    }
}

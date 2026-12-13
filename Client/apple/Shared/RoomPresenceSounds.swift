import AVFoundation
import Foundation

enum RoomPresenceSound: String, CaseIterable, Sendable {
    case joined = "JoinTheRoom"
    case left = "LeftTheRoom"
    case verification = "VerificationNeeded"

    var resourceURL: URL? {
        AppLocalization.resourceBundle.url(forResource: rawValue, withExtension: self == .verification ? "m4a" : "mp3")
    }
}

/// Only changes to the confirmed roster produce arrival and departure cues.
struct RoomPresenceTracker {
    private var peers: Set<String>?
    private var needsBaseline = false

    mutating func confirm(_ identities: Set<String>, localIdentity: String) -> [RoomPresenceSound] {
        guard identities.contains(localIdentity) else { return [] }
        let next = identities.subtracting([localIdentity])
        defer { peers = next; needsBaseline = false }
        // The first ready group confirms our own entry once, regardless of room size.
        guard let peers else { return [.joined] }
        guard !needsBaseline else { return [] }
        var sounds: [RoomPresenceSound] = []
        if !peers.subtracting(next).isEmpty { sounds.append(.left) }
        if !next.subtracting(peers).isEmpty { sounds.append(.joined) }
        return sounds
    }

    /// Changes while we could not hear the room are not replayed on recovery.
    mutating func resynchronize() { needsBaseline = peers != nil }
}

@MainActor
protocol RoomSoundPlaying: AnyObject {
    var isPlaying: Bool { get }
    func playFromStart() -> Bool
    func stop()
    func setOutputDeviceID(_ id: String?)
}

extension AVAudioPlayer: RoomSoundPlaying {
    func playFromStart() -> Bool {
        currentTime = 0
        return play()
    }
}

/// Share the call's existing output. Never reconfigure its audio session for a cue.
@MainActor
final class RoomPresenceSounds {
    private struct Pending {
        let sound: RoomPresenceSound
        let deadline: ContinuousClock.Instant
    }
    private let makePlayer: (RoomPresenceSound) throws -> any RoomSoundPlaying
    private let now: () -> ContinuousClock.Instant
    private let repeatInterval: Duration
    private var pending: [Pending] = []
    private var current: (sound: RoomPresenceSound, player: any RoomSoundPlaying)?
    private var task: Task<Void, Never>?
    private var outputDeviceID: String?
    private var verificationPlayer: (any RoomSoundPlaying)?
    private var once = [Data: ContinuousClock.Instant]()
    private var repeating = [Data: ContinuousClock.Instant]()
    private var pause: Task<Void, Never>?

    init(makePlayer: @escaping (RoomPresenceSound) throws -> any RoomSoundPlaying = { sound in
        guard let url = sound.resourceURL else { throw CocoaError(.fileNoSuchFile) }
        return try AVAudioPlayer(contentsOf: url)
    }, now: @escaping () -> ContinuousClock.Instant = { .now },
       repeatInterval: Duration = .seconds(5)) {
        self.makePlayer = makePlayer
        self.now = now
        self.repeatInterval = repeatInterval
    }

    isolated deinit { stop() }

    /// A single cue covers all its owners, even requests arriving during playback.
    /// Once a pair needs local work, completion must stop its share of the cue
    /// even when someone else in the room still needs verification.
    func updateVerification(first: Set<Data>, active: [Data: ContinuousClock.Instant], repeating local: Set<Data>) {
        // A new request can arrive between the end of a cue and the next poll.
        if let current, current.sound == .verification, !current.player.isPlaying {
            task?.cancel()
            task = nil
            finishCurrent()
        }
        once = active.filter { id, _ in !local.contains(id) && (first.contains(id) || once[id] != nil) }
        let next = active.filter { local.contains($0.key) }
        if next.isEmpty || next.keys.contains(where: { repeating[$0] == nil }) { cancelPause() }
        repeating = next
        if once.isEmpty && repeating.isEmpty {
            if current?.sound == .verification { stopCurrent() }
            verificationPlayer = nil
        }
        schedule()
    }

    func enqueue(_ sound: RoomPresenceSound) {
        precondition(sound != .verification)
        let instant = now()
        pending.removeAll { $0.deadline < instant }
        let next = Pending(sound: sound, deadline: instant.advanced(by: .seconds(3)))
        if pending.last?.sound == sound {
            pending[pending.count - 1] = next
        } else {
            if pending.count == 4 { pending.removeFirst() }
            pending.append(next)
        }
        schedule()
    }

    func setOutputDeviceID(_ id: String?) {
        guard id != outputDeviceID else { return }
        if current?.sound == .verification { finishVerification() }
        stopCurrent()
        pending.removeAll()
        verificationPlayer = nil
        outputDeviceID = id
        schedule()
    }

    func stop() {
        stopCurrent()
        cancelPause()
        pending.removeAll()
        once.removeAll()
        repeating.removeAll()
        verificationPlayer = nil
    }

    private var verificationDue: Bool {
        !once.isEmpty || (!repeating.isEmpty && pause == nil)
    }

    private func schedule() {
        guard task == nil, !pending.isEmpty || verificationDue else { return }
        task = Task { [weak self] in
            while !Task.isCancelled, let player = self?.startNext() {
                do {
                    while player.isPlaying { try await Task.sleep(for: .milliseconds(50)) }
                } catch { return }
                guard !Task.isCancelled else { return }
                self?.finishCurrent()
            }
            if !Task.isCancelled { self?.task = nil }
        }
    }

    private func startNext() -> (any RoomSoundPlaying)? {
        while !pending.isEmpty {
            let next = pending.removeFirst()
            if next.deadline >= now(), let player = play(next.sound) { return player }
        }
        // A queued cue or repeat can wake before the session's expiry callback.
        let instant = now()
        once = once.filter { $0.value > instant }
        repeating = repeating.filter { $0.value > instant }
        guard verificationDue else { return nil }
        cancelPause()
        if let player = play(.verification) { return player }
        // A failed attempt still observes the gap. The request stays visible.
        verificationPlayer = nil
        finishVerification()
        return nil
    }

    private func play(_ sound: RoomPresenceSound) -> (any RoomSoundPlaying)? {
        do {
            let cached = sound == .verification ? verificationPlayer : nil
            let player = try cached ?? makePlayer(sound)
            player.setOutputDeviceID(outputDeviceID)
            guard player.playFromStart() else { player.stop(); return nil }
            if sound == .verification { verificationPlayer = player }
            current = (sound, player)
            return player
        } catch {
            ClientLog.shared.record(.audio, "presenceSound", outcome: .failed)
            return nil
        }
    }

    private func finishCurrent() {
        if current?.sound == .verification { finishVerification() }
        current?.player.stop()
        current = nil
    }

    private func stopCurrent() {
        task?.cancel()
        task = nil
        current?.player.stop()
        current = nil
    }

    private func finishVerification() {
        once.removeAll()
        guard !repeating.isEmpty else { verificationPlayer = nil; return }
        pause = Task { [weak self, repeatInterval] in
            do { try await Task.sleep(for: repeatInterval) } catch { return }
            guard !Task.isCancelled else { return }
            self?.pause = nil
            self?.schedule()
        }
    }

    private func cancelPause() {
        pause?.cancel()
        pause = nil
    }
}

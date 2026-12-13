import AVFoundation
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@MainActor
final class TestRoomSoundPlayer: RoomSoundPlaying {
    var isPlaying = false
    var canPlay = true
    var outputDeviceID: String?
    var stops = 0
    var finishesImmediately = false
    private(set) var starts = [ContinuousClock.Instant]()
    func playFromStart() -> Bool {
        starts.append(.now)
        isPlaying = canPlay && !finishesImmediately
        return canPlay
    }
    func stop() { stops += 1; isPlaying = false }
    func setOutputDeviceID(_ id: String?) { outputDeviceID = id }
}

private var expiry: ContinuousClock.Instant { .now + .seconds(60) }

@MainActor
private func soundEventually(timeout: Duration = .seconds(3), _ predicate: () -> Bool) async throws {
    let deadline = ContinuousClock.now.advanced(by: timeout)
    while !predicate() {
        guard ContinuousClock.now < deadline else { throw NSError(domain: "Room sound condition timed out", code: 1) }
        try await Task.sleep(for: .milliseconds(5))
    }
}

@Test func confirmedPresenceIgnoresRekeysAndCoalescesEachKindOfMembershipChange() {
    var tracker = RoomPresenceTracker()
    #expect(tracker.confirm(["self", "a", "b"], localIdentity: "self") == [.joined])
    #expect(tracker.confirm(["b", "self", "a"], localIdentity: "self").isEmpty)
    #expect(tracker.confirm(["self", "c", "d"], localIdentity: "self") == [.left, .joined])
    #expect(tracker.confirm(["self"], localIdentity: "self") == [.left])
    #expect(tracker.confirm(["self"], localIdentity: "self").isEmpty)
}

@Test func presenceRecoveryEstablishesASilentBaselineWithoutRepeatingOurEntry() {
    var tracker = RoomPresenceTracker()
    tracker.resynchronize() // An interruption before first readiness still allows our confirmation.
    #expect(tracker.confirm(["self", "a"], localIdentity: "self") == [.joined])
    tracker.resynchronize()
    #expect(tracker.confirm(["self", "b"], localIdentity: "self").isEmpty)
    #expect(tracker.confirm(["self", "b", "c"], localIdentity: "self") == [.joined])
    #expect(tracker.confirm([], localIdentity: "self").isEmpty)
    #expect(tracker.confirm(["self", "b", "c"], localIdentity: "self").isEmpty)
}

@Test @MainActor func verificationRepeatsFiveSecondsAfterCompletionAndReusesThePlayer() async throws {
    let d = Data([1]), player = TestRoomSoundPlayer()
    var created = 0
    let audio = RoomPresenceSounds(makePlayer: { sound in
        #expect(sound == .verification)
        created += 1
        return player
    })
    defer { audio.stop() }
    audio.updateVerification(first: [d], active: [d: expiry], repeating: [d])
    try await soundEventually { player.isPlaying }
    try await Task.sleep(for: .milliseconds(150))
    let end = ContinuousClock.now
    player.isPlaying = false
    try await soundEventually(timeout: .seconds(7)) { player.starts.count == 2 }
    #expect(created == 1 && player.isPlaying)
    #expect(end.duration(to: player.starts[1]) >= .seconds(5))
    audio.updateVerification(first: [], active: [d: expiry], repeating: [])
    #expect(!player.isPlaying)
}

@Test @MainActor func verificationMergesOverlapsWithoutLosingMembershipCues() async throws {
    let d = Data([1]), e = Data([2])
    var requested: [RoomPresenceSound] = [], players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer(); players.append(player); return player
    })
    defer { audio.stop() }
    audio.updateVerification(first: [d], active: [d: expiry], repeating: [d])
    try await soundEventually { players.count == 1 }
    audio.enqueue(.joined)
    // E's one-off overlaps D's loop. Removing D must let E finish.
    audio.updateVerification(first: [e], active: [d: expiry, e: expiry], repeating: [d])
    audio.updateVerification(first: [], active: [e: expiry], repeating: [])
    #expect(players[0].isPlaying && players[0].starts.count == 1)
    players[0].isPlaying = false
    try await soundEventually { players.count == 2 }
    // A withdrawn request waiting behind the arrival must never play.
    audio.updateVerification(first: [d], active: [d: expiry], repeating: [d])
    audio.updateVerification(first: [], active: [:], repeating: [])
    #expect(players[1].isPlaying)
    audio.enqueue(.left)
    players[1].isPlaying = false
    try await soundEventually { players.count == 3 }
    #expect(requested == [.verification, .joined, .left])
}

@Test @MainActor func verificationTracksTheSelectedOutputAndCancelsOldSleeps() async throws {
    let d = Data([1]), e = Data([2])
    var players = [TestRoomSoundPlayer]()
    let audio = RoomPresenceSounds(makePlayer: { _ in
        let player = TestRoomSoundPlayer(); players.append(player); return player
    }, repeatInterval: .milliseconds(60))
    defer { audio.stop() }
    audio.setOutputDeviceID("usb-test")
    audio.updateVerification(first: [d], active: [d: expiry], repeating: [d])
    try await soundEventually { players.count == 1 }
    #expect(players[0].outputDeviceID == "usb-test")
    audio.setOutputDeviceID(nil)
    #expect(!players[0].isPlaying)
    try await soundEventually { players.count == 2 }
    #expect(players[1].outputDeviceID == nil)
    players[1].isPlaying = false
    try await soundEventually { players[1].stops > 0 }
    audio.stop()
    audio.updateVerification(first: [e], active: [e: expiry], repeating: [])
    try await soundEventually { players.count == 3 }
    try await Task.sleep(for: .milliseconds(150))
    #expect(players[2].isPlaying && players[2].starts.count == 1)
    audio.setOutputDeviceID("headphones-test")
    #expect(!players[2].isPlaying)
    try await Task.sleep(for: .milliseconds(120))
    #expect(players.count == 3)
}

@Test @MainActor func verificationArrivingJustAfterPlaybackStillGetsItsFirstCue() async throws {
    let d = Data([1]), e = Data([2]), player = TestRoomSoundPlayer()
    let audio = RoomPresenceSounds(makePlayer: { _ in player })
    defer { audio.stop() }
    audio.updateVerification(first: [d], active: [d: expiry], repeating: [])
    try await soundEventually { player.isPlaying }
    player.isPlaying = false
    audio.updateVerification(first: [e], active: [d: expiry, e: expiry], repeating: [])
    try await soundEventually { player.starts.count == 2 }
    audio.updateVerification(first: [], active: [d: expiry], repeating: [])
    #expect(!player.isPlaying)
}

@Test @MainActor func verificationChecksExpiryAgainWhenDequeuing() async throws {
    let d = Data([1]), e = Data([2]), player = TestRoomSoundPlayer()
    var instant = ContinuousClock.now
    var requested = [RoomPresenceSound]()
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        return player
    }, now: { instant })
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { player.isPlaying }
    let deadline = instant + .seconds(1)
    audio.updateVerification(first: [d, e], active: [d: deadline, e: deadline], repeating: [e])
    instant = deadline
    player.isPlaying = false
    try await soundEventually { player.stops > 0 }
    #expect(requested == [.joined])
}

@Test @MainActor func roomSoundsPlaySeriallyAndCoalescePendingDuplicates() async throws {
    var requested: [RoomPresenceSound] = [], players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer(); players.append(player); return player
    })
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    audio.enqueue(.left); audio.enqueue(.left)
    #expect(requested == [.joined] && players[0].isPlaying)
    players[0].isPlaying = false
    try await soundEventually { players.count == 2 }
    #expect(requested == [.joined, .left] && players[0].stops > 0 && players[1].isPlaying)
    players[1].isPlaying = false
    audio.enqueue(.joined)
    try await soundEventually { players.count == 3 }
    #expect(requested == [.joined, .left, .joined])
}

@Test @MainActor func stoppingRoomSoundsDiscardsTheOldQueueWithoutCancellingNewPlayback() async throws {
    var requested: [RoomPresenceSound] = [], players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer(); players.append(player); return player
    })
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    audio.enqueue(.left)
    audio.stop()
    #expect(!players[0].isPlaying)
    audio.enqueue(.joined)
    try await soundEventually { players.count == 2 }
    #expect(requested == [.joined, .joined] && players[1].isPlaying)
}

@Test @MainActor func roomSoundsFollowExplicitOutputAndReturnToTheSystemDevice() async throws {
    var players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { _ in
        let player = TestRoomSoundPlayer(); players.append(player); return player
    })
    defer { audio.stop() }
    audio.setOutputDeviceID("usb-test")
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    #expect(players[0].outputDeviceID == "usb-test")
    audio.enqueue(.left)
    audio.setOutputDeviceID("headphones-test")
    #expect(!players[0].isPlaying)
    audio.enqueue(.joined)
    try await soundEventually { players.count == 2 }
    #expect(players[1].outputDeviceID == "headphones-test")
    audio.setOutputDeviceID(nil)
    audio.enqueue(.left)
    try await soundEventually { players.count == 3 }
    #expect(players[2].outputDeviceID == nil && !players[1].isPlaying)
}

@Test @MainActor func roomSoundsDropExpiredAnnouncementsInsteadOfBuildingABacklog() async throws {
    var instant = ContinuousClock.now
    var requested: [RoomPresenceSound] = [], players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer(); players.append(player); return player
    }, now: { instant })
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    audio.enqueue(.left)
    instant = instant.advanced(by: .seconds(4))
    players[0].isPlaying = false
    audio.enqueue(.joined)
    try await soundEventually { players.count == 2 }
    #expect(requested == [.joined, .joined])
}

@Test @MainActor func failedRoomSoundsDoNotBlockLaterAnnouncements() async throws {
    var attempts = 0, players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { _ in
        attempts += 1
        if attempts == 1 { throw CocoaError(.fileReadCorruptFile) }
        let player = TestRoomSoundPlayer()
        player.canPlay = attempts != 2
        players.append(player)
        return player
    })
    defer { audio.stop() }
    audio.enqueue(.joined); audio.enqueue(.left); audio.enqueue(.joined)
    try await soundEventually { attempts == 3 }
    #expect(players.count == 2 && players[0].stops > 0 && players[1].isPlaying)
}

@Test @MainActor func coalescedRoomSoundsKeepTheNewestEventsDeadline() async throws {
    var instant = ContinuousClock.now
    var requested: [RoomPresenceSound] = [], players: [TestRoomSoundPlayer] = []
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer(); players.append(player); return player
    }, now: { instant })
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    audio.enqueue(.left)
    instant = instant.advanced(by: .seconds(2))
    audio.enqueue(.left)
    instant = instant.advanced(by: .seconds(2))
    players[0].isPlaying = false
    try await soundEventually { players.count == 2 }
    #expect(requested == [.joined, .left])
}

@Test @MainActor func releasingRoomSoundsStopsOutputAndPendingAnnouncements() async throws {
    let player = TestRoomSoundPlayer()
    var audio: RoomPresenceSounds? = RoomPresenceSounds(makePlayer: { _ in player })
    audio?.enqueue(.joined)
    try await soundEventually { player.isPlaying }
    audio?.enqueue(.left)
    audio = nil
    #expect(!player.isPlaying && player.stops > 0)
}

@Test @MainActor func bundledRoomSoundsDecodeWithoutStartingAudioOutput() throws {
    for sound in RoomPresenceSound.allCases {
        let player = try AVAudioPlayer(contentsOf: #require(sound.resourceURL))
        #expect(player.duration > 1 && player.duration < 3)
        #expect(player.numberOfChannels == 1 && !player.isPlaying)
    }
}

@Test func verificationSoundHasTwoGroupsOfThreeShortTones() throws {
    let file = try AVAudioFile(forReading: #require(RoomPresenceSound.verification.resourceURL))
    let buffer = try #require(AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: AVAudioFrameCount(file.length)))
    try file.read(into: buffer)
    let samples = try #require(buffer.floatChannelData)[0]
    let window = Int(file.processingFormat.sampleRate / 100)
    var starts: [Int] = []
    var audible = false
    for frame in stride(from: 0, to: Int(buffer.frameLength) - window, by: window) {
        let loud = (frame..<(frame + window)).contains { abs(samples[$0]) > 0.05 }
        if loud && !audible { starts.append(frame / window) }
        audible = loud
    }
    try #require(starts.count == 6)
    let gaps = zip(starts.dropFirst(), starts).map { $0 - $1 }
    #expect(gaps[2] > 45)
    #expect([gaps[0], gaps[1], gaps[3], gaps[4]].allSatisfy { (18...30).contains($0) })
}

@MainActor
private final class RoomSoundCompletion: NSObject, AVAudioPlayerDelegate {
    var completed: [Bool] = []
    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        completed.append(flag)
    }
}

/// Run in a separate process to exercise cold, output-only playback. No input
/// device, microphone permission, room, login, or network transport is involved.
@Suite(.serialized, .enabled(if: ProcessInfo.processInfo.environment["CHIRP_ROOM_SOUND_PLAYBACK_CHECK"] == "1"))
@MainActor struct RoomPresencePlaybackHardwareTests {
    // Opening output and playing a cue must leave time to renew the three-second grant.
    private func monitorMainActor() -> () -> Void {
        var last = ContinuousClock.now
        var longest = Duration.zero
        let ticks = Task {
            while !Task.isCancelled {
                try await Task.sleep(for: .milliseconds(20))
                let now = ContinuousClock.now
                longest = max(longest, last.duration(to: now))
                last = now
            }
        }
        return {
            ticks.cancel()
            let gap = max(longest, last.duration(to: .now))
            print("Longest main actor interval", gap)
            #expect(gap < .seconds(3))
        }
    }

    @Test func mutedPlayerCompletesTwoVerificationCues() async throws {
        let completion = RoomSoundCompletion(), d = Data([1])
        // The controller only enables cues after the room has opened output.
        let playback = RoomAudioPlayback()
        let check = monitorMainActor()
        defer { check() }
        let start = ContinuousClock.now
        try await playback.start { {} }
        print("Room output opened in", start.duration(to: .now))
        defer { playback.stop() }
        let silence = try #require(playback.player)
        try #require(silence.isPlaying)
        var created = 0
        let cues = RoomPresenceSounds(makePlayer: { sound in
            let player = try AVAudioPlayer(contentsOf: #require(sound.resourceURL))
            player.volume = 0
            player.delegate = completion
            created += 1
            return player
        })
        defer { cues.stop() }
        cues.updateVerification(first: [d], active: [d: expiry], repeating: [d])
        try await soundEventually(timeout: .seconds(16)) { completion.completed.count == 2 }
        cues.updateVerification(first: [], active: [:], repeating: [])
        #expect(created == 1 && completion.completed.allSatisfy { $0 } && silence.isPlaying)
    }

    @Test func coldListeningKeepsOutputRunningBetweenCompleteRoomCues() async throws {
        let playback = RoomAudioPlayback()
        let completion = RoomSoundCompletion()
        let cues = RoomPresenceSounds(makePlayer: { sound in
            let player = try AVAudioPlayer(contentsOf: #require(sound.resourceURL))
            player.volume = 0.05
            player.delegate = completion
            return player
        })
        defer { cues.stop(); playback.stop() }
        #if os(macOS)
        let check = monitorMainActor()
        defer { check() }
        #endif
        try await playback.start { {} }
        let silence = try #require(playback.player)
        for (index, sound) in RoomPresenceSound.allCases.enumerated() {
            // Let the output advance without a microphone or remote audio,
            // including an idle gap longer than the silence buffer itself.
            try await Task.sleep(for: .milliseconds(1_200))
            #expect(silence.isPlaying && silence.numberOfLoops == -1)
            if sound == .verification {
                cues.updateVerification(first: [Data([1])], active: [Data([1]): expiry], repeating: [])
            } else {
                cues.enqueue(sound)
            }
            try await soundEventually { completion.completed.count == index + 1 }
            #expect(completion.completed.allSatisfy { $0 } && silence.isPlaying)
        }
        playback.stop()
        #expect(!silence.isPlaying)
    }
}

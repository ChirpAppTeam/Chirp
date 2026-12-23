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
    var volume: Float = 1
    var hasAudibleSamples = true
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


@Test @MainActor func appVolumeCapsCuesAndCancelsPendingWarningsWithoutReplayingThem() {
    let first = TestRoomSoundPlayer()
    first.volume = 0.5
    first.hasAudibleSamples = false
    let sounds = RoomPresenceSounds(makePlayer: { _ in first })
    var releases = 0
    sounds.setPlaybackVolume(200)
    #expect(sounds.security(.limited) { releases += 1 })
    #expect(first.volume == 0.5 && first.isPlaying)
    sounds.setPlaybackVolume(50)
    #expect(first.volume == 0.25 && releases == 0)
    sounds.setPlaybackVolume(0)
    #expect(!first.isPlaying && releases == 1)
    #expect(!sounds.security(.limited) { releases += 1 })
    sounds.enqueue(.joined)
    sounds.invitations([Data([1])], audible: true)
    sounds.setPlaybackVolume(100)
    sounds.invitations([Data([1])], audible: true)
    #expect(releases == 2 && first.starts.count == 1 && !first.isPlaying)
}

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

@Test @MainActor func securityCuesPreemptPresenceAndDoNotRepeat() async throws {
    var requests = [RoomPresenceSound](), players = [TestRoomSoundPlayer]()
    let audio = RoomPresenceSounds { cue in
        requests.append(cue)
        let player = TestRoomSoundPlayer()
        players.append(player)
        return player
    }
    defer { audio.stop() }
    audio.enqueue(.joined)
    try await soundEventually { players.count == 1 }
    audio.enqueue(.left)
    #expect(audio.security(.limited))
    #expect(!players[0].isPlaying && players[1].isPlaying)
    #expect(audio.security(.restored))
    #expect(players[1].isPlaying && players.count == 2)
    players[1].isPlaying = false
    try await soundEventually { players.count == 3 && players[2].isPlaying }
    players[2].isPlaying = false
    try await soundEventually { players[2].stops > 0 }
    #expect(requests == [.joined, .limited, .restored])
    let failed = RoomPresenceSounds { _ in throw CocoaError(.fileNoSuchFile) }
    #expect(!failed.security(.limited))
}

@Test @MainActor func roomSoundsDuringMicrophoneSetupKeepPrioritiesAndExpiry() async throws {
    var instant = ContinuousClock.now
    var requested = [RoomPresenceSound]()
    let audio = RoomPresenceSounds(makePlayer: { sound in
        requested.append(sound)
        let player = TestRoomSoundPlayer()
        player.finishesImmediately = true
        return player
    }, now: { instant })
    defer { audio.stop() }
    audio.waitingForEntryMicrophone = true
    audio.enqueue(.joined)
    audio.invitations([Data([1])], audible: true)
    try await soundEventually { !requested.isEmpty }
    #expect(requested == [.invitation])
    #expect(audio.security(.limited))
    audio.enqueue(.left)
    instant += .seconds(4)
    audio.waitingForEntryMicrophone = false
    audio.enqueue(.joined)
    try await soundEventually { requested.count >= 3 }
    #expect(requested == [.invitation, .limited, .joined])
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
        for language in [AppLanguage.english, .simplifiedChinese] {
            let player = try AVAudioPlayer(contentsOf: #require(sound.resource(for: language)))
            #expect(player.duration > 1 && player.duration < 4)
            #expect(player.numberOfChannels == 1 && !player.isPlaying)
        }
    }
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

    @Test func mutedPlayerCompletesBothSecurityCues() async throws {
        let completion = RoomSoundCompletion()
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
        cues.enqueue(.limited)
        try await soundEventually(timeout: .seconds(6)) { completion.completed.count == 1 }
        cues.enqueue(.restored)
        try await soundEventually(timeout: .seconds(16)) { completion.completed.count == 2 }
        #expect(created == 2 && completion.completed.allSatisfy { $0 } && silence.isPlaying)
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
            cues.enqueue(sound)
            try await soundEventually(timeout: .seconds(6)) { completion.completed.count == index + 1 }
            #expect(completion.completed.allSatisfy { $0 } && silence.isPlaying)
        }
        playback.stop()
        #expect(!silence.isPlaying)
    }
}

@Test @MainActor func warningsWaitForAudibleSamplesOrCancellationAndAcknowledgeOnce() async throws {
    var players = [TestRoomSoundPlayer](), acknowledgements = [Int]()
    let sounds = RoomPresenceSounds { _ in
        let player = TestRoomSoundPlayer()
        player.hasAudibleSamples = false
        players.append(player)
        return player
    }
    defer { sounds.stop() }
    sounds.security(.limited) { acknowledgements.append(1) }
    try #require(players.count == 1 && players[0].isPlaying)
    #expect(acknowledgements.isEmpty)
    sounds.silenceMembership()
    players[0].hasAudibleSamples = true
    try await soundEventually { acknowledgements == [1] }
    players[0].isPlaying = false
    try await soundEventually { players[0].stops == 1 }
    sounds.security(.limited) { acknowledgements.append(2) }
    sounds.security(.limited) { acknowledgements.append(3) }
    try #require(acknowledgements == [1] && players.count == 2)
    sounds.stop()
    sounds.stop()
    #expect(acknowledgements == [1, 2, 3])
    let failed = RoomPresenceSounds { _ in throw CocoaError(.fileNoSuchFile) }
    #expect(!failed.security(.limited, acknowledge: { acknowledgements.append(4) }))
    #expect(acknowledgements == [1, 2, 3, 4])
}

@Test @MainActor func roomInvitationsAreScopedDeduplicatedAndIndependentOfMembershipSounds() async throws {
    var requested = [RoomPresenceSound](), players = [TestRoomSoundPlayer]()
    let audio = RoomPresenceSounds { cue in
        requested.append(cue)
        let player = TestRoomSoundPlayer()
        players.append(player)
        return player
    }
    defer { audio.stop() }
    let a = Data([1]), b = Data([2]), c = Data([3])
    audio.enqueue(.joined)
    try await soundEventually { requested == [.joined] }
    audio.enqueue(.left)
    audio.invitations([a, b, a], audible: true)
    audio.silenceMembership()
    try await soundEventually { requested == [.joined, .invitation] }
    audio.invitations([b], audible: true)
    try await soundEventually { requested.count == 3 }
    #expect(!players[1].isPlaying && players[2].isPlaying)
    audio.invitations([], audible: true)
    #expect(!players[2].isPlaying)
    audio.invitations([c], audible: false)
    audio.invitations([a, b, c], audible: true)
    audio.enqueue(.joined)
    try await soundEventually { requested.count == 4 }
    #expect(requested == [.joined, .invitation, .invitation, .joined])
}

@Test @MainActor func verifiedArrivalWaitsForGradeWithoutExtendingItsThreeSecondDeadline() async throws {
    var instant = ContinuousClock.now
    var tracker = RoomPresenceTracker(), requested = [RoomPresenceSound]()
    let active = TestRoomSoundPlayer()
    let sounds = RoomPresenceSounds(makePlayer: { cue in
        requested.append(cue)
        return active
    }, now: { instant })
    defer { sounds.stop() }
    let original: Set<String> = ["me", "a"], expanded = original.union(["b"])
    _ = tracker.confirm(original, localIdentity: "me", level: .verified, now: instant)
    #expect(tracker.confirm(expanded, localIdentity: "me", level: .pending, now: instant).isEmpty)
    let deadline = instant + .seconds(3)
    sounds.security(.restored)
    instant += .seconds(2)
    #expect(tracker.confirm(expanded, localIdentity: "me", level: .verified, now: instant) == [.joined])
    #expect(tracker.joinDeadline == deadline)
    sounds.enqueue(.joined, expiresAt: tracker.joinDeadline)
    instant = deadline
    active.isPlaying = false
    try await soundEventually { active.stops > 0 }
    #expect(requested == [.restored])
    #expect(tracker.confirm(original, localIdentity: "me", level: .verified, now: instant) == [.left])
    #expect(tracker.confirm(expanded, localIdentity: "me", level: .pending, now: instant).isEmpty)
    #expect(tracker.confirm(expanded, localIdentity: "me", level: .limited, now: instant).isEmpty)
    #expect(tracker.confirm(expanded, localIdentity: "me", level: .verified, now: instant).isEmpty)
}

@Test @MainActor func membershipSoundPreferenceIsPersistedAndOnlyEmitsOnChange() throws {
    let name = "test.chirp.room.sounds." + UUID().uuidString
    let defaults = try #require(UserDefaults(suiteName: name))
    defer { defaults.removePersistentDomain(forName: name) }
    let audio = CallAudioController(hardware: nil, defaults: defaults)
    var changes = [Bool]()
    audio.onMembershipSoundsChange = { changes.append($0) }
    #expect(audio.membershipSounds)
    audio.setMembershipSounds(false)
    audio.setMembershipSounds(false)
    #expect(!CallAudioController(hardware: nil, defaults: defaults).membershipSounds)
    audio.setMembershipSounds(true)
    #expect(CallAudioController(hardware: nil, defaults: defaults).membershipSounds && changes == [false, true])
}

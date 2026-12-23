import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func voiceActivationDefaultsToOffAndPersistsIndependentlyOfPresets() throws {
    let suite = "ChirpVoiceActivationTests.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    #expect(VoiceActivationSettings.load(from: defaults) == VoiceActivationSettings(enabled: false, thresholdDBFS: -45))
    let settings = VoiceActivationSettings(enabled: true, thresholdDBFS: -52)
    settings.save(to: defaults)
    for preset in AudioPreset.allCases {
        preset.save(to: defaults)
        #expect(VoiceActivationSettings.load(from: defaults) == settings)
    }
    #expect(VoiceActivationSettings.load(from: try #require(UserDefaults(suiteName: suite))) == settings)
}

@Test func invalidVoiceActivationThresholdsAreBounded() {
    #expect(VoiceActivationSettings(thresholdDBFS: -.infinity).thresholdDBFS == -45)
    #expect(VoiceActivationSettings(thresholdDBFS: .nan).thresholdDBFS == -45)
    #expect(VoiceActivationSettings(thresholdDBFS: -100).thresholdDBFS == -80)
    #expect(VoiceActivationSettings(thresholdDBFS: 100).thresholdDBFS == -10)
    #expect(VoiceActivationSettings(thresholdDBFS: -42.3).thresholdDBFS == -42)
}

@Test @MainActor func settingsAreAppliedToTheAudioControlAndMeteringDoesNotChangeThem() throws {
    let suite = "ChirpVoiceActivationTests.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    let controller = VoiceActivationController(defaults: defaults)
    controller.setThreshold(-51)
    controller.setEnabled(true)
    #expect(controller.control.settings == VoiceActivationSettings(enabled: true, thresholdDBFS: -51))
    controller.control.publish(inputDBFS: -60, isOpen: false)
    controller.refresh()
    #expect(controller.reading.isProcessing && !controller.reading.isOpen)
    #expect(controller.reading.inputDBFS == -60 && controller.reading.level > 0)
    #expect(VoiceActivationSettings.load(from: defaults) == controller.settings)
    controller.control.resetMeter()
    controller.refresh()
    #expect(controller.reading == VoiceActivationReading())
    controller.setEnabled(false)
    #expect(controller.control.settings == VoiceActivationSettings(enabled: false, thresholdDBFS: -51))
}

@Test func audioSettingsAndReadingsRemainCoherentAcrossThreads() async {
    let control = VoiceActivationControl()
    await withTaskGroup(of: Void.self) { group in
        group.addTask {
            for _ in 0..<10_000 {
                control.update(VoiceActivationSettings(enabled: true, thresholdDBFS: -70))
                control.update(VoiceActivationSettings(enabled: false, thresholdDBFS: -20))
            }
        }
        group.addTask {
            for _ in 0..<10_000 {
                let settings = control.settings
                #expect(settings == VoiceActivationSettings() ||
                        settings == VoiceActivationSettings(enabled: true, thresholdDBFS: -70) ||
                        settings == VoiceActivationSettings(enabled: false, thresholdDBFS: -20))
                control.publish(inputDBFS: -35, isOpen: true)
                #expect(control.reading == VoiceActivationReading(inputDBFS: -35, isProcessing: true, isOpen: true))
            }
        }
    }
}

#if !SWIFT_PACKAGE
import AVFoundation

@Test func remoteActivityNeedsRecentAudioAndAuthentication() throws {
    let format = try #require(AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1))
    let pcm = try #require(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 480))
    pcm.frameLength = 480
    let samples = try #require(pcm.floatChannelData?[0])
    let meter = RemoteVoiceActivity()
    samples.update(repeating: 0, count: 480)
    meter.render(pcmBuffer: pcm)
    #expect(!meter.isActive(authenticated: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)))

    samples.update(repeating: 0.1, count: 480)
    meter.render(pcmBuffer: pcm)
    let now = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
    #expect(!meter.isActive(authenticated: nil, now: now))
    #expect(meter.isActive(authenticated: now, now: now))
    let later = now + 1_000_000_000
    #expect(!meter.isActive(authenticated: later, now: later))
    let nextTrack = RemoteVoiceActivity()
    nextTrack.render(pcmBuffer: pcm)
    #expect(!nextTrack.isActive(authenticated: now))

    let mono = try #require(AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 48_000, channels: 1, interleaved: true))
    let decoded = try #require(AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: 480))
    decoded.frameLength = 480
    let integers = try #require(decoded.int16ChannelData?[0])
    integers.update(repeating: 1024, count: 480)
    let incoming = RemoteVoiceActivity()
    incoming.render(pcmBuffer: decoded)
    #expect(incoming.isActive(authenticated: clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)))
}

@Test @MainActor func revokedAndUnconfirmedCaptureGatesStaySilent() throws {
    let control = VoiceActivationControl()
    func processor(for gate: MediaContentGate, reusing previous: CaptureAudioProcessor? = nil) -> CaptureAudioProcessor {
        let processor = CaptureAudioProcessor.configure(for: .appleOnly, voiceActivation: control, reusing: previous,
                                                        authorization: gate) { failure in Issue.record("Capture failed: \(failure)") }
        processor.audioProcessingInitialize(sampleRate: 48_000, channels: 1)
        return processor
    }
    func frame(_ sample: Float, through processor: CaptureAudioProcessor) -> Set<Float> {
        var pcm = [Float](repeating: sample, count: 480)
        pcm.withUnsafeMutableBufferPointer { buffer in
            processor.process(frames: buffer.count, channels: 1) { _ in buffer.baseAddress! }
        }
        return Set(pcm)
    }
    let old = MediaContentGate()
    old.install(round: Data(repeating: 1, count: 32), keyDeadline: .now.advanced(by: .seconds(120)))
    let first = processor(for: old)
    defer { CaptureAudioProcessor.remove(first) }
    try #require(old.authorize(until: .now.advanced(by: .seconds(3))))
    old.microphone(true)
    #expect(frame(100, through: first) == [100])
    old.revoke()
    #expect(frame(200, through: first) == [0])

    let current = MediaContentGate()
    current.install(round: Data(repeating: 1, count: 32), keyDeadline: .now.advanced(by: .seconds(120)))
    let resumed = processor(for: current, reusing: first)
    defer { CaptureAudioProcessor.remove(resumed) }
    #expect(resumed !== first)
    #expect(frame(200, through: resumed) == [0])
    try #require(current.authorize(until: .now.advanced(by: .seconds(3))))
    #expect(frame(200, through: resumed) == [0])
    current.microphone(true)
    #expect(frame(200, through: first) == [0])
    #expect(frame(300, through: resumed) == [300])

    current.install(round: Data(repeating: 1, count: 32), keyDeadline: .now.advanced(by: .seconds(120)))
    #expect(frame(350, through: resumed) == [0])
    try #require(current.authorize(until: .now.advanced(by: .seconds(3))))
    #expect(current.permitsReceiving() && !current.permitsCapture())
    current.microphone(true)
    #expect(frame(400, through: first) == [0])
    #expect(frame(500, through: resumed) == [500])

    let window = try #require(current.captureWindow())
    try #require(current.authorize(until: .now.advanced(by: .seconds(3))))
    #expect(current.captureWindow() === window)
    #expect(current.captureRound(at: window.openedMS, historyFrom: window.openedMS) == nil)
    #expect(current.captureRound(at: UInt64.max, historyFrom: UInt64.max) == nil)
    var samples = [Float](repeating: 600, count: 480)
    var switched = false
    samples.withUnsafeMutableBufferPointer { buffer in
        resumed.process(frames: buffer.count, channels: 1) { _ in
            if !switched {
                switched = true
                current.microphone(false)
                current.microphone(true)
            }
            return buffer.baseAddress!
        }
    }
    #expect(switched && current.captureWindow() !== window)
    #expect(samples.allSatisfy { $0 == 0 })
    #expect(frame(700, through: resumed) == [700])

    // Rotate during the same callback. The PCM processor retains continuity,
    // while the sender still rejects a packet stamped with the old round.
    let before = try #require(current.captureWindow())
    let next = Data(repeating: 2, count: 32)
    var rotating = [Float](repeating: 800, count: 480)
    var changed = false
    rotating.withUnsafeMutableBufferPointer { buffer in
        resumed.process(frames: buffer.count, channels: 1) { _ in
            if !changed {
                changed = true
                current.switchRound(to: next, from: before.round, keyDeadline: .now + .seconds(120),
                                    grant: .now + .seconds(3), graceUntil: .now + .milliseconds(100),
                                    peers: [Data(repeating: 3, count: 32)], cutover: .now, microphone: true)
            }
            return buffer.baseAddress!
        }
    }
    let after = try #require(current.captureWindow())
    #expect(changed && after.history === before.history && after.round == next)
    #expect(rotating.allSatisfy { $0 == 800 })
    #expect(current.captureRound(at: after.openedMS, historyFrom: before.openedMS) == nil)
}
#endif

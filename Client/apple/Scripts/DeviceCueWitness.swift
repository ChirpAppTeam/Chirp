#if DEBUG && os(macOS)
import Accelerate
import AVFoundation
import Foundation
import Testing
@testable import Chirp

// For the two-device acoustic comparison only. Consume at most 40 ms of the
// USB input at a time. Retain matches against known assets, never input audio.
private struct CueSpectrum {
    private let decimation: Int
    private let size: Int
    private let weights: [([Float], [Float])]
    private var skip = 0
    private var block = [Float]()

    init(rate: Double) {
        decimation = max(1, Int(rate / 8_000))
        let sampleRate = rate / Double(decimation)
        let count = Int((sampleRate * 0.04).rounded())
        size = count
        weights = stride(from: 125, through: 2975, by: 50).compactMap { hz in
            // Exclude the continuous room marker and its immediate neighbours.
            guard !(450...600).contains(hz) else { return nil }
            var real = [Float](), imaginary = [Float]()
            for i in 0..<count {
                let window = 0.5 - 0.5 * cos(2 * .pi * Double(i) / Double(count - 1))
                let angle = 2 * .pi * Double(hz * i) / sampleRate
                real.append(Float(window * cos(angle)))
                imaginary.append(Float(window * sin(angle)))
            }
            return (real, imaginary)
        }
        block.reserveCapacity(count)
    }

    mutating func consume(_ buffer: AVAudioPCMBuffer, _ emit: ([Float]) -> Void) {
        guard let samples = buffer.floatChannelData?.pointee else { return }
        for i in 0..<Int(buffer.frameLength) {
            if skip == 0 {
                block.append(samples[i * buffer.stride])
                skip = decimation
            }
            skip -= 1
            if block.count == size {
                let amplitudes = weights.map { real, imaginary in
                    hypot(vDSP.dot(block, real), vDSP.dot(block, imaginary))
                }
                let norm = max(sqrt(vDSP.dot(amplitudes, amplitudes)), 0.0001)
                emit(vDSP.divide(amplitudes, norm))
                block.removeAll(keepingCapacity: true)
            }
        }
    }
}

private struct CueReference {
    let cue: RoomPresenceSound
    var frames = [(index: Int, segment: Int, spectrum: [Float])]()
    var counts = [Int](repeating: 0, count: 3)

    init(_ cue: RoomPresenceSound) throws {
        self.cue = cue
        let file = try AVAudioFile(forReading: #require(cue.resourceURL))
        let buffer = try #require(AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: 4096))
        var features = CueSpectrum(rate: file.processingFormat.sampleRate)
        var index = 0
        while file.framePosition < file.length {
            try file.read(into: buffer)
            guard buffer.frameLength > 0 else { break }
            features.consume(buffer) { spectrum in
                defer { index += 1 }
                let t = (Double(index) + 0.5) * 0.04
                let segment: Int
                switch t {
                case 0.10..<0.34: segment = 0
                case 0.36..<0.60: segment = 1
                case 0.76..<1.12: segment = 2
                default: return
                }
                frames.append((index, segment, spectrum))
                counts[segment] += 1
            }
        }
    }
}

private final class CueMatches: @unchecked Sendable {
    private let lock = NSLock()
    private var features: CueSpectrum
    private var reference: CueReference?
    private var scores = [[Float]]()

    init(rate: Double) { features = CueSpectrum(rate: rate) }

    func begin(_ value: CueReference) {
        lock.withLock {
            reference = value
            scores.removeAll(keepingCapacity: true)
        }
    }

    func consume(_ buffer: AVAudioPCMBuffer) {
        lock.withLock {
            guard let reference else { return }
            features.consume(buffer) { spectrum in
                let now = scores.count
                scores.append([0, 0, 0])
                for frame in reference.frames where now >= frame.index {
                    scores[now - frame.index][frame.segment] += vDSP.dot(frame.spectrum, spectrum)
                }
            }
        }
    }

    func finish(_ label: String) throws {
        try lock.withLock {
            let r = try #require(reference)
            reference = nil
            let length = try #require(r.frames.last).index
            try #require(scores.count > length)
            // All three segments must share one onset. Find that alignment,
            // then report each segment separately to expose a missing edge.
            let aligned = scores.dropLast(length).map { row in zip(row, r.counts).map { $0 / Float($1) } }
            let best = try #require(aligned.max { $0.reduce(0, +) < $1.reduce(0, +) })
            print("Device acoustic", label, r.cue.rawValue, "blocks", scores.count,
                  "early_mid_late", best.map { String(format: "%.3f", $0) }.joined(separator: "/"))
            scores.removeAll(keepingCapacity: true)
        }
    }
}

@MainActor final class DeviceCueWitness {
    private let engine = AVAudioEngine()
    private let meter: CueMatches
    private let joined: CueReference
    private let left: CueReference

    init() throws {
        joined = try CueReference(.joined)
        left = try CueReference(.left)
        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)
        try #require(format.channelCount > 0 && format.sampleRate >= 8_000)
        let meter = CueMatches(rate: format.sampleRate)
        self.meter = meter
        input.installTap(onBus: 0, bufferSize: 1024, format: nil, block: Self.tap(meter))
        engine.prepare()
        try engine.start()
    }

    private nonisolated static func tap(_ meter: CueMatches) -> AVAudioNodeTapBlock {
        { @Sendable buffer, _ in meter.consume(buffer) }
    }

    func stop() {
        engine.stop()
        engine.inputNode.removeTap(onBus: 0)
    }

    func begin(_ cue: RoomPresenceSound) { meter.begin(cue == .joined ? joined : left) }
    func finish(_ label: String) throws { try meter.finish(label) }

    func calibrate(_ f: Fixture) async throws {
        for (cue, token) in [(RoomPresenceSound.joined, "join"), (.left, "leave")] {
            begin(cue)
            try await Task.sleep(for: .seconds(3))
            try finish("ambient")
            begin(cue)
            try f.put("out-calibrate-" + token)
            _ = try await f.get("out-calibrated-" + token)
            try finish("reference")
        }
    }
}
#endif

import ChirpMLS
import Foundation
import Testing
import VoiceCore

// Short correctness run in every package test. The script selects the longer,
// paced sample. Keep only aggregate times, lengths and counts.
@Test func syntheticVoiceRoundTrip() throws {
    let paced = ProcessInfo.processInfo.environment["CHIRP_VOICE_BENCH"] == "1"
    let f = try VoiceFixture()
    defer { f.close() }
    let a = VoiceSession(authorized: { true }, capture: { true })
    let b = VoiceSession(authorized: { true }, capture: { false })
    try a.update(native: f.a.mediaSession(), entries: ["a": f.x])
    try b.update(native: f.b.mediaSession(), entries: ["a": f.x])
    let tx = try #require(a.attach("a", transmit: true))
    let rx = try #require(b.attach("a", transmit: false))
    a.restrict(microphone: true, listening: false)
    b.restrict(microphone: false, listening: true)
    let input = Data(repeating: 0xf8, count: 60)
    var times = [[UInt64]](repeating: [], count: 4)
    var previous: UInt64 = 0
    for i in 0..<(paced ? 1900 : 20) {
        if i % 45 == 0 { try f.permit() }
        let start = DispatchTime.now().uptimeNanoseconds
        guard case let .audio(wire, allowed) = a.process(input, from: "a", track: tx, capturedRound: f.id),
              allowed(), wire.count == 90 else { throw MLSError.rejected }
        let sent = DispatchTime.now().uptimeNanoseconds
        guard case let .audio(plain, valid) = b.process(wire, from: "a", track: rx),
              valid(), plain == input else { throw MLSError.rejected }
        let end = DispatchTime.now().uptimeNanoseconds
        if i >= 100 {
            times[0].append(sent-start)
            times[1].append(end-sent)
            times[2].append(end-start)
            times[3].append(sent-previous)
        }
        previous = sent
        if paced { Thread.sleep(forTimeInterval: 0.020) }
    }
    if paced {
        for (name, values) in zip(["tx","rx","total","interval"], times) {
            let sorted = values.sorted()
            print(name, "count", sorted.count, "mean/p99/max ns",
                  values.reduce(0,+)/UInt64(values.count), sorted[sorted.count*99/100], sorted.last!)
        }
    }
}

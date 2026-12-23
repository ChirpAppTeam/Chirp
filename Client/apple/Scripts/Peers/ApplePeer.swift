import ChirpMLS
import Foundation
import Testing
@testable import ChirpCore

@MainActor @Test(.timeLimit(.minutes(130))) func appleMixedRoom() async throws {
    let env = ProcessInfo.processInfo.environment
    let dir = try URL(filePath: #require(env["CHIRP_TEST_TRIO"]))
    let count = try #require(Int(env["CHIRP_TRIO_ROTATIONS"] ?? ""))
    try #require((0...100).contains(count))
    let peers = ["windows", "android"]
    func put(_ name: String, _ data: Data = Data()) throws {
        try data.write(to: dir.appending(path: name), options: .atomic)
    }
    func wait(_ label: String, seconds: Int = 15, until ready: () -> Bool) async throws {
        let limit = ContinuousClock.now + .seconds(seconds)
        while !ready() {
            try #require(ContinuousClock.now < limit, "Timed out waiting for \(label)")
            try await Task.sleep(for: .milliseconds(15))
        }
    }
    func get(_ name: String) async throws -> Data {
        let url = dir.appending(path: name)
        try await wait(name, seconds: 90) { FileManager.default.fileExists(atPath: url.path) }
        return try Data(contentsOf: url)
    }
    func text(_ name: String) async throws -> String { String(decoding: try await get(name), as: UTF8.self) }
    func sync(_ stage: String) async throws {
        try put(stage + "-apple")
        for name in peers { _ = try await get(stage + "-" + name) }
    }
    let site = try await ServerConnection(invite: text("invite"))
    let trust = try await FixtureTrust(get("anchor.der"), host: "127.0.0.1")
    let session = URLSession(configuration: .ephemeral, delegate: trust, delegateQueue: nil)
    let api = try await APIClient.connect(site, floor: 0, clock: FixtureTime().makeClock(), session: session)
    defer { api.close() }
    let pass = Data("temporary device backup".utf8)
    var form = try await Enrollment.register(api.native, name: "Swift", password: pass)
    try await form.readBack(api.native, file: #require(form.backup), password: pass)
    let result = try await form.prepared().submit(api)
    try #require(result.state == .pending)
    try put("request-apple", Data((result.id + " " + result.fingerprint).utf8))
    _ = try await get("approved-apple")
    var device = form.device
    _ = try await api.authenticate(device)
    device.application = nil
    try await sync("signed")
    let pins = try FixturePins(api, device)
    func authorization() async throws -> RoomTrust {
        let start = ContinuousClock.now
        let signed = try await AuthorizationRefresh.read(own: pins.own, core: api.native, pins: pins.book) {
            try await api.statusTargets(own: pins.own)
        } status: { account, id, root in
            try await api.verifiedStatus(account: account, device: id, root: root, minimum: 0)
        }
        let friends = pins.book.friends(identities: signed.identities, removed: [:])
        return RoomTrust(signed, friends: friends, pins: pins.book, expires: start + .seconds(60))
    }
    _ = try await get("entry-windows")
    let signed = try await authorization()
    let entry = try await api.reserve(room: "friends", password: "")
    let group = try GroupSession(api: api, admission: entry, local: device, trust: signed)
    pins.install(group)
    defer { group.stop() }
    group.failed = { _ in Issue.record("Group stopped unexpectedly") }
    group.localAudio = { RoomAudioStatus(microphone: true, listening: true) }
    var received = [Data: String]()
    group.received = { peer, file, payload in
        try #require(!file)
        received[peer.entry] = String(decoding: payload, as: UTF8.self)
    }
    group.start()
    try await wait("second participant") { group.permitted && group.activeMembers.count == 2 }
    try put("entry-apple", Data(entry.entryID.utf8))
    try await wait("final roster") { group.permitted && group.activeMembers.count == 3 && group.security.level == .limited }
    let view = group.activeMembers
    let media = try #require(group.media)
    try #require(media.restrict(microphone: true, listening: true))
    let tx = try media.bind(entry: entry.entry, transmit: true)
    var entries = [String: Data]()
    for name in peers {
        let id = try await Data(hex: text("entry-" + name), count: 32)
        entries[name] = id
        let platform = view.first { $0.entry == id }?.platform
        try #require(platform == name)
    }
    let rx = try entries.mapValues { try media.bind(entry: $0, transmit: false) }
    try await sync("active")
    print("PASS Apple three admissions with unverified peers")
    func exchange(_ stage: String) async throws {
        let round = try #require(group.active)
        let sealed = try group.core.sealText("hello-" + stage + "-apple")
        _ = try await api.group(entry, "chat", round: round, fields: ["data": .bytes(sealed)])
        try await wait("cross-client chat") {
            entries.allSatisfy { received[$0.value] == "hello-" + stage + "-" + $0.key }
        }
        let opus = Data([0xf8, 0xff, 0xfe])
        let id = try Data(hex: round, count: 32)
        guard case let .frame(packet, valid) = tx.process(opus, capturedRound: id), valid() else { throw MLSError.rejected }
        try put("voice-" + stage + "-apple", packet)
        for (peer, binding) in rx {
            let bytes = try await get("voice-" + stage + "-" + peer)
            guard case let .frame(audio, playable) = binding.process(bytes), audio == opus, playable() else {
                throw MLSError.rejected
            }
            if case .frame = binding.process(bytes) { throw MLSError.rejected }
        }
        try await sync("done-" + stage)
        print("PASS Apple chat, voice, replay", stage)
    }
    try await exchange("initial")

    // This CLI process has no app keychain. Use the real room invitation,
    // signed status and native exchange with the fixture's in-memory floors.
    func verify(_ name: String, _ pair: String) async throws {
        let target = try #require(group.verificationTargets.first { $0.peerEntry == entries[name] })
        let check = try await DevicePairingSession.verifyFriend(api, own: device, request: .init(room: target))
        try put(pair + "-invite", Data(check.id.hexString.utf8))
        func send(_ value: Data, _ kind: String = "flight") async throws {
            _ = try await api.post("/sas/send", ["id": .bytes(check.id), "kind": .text(kind), "wire": .bytes(value)])
        }
        func next(_ kind: String = "flight") async throws -> Data {
            while true {
                let row = try await api.post("/sas/next", ["id": .bytes(check.id)])
                let type = try row.field("kind").string
                if type == "wait" { continue }
                guard kind == type else { throw MLSError.rejected }
                return try row.field("wire").blob
            }
        }
        let remote = try await DeviceBundle(CBOR.decode(next("peer")))
        let status = try await api.verifiedStatus(account: target.peer.account, device: target.peer.id, root: target.peer.root, minimum: 0)
        guard !status.revoked, !status.banned, status.bundle == remote,
              target.peer == (try TrustedDevice(remote, api.native.verify(remote))) else { throw MLSError.rejected }
        let core = try MLSClient(sid: site.sid, origin: site.origin)
        try await send(core.startSAS(own: device.bundle, peer: remote, keys: device.keys))
        try await send(core.receiveSAS(next()))
        guard try await core.receiveSAS(next()).isEmpty else { throw MLSError.rejected }
        let code = try core.sasCode()
        // Readers consume one fixed-width code, not EOF. On Darwin, closing a
        // short-lived FIFO before the other open returns can strand the reader.
        guard code.utf8.count == 14 else { throw MLSError.rejected }
        let pipe = try FileHandle(forWritingTo: dir.appending(path: pair + "-compare"))
        try pipe.write(contentsOf: Data(code.utf8))
        _ = try await get(pair + "-match")
        try pipe.close()
        try await send(core.confirmSAS(code), "tag")
        guard try await core.finishSAS(next("tag")) == target.peer.fingerprint,
              group.verificationTargets.contains(target) else { throw MLSError.rejected }
        let confirmed = try await api.verifiedStatus(account: target.peer.account, device: target.peer.id,
                                                      root: target.peer.root, minimum: status.revision)
        guard !confirmed.revoked, !confirmed.banned, confirmed.bundle == remote,
              group.verificationTargets.contains(target) else { throw MLSError.rejected }
        let friend = try FriendDevice(target.peer, label: "Friend", platform: name)
        try await pins.save(friend)
        group.updateTrust(try await authorization())
        try await sync(pair)
    }
    try await verify("windows", "aw")
    try await verify("android", "ak")
    try await wait("all pairwise reports") { group.security.level == .verified && group.security.done == 3 }
    try await sync("verified")
    print("PASS Apple three room-bound comparisons")
    try await exchange("trusted")
    let refresh = Task {
        do {
            while !Task.isCancelled {
                try await Task.sleep(for: .seconds(15))
                try await api.networkClock.verify()
                group.updateTrust(try await authorization())
            }
        } catch {
            if !Task.isCancelled { Issue.record("Scheduled trust refresh failed") }
        }
    }
    defer { refresh.cancel() }
    var interruptions = 0
    group.changed = {
        if !group.permitted || group.security.level != .verified || group.activeMembers != view { interruptions += 1 }
    }
    guard case let .current(first, _) = group.rotationStatus else { throw MLSError.rejected }
    try #require(first.number == 1 && first.members == 3)
    for n in 0..<count {
        let cycle = n + 1
        let initial = group.active, stage = String(cycle)
        try await wait("scheduled rotation", seconds: 85) { group.active != initial && group.permitted }
        try await sync("switched-" + stage)
        guard case let .current(info, remaining) = group.rotationStatus else { throw MLSError.rejected }
        try #require(info.number == first.number + cycle && info.members == 3 && info.reason == .scheduled && remaining > 0)
        try #require(interruptions == 0 && tx.permitted && group.security.done == 3)
        try await exchange(stage)
    }
    group.changed = {}
    refresh.cancel()
    await refresh.value
    try await sync("finish")
    _ = try await get("closed-android")
    try await wait("two participants after removal") { group.permitted && group.activeMembers.count == 2 }
    _ = try await group.withdraw().value
    try put("closed-apple")
}

import ChirpMLS
import CoreGraphics
import CryptoKit
import Foundation
import ImageIO
import Testing
import UniformTypeIdentifiers
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

enum AvatarFixture {
    static func encode(_ image: CGImage, as type: UTType = .png, properties: [CFString: Any] = [:]) throws -> Data {
        let data = NSMutableData()
        let writer = try #require(CGImageDestinationCreateWithData(data, type.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(writer, image, properties as CFDictionary)
        try #require(CGImageDestinationFinalize(writer))
        return data as Data
    }

    static func canvas(_ width: Int, _ height: Int) throws -> CGContext {
        try #require(CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                               space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    }

    static func photo() throws -> Data {
        let ctx = try canvas(512, 512)
        let bytes = try #require(ctx.data).assumingMemoryBound(to: UInt8.self)
        var seed: UInt32 = 13
        for i in 0..<(512 * 512) {
            seed = seed &* 1664525 &+ 1013904223
            for c in 0..<3 { bytes[4 * i + c] = UInt8(truncatingIfNeeded: seed >> (8 * (c + 1))) }
            bytes[4 * i + 3] = 255
        }
        return try encode(#require(ctx.makeImage()))
    }

    static func solid(_ value: CGFloat = 0.4, width: Int = 240, height: Int = 240) throws -> Data {
        let ctx = try canvas(width, height)
        ctx.setFillColor(gray: value, alpha: 1)
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        return try encode(#require(ctx.makeImage()))
    }
}

struct AvatarTests {
    @Test(arguments: [UTType.jpeg, .png, .heic])
    func centersCropAndDropsOriginalMetadata(_ type: UTType) throws {
        let ctx = try AvatarFixture.canvas(400, 200)
        ctx.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
        ctx.fill(CGRect(x: 0, y: 0, width: 400, height: 200))
        ctx.setFillColor(red: 0, green: 1, blue: 0, alpha: 1)
        ctx.fill(CGRect(x: 100, y: 0, width: 200, height: 200))
        ctx.setFillColor(red: 0, green: 0, blue: 1, alpha: 1)
        ctx.fill(CGRect(x: 200, y: 0, width: 100, height: 200))
        let original = try AvatarFixture.encode(#require(ctx.makeImage()), as: type, properties: [
            kCGImagePropertyOrientation: 6,
            kCGImagePropertyGPSDictionary: [kCGImagePropertyGPSLatitude: 22.3, kCGImagePropertyGPSLatitudeRef: "N"],
        ])
        let prepared = try AvatarImage.prepare(original)
        #expect(prepared.image.width == 240 && prepared.image.height == 240)
        let source = try #require(CGImageSourceCreateWithData(prepared.data as CFData, nil))
        #expect(CGImageSourceGetType(source) as String? == UTType.png.identifier)
        let properties = try #require(CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any])
        #expect(properties[kCGImagePropertyGPSDictionary] == nil)
        let sample = try AvatarFixture.canvas(8, 8)
        sample.draw(prepared.image, in: CGRect(x: 0, y: 0, width: 8, height: 8))
        let pixels = try #require(sample.data).assumingMemoryBound(to: UInt8.self)
        // No red margins remain. Rotating the JPEG/HEIC turns left/right into top/bottom.
        #expect(pixels[0] < 50)
        if type != .png {
            let top = sample.bytesPerRow + 12, bottom = 6 * sample.bytesPerRow + 12
            #expect(Int(pixels[top + 1]) > Int(pixels[top + 2]) + 100)
            #expect(Int(pixels[bottom + 2]) > Int(pixels[bottom + 1]) + 100)
        }
    }

    @Test func boundsFileReadsPixelsAndWireSize() async throws {
        let url = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        try AvatarFixture.photo().write(to: url)
        let prepared = try await AvatarImage.load(url)
        #expect(CBOR.map(["image": .bytes(prepared.data)]).data.count <= 256 * 1024)
        #expect(prepared.data.count <= AvatarImage.byteLimit)
        #expect(prepared.image.width == 240 && prepared.image.height == 240)
        try Data(count: AvatarImage.fileLimit).write(to: url)
        await #expect(throws: ClientFailure(.avatarTooLarge)) { try await AvatarImage.load(url) }
        #expect(throws: ClientFailure(.avatarInvalid)) { try AvatarImage.prepare(Data("not an image".utf8)) }
        let oversized = try AvatarFixture.solid(width: 8193)
        #expect(throws: ClientFailure(.avatarDimensions)) { try AvatarImage.prepare(oversized) }
    }

    @Test func acceptsOnlyTheExpectedNormalizedPNG() async throws {
        let png = try AvatarFixture.solid()
        let digest = Data(SHA384.hash(data: png))
        let image = try await AvatarImage.downloaded(png, revision: digest, limit: 96)
        #expect(image.width == 96 && image.height == 96)
        await #expect(throws: ClientFailure.self) {
            try await AvatarImage.downloaded(png, revision: Data(count: 48), limit: 96)
        }
        let jpeg = try AvatarFixture.encode(AvatarImage.prepare(png).image, as: .jpeg)
        for invalid in [try AvatarFixture.solid(width: 239), try AvatarFixture.solid(width: 512, height: 512),
                        jpeg, Data(png.prefix(32)), Data(count: AvatarImage.byteLimit + 1)] {
            await #expect(throws: ClientFailure(.avatarInvalid)) {
                try await AvatarImage.downloaded(invalid, revision: Data(SHA384.hash(data: invalid)), limit: 96)
            }
        }
    }

    @MainActor @Test func retryPreservesOnlyUncommittedEdits() async throws {
        let selection = try AvatarImage.prepare(AvatarFixture.solid())
        let draft = ProfileDraft()
        draft.nickname = "  New  "
        draft.avatar = .replace(selection)
        var names = [String]()
        var uploads = [Data?]()
        do {
            try await draft.save(currentName: "Old", rename: { names.append($0) }, changeAvatar: { _ in
                throw ClientFailure(.networkFailure)
            })
            Issue.record("Expected the avatar write to fail")
        } catch let failure as ClientFailure {
            #expect(failure == ClientFailure(.networkFailure))
        }
        #expect(draft.nicknameSaved && draft.nickname == nil && draft.avatar.changed)
        #expect(draft.avatar.preview(saved: nil) != nil)
        try await draft.save(currentName: "Assigned", rename: { names.append($0) }, changeAvatar: { uploads.append($0) })
        #expect(names == ["New"] && uploads == [selection.data])
        #expect(!draft.hasChanges(currentName: "Assigned"))
        draft.avatar = .remove
        #expect(draft.avatar.preview(saved: selection.image) == nil)
        draft.avatar = .unchanged
        #expect(draft.avatar.preview(saved: selection.image) != nil)
        draft.avatar = .remove
        try await draft.save(currentName: "Assigned", rename: { names.append($0) }, changeAvatar: { uploads.append($0) })
        #expect(uploads == [selection.data, nil])
    }

    @Test func pendingRoomIdentitiesNeverUseDirectoryPhotos() {
        let own = Data(count: 32), other = Data(repeating: 1, count: 32)
        #expect(RoomIdentity.own.avatarAccount(own: own) == own)
        #expect(RoomIdentity.pending(account: other).avatarAccount(own: own) == nil)
        let guest = RoomIdentity.guest(name: "Guest", fingerprint: Data(count: 48), account: other, newDevice: false)
        #expect(guest.avatarAccount(own: own) == other)
        let friend = RoomIdentity.friend(label: "Same name", fingerprint: Data(count: 48), account: other)
        #expect(friend.avatarAccount(own: own) == other)
    }
}

@MainActor struct AvatarSyncTests {
    private let account = Data(repeating: 1, count: 32)

    private func profile(_ revision: UInt64, image: Data?, id: Data? = nil) throws -> MemberChoice {
        var row: [String: CBOR] = ["account": .bytes(id ?? account), "display_name": .text("Member"), "profile_revision": .uint(revision)]
        if let image { row["avatar_revision"] = .text(Data(SHA384.hash(data: image)).hexString) }
        return try MemberChoice(.map(row))
    }

    private func wait(_ ready: () -> Bool) async throws {
        let end = ContinuousClock.now + .seconds(5)
        while !ready() {
            try #require(ContinuousClock.now < end)
            try await Task.sleep(for: .milliseconds(5))
        }
    }

    @Test func signInPreviewUsesOnlyTheVerifiedOwnImageAndInvalidatesOnRevisionChange() async throws {
        let core = try v6Core(), local = try v6Device(core)
        let own = try TrustedDevice(local.bundle, core.verify(local.bundle))
        let site = try ServerConnection(invite: v6Invite())
        let png = try AvatarFixture.solid(0.2), other = try AvatarFixture.solid(0.8)
        let profileA = try profile(1, image: png, id: own.account)
        let profileB = try profile(1, image: other)
        let cache = MemberAvatars()
        var previews = [(portrait: SignInPortrait, png: Data)]()
        cache.sync([profileB, profileA], own: own.account, savePortrait: { previews.append(($0, $1)) }) { ref in
            ref.account == own.account ? png : other
        }
        try await wait { cache.image(for: account) != nil && !previews.isEmpty }
        try #require(previews.count == 1 && previews[0].portrait.revision == profileA.avatarRevision)
        #expect(previews[0].png == png)
        var saved = SavedSignIn(site: site, own: own, name: "Guest", enabled: true)
        saved.portrait = previews[0].portrait
        saved.refresh(profileB)
        #expect(saved.name == "Guest" && saved.portrait == previews[0].portrait)
        saved.refresh(profileA)
        #expect(saved.name == profileA.name && saved.portrait == previews[0].portrait)
        let stored = try SavedSignIn(saved.data)
        #expect(stored == saved && stored.data.count < 4096)
        let portrait = try #require(stored.portrait)
        let image = try await AvatarImage.openPortrait(portrait, png: previews[0].png)
        #expect(image.width == AvatarImage.size && image.height == AvatarImage.size)
        await #expect(throws: ClientFailure(.invalidResponse)) { try await AvatarImage.openPortrait(portrait, png: other) }
        await #expect(throws: ClientFailure(.avatarInvalid)) { try await AvatarImage.openPortrait(portrait, png: nil) }
        saved.refresh(try profile(2, image: other, id: own.account))
        #expect(saved.portrait == nil)
        saved = stored
        saved.refresh(try profile(3, image: nil, id: own.account))
        #expect(saved.portrait == nil)
        cache.reset()
        cache.sync([profileA], own: own.account, savePortrait: { _, _ in Issue.record("Unverified image saved") }) { _ in other }
        try await wait { cache.failure(for: own.account) != nil }
        #expect(cache.image(for: own.account) == nil)
    }

    @Test func detailedPhotoStaysSharpOnLoginAndInALargeDirectory() async throws {
        let png = try AvatarImage.prepare(AvatarFixture.photo()).data
        let own = try profile(1, image: png)
        let small = try AvatarFixture.solid()
        let peers = try (2...100).map { try profile(1, image: small, id: Data(repeating: UInt8($0), count: 32)) }
        let peer = try #require(peers.last)
        let cache = MemberAvatars()
        defer { cache.reset() }
        var saved: (SignInPortrait, Data)?
        cache.sync(peers + [own], own: account, savePortrait: { saved = ($0, $1) }) { ref in
            ref.account == account ? png : small
        }
        try await wait { saved != nil && cache.image(for: peer.id) != nil }
        let (portrait, bytes) = try #require(saved)
        #expect(bytes == png && bytes.count > 3_072)
        let image = try await AvatarImage.openPortrait(portrait, png: bytes)
        #expect(image.width == AvatarImage.size)
        #expect(cache.image(for: account)?.width == AvatarImage.size)
        #expect(try #require(cache.image(for: peer.id)).width >= 120)
    }

    @Test func growingDirectoryKeepsRetinaRoomPhotosWithoutRefetching() async throws {
        let png = try AvatarFixture.solid(0.8)
        let own = try profile(1, image: png)
        let peers = try (0..<320).map { index in
            var id = Data(count: 32)
            id[0] = UInt8(truncatingIfNeeded: index)
            id[1] = UInt8(index >> 8)
            return try profile(1, image: png, id: id)
        }
        let cache = MemberAvatars()
        defer { cache.reset() }
        var requested = Set<Data>()
        let fetch: MemberAvatars.Fetch = { ref in
            #expect(requested.insert(ref.account).inserted)
            return png
        }
        cache.sync([own, peers[0]], own: account, fetch: fetch)
        try await wait { cache.image(for: peers[0].id) != nil }
        cache.sync([own] + peers, own: account, fetch: fetch)
        try await wait { requested.count == peers.count + 1 && cache.image(for: peers[1].id) != nil }
        #if os(macOS)
        let minimum = 120
        #else
        let minimum = 180
        #endif
        #expect(peers.allSatisfy { (cache.image(for: $0.id)?.width ?? 0) >= minimum })
        let photo = try #require(cache.image(for: peers[1].id))
        let sample = try AvatarFixture.canvas(1, 1)
        sample.draw(photo, in: CGRect(x: 0, y: 0, width: 1, height: 1))
        #expect(try #require(sample.data).load(as: UInt8.self) > 150)
    }

    @Test(arguments: [48, 64, 96])
    func legacyLoginPhotoRemainsReadableUntilSync(_ side: Int) async throws {
        let core = try v6Core(), local = try v6Device(core)
        let own = try TrustedDevice(local.bundle, core.verify(local.bundle))
        let site = try ServerConnection(invite: v6Invite())
        let saved = SavedSignIn(site: site, own: own, name: "Robin", enabled: false)
        let jpeg = try AvatarFixture.encode(#require(AvatarFixture.canvas(side, side).makeImage()), as: .jpeg)
        let png = try AvatarFixture.solid()
        let revision = Data(SHA384.hash(data: png))
        var fields = try CBOR.decode(saved.data).items
        fields[6] = .array([.bytes(revision), .bytes(jpeg)])
        let old = CBOR.array(fields).data
        var loaded = try SavedSignIn(old)
        #expect(loaded.data == old && loaded.pin == saved.pin)
        let preview = try await AvatarImage.openPortrait(#require(loaded.portrait), png: nil)
        #expect(preview.width == side)
        loaded.portrait = SignInPortrait(revision: revision)
        let upgraded = try SavedSignIn(loaded.data)
        #expect(upgraded.portrait?.legacyJPEG == nil && upgraded.pin == saved.pin)
        let image = try await AvatarImage.openPortrait(#require(upgraded.portrait), png: png)
        #expect(image.width == AvatarImage.size)
    }

    @Test func malformedPortraitCannotChangeTheSelectedDeviceOrRequireUnboundedDecoding() async throws {
        let revision = Data(count: 48)
        #expect(SignInPortrait(revision: revision, legacyJPEG: Data(count: 3_073)) == nil)
        #expect(SignInPortrait(revision: Data(count: 47)) == nil)
        let invalid = try #require(SignInPortrait(revision: revision, legacyJPEG: Data([0, 1])))
        await #expect(throws: ClientFailure(.avatarInvalid)) { try await AvatarImage.openPortrait(invalid, png: nil) }
        let portrait = try #require(SignInPortrait(revision: revision))
        await #expect(throws: ClientFailure(.avatarInvalid)) {
            try await AvatarImage.openPortrait(portrait, png: Data(count: AvatarImage.byteLimit + 1))
        }
    }

    @Test func cachesByRevisionRetriesAndDropsRemovedMembers() async throws {
        let bytes = try AvatarFixture.solid()
        let original = try profile(1, image: bytes)
        let cache = MemberAvatars()
        var requests = 0
        let fetch: MemberAvatars.Fetch = { ref in
            #expect(ref.account == original.id && ref.revision == original.avatarRevision)
            requests += 1
            return requests == 1 ? Data() : bytes
        }
        cache.sync([original], own: account, fetch: fetch)
        try await wait { cache.failure(for: account) == .retry }
        #expect(cache.image(for: account) == nil)
        cache.sync([original], own: account, fetch: fetch)
        cache.sync([original], own: account, fetch: fetch)
        try await wait { cache.image(for: account) != nil }
        #expect(cache.failure(for: account) == nil)
        cache.sync([try profile(2, image: bytes)], own: account, fetch: fetch)
        #expect(cache.image(for: account) != nil && requests == 2)
        cache.sync([], own: account, fetch: fetch)
        #expect(cache.image(for: account) == nil)
    }

    @Test func invalidImageWaitsForAReplacement() async throws {
        let invalid = try AvatarFixture.solid(width: 512, height: 512)
        let original = try profile(1, image: invalid)
        let cache = MemberAvatars()
        cache.sync([original], own: account) { _ in invalid }
        try await wait { cache.failure(for: account) == .invalid }
        #expect(cache.image(for: account) == nil)
        let replacement = try AvatarFixture.solid()
        // Own photos have priority. Wait for another account to finish so the
        // assertion covers a full refresh even when downloads run slowly.
        let other = try profile(1, image: replacement, id: Data(repeating: 2, count: 32))
        cache.sync([original, other], own: account) { ref in
            #expect(ref.account == other.id)
            return replacement
        }
        try await wait { cache.image(for: other.id) != nil }
        #expect(cache.failure(for: account) == .invalid)
        cache.sync([try profile(2, image: replacement)], own: account) { _ in replacement }
        try await wait { cache.image(for: account) != nil }
        #expect(cache.failure(for: account) == nil)
    }

    @Test func newerProfileAndLogoutInvalidateDelayedDownloads() async throws {
        let before = try AvatarFixture.solid(), after = try AvatarFixture.solid(0.8)
        let original = try profile(1, image: before), replacement = try profile(2, image: after)
        let removed = try profile(3, image: nil)
        var directory = MemberDirectory()
        try directory.refresh([original], own: account)
        directory.update(replacement)
        try directory.refresh([original], own: account)
        #expect(directory.members == [replacement])
        let cache = MemberAvatars()
        var delayed: CheckedContinuation<Data, Never>?
        cache.sync([original], own: account) { _ in await withCheckedContinuation { delayed = $0 } }
        try await wait { delayed != nil }
        cache.sync(directory.members, own: account) { _ in after }
        delayed?.resume(returning: before)
        try await wait { cache.image(for: account) != nil }
        directory.update(removed)
        directory.update(replacement)
        cache.sync(directory.members, own: account) { _ in Issue.record("Removed photo requested"); return after }
        #expect(cache.image(for: account) == nil)
        var returned = false
        delayed = nil
        cache.sync([original], own: account) { _ in
            let data = await withCheckedContinuation { delayed = $0 }
            returned = true
            return data
        }
        try await wait { delayed != nil }
        cache.reset()
        delayed?.resume(returning: before)
        try await wait { returned }
        #expect(cache.image(for: account) == nil && cache.failure(for: account) == nil)
    }
}

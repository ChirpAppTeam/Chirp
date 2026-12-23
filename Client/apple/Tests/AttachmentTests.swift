import Foundation
import CryptoKit
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers
import Testing
import ChirpMLS
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private let audience = RoomAudience(sid: Data(repeating: 9, count: 32), session: Data(repeating: 8, count: 32), members: [])

@Test func attachmentVerificationUsesItsQueueAndHonorsCancellationBeforeIO() async throws {
    let queue = DispatchQueue(label: "test.attachment.verification")
    let marker = DispatchSpecificKey<Bool>()
    queue.setSpecific(key: marker, value: true)
    let onQueue = try await attachmentWork(on: queue) { DispatchQueue.getSpecific(key: marker) }
    #expect(onQueue == true)
    let independent = try await attachmentWork { DispatchQueue.getSpecific(key: marker) }
    #expect(independent == nil)

    let cancelled = Task {
        withUnsafeCurrentTask { $0?.cancel() }
        try await attachmentWork(on: queue) {
            _ = Issue.record("A cancelled verification started reading the file")
        }
    }
    await #expect(throws: CancellationError.self) { try await cancelled.value }
}

private func attachmentInfo(id: String = String(repeating: "a", count: 32), size: Int64) -> AttachmentInfo {
    AttachmentInfo(audience: audience, id: id, roomID: "friends", sender: String(repeating: "a", count: 64), name: "example.bin",
        mimeType: "application/octet-stream", size: size, digest: String(repeating: "0", count: 96), hasThumbnail: false)
}

@Test func attachmentCacheReportsQuotaWhenValidFilesFillTheRoomCache() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let lease = try AttachmentCache(directory: root).begin(), key = Data(repeating: 1, count: 32)
    for digit in 1...5 {
        try lease.register(attachmentInfo(id: String(repeating: String(digit), count: 32), size: AttachmentInfo.maxFileBytes), key: key)
    }
    do {
        try lease.register(attachmentInfo(size: AttachmentInfo.maxFileBytes), key: key)
        Issue.record("Oversubscribed the attachment cache")
    } catch let error as ClientFailure { #expect(error.code == ClientErrorCode.attachmentQuota.rawValue) }
}

@Test func attachmentStreamsLargeFilesAndRetiresAllKeysOnClear() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let source = root.appendingPathComponent("source")
    #expect(FileManager.default.createFile(atPath: source.path, contents: nil))
    let writer = try FileHandle(forWritingTo: source)
    let chunk = Data(repeating: 0x6b, count: AttachmentInfo.chunkBytes)
    var sourceHash = SHA256()
    for _ in 0..<400 { try writer.write(contentsOf: chunk); sourceHash.update(data: chunk) }
    try writer.close()
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache", isDirectory: true))
    let lease = try cache.begin()
    let info = attachmentInfo(size: AttachmentInfo.maxFileBytes)
    try lease.register(info, key: Data(repeating: 0x5d, count: 32))
    let encrypted = try AttachmentCrypto.encrypt(source: source, info: info, lease: lease)
    #expect(throws: (any Error).self) { try AttachmentCrypto.encrypt(source: source, info: info, lease: lease) }
    var decodedHash = SHA256(), maximumChunk = 0, count = 0
    try AttachmentCrypto.decrypt(info: encrypted, lease: lease) { data in
        maximumChunk = max(maximumChunk, data.count); decodedHash.update(data: data); count += 1
    }
    #expect(decodedHash.finalize() == sourceHash.finalize())
    #expect(maximumChunk == AttachmentInfo.chunkBytes && count == 400)
    #expect(cache.size() == encrypted.ciphertextSize)
    let file = try lease.url(info.id)
    try cache.clearAll()
    #expect(!lease.contains(info.id))
    #expect(cache.size() == 0 && !FileManager.default.fileExists(atPath: file.path))
    #expect(throws: (any Error).self) { try AttachmentCrypto.decrypt(info: encrypted, lease: lease) { _ in } }
    #expect(throws: (any Error).self) { try lease.register(info, key: Data(repeating: 1, count: 32)) }
    let reentry = try cache.begin()
    #expect(!reentry.contains(info.id))
    cache.end(reentry)
}

@Test func attachmentRejectsTamperingTruncationReorderingAndWrongContext() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let source = root.appendingPathComponent("original")
    try Data(repeating: 7, count: AttachmentInfo.chunkBytes * 2 + 11).write(to: source)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache", isDirectory: true)), lease = try cache.begin()
    let info = attachmentInfo(size: Int64(AttachmentInfo.chunkBytes * 2 + 11))
    try lease.register(info, key: Data(repeating: 8, count: 32))
    let encrypted = try AttachmentCrypto.encrypt(source: source, info: info, lease: lease)
    let url = try lease.url(info.id), ciphertext = try Data(contentsOf: url)
    #expect(!ciphertext.prefix(64).allSatisfy { $0 == 7 })
    var tampered = ciphertext; tampered[0] ^= 1
    let boundary = AttachmentInfo.chunkBytes + 16
    let reordered = ciphertext.subdata(in: boundary..<(boundary * 2)) + ciphertext.prefix(boundary) + ciphertext.suffix(27)
    for invalid in [tampered, Data(ciphertext.dropLast()), ciphertext + Data([0]), reordered] {
        try invalid.write(to: url)
        #expect(throws: (any Error).self) { try AttachmentCrypto.validateCiphertext(info: encrypted, lease: lease) }
    }
    try ciphertext.write(to: url)
    let wrong = AttachmentInfo(audience: encrypted.audience, id: encrypted.id, roomID: "other", sender: encrypted.sender,
        name: encrypted.name, mimeType: encrypted.mimeType, size: encrypted.size, digest: encrypted.digest, hasThumbnail: false)
    #expect(throws: (any Error).self) { try AttachmentCrypto.validateCiphertext(info: wrong, lease: lease) }
    let thumb = try AttachmentCrypto.thumbnail(Data("private thumbnail".utf8), info: encrypted, lease: lease, decrypt: false)
    #expect(try AttachmentCrypto.thumbnail(thumb, info: encrypted, lease: lease, decrypt: true) == Data("private thumbnail".utf8))
    cache.end(lease)
}

@Test func attachmentEmptyFilesAndStartupRecoveryNeverRestoreKeysOrFollowSymlinks() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let outside = root.appendingPathComponent("user-saved-file")
    try Data("keep".utf8).write(to: outside)
    let cacheURL = root.appendingPathComponent("cache", isDirectory: true)
    try FileManager.default.createDirectory(at: cacheURL, withIntermediateDirectories: true)
    try FileManager.default.createSymbolicLink(at: cacheURL.appendingPathComponent("escaped"), withDestinationURL: outside)
    try Data("old ciphertext".utf8).write(to: cacheURL.appendingPathComponent("crashed.partial"))
    let cache = AttachmentCache(directory: cacheURL)
    #expect(cache.size() == 0)
    #expect(try Data(contentsOf: outside) == Data("keep".utf8))
    let lease = try cache.begin(), info = attachmentInfo(size: 0)
    let empty = root.appendingPathComponent("empty"); try Data().write(to: empty)
    try lease.register(info, key: Data(repeating: 9, count: 32))
    let encrypted = try AttachmentCrypto.encrypt(source: empty, info: info, lease: lease)
    #expect(encrypted.ciphertextSize == 16)
    try AttachmentCrypto.validateCiphertext(info: encrypted, lease: lease)
    cache.end(lease)
}

@Test func attachmentImagePipelineDownsamplesBeforeDisplaying() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let context = try #require(CGContext(data: nil, width: 4096, height: 32, bitsPerComponent: 8, bytesPerRow: 4096 * 4,
        space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    context.setFillColor(CGColor(red: 0.2, green: 0.5, blue: 0.8, alpha: 1))
    context.fill(CGRect(x: 0, y: 0, width: 4096, height: 32))
    let image = try #require(context.makeImage()), url = root.appendingPathComponent("image.png")
    let destination = try #require(CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil))
    CGImageDestinationAddImage(destination, image, nil)
    #expect(CGImageDestinationFinalize(destination))
    let thumbnail = try AttachmentImages.thumbnail(source: url)
    #expect(thumbnail.count <= AttachmentInfo.maxThumbnailBytes - 28)
    let small = try AttachmentImages.decode(thumbnail, maxPixels: 256)
    #expect(small.image.width <= 256 && small.image.height > 0)
    let preview = try AttachmentImages.decode(Data(contentsOf: url))
    #expect(preview.image.width <= 2048)
    #expect(throws: (any Error).self) { try AttachmentImages.decode(Data("invalid image".utf8)) }
}

private func photoFixture(in root: URL) throws -> URL {
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let context = try #require(CGContext(data: nil, width: 80, height: 48, bitsPerComponent: 8, bytesPerRow: 80 * 4,
        space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
    context.setFillColor(CGColor(red: 0.3, green: 0.6, blue: 0.2, alpha: 1))
    context.fill(CGRect(x: 0, y: 0, width: 80, height: 48))
    let image = try #require(context.makeImage()), url = root.appendingPathComponent("original.png")
    let destination = try #require(CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil))
    CGImageDestinationAddImage(destination, image, nil)
    try #require(CGImageDestinationFinalize(destination))
    return url
}

@Test func incomingThumbnailIsKeptOnlyAfterTheCacheWriteSucceeds() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let source = try photoFixture(in: root)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache"))
    let sender = try cache.begin(), receiver = try cache.begin()
    defer { cache.end(sender); cache.end(receiver) }
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 1, count: 32))
    func photo() throws -> AttachmentDescriptor {
        let file = try RoomAttachmentController.prepareFile(source: source, lease: sender, admission: admission, context: audience)
        return try AttachmentDescriptor(packet: file.encode(), audience: audience, room: admission.roomID, sender: admission.entryID)
    }

    // The empty temporary cache folder disappeared after the lease was opened.
    try FileManager.default.removeItem(at: receiver.directory)
    let missed = try photo()
    let failure = try AttachmentLease.receive(missed, in: receiver, existing: [:])
    #expect(failure == .attachmentMissedCache)
    #expect(!receiver.contains(missed.info.id))

    try FileManager.default.createDirectory(at: receiver.directory, withIntermediateDirectories: false)
    let next = try photo()
    let result = try AttachmentLease.receive(next, in: receiver, existing: [:])
    #expect(result == nil && receiver.contains(next.info.id))
    let url = try receiver.url(next.info.id, thumbnail: true)
    let stored = try Data(contentsOf: url)
    #expect(stored == next.thumbnail)
    #expect(try FileManager.default.contentsOfDirectory(atPath: receiver.directory.path) == [url.lastPathComponent])

    let pending = try photo()
    try cache.clearAll()
    let cleared = try AttachmentLease.receive(pending, in: receiver, existing: [:])
    #expect(cleared == .attachmentMissedCache)
    #expect(!receiver.contains(next.info.id) && !receiver.contains(pending.info.id))
    #expect(cache.size() == 0)
}

@Test func incomingPhotoRespectsReservedBytesAndFitsAfterRelease() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let source = try photoFixture(in: root)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache"))
    let sender = try cache.begin(), receiver = try cache.begin()
    defer { cache.end(sender); cache.end(receiver) }
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 1, count: 32))

    // Reserve only metadata. Include the per-record tags when filling the remaining space.
    var remaining = AttachmentLease.maxBytes
    for digit in 1...5 {
        let info = attachmentInfo(id: String(repeating: String(digit), count: 32), size: AttachmentInfo.maxFileBytes)
        try receiver.register(info, key: MLSClient.randomID())
        remaining -= info.ciphertextSize
    }
    let records = Int64(attachmentInfo(size: remaining).chunkCount)
    let last = attachmentInfo(size: remaining - records * 16)
    try #require(last.ciphertextSize == remaining)
    try receiver.register(last, key: MLSClient.randomID())
    #expect(cache.size() == 0)

    let missed = try RoomAttachmentController.prepareFile(source: source, lease: sender, admission: admission, context: audience)
    let failure = try AttachmentLease.receive(missed, in: receiver, existing: [:])
    #expect(failure == .attachmentMissedQuota)
    #expect(receiver.contains(last.id) && !receiver.contains(missed.info.id))
    #expect(try FileManager.default.contentsOfDirectory(atPath: receiver.directory.path).isEmpty)

    receiver.discard(last)
    let next = try RoomAttachmentController.prepareFile(source: source, lease: sender, admission: admission, context: audience)
    let result = try AttachmentLease.receive(next, in: receiver, existing: [:])
    #expect(result == nil && receiver.contains(next.info.id))
}

@Test func photoProviderEncryptsItsTemporaryFileWithoutPersistingPlaintext() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = try photoFixture(in: root), original = try Data(contentsOf: url)
    let provider = NSItemProvider()
    provider.suggestedName = "Holiday"
    provider.registerFileRepresentation(forTypeIdentifier: UTType.png.identifier, fileOptions: [], visibility: .all) { reply in
        reply(url, false, nil); return nil
    }
    let cacheURL = root.appendingPathComponent("cache", isDirectory: true)
    let cache = AttachmentCache(directory: cacheURL), lease = try cache.begin()
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 0xaa, count: 32))
    var descriptor = try await AttachmentPhotoSource(provider: provider).prepare(lease: lease, admission: admission, context: audience)
    defer { descriptor.key.resetBytes(in: 0..<descriptor.key.count) }
    #expect(descriptor.info.name == "Holiday.png" && descriptor.info.mimeType == "image/png")
    #expect(descriptor.info.sender == admission.entryID && descriptor.info.roomID == admission.roomID)
    #expect(descriptor.info.hasThumbnail && descriptor.thumbnail != nil)
    try FileManager.default.removeItem(at: url)
    var restored = Data()
    try AttachmentCrypto.decrypt(info: descriptor.info, lease: lease) { restored.append($0) }
    #expect(restored == original)
    let files = try #require(FileManager.default.enumerator(at: cacheURL, includingPropertiesForKeys: [.isRegularFileKey]))
    for case let file as URL in files.allObjects where (try? file.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true {
        #expect(["cipher", "thumb"].contains(file.pathExtension))
        #expect(try Data(contentsOf: file) != original)
    }
    cache.end(lease)
    #expect(!lease.contains(descriptor.info.id) && cache.size() == 0)
}

private final class PendingPhotoProvider: @unchecked Sendable {
    private let lock = NSLock()
    private var reply: (@Sendable (URL?, Bool, (any Error)?) -> Void)?
    let progress = Progress(totalUnitCount: 1)
    var requested: Bool { lock.withLock { reply != nil } }

    func provider() -> NSItemProvider {
        let provider = NSItemProvider()
        provider.registerFileRepresentation(forTypeIdentifier: UTType.png.identifier, fileOptions: [], visibility: .all) { [self] reply in
            lock.withLock { self.reply = reply }; return progress
        }
        return provider
    }

    func complete(with url: URL) { lock.withLock { reply }?(url, false, nil) }
}

@Test func photoImportCancelsCloudLoadingAndIgnoresResultsAfterCacheClear() async throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = try photoFixture(in: root)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache")), lease = try cache.begin()
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 0xaa, count: 32))
    let pending = PendingPhotoProvider(), source = AttachmentPhotoSource(provider: pending.provider())
    let task = Task { try await source.prepare(lease: lease, admission: admission, context: audience) }
    for _ in 0..<200 where !pending.requested { try await Task.sleep(for: .milliseconds(5)) }
    try #require(pending.requested)
    try cache.clearAll()
    task.cancel()
    do { _ = try await task.value; Issue.record("Cancelled photo import returned an attachment") }
    catch { #expect(error is CancellationError) }
    #expect(pending.progress.isCancelled)
    pending.complete(with: url)
    try await Task.sleep(for: .milliseconds(50))
    #expect(cache.size() == 0)
    #expect(throws: (any Error).self) {
        try RoomAttachmentController.prepareFile(source: url, lease: lease, admission: admission, context: audience)
    }
}

@Test func attachmentPreparationKeepsOriginalFilesAboveThePreviewLimit() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    let url = try photoFixture(in: root)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache")), lease = try cache.begin()
    defer { cache.end(lease) }
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 0xaa, count: 32))
    let writer = try FileHandle(forWritingTo: url)
    defer { try? writer.close() }
    try writer.truncate(atOffset: UInt64(AttachmentInfo.maxImageBytes))
    let previewable = try RoomAttachmentController.prepareFile(source: url, lease: lease, admission: admission, context: audience)
    #expect(previewable.info.isImage && previewable.info.hasThumbnail && previewable.thumbnail != nil)
    lease.discard(previewable.info)

    // Invalid image bytes expose any accidental attempt to run the image decoder.
    try writer.seek(toOffset: 0)
    try writer.write(contentsOf: Data("ordinary attachment".utf8))
    for size in [AttachmentInfo.maxImageBytes + 1, AttachmentInfo.maxFileBytes] {
        try writer.truncate(atOffset: UInt64(size))
        let original = try Data(contentsOf: url, options: .mappedIfSafe)
        let file = try RoomAttachmentController.prepareFile(source: url, lease: lease, admission: admission, context: audience,
                                                           contentType: .png, name: "Holiday.png")
        #expect(file.isValid && file.info.name == "Holiday.png" && file.info.size == size)
        #expect(file.info.mimeType == "application/octet-stream" && !file.info.isImage)
        #expect(!file.info.hasThumbnail && file.thumbnail == nil)
        #expect(try !FileManager.default.fileExists(atPath: lease.url(file.info.id, thumbnail: true).path))
        var digest = SHA256()
        try AttachmentCrypto.decrypt(info: file.info, lease: lease) { digest.update(data: $0) }
        #expect(digest.finalize() == SHA256.hash(data: original))
        lease.discard(file.info)
    }
}

@Test func attachmentPreparationRejectsFilesAbove100MiBAndInvalidSmallImages() throws {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    defer { try? FileManager.default.removeItem(at: root) }
    try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache")), lease = try cache.begin()
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 0xaa, count: 32))
    let url = root.appendingPathComponent("file.bin")
    try Data().write(to: url)
    let writer = try FileHandle(forWritingTo: url)
    try writer.truncate(atOffset: UInt64(AttachmentInfo.maxFileBytes + 1)); try writer.close()
    for type: UTType? in [nil, .jpeg] {
        do {
            _ = try RoomAttachmentController.prepareFile(source: url, lease: lease, admission: admission, context: audience, contentType: type)
            Issue.record("File larger than 100 MiB accepted")
        } catch let error as ClientFailure { #expect(error.code == ClientErrorCode.attachmentTooLarge.rawValue) }
    }
    #expect(cache.size() == 0)
    try Data("invalid image".utf8).write(to: url)
    #expect(throws: (any Error).self) {
        try RoomAttachmentController.prepareFile(source: url, lease: lease, admission: admission, context: audience, contentType: .jpeg, name: "Photo.jpg")
    }
    #expect(cache.size() == 0)
    cache.end(lease)
}

@Test func descriptorBindsRoomRosterSessionAndSender() throws {
    let info = attachmentInfo(size: AttachmentInfo.maxFileBytes)
    let descriptor = AttachmentDescriptor(info: info, key: Data(repeating: 7, count: 32), thumbnail: nil)
    let packet = try descriptor.encode()
    let opened = try AttachmentDescriptor(packet: packet, audience: audience, room: info.roomID, sender: info.sender)
    #expect(opened.info == info)
    #expect(opened.key == descriptor.key)
    let other = RoomAudience(sid: audience.sid, session: Data(repeating: 0, count: 32), members: [])
    #expect(throws: ClientFailure.self) { try AttachmentDescriptor(packet: packet, audience: other, room: info.roomID, sender: info.sender) }
    #expect(throws: ClientFailure.self) { try AttachmentDescriptor(packet: packet, audience: audience, room: "other", sender: info.sender) }
    #expect(throws: ClientFailure.self) { try AttachmentDescriptor(packet: packet, audience: audience, room: info.roomID, sender: String(repeating: "b", count: 64)) }
    #expect(throws: ClientFailure.self) { try AttachmentDescriptor(info: info, key: Data(count: 16), thumbnail: nil).encode() }
}

#if SWIFT_PACKAGE
// The Stage 3 Rust reviewer consumes these same Apple attachment vectors.
@Test func attachmentMatchesStage3Vector() throws {
    let fixture = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        .appendingPathComponent("../../../internal/testv6/testdata/attachment.cbor").standardizedFileURL
    func id(_ byte: UInt8) -> Data { Data(repeating: byte, count: 32) }
    let members = try [UInt8(3), 6].map { n in
        try RoomMember(.map(["entry_id": .text(id(n).hexString), "account": .text(id(n + 1).hexString),
                             "device": .bytes(id(n + 2)), "admitted": .bool(true)]))
    }
    let audience = RoomAudience(sid: id(1), session: id(2), members: members)
    let png = try #require(Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
    let info = AttachmentInfo(audience: audience, id: "102132435465768798a9bacbdcedfe0f", roomID: "friends",
                              sender: members[0].entry.hexString, name: "像素.png", mimeType: "image/png",
                              size: Int64(png.count), digest: String(repeating: "0", count: 96), hasThumbnail: true)
    let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let cache = AttachmentCache(directory: root.appendingPathComponent("cache")), lease = try cache.begin()
    defer { cache.end(lease) }
    func encrypt(_ data: Data, _ info: AttachmentInfo, key: Data) throws -> AttachmentInfo {
        let source = root.appendingPathComponent(info.name)
        try data.write(to: source)
        try lease.register(info, key: key)
        return try AttachmentCrypto.encrypt(source: source, info: info, lease: lease)
    }

    let vector = try CBOR.decode(Data(contentsOf: fixture)).items
    try #require(vector.count == 3)
    let key = id(9), encrypted = try encrypt(png, info, key: key)
    let packet = try vector[0].blob
    let opened = try AttachmentDescriptor(packet: packet, audience: audience, room: info.roomID, sender: info.sender)
    #expect(opened.info == encrypted && opened.key == key)
    // Thumbnail encryption chooses a fresh nonce. Authenticate the saved JPEG
    // and reuse its sealed bytes when checking the deterministic descriptor.
    let thumbnail = try #require(opened.thumbnail)
    let jpeg = try AttachmentCrypto.thumbnail(thumbnail, info: encrypted, lease: lease, decrypt: true)
    let image = try AttachmentImages.decode(jpeg).image
    #expect(image.width == 1 && image.height == 1)
    #expect(try AttachmentDescriptor(info: encrypted, key: key, thumbnail: thumbnail).encode() == packet)
    #expect(try Data(contentsOf: lease.url(info.id)) == vector[1].blob)

    // The second descriptor commits to both records through the whole-file
    // digest, so the fixture need not carry another 256 KiB of ciphertext.
    let data = Data(repeating: 0x5a, count: 256 * 1024 + 1), fileKey = id(10)
    let file = AttachmentInfo(audience: audience, id: String(repeating: "b", count: 32), roomID: info.roomID,
                              sender: info.sender, name: "example.bin", mimeType: "application/octet-stream",
                              size: Int64(data.count), digest: String(repeating: "0", count: 96), hasThumbnail: false)
    let sealed = try encrypt(data, file, key: fileKey)
    let description = try AttachmentDescriptor(info: sealed, key: fileKey, thumbnail: nil).encode()
    #expect(try description == vector[2].blob)
}
#endif

@Test func selectedAttachmentsCannotFollowRoomOrCacheChanges() throws {
    let revision = UUID()
    let selection = AttachmentSelection(revision: revision, audience: audience)
    #expect(selection.isCurrent(revision: revision, audience: audience))
    #expect(!selection.isCurrent(revision: UUID(), audience: audience))
    #expect(!selection.isCurrent(revision: revision, audience: nil))
    let member = try RoomMember(.map([
        "entry_id": .text(String(repeating: "a", count: 64)), "account": .text(String(repeating: "b", count: 64)),
        "device": .bytes(Data(repeating: 7, count: 32)), "admitted": .bool(true)
    ]))
    let changed = RoomAudience(sid: audience.sid, session: audience.session, members: [member])
    #expect(!selection.isCurrent(revision: revision, audience: changed))
    let nextSession = RoomAudience(sid: audience.sid, session: Data(count: 32), members: [])
    #expect(!selection.isCurrent(revision: revision, audience: nextSession))
}

@MainActor @Test func unavailableUploadReportsThatSelectionWasNotAccepted() {
    let controller = RoomAttachmentController()
    let selection = AttachmentSelection(revision: controller.selectionRevision, audience: audience)
    let accepted = controller.send(source: URL(fileURLWithPath: "/unopened"), selection: selection)
    #expect(!accepted)
    #expect(controller.error == ClientFailure(.attachmentUnavailable))
    #expect(!controller.isSending)
}

#if DEBUG
// The controller encrypts a real file. Interleave roster changes at the
// transport boundaries without putting keys or plaintext in test output.
@MainActor private final class AttachmentRelay: AttachmentServing {
    var reserving: () throws -> Void = {}
    var reserved = [String]()
    var cancelled = 0
    var uploads = [String]()
    private var remote: RemoteAttachment?
    var incoming = [RemoteAttachment]()
    var downloads = [String: Int]()
    var completeDownload = false
    var downloadedFile: URL?
    var uploadedFile: URL?
    var receiptAttempts = 0
    var onReceipt: (Int) async throws -> RemoteAttachmentState = { _ in throw MLSError.invalid }

    func report(_ info: AttachmentInfo, _ state: RemoteAttachmentState) -> RemoteAttachment {
        let now = Int64(Date().timeIntervalSince1970)
        let result = RemoteAttachment(id: info.id, room_id: info.roomID, ciphertext_size: info.ciphertextSize,
            uploaded_chunks: state.isUploaded ? 1 : 0, ciphertext_sha384: info.digest, state: state,
            revision: state == .reserved ? 1 : 2, updated_at: now, completed_at: state.isUploaded ? now : 0,
            expires_at: now + 900, chunk_sha384: nil, transferID: String(repeating: "1", count: 64))
        remote = result
        return result
    }

    func create(_ info: AttachmentInfo, round: String) async throws -> RemoteAttachment {
        reserved.append(round)
        try reserving()
        return report(info, .reserved)
    }
    func cancel(_ info: AttachmentInfo) async throws -> RemoteAttachment {
        cancelled += 1
        guard remote != nil else { throw ClientFailure(.notFound, httpStatus: 404) }
        return report(info, .cancelled)
    }
    func upload(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                progress: @escaping @Sendable (Double) async -> Void) async throws -> RemoteAttachment {
        try await authorize()
        try AttachmentCrypto.validateCiphertext(info: info, lease: lease)
        uploadedFile = try lease.url(info.id)
        uploads.append(info.id)
        if uploads.count == 1 { throw URLError(.timedOut) }
        return report(info, .completed)
    }
    func catalog() async throws -> AttachmentCatalog {
        if !incoming.isEmpty { return AttachmentCatalog(revision: UInt64(incoming.count), attachments: incoming) }
        return AttachmentCatalog(revision: remote?.revision ?? 1, attachments: remote.map { [$0] } ?? [])
    }
    nonisolated func events() -> AttachmentEventSubscription {
        let pipe = AsyncThrowingStream<UInt64, Error>.makeStream()
        return AttachmentEventSubscription(events: pipe.stream, cancel: { pipe.continuation.finish() })
    }
    func status(_ info: AttachmentInfo) async throws -> RemoteAttachment { throw MLSError.invalid }
    func received(_ info: AttachmentInfo) async throws -> RemoteAttachment {
        receiptAttempts += 1
        return try await report(info, onReceipt(receiptAttempts))
    }
    func download(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                  progress: @escaping @Sendable (Double) async -> Void) async throws {
        downloads[info.id, default: 0] += 1
        if completeDownload {
            let file = try lease.url(info.id)
            try Data(count: Int(info.ciphertextSize)).write(to: file)
            downloadedFile = file
            return
        }
        try await Task.sleep(for: .seconds(60))
    }
    func pause(_ id: String) async {}
    func reportCancellation(_ ids: [String]) async {}
    nonisolated func close() {}
}

@MainActor @Test(.serialized, arguments: ["selection", "preparation", "reserveDenied", "reserved", "lostAnnouncement", "resume", "refetch",
                           "maintenanceSelection", "maintenancePreparation", "maintenanceAfterReserve"])
func attachmentKeepsConfirmedDevicesAcrossChanges(_ stage: String) async throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let relay = AttachmentRelay(), fixture = try ClientLogFixture(enabled: stage == "resume")
    let controller = RoomAttachmentController(cache: AttachmentCache(directory: dir.appendingPathComponent("cache")),
                                              log: fixture.log, makeTransport: { _, _, _ in relay })
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { _, _, _ in throw MLSError.invalid }
    defer { controller.end(); api.close(); try? FileManager.default.removeItem(at: dir) }
    let source = dir.appendingPathComponent("file.bin")
    try Data([1, 2, 3]).write(to: source)
    func member(_ n: UInt8) throws -> RoomMember {
        let id = Data(repeating: n, count: 32)
        return try RoomMember(.map(["entry_id": .text(id.hexString), "account": .text(id.hexString),
                                    "device": .bytes(id), "admitted": .bool(true)]))
    }
    let abc = try [member(1), member(2), member(3)]
    let original = RoomAudience(sid: api.site.sid, session: audience.session, members: abc)
    let expanded = try RoomAudience(sid: api.site.sid, session: audience.session, members: abc + [member(4)])
    let admission = RoomAdmission(roomID: "friends", entry: abc[0].entry)
    var current = AttachmentAudience(groupID: "first", context: original)
    let joined = AttachmentAudience(groupID: "expanded", context: expanded)
    var announced = [AttachmentInfo]()
    controller.begin(login: api, admission: admission, authorize: {}, audience: { current }, announce: { descriptor in
        var file = try descriptor()
        defer { file.clearKey() }
        try #require(current.groupID == "rotated" && file.info.audience == original && file.isValid)
        announced.append(file.info)
        current = joined
        return Task { if stage == "lostAnnouncement" { throw URLError(.timedOut) } }
    })
    let choice = AttachmentSelection(revision: controller.selectionRevision, audience: original)
    func waitFor(_ done: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(4)
        while !done() && ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(5)) }
        try #require(done())
    }
    if stage == "maintenanceSelection" {
        controller.setMaintenance(true)
        #expect(!controller.send(source: source, selection: choice) && controller.error == ClientFailure(.maintenance))
        controller.setMaintenance(false)
        #expect(!controller.send(source: source, selection: choice) && controller.error == ClientFailure(.recipientsChanged))
        #expect(relay.reserved.isEmpty)
        return
    }
    if stage == "selection" {
        current = joined
        #expect(!controller.send(source: source, selection: choice))
        #expect(controller.error == ClientFailure(.recipientsChanged) && relay.reserved.isEmpty)
        return
    }
    relay.reserving = {
        if stage == "maintenanceAfterReserve" { controller.setMaintenance(true) }
        if stage == "reserveDenied" {
            current = joined
            throw ClientFailure(.denied, httpStatus: 403)
        }
        current = stage == "reserved" ? joined : AttachmentAudience(groupID: "rotated", context: original)
    }
    try #require(controller.send(source: source, selection: choice))
    if stage == "maintenancePreparation" {
        controller.setMaintenance(true)
        try await waitFor { !controller.isSending }
        #expect(relay.reserved.isEmpty && controller.states.isEmpty && announced.isEmpty)
        return
    }
    if stage == "preparation" { current = joined }
    try await waitFor { !controller.isSending }
    if stage == "preparation" {
        #expect(controller.error == ClientFailure(.recipientsChanged))
        #expect(relay.reserved.isEmpty && controller.states.isEmpty && announced.isEmpty)
        return
    }
    #expect(relay.reserved == ["first"])
    if stage == "reserveDenied" || stage == "reserved" {
        try await waitFor { relay.cancelled == 1 && controller.unpublished.isEmpty }
        #expect(announced.isEmpty && relay.uploads.isEmpty && controller.error != nil)
        #expect(controller.states.isEmpty)
        if stage == "reserved" { #expect(controller.error == ClientFailure(.recipientsChanged)) }
        return
    }
    let info = try #require(announced.first)
    if stage == "lostAnnouncement" {
        try await waitFor { relay.cancelled == 1 && controller.states[info.id]?.phase == .cancelled }
        #expect(!controller.canRetry(info) && !controller.available(info) && relay.uploads.isEmpty)
        return
    }
    try #require(controller.canRetry(info) && current == joined)
    controller.retry(info)
    try await waitFor { !controller.isSending }
    #expect(controller.states[info.id]?.phase == .completed && relay.uploads == [info.id, info.id])
    #expect(relay.reserved == ["first"] && announced.count == 1 && relay.cancelled == 0)
    if stage == "refetch" {
        let file = try #require(relay.uploadedFile)
        try FileManager.default.removeItem(at: file)
        let saving = Task { await controller.download(info) }
        try await waitFor { relay.downloads[info.id] == 1 }
        #expect(controller.states[info.id]?.pendingUpload == false)
        controller.pauseDownload(info)
        _ = await saving.value
        try #require(controller.canRetry(info))
        relay.completeDownload = true
        controller.retry(info)
        try await waitFor { controller.states[info.id]?.cached == true }
        #expect(relay.downloads[info.id] == 2 && relay.uploads.count == 2 && relay.receiptAttempts == 0)
    }
    if stage == "resume" {
        let rows = try fixture.rows(await fixture.log.export(), "SELECT event FROM attachment WHERE event LIKE 'retry%'")
        #expect(rows == [["retryUpload"]])
    }
}

@MainActor private final class ReceiptGrant {
    var allowed = true
    var checks = 0
    func check() throws {
        checks += 1
        if !allowed { throw ClientFailure(.groupStateChanged) }
    }
}

@MainActor @Test(arguments: ["manual", "automatic", "removed", "truncated", "symlink", "permit", "leave",
                             "catalogEnded", "delivered", "slowReceipt"])
func receiptRetryUsesTheVerifiedCacheAndOriginalAdmission(_ mode: String) async throws {
    let fixture = try ClientLogFixture(enabled: false), relay = AttachmentRelay(), grant = ReceiptGrant()
    let controller = RoomAttachmentController(cache: AttachmentCache(directory: fixture.root.appending(path: "cache")),
                                              log: fixture.log, makeTransport: { _, _, _ in relay })
    let api = try APIClient(testSite: ServerConnection(invite: v6Invite())) { _, _, _ in throw MLSError.invalid }
    defer { controller.end(); api.close() }
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 1, count: 32))
    controller.begin(login: api, admission: admission, authorize: { try await grant.check() },
                     audience: { throw MLSError.invalid }, announce: { _ in throw MLSError.invalid })
    let info = attachmentInfo(size: 100)
    relay.completeDownload = true
    relay.incoming = [relay.report(info, .completed)]
    var first: CheckedContinuation<Void, Never>?
    defer { first?.resume() }
    relay.onReceipt = { count in
        if count == 1 {
            if mode == "slowReceipt" {
                await withCheckedContinuation { first = $0 }
                throw URLError(.timedOut)
            }
            if mode == "automatic" { throw URLError(.timedOut) }
            if mode == "leave" { controller.end(); return .delivered }
            throw ClientFailure(.groupStateChanged)
        }
        return .delivered
    }
    defer { relay.onReceipt = { _ in throw MLSError.invalid } }
    try #require(try controller.receive(AttachmentDescriptor(info: info, key: Data(repeating: 3, count: 32), thumbnail: nil)))
    if mode == "leave" {
        try await wait { relay.receiptAttempts == 1 && controller.states.isEmpty }
        #expect(!controller.canRetry(info))
        return
    }
    if mode == "slowReceipt" {
        try await wait { first != nil }
        let url = try #require(relay.downloadedFile)
        try FileManager.default.removeItem(at: url)
        try await controller.ensureDownloaded(info)
        try await wait { relay.receiptAttempts == 2 }
        first?.resume(); first = nil
        try await wait { controller.states[info.id]?.remoteState == .delivered }
        #expect(relay.downloads[info.id] == 2 && !controller.canRetry(info))
        return
    }
    if mode != "automatic" {
        try await wait { controller.canRetry(info) }
        #expect(controller.states[info.id]?.receipt == .retry)
        #expect(controller.states[info.id]?.cached == true && controller.states[info.id]?.phase == .completed)
        let file = try #require(relay.downloadedFile)
        switch mode {
        case "catalogEnded":
            let next = attachmentInfo(id: String(repeating: "b", count: 32), size: 100)
            relay.incoming = [relay.report(next, .reserved)]
            try #require(try controller.receive(AttachmentDescriptor(info: next, key: Data(repeating: 4, count: 32), thumbnail: nil)))
            try await wait { controller.states[info.id]?.receipt == .unavailable }
            try await controller.ensureDownloaded(info)
            try FileManager.default.removeItem(at: file)
            #expect(await controller.download(info) == false)
            #expect(controller.states[info.id]?.phase == .expired && !controller.available(info))
            #expect(relay.receiptAttempts == 1 && relay.downloads[info.id] == 1 && !controller.canRetry(info))
            return
        case "removed": try FileManager.default.removeItem(at: file)
        case "truncated": try Data([0]).write(to: file)
        case "symlink":
            let other = file.appendingPathExtension("other")
            try FileManager.default.moveItem(at: file, to: other)
            try FileManager.default.createSymbolicLink(at: file, withDestinationURL: other)
        case "permit": grant.allowed = false
        default:
            try await controller.ensureDownloaded(info)
            #expect(relay.receiptAttempts == 1)
        }
        controller.retry(info)
        controller.retry(info)
        if ["removed", "truncated", "symlink"].contains(mode) {
            try await wait { controller.states[info.id]?.phase == .retryableFailure }
            #expect(controller.states[info.id]?.cached == false && controller.canRetry(info))
            #expect(relay.receiptAttempts == 1 && relay.downloads[info.id] == 1)
            return
        }
        if mode == "permit" {
            try await wait { controller.states[info.id]?.receipt == .retry }
            #expect(relay.receiptAttempts == 1)
            grant.allowed = true
            controller.retry(info)
        }
    }
    try await wait(timeout: .seconds(6)) { controller.states[info.id]?.remoteState == .delivered }
    #expect(relay.downloads[info.id] == 1 && relay.receiptAttempts == 2)
    #expect(grant.checks >= 2 && !controller.canRetry(info))
    try await controller.ensureDownloaded(info)
    #expect(controller.states[info.id]?.cached == true && relay.receiptAttempts == 2)
    if mode == "delivered" {
        let url = try #require(relay.downloadedFile)
        try FileManager.default.removeItem(at: url)
        #expect(await controller.download(info) == false)
        #expect(controller.states[info.id]?.phase == .expired && !controller.available(info))
        #expect(!controller.canRetry(info) && relay.downloads[info.id] == 1)
    }
}

@MainActor @Test func pausedDownloadsStayPausedWhenASlotReopens() async throws {
    let fixture = try ClientLogFixture(enabled: true), relay = AttachmentRelay()
    let controller = RoomAttachmentController(cache: AttachmentCache(directory: fixture.root.appending(path: "cache")),
                                              log: fixture.log, makeTransport: { _, _, _ in relay })
    let site = try ServerConnection(invite: v6Invite())
    let api = try APIClient(testSite: site) { _, _, _ in throw MLSError.invalid }
    defer { controller.end(); api.close() }
    let admission = RoomAdmission(roomID: "friends", entry: Data(repeating: 1, count: 32))
    controller.begin(login: api, admission: admission, authorize: {}, audience: { throw MLSError.invalid },
                     announce: { _ in throw MLSError.invalid })
    func receive(_ digit: String, _ state: RemoteAttachmentState) throws -> AttachmentInfo {
        let info = attachmentInfo(id: String(repeating: digit, count: 32), size: 100)
        relay.incoming.append(relay.report(info, state))
        let descriptor = AttachmentDescriptor(info: info, key: Data(repeating: 3, count: 32), thumbnail: nil)
        try #require(try controller.receive(descriptor))
        return info
    }
    let first = try receive("1", .reserved), second = try receive("2", .reserved)
    let a = Task { await controller.download(first) }
    let b = Task { await controller.download(second) }
    try await wait { relay.downloads.count == 2 }
    let third = try receive("3", .completed)
    try await wait { controller.states[third.id]?.remoteState == .completed }
    #expect(relay.downloads[third.id] == nil)
    controller.pauseDownload(first)
    _ = await a.value
    // The manual request may join a download that just got the released slot.
    let c = Task { await controller.download(third) }
    try await wait { relay.downloads[third.id] == 1 }
    let fourth = try receive("4", .completed)
    try await wait { controller.states[fourth.id]?.remoteState == .completed }
    controller.pauseDownload(third)
    _ = await c.value
    // Seeing a later eligible file start proves scheduling ran after the pause.
    try await wait { relay.downloads[fourth.id] == 1 }
    #expect(controller.states[third.id]?.phase == .downloadPaused && controller.canRetry(third))
    #expect(relay.downloads[third.id] == 1)
    controller.pauseDownload(second)
    _ = await b.value
    controller.retry(third)
    try await wait { relay.downloads[third.id] == 2 }
    controller.pauseDownload(third)
    try await wait { controller.canRetry(third) }
    let save = Task { await controller.prepareExport(third) }
    try await wait { relay.downloads[third.id] == 3 }
    controller.pauseDownload(third)
    _ = await save.value
    let rows = try fixture.rows(await fixture.log.export(),
        "SELECT event FROM attachment WHERE event LIKE 'retry%' OR event = 'prepareExport' ORDER BY seq")
    #expect(rows == [["retryDownload"], ["prepareExport"]])
}
#endif

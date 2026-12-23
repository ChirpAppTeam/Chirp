import ChirpMLS
import CoreGraphics
import Foundation
import Observation

/// Sync the directory independently of which friends, rooms or messages are on screen.
/// Only one image at a time shares the control tunnel with authorization and room traffic.
@MainActor @Observable final class MemberAvatars {
    struct Reference: Hashable {
        let account: Data
        let revision: Data
    }
    typealias Fetch = @MainActor (Reference) async throws -> Data
    typealias SavePortrait = (SignInPortrait, Data) -> Void
    enum Failure { case retry, invalid }

    // The largest other-member portrait is the 60 pt room tile.
    #if os(macOS)
    private static let peerSize = 60 * 2
    #else
    private static let peerSize = 60 * 3
    #endif
    // Always reserve one full-sized image for the account and profile editor.
    private static let pixelBudget = 4_194_304
    private static let fullSizePixels = AvatarImage.size * AvatarImage.size

    private var images = [Data: (revision: Data, image: CGImage, cachedPixels: Int)]()
    private var failures = [Reference: Failure]()
    @ObservationIgnored private var savePortrait: SavePortrait?
    @ObservationIgnored private var local: Reference?
    @ObservationIgnored private var pending = [Reference]()
    @ObservationIgnored private var active: Reference?
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored private var peerPixels = 0

    func image(for account: Data) -> CGImage? { images[account]?.image }
    func failure(for account: Data) -> Failure? { failures.first { $0.key.account == account }?.value }

    func reset() {
        worker?.cancel()
        worker = nil
        active = nil
        pending = []
        images = [:]
        failures = [:]
        peerPixels = 0
        savePortrait = nil
        local = nil
    }

    func sync(_ profiles: [MemberChoice], own: Data, savePortrait: SavePortrait? = nil,
              fetch: @escaping Fetch) {
        let wanted = profiles.compactMap { profile in
            profile.avatarRevision.map { Reference(account: profile.id, revision: $0) }
        }
        let valid = Set(wanted)
        local = wanted.first { $0.account == own }
        self.savePortrait = savePortrait
        for (account, cached) in images where !valid.contains(Reference(account: account, revision: cached.revision)) {
            peerPixels -= cached.cachedPixels
            images[account] = nil
        }
        failures = failures.filter { valid.contains($0.key) }
        if let active, !valid.contains(active) {
            worker?.cancel()
            self.active = nil
        }
        pending = wanted.filter { images[$0.account] == nil && $0 != active && failures[$0] != .invalid }
        if let index = pending.firstIndex(where: { $0.account == own }) {
            pending.swapAt(index, pending.count - 1)
        }
        if active == nil { startNext(fetch) }
    }

    private func startNext(_ fetch: @escaping Fetch) {
        active = pending.popLast()
        guard let ref = active else { worker = nil; return }
        // As the directory grows, adjust new downloads without discarding
        // existing images or fetching them a second time.
        let fullSize = (images.count + pending.count + 1) * Self.fullSizePixels <= Self.pixelBudget
        let limit = ref == local || fullSize ? AvatarImage.size : Self.peerSize
        let cost = ref == local ? 0 : limit * limit
        let cachePixels = Self.fullSizePixels + peerPixels + cost <= Self.pixelBudget
        worker = Task { [weak self] in
            do {
                try Task.checkCancellation()
                let bytes = try await fetch(ref)
                try Task.checkCancellation()
                let image = try await AvatarImage.downloaded(bytes, revision: ref.revision, limit: limit, cachePixels: cachePixels)
                guard !Task.isCancelled else { return }
                let cachedPixels = cachePixels ? cost : 0
                self?.peerPixels += cachedPixels
                self?.images[ref.account] = (ref.revision, image, cachedPixels)
                self?.failures[ref] = nil
                if self?.local == ref, let portrait = SignInPortrait(revision: ref.revision) {
                    self?.savePortrait?(portrait, bytes)
                }
            } catch {
                guard !Task.isCancelled else { return }
                self?.failures[ref] = (error as? ClientFailure) == ClientFailure(.avatarInvalid) ? .invalid : .retry
            }
            self?.startNext(fetch)
        }
    }
}

extension APIClient {
    func avatar(_ ref: MemberAvatars.Reference) async throws -> Data {
        try await post("/profile/avatar", ["account": .bytes(ref.account), "revision": .text(ref.revision.hexString)]).blob
    }

    func changeAvatar(_ image: Data?, account: Data) async throws -> MemberChoice {
        let response: CBOR
        if let image {
            guard !image.isEmpty, image.count <= AvatarImage.byteLimit else { throw ClientFailure(.avatarInvalid) }
            response = try await post("/profile/avatar/set", ["image": .bytes(image)])
        } else {
            response = try await post("/profile/avatar/delete")
        }
        let profile = try MemberChoice(response)
        guard profile.id == account, (profile.avatarRevision != nil) == (image != nil) else {
            throw ClientFailure(.invalidResponse)
        }
        return profile
    }
}

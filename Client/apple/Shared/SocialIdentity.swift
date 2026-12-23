import ChirpMLS
import CryptoKit
import Foundation

struct TrustedDevice: Hashable, Sendable, Identifiable {
    let account: Data
    let root: Data
    let id: Data
    let fingerprint: Data
    var shortFingerprint: String { fingerprint.prefix(6).hexString }

    func named(_ label: String) throws -> FriendDevice {
        try FriendDevice(self, label: label)
    }
}

extension TrustedDevice {
    init(_ bundle: DeviceBundle, _ certificate: DeviceCertificate) {
        account = bundle.account; root = bundle.root; id = certificate.id; fingerprint = certificate.fingerprint
    }
}

// Keep the private label out of certificate equality and authorization.
struct FriendDevice: Equatable, Sendable, Identifiable {
    let device: TrustedDevice
    let label: String
    let platform: String
    var id: Data { device.id }

    static func normalizedLabel(_ raw: String) -> String? {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard name.unicodeScalars.count <= 80,
              name.unicodeScalars.contains(where: { !$0.properties.isWhitespace && !$0.properties.isDefaultIgnorableCodePoint }),
              !name.unicodeScalars.contains(where: {
                  $0.properties.generalCategory == .control || $0.properties.isBidiControl || CharacterSet.newlines.contains($0)
              }) else { return nil }
        return name
    }

    init(_ device: TrustedDevice, label: String, platform: String = "") throws {
        guard let name = Self.normalizedLabel(label) else { throw MLSError.invalid }
        self.device = device
        self.label = name
        self.platform = TrustBook.platform(platform)
    }

}

/// Read-only projection of verified devices, excluding local removals.
struct FriendList: Equatable {
    let version: UInt64
    let devices: [FriendDevice]
}

struct PeerPin: Hashable {
    let account: Data, device: Data, fingerprint: Data
    init(account: Data, device: Data, fingerprint: Data) throws {
        guard account.count == 32, device.count == 32, fingerprint.count == 48 else { throw MLSError.invalid }
        self.account = account; self.device = device; self.fingerprint = fingerprint
    }
    init(_ peer: TrustedDevice) {
        account = peer.account; device = peer.id; fingerprint = peer.fingerprint
    }
    init(_ local: LocalDevice, core: MLSClient) throws {
        self.init(TrustedDevice(local.bundle, try core.verify(local.bundle)))
    }
}

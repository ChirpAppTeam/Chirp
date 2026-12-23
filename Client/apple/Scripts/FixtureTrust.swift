import ChirpMLS
import Foundation
import Security
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

// Keep the isolated gateway tests independent of public UDP access.
@MainActor final class FixtureTime {
    var offset: TimeInterval = 0

    func makeClock() -> NetworkClock {
        NetworkClock(wallNow: { Date().addingTimeInterval(self.offset) }, query: {
            [NetworkTimeSample(utc: Date(), received: .now, roundTrip: .zero)]
        })
    }
}

// Only this test process trusts the disposable HTTPS front end. The hostname,
// certificate chain and validity period are checked by Security.framework. The
// production Rust client independently authenticates the inner PQ server.
final class FixtureTrust: NSObject, URLSessionTaskDelegate {
    let anchor: SecCertificate
    private let host: String
    init(_ der: Data, host: String = "localhost") throws {
        self.host = host
        anchor = try #require(SecCertificateCreateWithData(nil, der as CFData))
    }
    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge)
        async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        validate(challenge)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge)
        async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        validate(challenge)
    }
    private func validate(_ challenge: URLAuthenticationChallenge) -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust, space.host == host,
              let trust = space.serverTrust,
              SecTrustSetAnchorCertificates(trust, [anchor] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess else { return (.cancelAuthenticationChallenge, nil) }
        var error: CFError?
        guard SecTrustEvaluateWithError(trust, &error) else {
            Issue.record("Outer fixture certificate failed trust evaluation: \(String(describing: error))")
            return (.cancelAuthenticationChallenge, nil)
        }
        return (.useCredential, URLCredential(trust: trust))
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest) async -> URLRequest? { nil }
}

/// The gateway harness has multiple independent users in one process. Keep
/// their rollback floors separate, and exercise the same encrypted CAS as the app.
@MainActor final class FixturePins {
    let api: APIClient
    let own: TrustedDevice
    private let key: Data
    private(set) var book = TrustBook()

    init(_ api: APIClient, _ local: LocalDevice) throws {
        self.api = api
        own = try TrustedDevice(local.bundle, api.native.verify(local.bundle))
        key = local.syncKey
    }

    private func read(_ response: CBOR) throws -> TrustBook {
        let next = try TrustBook.open(response, site: api.site, own: own, key: key, previous: book.record)
        book = next
        return next
    }

    func install(_ group: GroupSession) {
        group.pinBuilt = { [self] peers, check in
            try await api.changeBook(own: own, key: key, check: check, accept: read) { try $0.pin(peers) }
        }
    }

    func save(_ friend: FriendDevice) async throws {
        let stale = try book.seal(site: api.site, own: own, key: key)
        let version = book.version
        try await api.changeBook(own: own, key: key, check: {}, accept: read) {
            try $0.verify(friend, previousLabel: $0.label(friend.device.account))
        }
        try #require(book.version == version + 1 && book.records[friend.id]?.verified == true)
        #expect(try await api.request("/sync/put", stale).0 == 409)
    }
}

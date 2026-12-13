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

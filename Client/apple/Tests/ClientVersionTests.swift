import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

#if !SWIFT_PACKAGE
#if os(macOS)
@Test func macAppAllowsOneInstanceUntilItsLockIsReleased() throws {
    let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
    defer { try? FileManager.default.removeItem(at: directory) }
    let url = directory.appending(path: "Chirp.lock")

    let first = try #require(try MacAppInstance.acquire(at: url))
    #expect(try MacAppInstance.acquire(at: url) == nil)
    try first.close()

    // Relaunch must work even when a previous process left the file behind.
    let next = try #require(try MacAppInstance.acquire(at: url))
    try next.close()
    #expect(throws: POSIXError.self) { try MacAppInstance.acquire(at: directory) }
}
#endif

@Test func installedApplicationContainsVersionPermissionsAndPrivacyManifest() throws {
    let bundle = Bundle.main
    #expect(ClientVersion(bundle: bundle) != nil)
    for key in ["NSMicrophoneUsageDescription", "NSCameraUsageDescription", "NSLocalNetworkUsageDescription"] {
        #expect((bundle.object(forInfoDictionaryKey: key) as? String)?.isEmpty == false)
    }
    let url = try #require(bundle.url(forResource: "PrivacyInfo", withExtension: "xcprivacy"))
    let manifest = try #require(PropertyListSerialization.propertyList(from: Data(contentsOf: url), format: nil) as? [String: Any])
    #expect(manifest["NSPrivacyTracking"] as? Bool == false)
    let apis = try #require(manifest["NSPrivacyAccessedAPITypes"] as? [[String: Any]])
    let reasons = apis.reduce(into: [String: Set<String>]()) { result, api in
        if let type = api["NSPrivacyAccessedAPIType"] as? String,
           let values = api["NSPrivacyAccessedAPITypeReasons"] as? [String] { result[type] = Set(values) }
    }
    #expect(reasons["NSPrivacyAccessedAPICategoryUserDefaults"] == ["CA92.1"])
    #expect(reasons["NSPrivacyAccessedAPICategoryFileTimestamp"] == ["C617.1", "3B52.1"])
    #expect(reasons["NSPrivacyAccessedAPICategorySystemBootTime"] == ["35F9.1"])
}
#endif

@Test func versionMetadataUsesTheActualBundleAndRejectsMalformedNumbers() throws {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".bundle")
    try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: directory) }
    let info: [String: Any] = ["CFBundleIdentifier": "test.chirp.version", "CFBundleShortVersionString": "1.23.4", "CFBundleVersion": "123"]
    try PropertyListSerialization.data(fromPropertyList: info, format: .xml, options: 0).write(to: directory.appendingPathComponent("Info.plist"))
    let bundle = try #require(Bundle(path: directory.path))
    let metadata = try #require(ClientVersion(bundle: bundle))
    #expect(metadata.version == "1.23.4" && metadata.build == 123)
    for version in ["0.11", "01.11.0", "0.11.0\n", " 0.11.0", "0.11.0-beta", "1000000.0.0"] {
        #expect(ClientVersion(version: version, build: "25") == nil)
    }
    for build in ["0", "-1", "01", "2147483648"] {
        #expect(ClientVersion(version: "0.11.0", build: build) == nil)
    }
}

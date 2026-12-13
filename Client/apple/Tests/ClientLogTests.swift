import CryptoKit
import Foundation
import SQLite3
import Synchronization
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
@testable import LiveKit
#endif

/// Read the actual exported file using a fresh, read-only SQLite connection.
final class ClientLogFixture: Sendable {
    let root = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
    let suite = UUID().uuidString
    final class Clock: Sendable {
        private let instant = Mutex(Date(timeIntervalSince1970: 1_800_000_000))
        var now: Date { instant.withLock { $0 } }
        func set(_ date: Date) { instant.withLock { $0 = date } }
    }
    let clock = Clock()
    let log: ClientLog
    var directory: URL { root.appending(path: "logs") }

    init(enabled: Bool = false) throws {
        let defaults = try #require(UserDefaults(suiteName: suite))
        log = ClientLog(directory: root.appending(path: "logs"), defaults: defaults, now: { [clock] in clock.now })
        if enabled { log.setEnabled(true) }
    }

    deinit {
        log.flushAtExit()
        try? FileManager.default.removeItem(at: root)
        UserDefaults.standard.removePersistentDomain(forName: suite)
    }

    func rows(_ data: Data, _ sql: String) throws -> [[String]] {
        let url = root.appending(path: UUID().uuidString + ".chirplog")
        try data.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        return try rows(at: url, sql)
    }

    func rows(at url: URL, _ sql: String) throws -> [[String]] {
        var db: OpaquePointer?
        defer { sqlite3_close(db) }
        try #require(sqlite3_open_v2(url.path, &db, SQLITE_OPEN_READONLY, nil) == SQLITE_OK)
        var stmt: OpaquePointer?
        defer { sqlite3_finalize(stmt) }
        try #require(sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK)
        var rows: [[String]] = []
        while true {
            let step = sqlite3_step(stmt)
            if step == SQLITE_DONE { return rows }
            try #require(step == SQLITE_ROW)
            rows.append((0..<sqlite3_column_count(stmt)).map { index in
                sqlite3_column_text(stmt, index).map { String(cString: $0) } ?? ""
            })
        }
    }
}

@Suite struct ClientLogTests {
    @Test func exportFilenameUsesOneUTCTimestampAcrossMidnight() {
        #if os(iOS)
        let platform = "iOS"
        #else
        let platform = "macOS"
        #endif
        let instant = Date(timeIntervalSince1970: 1_798_761_599)
        #expect(ClientLog.exportFilename(at: instant) == "\(platform)_2026-12-31_235959Z.chirplog")
        #expect(ClientLog.exportFilename(at: instant.addingTimeInterval(1)) == "\(platform)_2027-01-01_000000Z.chirplog")
    }

    @MainActor @Test func preLoginFailuresAreExportableWithoutTheInvitation() async throws {
        let fixture = try ClientLogFixture()
        let app = ApplicationSession(savedInvite: "private-invitation", log: fixture.log)
        await #expect(throws: ClientFailure(.invalidServerAddress)) { try await app.connect() }
        fixture.log.setEnabled(true)
        await #expect(throws: ClientFailure(.invalidServerAddress)) { try await app.connect() }
        await #expect(throws: ClientFailure(.deviceIdentityRequired)) { try await app.login() }
        let data = try await fixture.log.export()
        #expect(try fixture.rows(data, "SELECT event, outcome, error_code FROM network ORDER BY seq") == [
            ["connect", "started", ""], ["connect", "failed", ClientErrorCode.invalidServerAddress.rawValue]
        ])
        #expect(try fixture.rows(data, "SELECT event, outcome, error_code FROM account ORDER BY seq") == [
            ["login", "started", ""], ["login", "failed", ClientErrorCode.deviceIdentityRequired.rawValue]
        ])
        #expect(data.range(of: Data("private-invitation".utf8)) == nil)
    }

    #if !SWIFT_PACKAGE
    @Test func appStartsWithLiveKitLoggingDisabled() {
        // Check the logger cached by the SDK in the running app without reconfiguring it.
        #expect(type(of: sharedLogger) == DisabledLogger.self)
    }
    #endif

    @Test func consentClearAndSnapshotAreOrdered() async throws {
        let fixture = try ClientLogFixture(), log = fixture.log
        log.startRetention()
        log.record(.account, "beforeConsent")
        await #expect(throws: ChirpLogError.empty) { try await log.export() }
        #expect(!FileManager.default.fileExists(atPath: fixture.directory.path))

        log.setEnabled(true)
        let oldSpan = log.begin()
        log.record(.account, "firstLogin")
        log.setEnabled(false)
        log.record(.account, "afterOptOut")
        let snapshot = try await log.export()
        #expect(try fixture.rows(snapshot, "SELECT event FROM account") == [["firstLogin"]])
        #expect(try fixture.rows(snapshot, "SELECT event FROM settings ORDER BY rowid") == [["recordingEnabled"], ["recordingDisabled"]])
        #expect(try fixture.rows(snapshot, "PRAGMA application_id") == [["1128813136"]])
        #expect(try fixture.rows(snapshot, "PRAGMA user_version") == [["1"]])
        #expect(try fixture.rows(snapshot, "PRAGMA integrity_check") == [["ok"]])
        let tables = try fixture.rows(snapshot, "SELECT name FROM sqlite_schema WHERE type='table' ORDER BY name").flatMap { $0 }
        #expect(tables == LogCategory.allCases.map(\.rawValue).sorted())

        log.setEnabled(true)
        let clearedSpan = log.begin()
        log.record(.account, "pendingAtClear")
        try await log.clear()
        try await log.clear()
        #expect(log.recordingGeneration != 0)
        log.finish(oldSpan, .crypto, "beforeOptOut")
        log.finish(clearedSpan, .crypto, "beforeClear")
        await #expect(throws: ChirpLogError.empty) { try await log.export() }
        log.record(.account, "secondLogin")
        let next = try await log.export()
        #expect(try fixture.rows(next, "SELECT event FROM account") == [["secondLogin"]])
        #expect(try fixture.rows(next, "SELECT COUNT(*) FROM crypto") == [["0"]])
        #expect(try fixture.rows(next, "SELECT seq FROM account") == [["1"]])
        #expect(try fixture.rows(next, "SELECT segment FROM account") != fixture.rows(snapshot, "SELECT segment FROM account"))
        #expect(try fixture.rows(snapshot, "SELECT event FROM account") == [["firstLogin"]])
    }

    @Test func disabledRelaunchDeletesExpiredShardsAndOnlyExpiredRowsOfBoundaryHour() async throws {
        let fixture = try ClientLogFixture(enabled: true), log = fixture.log
        let hour = 3_600.0
        let start = fixture.clock.now
        log.record(.navigation, "expiredWholeHour")
        _ = try await log.export()
        fixture.clock.set(start.addingTimeInterval(hour + 28))
        log.record(.navigation, "expiredOneSecondAgo")
        _ = try await log.export()
        fixture.clock.set(start.addingTimeInterval(hour + 29))
        log.record(.navigation, "atCutoff")
        fixture.clock.set(start.addingTimeInterval(hour * 2))
        log.record(.navigation, "recent")
        log.setEnabled(false)
        _ = try await log.export()
        let manager = FileManager.default
        #expect(try manager.contentsOfDirectory(atPath: fixture.directory.path).count == 3)

        log.flushAtExit()
        fixture.clock.set(start.addingTimeInterval(hour * 25 + 29))
        let defaults = try #require(UserDefaults(suiteName: fixture.suite))
        let reopened = ClientLog(directory: fixture.directory, defaults: defaults, now: { fixture.clock.now })
        #expect(reopened.recordingGeneration == 0)
        reopened.startRetention()
        reopened.flushAtExit() // Wait for startup cleanup without letting export perform it.
        let shards = try manager.contentsOfDirectory(at: fixture.directory, includingPropertiesForKeys: nil)
        #expect(shards.count == 2)
        let boundary = try #require(shards.min { $0.lastPathComponent < $1.lastPathComponent })
        #expect(try fixture.rows(at: boundary, "SELECT event FROM navigation") == [["atCutoff"]])
        let exported = try await reopened.export()
        #expect(try fixture.rows(exported, "SELECT event FROM navigation ORDER BY time_ms") == [["atCutoff"], ["recent"]])

        fixture.clock.set(start.addingTimeInterval(hour * 26 + 1))
        reopened.maintain()
        reopened.flushAtExit()
        #expect(try manager.contentsOfDirectory(atPath: fixture.directory.path).isEmpty)
        await #expect(throws: ChirpLogError.empty) { try await reopened.export() }
    }

    @Test func networkLogsKeepUnknownServerCodesPrivate() async throws {
        let fixture = try ClientLogFixture(enabled: true)
        let failure = ClientFailure(serverCode: "PRIVATE_SERVER_VALUE", httpStatus: 403)
        fixture.log.finish(fixture.log.begin(), .network, "download", error: failure)
        fixture.log.finish(fixture.log.begin(), .account, "login", error: CancellationError())
        let data = try await fixture.log.export()
        #expect(try fixture.rows(data, "SELECT outcome, error_code IS NULL FROM account") == [["cancelled", "1"]])
        let rows = try fixture.rows(data, "SELECT event,outcome,error_code,http_status,duration_us FROM network")
        #expect(rows.count == 1)
        #expect(rows.first?.prefix(4) == ["download", "failed", ClientErrorCode.unknownServerError.rawValue, "403"])
        #expect(Int64(rows.first?.last ?? "") != nil)
        #expect(data.range(of: Data("PRIVATE_SERVER_VALUE".utf8)) == nil)
    }

    @Test func identityFailuresDoNotPersistCredentials() async throws {
        let fixture = try ClientLogFixture(enabled: true)
        let privateError = NSError(domain: "private-account", code: 1, userInfo: [NSLocalizedDescriptionKey: "private-recovery-password"])
        fixture.log.finish(fixture.log.begin(), .account, "login", error: privateError)
        let data = try await fixture.log.export()
        #expect(try fixture.rows(data, "SELECT outcome FROM account") == [["failed"]])
        for marker in ["private-account", "private-recovery-password"] {
            #expect(data.range(of: Data(marker.utf8)) == nil)
        }
    }

    @Test func unavailableStorageRetriesWithAnExplicitLossCount() async throws {
        let fixture = try ClientLogFixture(), log = fixture.log
        let manager = FileManager.default
        try manager.createDirectory(at: fixture.root, withIntermediateDirectories: true)
        try Data().write(to: fixture.directory) // A file in place of the directory prevents all writes.
        log.setEnabled(true)
        for _ in 0..<2200 { log.record(.room, "join") }
        do {
            _ = try await log.export()
            Issue.record("Export unexpectedly succeeded without writable storage")
        } catch {}
        try manager.removeItem(at: fixture.directory)
        let data = try await log.export()
        let count = try fixture.rows(data, """
            SELECT (SELECT count(*) FROM room) + (SELECT count(*) FROM settings) +
                   (SELECT sum(json_extract(details, '$.count')) FROM application WHERE event='storageOverflow')
            """)
        #expect(count == [["2201"]])
    }

    @Test func concurrentProducersAndExportKeepCommittedBatches() async throws {
        let fixture = try ClientLogFixture(enabled: true), log = fixture.log
        await withTaskGroup(of: Void.self) { group in
            for _ in 0..<12 {
                group.addTask {
                    for _ in 0..<70 { log.record(.chat, "receiveMessage") }
                }
            }
            group.addTask { _ = try? await log.export() }
        }
        let data = try await log.export()
        #expect(try fixture.rows(data, "SELECT COUNT(*) FROM chat") == [["840"]])
    }
}

@Test(arguments: ["", "PRAGMA application_id=1128813136; PRAGMA user_version=1;",
                  "PRAGMA application_id=1128813136; PRAGMA user_version=2;"])
func incompatibleLogShardsAreLeftIntact(markers: String) throws {
    let fixture = try ClientLogFixture()
    try FileManager.default.createDirectory(at: fixture.directory, withIntermediateDirectories: true)
    let shard = fixture.directory.appending(path: "1.chirplog")
    var db: OpaquePointer?
    try #require(sqlite3_open(shard.path, &db) == SQLITE_OK)
    let result = sqlite3_exec(db, markers + "CREATE TABLE other(value TEXT);", nil, nil, nil)
    sqlite3_close(db)
    try #require(result == SQLITE_OK)
    let before = try Data(contentsOf: shard)
    let store = ChirpLogStore(directory: fixture.directory)
    #expect(throws: ChirpLogError.storage) { try store.write([], hour: 1) }
    #expect(throws: ChirpLogError.storage) { try store.export(at: 3_600_000) }
    #expect(try Data(contentsOf: shard) == before)
}

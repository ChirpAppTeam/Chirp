import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func languagePreferenceUsesPlatformDefaultAndPersistsExplicitChoices() throws {
    let suite = "ChirpLanguageTests.\(UUID().uuidString)"
    let defaults = try #require(UserDefaults(suiteName: suite))
    defer { defaults.removePersistentDomain(forName: suite) }
    #if os(macOS)
    let fallback = AppLanguage.system
    #else
    let fallback = AppLanguage.simplifiedChinese
    #endif
    #expect(AppLanguage.load(from: defaults) == fallback)
    for language in AppLanguage.allCases {
        defaults.set(language.rawValue, forKey: AppLanguage.preferenceKey)
        #expect(AppLanguage.load(from: try #require(UserDefaults(suiteName: suite))) == language)
    }
    defaults.set("removed-language", forKey: AppLanguage.preferenceKey)
    #expect(AppLanguage.load(from: defaults) == fallback)
}

@Test(arguments: [
    (["zh-Hans-CN"], AppLanguage.simplifiedChinese),
    (["zh-CN"], .simplifiedChinese),
    (["zh-SG"], .simplifiedChinese),
    (["en-US"], .english),
    (["en-GB"], .english),
    (["fr-FR", "zh-Hans"], .simplifiedChinese),
    (["zh-Hant-HK", "en-US"], .english),
    (["ja-JP"], .english),
    ([], .english),
]) func systemLanguageMatchesSupportedPreferencesAndFallsBackToEnglish(_ languages: [String], _ expected: AppLanguage) {
    #expect(AppLanguage.system.resolved(preferredLanguages: languages) == expected)
    #expect(AppLanguage.simplifiedChinese.resolved(preferredLanguages: languages) == .simplifiedChinese)
    #expect(AppLanguage.english.resolved(preferredLanguages: languages) == .english)
}

@Test func deferredTextChangesLanguageWithoutChangingItsStateOrUserContent() {
    let preset: LocalizedMessage = "Apple 系统处理＋RNNoise"
    let status: LocalizedMessage = "已生效：\(preset)"
    #expect(status.localized(in: AppLanguage.english.locale) == "Active: Apple audio processing + RNNoise")
    #expect(status.localized(in: AppLanguage.simplifiedChinese.locale) == "已生效：Apple 系统处理＋RNNoise")
    let verbatim = "你 %@ 小林"
    let message: LocalizedMessage = "已生效：\(verbatim)"
    #expect(message.localized(in: Locale(identifier: "ja-JP")) == "Active: 你 %@ 小林")
}

#if !SWIFT_PACKAGE
@MainActor @Test func pairSummaryNamesOnlyOutstandingWork() {
    func summary(_ statuses: [RoomSecurity.Pair.Status]) -> LocalizedMessage {
        var view = RoomSecurity()
        view.others = statuses.enumerated().map { index, status in
            .init(first: Data([0]), second: Data([UInt8(index + 1)]), status: status)
        }
        return view.otherPairSummary
    }
    let zh = AppLanguage.simplifiedChinese.locale, en = AppLanguage.english.locale
    #expect(summary([.complete]).localized(in: zh) == "已全部核验")
    #expect(summary([.complete]).localized(in: en) == "All verified")
    #expect(summary([.pending, .complete]).localized(in: zh) == "1 对等待确认")
    #expect(summary([.incomplete, .incomplete]).localized(in: en) == "Incomplete pairs · 2")
    #expect(summary([.incomplete, .pending, .pending]).localized(in: zh) == "1 对未完成 · 2 对等待确认")
}
#endif

@Test func administratorRoomNamesStayVerbatim() throws {
    let room = try LobbyRoom(.map(["room_id": .text("friends"), "display_name": .text("公开大厅"),
                                   "description": .text(""), "is_default": .bool(true),
                                   "waiting_count": .uint(0), "has_place": .bool(false),
                                   "max_members": .uint(10), "members": .array([]), "password_required": .bool(true)]))
    #expect(room.name == "公开大厅" && room.passwordRequired)
}

@Test func roomSwitchConfirmationExplainsWhatCanHappenAfterLeavingInBothLanguages() throws {
    let name = "小林 %@"
    var fields = lobbyRoomFields(admitted: 0, waiting: 0, mine: false)
    fields["display_name"] = .text(name)
    let source = RoomAdmission(roomID: "source", entry: Data(repeating: 1, count: 32))
    let request = RoomSwitchRequest(source: source, target: try LobbyRoom(.map(fields)), password: "")
    let english = request.confirmationMessage.localized(in: AppLanguage.english.locale)
    let chinese = request.confirmationMessage.localized(in: AppLanguage.simplifiedChinese.locale)
    for term in [name, "fills up", "password", "maintenance", "rejoin the original room", "cancel"] {
        #expect(english.contains(term))
    }
    for term in [name, "满员", "密码", "维护", "取消申请", "返回原房也需重新加入"] {
        #expect(chinese.contains(term))
    }
}

@Test func onlineCertificateReminderFollowsAdminAndCurrentExpiry() throws {
    let expiry = Date(timeIntervalSince1970: 1_800_000_000)
    let start = expiry.addingTimeInterval(-2_592_000)
    #expect(OnlineCertificateReminder(isAdmin: false, expires: expiry, now: start) == nil)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: nil, now: start) == nil)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: start.addingTimeInterval(-1)) == nil)
    let reminder = try #require(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: start))
    #expect(reminder.expires == expiry)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: expiry.addingTimeInterval(-1)) == reminder)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: expiry) == nil)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: expiry.addingTimeInterval(1)) == nil)

    let now = expiry.addingTimeInterval(-3600)
    let replacement = expiry.addingTimeInterval(86400)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: replacement, now: now)?.expires == replacement)
    #expect(OnlineCertificateReminder(isAdmin: true, expires: now.addingTimeInterval(31 * 86400), now: now) == nil)
}

@Test func onlineCertificateReminderUsesAppLanguageAndLocalTime() throws {
    let expiry = Date(timeIntervalSince1970: 1_800_000_000)
    let reminder = try #require(OnlineCertificateReminder(isAdmin: true, expires: expiry, now: expiry.addingTimeInterval(-3600)))
    let hongKong = try #require(TimeZone(identifier: "Asia/Hong_Kong"))
    let english = AppLanguage.english.locale, chinese = AppLanguage.simplifiedChinese.locale
    let en = reminder.message(locale: english, timeZone: hongKong).localized(in: english)
    let zh = reminder.message(locale: chinese, timeZone: hongKong).localized(in: chinese)
    #expect(en.contains("online certificate") && en.contains("rotate") && en.contains("2027"))
    #expect(zh.contains("在线证书") && zh.contains("轮换") && zh.contains("2027"))
    #expect(en != reminder.message(locale: english, timeZone: .gmt).localized(in: english))
}

@Test func appleOnlyPresetExplainsThatRNNoiseIsNotUsedInBothLanguages() {
    #expect(AudioPreset.appleOnly.title.localized(in: AppLanguage.english.locale) == "Apple audio processing (without RNNoise)")
    #expect(AudioPreset.appleOnly.title.localized(in: AppLanguage.simplifiedChinese.locale) == "Apple 系统处理（不使用 RNNoise）")
    #expect(AudioPreset.appleOnly.explanation.localized(in: AppLanguage.english.locale).contains("without RNNoise"))
}

@Test func errorsResolveLocallyAndExistingFailuresCanSwitchLanguages() {
    let data = Data(#"{"error":{"code":"ATTACHMENT_INVALID","message":"untrusted server text secret_payload"}}"#.utf8)
    let failure = ClientFailure.transferResponse(data: data, status: 403)
    #expect(failure.code == "ATTACHMENT_INVALID")
    #expect(failure.localized(in: AppLanguage.english.locale) == "The attachment format or integrity check is invalid.")
    #expect(failure.localized(in: AppLanguage.simplifiedChinese.locale) == "附件信息、格式或完整性校验失败。")
    #expect(ClientFailure.capture(failure) == failure)
    let withoutMessage = Data(#"{"error":{"code":"ATTACHMENT_BUSY"}}"#.utf8)
    #expect(ClientFailure.transferResponse(data: withoutMessage, status: 403).code == "ATTACHMENT_BUSY")
}

@Test func unknownErrorsNeverExposeServerMessagesAndRetryDelayStaysStructured() {
    let data = Data(#"{"error":{"code":"FUTURE_FILE_ERROR","message":"secret_payload"}}"#.utf8)
    let failure = ClientFailure.transferResponse(data: data, status: 429, retryAfter: "7")
    #expect(failure.code == "FUTURE_FILE_ERROR")
    #expect(failure.retryAfter == 7)
    let english = failure.localized(in: AppLanguage.english.locale)
    #expect(english.contains("FUTURE_FILE_ERROR"))
    #expect(english.contains("Retry in about 7 s."))
    #expect(!english.contains("secret_payload"))
    #expect(failure.localized(in: AppLanguage.simplifiedChinese.locale).contains("约 7 秒"))
    #expect(ClientFailure.transferResponse(data: data, status: 429, retryAfter: "-1").retryAfter == nil)
    #expect(ClientFailure.transferResponse(data: data, status: 403, retryAfter: "7").retryAfter == nil)
    #expect(ClientFailure(serverCode: "unsafe\ncode").code == ClientErrorCode.unknownServerError.rawValue)
    #expect(ClientFailure.transferResponse(data: Data(), status: 502).code == ClientErrorCode.httpFailure.rawValue)
}

@Test func transferMaintenanceStopsRetriesButTemporaryGatewayErrorsCanRetry() {
    let maintenance = ClientFailure.transferResponse(data: Data("MAINTENANCE\n".utf8), status: 503)
    #expect(maintenance.code == ClientErrorCode.maintenance.rawValue)
    #expect(!AttachmentTransport.retryable(maintenance))
    for status in [408, 429, 500, 502, 503] {
        #expect(AttachmentTransport.retryable(ClientFailure.transferResponse(data: Data(), status: status)))
    }
    for status in [400, 404, 409, 410, 413] {
        #expect(!AttachmentTransport.retryable(ClientFailure.transferResponse(data: Data(), status: status)))
    }
}

@Test func operatingSystemAndSDKDescriptionsUseLocalMessages() {
    #expect(ClientFailure.capture(URLError(.notConnectedToInternet)).code == ClientErrorCode.networkUnavailable.rawValue)
    #expect(ClientFailure.capture(URLError(.timedOut)).code == ClientErrorCode.networkTimeout.rawValue)
    let sdkError = NSError(domain: "SDK", code: -1, userInfo: [NSLocalizedDescriptionKey: "secret_payload"])
    let failure = ClientFailure.capture(sdkError, fallback: .voiceConnectionFailed)
    #expect(failure.code == ClientErrorCode.voiceConnectionFailed.rawValue)
    #expect(!failure.localized(in: AppLanguage.english.locale).contains("secret_payload"))
}

@Test func everyDocumentedErrorCodeHasChineseAndEnglishResources() throws {
    for language in [AppLanguage.simplifiedChinese, .english] {
        let bundle = AppLocalization.bundle(for: language.locale)
        for code in ClientErrorCode.allCases {
            let missing = "__MISSING__"
            let message = bundle.localizedString(forKey: code.rawValue, value: missing, table: "Errors")
            #expect(message != missing, "Missing \(language.rawValue) error resource: \(code.rawValue)")
        }
    }
}

@Test func adminRoomReviewUsesServerTextLimitsAndNormalizedValues() {
    #expect(AdminRoomInput.name("　聊天 🍵 \n") == "聊天 🍵")
    #expect(AdminRoomInput.name(" \t") == nil)
    #expect(AdminRoomInput.name("a\nb") == nil)
    #expect(AdminRoomInput.name(String(repeating: "🍵", count: 80)) != nil)
    #expect(AdminRoomInput.name(String(repeating: "e\u{301}", count: 41)) == nil)
    #expect(AdminRoomInput.description(" a\r\nb ") == "a\nb")
    #expect(AdminRoomInput.description(" \n ") == "")
    #expect(AdminRoomInput.description("a\tb") == nil)
    #expect(AdminRoomInput.description(String(repeating: "好", count: 280)) != nil)
    #expect(AdminRoomInput.description(String(repeating: "好", count: 281)) == nil)
    #expect(AdminRoomInput.validPassword(" 123456 "))
    #expect(!AdminRoomInput.validPassword("1234567"))
    #expect(!AdminRoomInput.validPassword("1234567\n"))
    #expect(AdminRoomInput.validPassword(String(repeating: "🍵", count: 128)))
    #expect(!AdminRoomInput.validPassword(String(repeating: "🍵", count: 129)))
}

@Test func noticePagesPreserveAllTextAndRespectGraphemeBoundaries() throws {
    #expect(LicenseNotices.pages("").isEmpty)
    let text = String(repeating: "许可👩‍💻e\u{301}\r\n", count: 37) + String(repeating: "字", count: 20)
    for n in [1, 7, 13, 80] {
        let pages = LicenseNotices.pages(text, size: n)
        #expect(pages.allSatisfy { !$0.isEmpty && $0.count <= n })
        #expect(pages.joined().utf8.elementsEqual(text.utf8))
        #expect(pages.reduce(0) { $0 + $1.count } == text.count)
    }
}

@Test func licenseReaderLoadsTheShippedNotices() throws {
    for source in LicenseNotices.allCases {
        #if SWIFT_PACKAGE
        if source == .audio || source == .core { continue } // Xcode hosts the two package bundles.
        #endif
        let url = try #require(source.url)
        let raw = try String(contentsOf: url, encoding: .utf8)
        let pages = LicenseNotices.pages(raw)
        #expect(!pages.isEmpty)
        #expect(pages.joined().utf8.elementsEqual(raw.utf8))
        let component = switch source {
        case .core: "ChirpMLS"
        case .swift: "swift-nio-http2"
        case .media: "LiveKitWebRTC"
        case .audio: "Copyright"
        }
        #expect(raw.contains(component))
    }
}

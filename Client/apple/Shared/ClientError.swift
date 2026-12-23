import Foundation
import ChirpMLS

// Keep raw values stable and add new codes to both language versions of Errors.strings.
enum ClientErrorCode: String, Codable, CaseIterable, Sendable {
    case profileMismatch = "PROFILE_MISMATCH"
    case profileRequired = "PROFILE_REQUIRED"
    case directoryInvalid = "DIRECTORY_INVALID"
    case directoryLimit = "DIRECTORY_LIMIT"
    case trustStoreFull = "TRUST_STORE_FULL"
    case trustChanged = "TRUST_CHANGED"
    case trustSyncInvalid = "TRUST_SYNC_INVALID"
    case tunnelBusy = "BUSY"
    case verificationPeerBusy = "SAS_PEER_BUSY"
    case v6Verification = "CLIENT_V6_VERIFICATION"
    case denied = "DENIED"
    case savedLoginDenied = "CLIENT_SAVED_LOGIN_DENIED"
    case loginExpired = "LOGIN_EXPIRED"
    case conflict = "CONFLICT"
    case notFound = "NOT_FOUND"
    case invalid = "INVALID"
    case avatarInvalid = "CLIENT_AVATAR_INVALID"
    case avatarTooLarge = "CLIENT_AVATAR_TOO_LARGE"
    case avatarDimensions = "CLIENT_AVATAR_DIMENSIONS"
    case reservedNickname = "RESERVED_NICKNAME"
    case maintenance = "MAINTENANCE"
    case registrationPending = "REGISTRATION_PENDING"
    case registrationRejected = "REGISTRATION_REJECTED"
    case backupSaveFailed = "CLIENT_BACKUP_SAVE_FAILED"
    case backupConfirmationFailed = "CLIENT_BACKUP_CONFIRMATION_FAILED"
    case activationRequired = "CLIENT_ACTIVATION_REQUIRED"
    case applicationNotReceived = "CLIENT_APPLICATION_NOT_RECEIVED"
    case identityBlacklisted = "IDENTITY_BLACKLISTED"
    case authorizationStale = "CLIENT_AUTHORIZATION_STALE"
    case deviceIdentityRequired = "DEVICE_IDENTITY_REQUIRED"
    case identityChanged = "CLIENT_IDENTITY_CHANGED"
    case pickupExpired = "CLIENT_PICKUP_EXPIRED"
    case pickupPending = "CLIENT_PICKUP_PENDING"
    case identityExpired = "CLIENT_IDENTITY_EXPIRED"
    case verificationMismatch = "CLIENT_VERIFICATION_MISMATCH"
    case verificationEnded = "CLIENT_VERIFICATION_ENDED"
    case unexpected = "CLIENT_UNEXPECTED"
    case unknownServerError = "CLIENT_UNKNOWN_SERVER_ERROR"
    case adminExpired = "CLIENT_ADMIN_EXPIRED"
    case adminTargetChanged = "CLIENT_ADMIN_TARGET_CHANGED"
    case adminResultUncertain = "CLIENT_ADMIN_RESULT_UNCERTAIN"
    case adminBanDenied = "CLIENT_ADMIN_BAN_DENIED"
    case accountDeletionUnavailable = "CLIENT_ACCOUNT_DELETION_UNAVAILABLE"
    case lastAdministrator = "LAST_ADMIN"
    case accountDeletionUncertain = "CLIENT_ACCOUNT_DELETION_UNCERTAIN"
    case invalidResponse = "CLIENT_INVALID_RESPONSE"
    case httpFailure = "CLIENT_HTTP_FAILURE"
    case networkUnavailable = "CLIENT_NETWORK_UNAVAILABLE"
    case networkTimeout = "CLIENT_NETWORK_TIMEOUT"
    case networkTimeRequired = "NETWORK_TIME_REQUIRED"
    case networkFailure = "CLIENT_NETWORK_FAILURE"
    case invalidServerAddress = "CLIENT_INVALID_SERVER_ADDRESS"
    case invalidServerConfiguration = "CLIENT_INVALID_SERVER_CONFIGURATION"
    case serverConfigurationChanged = "CLIENT_SERVER_CONFIGURATION_CHANGED"
    case localUnlockFailed = "CLIENT_LOCAL_UNLOCK_FAILED"
    case loginIncomplete = "CLIENT_LOGIN_INCOMPLETE"
    case qrGenerationFailed = "CLIENT_QR_GENERATION_FAILED"
    case secureTransportMissing = "CLIENT_SECURE_TRANSPORT_MISSING"
    case microphonePermissionRequired = "CLIENT_MICROPHONE_PERMISSION_REQUIRED"
    case microphoneUpdateFailed = "CLIENT_MICROPHONE_UPDATE_FAILED"
    case audioControlUnavailable = "CLIENT_AUDIO_CONTROL_UNAVAILABLE"
    case audioControlBusy = "CLIENT_AUDIO_CONTROL_BUSY"
    case audioDeviceChangeFailed = "CLIENT_AUDIO_DEVICE_CHANGE_FAILED"
    case microphoneTestFailed = "CLIENT_MICROPHONE_TEST_FAILED"
    case audioTakenOver = "CLIENT_AUDIO_TAKEN_OVER"
    case microphoneEncryptorNotReady = "CLIENT_MICROPHONE_ENCRYPTOR_NOT_READY"
    case remoteTrackUnencrypted = "CLIENT_REMOTE_TRACK_UNENCRYPTED"
    case voiceDisconnected = "CLIENT_VOICE_DISCONNECTED"
    case voiceConnectionFailed = "CLIENT_VOICE_CONNECTION_FAILED"
    case audioEncryptionFailed = "CLIENT_AUDIO_ENCRYPTION_FAILED"
    case audioEncryptionUnknown = "CLIENT_AUDIO_ENCRYPTION_UNKNOWN"
    case appleAudioUnavailable = "CLIENT_APPLE_AUDIO_UNAVAILABLE"
    case audioPresetUnconfirmed = "CLIENT_AUDIO_PRESET_UNCONFIRMED"
    case noiseInitializationFailed = "CLIENT_NOISE_INITIALIZATION_FAILED"
    case noiseFormatInvalid = "CLIENT_NOISE_FORMAT_INVALID"
    case noiseProcessingFailed = "CLIENT_NOISE_PROCESSING_FAILED"
    case audioProcessingFailed = "CLIENT_AUDIO_PROCESSING_FAILED"
    case groupStateChanged = "CLIENT_GROUP_STATE_CHANGED"
    case groupUnavailable = "CLIENT_GROUP_UNAVAILABLE"
    case groupIdentityInvalid = "CLIENT_GROUP_IDENTITY_INVALID"
    case groupLeaseExpired = "CLIENT_GROUP_LEASE_EXPIRED"
    case invalidMediaLease = "CLIENT_INVALID_MEDIA_LEASE"
    case chatTextTooLong = "CLIENT_CHAT_TEXT_TOO_LONG"
    case chatNotReady = "CLIENT_CHAT_NOT_READY"
    case recipientsChanged = "CLIENT_RECIPIENTS_CHANGED"
    case chatSendFailed = "CLIENT_CHAT_SEND_FAILED"
    case attachmentInvalid = "ATTACHMENT_INVALID"
    case attachmentUnavailable = "ATTACHMENT_UNAVAILABLE"
    case attachmentTooLarge = "ATTACHMENT_TOO_LARGE"
    case attachmentQuota = "ATTACHMENT_QUOTA"
    case attachmentConflict = "ATTACHMENT_CONFLICT"
    case attachmentPending = "ATTACHMENT_PENDING"
    case attachmentCancelled = "ATTACHMENT_CANCELLED"
    case attachmentExpired = "ATTACHMENT_EXPIRED"
    case attachmentIntegrity = "ATTACHMENT_INTEGRITY"
    case attachmentBusy = "ATTACHMENT_BUSY"
    case attachmentCacheFailed = "CLIENT_ATTACHMENT_CACHE_FAILED"
    case attachmentMissedQuota = "CLIENT_ATTACHMENT_MISSED_QUOTA"
    case attachmentMissedCache = "CLIENT_ATTACHMENT_MISSED_CACHE"
    case attachmentTransferFailed = "CLIENT_ATTACHMENT_TRANSFER_FAILED"
    case roomFull = "ROOM_FULL"
    case joinEnded = "CLIENT_JOIN_ENDED"
    case internalError = "INTERNAL"
}

protocol ClientFailureProviding: Error {
    var clientFailure: ClientFailure { get }
}

extension MLSError: ClientFailureProviding {
    var clientFailure: ClientFailure { ClientFailure(.v6Verification) }
}

/// No server message, SDK description, credentials, or chat content is retained.
struct ClientFailure: LocalizedError, Equatable, Sendable, ClientFailureProviding {
    let code: String
    let retryAfter: Int?
    let httpStatus: Int?

    init(_ code: ClientErrorCode, retryAfter: Int? = nil, httpStatus: Int? = nil) {
        self.code = code.rawValue
        self.retryAfter = retryAfter.flatMap { $0 > 0 ? $0 : nil }
        self.httpStatus = httpStatus
    }

    init(serverCode: String, retryAfter: Int? = nil, httpStatus: Int? = nil) {
        // Unknown codes remain available for diagnosis, without displaying an
        // arbitrary server-provided message or accepting unbounded input.
        let valid = !serverCode.isEmpty && serverCode.utf8.count <= 80
            && serverCode.utf8.allSatisfy { (65...90).contains($0) || (48...57).contains($0) || $0 == 95 }
        code = valid ? serverCode : ClientErrorCode.unknownServerError.rawValue
        self.retryAfter = retryAfter.flatMap { $0 > 0 ? $0 : nil }
        self.httpStatus = httpStatus
    }

    var clientFailure: ClientFailure { self }
    var errorDescription: String? { localized(in: AppLanguage.load().locale) }

    func localized(in locale: Locale) -> String {
        let known = ClientErrorCode(rawValue: code) != nil
        let key = known ? code : ClientErrorCode.unknownServerError.rawValue
        let english = AppLocalization.bundle(for: AppLanguage.english.locale)
            .localizedString(forKey: key, value: "Something went wrong. Please try again.", table: "Errors")
        var message = AppLocalization.bundle(for: locale).localizedString(forKey: key, value: english, table: "Errors")
        if !known { message += " (\(code))" }
        if let retryAfter {
            let suffix: LocalizedMessage = "（约 \(retryAfter) 秒后可重试）"
            message += suffix.localized(in: locale)
        }
        return message
    }

    static func capture(_ error: any Error, fallback: ClientErrorCode = .unexpected) -> ClientFailure {
        if let error = error as? any ClientFailureProviding { return error.clientFailure }
        if let error = error as? URLError {
            return switch error.code {
            case .notConnectedToInternet: ClientFailure(.networkUnavailable)
            case .timedOut: ClientFailure(.networkTimeout)
            default: ClientFailure(.networkFailure)
            }
        }
        if error is DecodingError { return ClientFailure(.invalidResponse) }
        return ClientFailure(fallback)
    }

    static func transferResponse(data: Data, status: Int, retryAfter: String? = nil) -> ClientFailure {
        struct Envelope: Decodable {
            struct Detail: Decodable { let code: String }
            let error: Detail
        }
        let delay = (status == 429 || status >= 500) ? retryAfter.flatMap { value -> Int? in
            if let seconds = Int(value) { return seconds }
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier: "en_US_POSIX"); formatter.timeZone = TimeZone(secondsFromGMT: 0)
            formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
            return formatter.date(from: value).map { max(0, Int(ceil($0.timeIntervalSinceNow))) }
        } : nil
        // The chunk endpoint returns plain text during maintenance.
        if status == 503, data == Data("MAINTENANCE\n".utf8) {
            return ClientFailure(.maintenance, retryAfter: delay, httpStatus: status)
        }
        if let envelope = try? JSONDecoder().decode(Envelope.self, from: data) {
            return ClientFailure(serverCode: envelope.error.code, retryAfter: delay, httpStatus: status)
        }
        return ClientFailure(.httpFailure, retryAfter: delay, httpStatus: status)
    }
}

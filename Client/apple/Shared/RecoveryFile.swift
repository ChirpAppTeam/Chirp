import ChirpMLS
import Darwin
import Foundation

enum RecoveryFile {
    static func filename(nickname: String, now: Date = .now, timeZone: TimeZone = .current) -> String {
        let unsafe = CharacterSet(charactersIn: "/\\:*?\"<>|").union(.controlCharacters)
        let cleaned = nickname.components(separatedBy: unsafe).joined(separator: "_")
            .trimmingCharacters(in: .whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
        // Leave space for the suffix within the filesystem's component limit.
        var name = ""
        for character in cleaned {
            guard name.utf8.count + character.utf8.count <= 220 else { break }
            name.append(character)
        }
        let date = DateFormatter()
        date.locale = Locale(identifier: "en_US_POSIX")
        date.calendar = Calendar(identifier: .gregorian)
        date.timeZone = timeZone
        date.dateFormat = "yyyy-MM-dd"
        return "\(name.isEmpty ? "Chirp" : name)_\(ClientVersion.platform)_\(date.string(from: now)).chirpkey"
    }

    static func read(_ url: URL, limit: Int = 4096) throws -> Data {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let info = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard info.isRegularFile == true, let size = info.fileSize, size > 0, size <= limit else { throw MLSError.invalid }
        let f = try FileHandle(forReadingFrom: url); defer { try? f.close() }
        guard let data = try f.read(upToCount: limit + 1), data.count == size else { throw MLSError.invalid }
        return data
    }
    @concurrent static func unlock(_ core: MLSClient, _ file: Data, _ password: Data) async throws -> AccountMaterial {
        try core.restore(file: file, password: password)
    }
}

extension RecoveryFile {
    static let alphabet = Array("ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".utf8)
    static let passwordSize = 20

    static func generatePassword() -> Data {
        var random = SystemRandomNumberGenerator()
        var bytes = Data(count: passwordSize)
        for i in bytes.indices { bytes[i] = alphabet.randomElement(using: &random)! }
        return bytes
    }

    struct Saved: Sendable {
        let key: String
        let password: String
        let keyFolder: String
        let passwordFolder: String
        let confirmedAt: ContinuousClock.Instant

        func reminder(at now: ContinuousClock.Instant) -> Int {
            let duration = now.duration(to: confirmedAt + .seconds(5)).components
            return min(5, max(0, Int(duration.seconds) + (duration.attoseconds > 0 ? 1 : 0)))
        }
    }

    enum LocationError: Error { case sameFolder }

    // File-provider bookmarks, case folding and symlinks may give one
    // directory two names. Compare the opened location after taking access.
    private static func directory(_ url: URL) throws -> stat {
        var info = stat()
        let valid = url.withUnsafeFileSystemRepresentation { name in
            guard let name else { return false }
            return fstatat(AT_FDCWD, name, &info, 0) == 0 && info.st_mode & S_IFMT == S_IFDIR
        }
        guard valid else { throw ClientFailure(.backupSaveFailed) }
        return info
    }

    /// Keep an exclusive handle to each new file through read-back. Rollback
    /// must never remove a pre-existing file or a different file at this path.
    private final class Output {
        let url: URL
        let file: FileHandle
        var committed = false

        init?(_ url: URL) throws {
            let fd = try url.withUnsafeFileSystemRepresentation { name in
                guard let name else { throw ClientFailure(.backupSaveFailed) }
                return Darwin.open(name, O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, S_IRUSR | S_IWUSR)
            }
            if fd == -1 && errno == EEXIST { return nil }
            guard fd >= 0 else { throw ClientFailure(.backupSaveFailed) }
            self.url = url
            file = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        }

        var matchesPath: Bool {
            var source = stat(), target = stat()
            return fstat(file.fileDescriptor, &source) == 0 && url.withUnsafeFileSystemRepresentation { name in
                guard let name else { return false }
                return lstat(name, &target) == 0 && source.st_ino == target.st_ino && source.st_dev == target.st_dev
            }
        }

        func writeAndRead(_ bytes: Data) throws -> Data {
            do {
                try file.write(contentsOf: bytes)
                try file.synchronize()
                try file.seek(toOffset: 0)
                guard let saved = try file.read(upToCount: bytes.count + 1), saved == bytes, matchesPath
                else { throw ClientFailure(.backupConfirmationFailed) }
                return saved
            } catch let failure as ClientFailure { throw failure }
            catch { throw ClientFailure(.backupSaveFailed) }
        }

        deinit {
            if !committed && matchesPath { try? FileManager.default.removeItem(at: url) }
            try? file.close()
        }
    }

    /// The password never enters a SwiftUI binding, a draft or a serialized
    /// application. The provider has to support both exclusive create and read.
    @concurrent static func register(_ core: MLSClient, name: String, keyFolder: URL, passwordFolder: URL,
                                     confirmedSameFolder: Bool = false, now: Date = .now) async throws -> Enrollment {
        guard let nickname = NicknameInput.value(name), keyFolder.isFileURL, passwordFolder.isFileURL
        else { throw ClientFailure(.invalid) }
        let keyAccess = keyFolder.startAccessingSecurityScopedResource()
        let passwordAccess = passwordFolder.startAccessingSecurityScopedResource()
        defer {
            if keyAccess { keyFolder.stopAccessingSecurityScopedResource() }
            if passwordAccess { passwordFolder.stopAccessingSecurityScopedResource() }
        }
        let keys = try directory(keyFolder), passwords = try directory(passwordFolder)
        if !confirmedSameFolder && keys.st_dev == passwords.st_dev && keys.st_ino == passwords.st_ino {
            throw LocationError.sameFolder
        }
        let filename = filename(nickname: nickname, now: now)
        let stem = filename.dropLast(".chirpkey".count)
        var password = generatePassword()
        defer { password.resetBytes(in: password.indices) }
        var draft = try await Enrollment.register(core, name: nickname, password: password)
        guard let bytes = draft.backup, (1...4096).contains(bytes.count)
        else { throw ClientFailure(.backupConfirmationFailed) }
        for copy in 1...1000 {
            try Task.checkCancellation()
            let base = copy == 1 ? String(stem) : "\(stem) (\(copy))"
            let keyURL = keyFolder.appending(path: base + ".chirpkey")
            let passwordURL = passwordFolder.appending(path: base + ".txt")
            guard let key = try Output(keyURL), let secret = try Output(passwordURL) else { continue }
            let saved = try key.writeAndRead(bytes)
            var checked = try secret.writeAndRead(password)
            defer { checked.resetBytes(in: checked.indices) }
            try await draft.readBack(core, file: saved, password: checked)
            try Task.checkCancellation()
            guard key.matchesPath, secret.matchesPath else { throw ClientFailure(.backupConfirmationFailed) }
            draft.completeBackup(Saved(key: keyURL.lastPathComponent, password: passwordURL.lastPathComponent,
                                      keyFolder: keyFolder.lastPathComponent, passwordFolder: passwordFolder.lastPathComponent,
                                      confirmedAt: .now))
            key.committed = true
            secret.committed = true
            return draft
        }
        throw ClientFailure(.backupSaveFailed)
    }
}

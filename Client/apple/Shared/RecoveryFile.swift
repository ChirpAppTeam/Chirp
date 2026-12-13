import ChirpMLS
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

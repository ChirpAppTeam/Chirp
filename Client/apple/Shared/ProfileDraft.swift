import CoreGraphics
import Foundation
import Observation

@MainActor @Observable final class ProfileDraft {
    enum Avatar {
        case unchanged
        case replace(PreparedAvatar)
        case remove

        var removing: Bool {
            if case .remove = self { return true }
            return false
        }

        var changed: Bool {
            if case .unchanged = self { return false }
            return true
        }

        func preview(saved: CGImage?) -> CGImage? {
            switch self {
            case .unchanged: saved
            case .replace(let selection): selection.image
            case .remove: nil
            }
        }
    }

    var nickname: String?
    var avatar = Avatar.unchanged { didSet { nicknameSaved = false } }
    private(set) var nicknameSaved = false

    func hasChanges(currentName: String) -> Bool {
        avatar.changed || NicknameInput.value(nickname ?? currentName) != currentName
    }

    // Each write commits separately. Drop a completed edit immediately so retry
    // uses the assigned nickname, including when the server resolved a collision.
    func save(currentName: String, rename: (String) async throws -> Void,
              changeAvatar: (Data?) async throws -> Void) async throws {
        guard let name = NicknameInput.value(nickname ?? currentName) else { throw ClientFailure(.invalid) }
        if name != currentName {
            try await rename(name)
            nicknameSaved = true
        }
        nickname = nil
        try Task.checkCancellation()
        switch avatar {
        case .unchanged: break
        case .replace(let selection): try await changeAvatar(selection.data)
        case .remove: try await changeAvatar(nil)
        }
        avatar = .unchanged
    }
}

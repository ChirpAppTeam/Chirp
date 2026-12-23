import Foundation
import ChirpMLS

/// Captured from the authenticated roster while sealing or opening a message.
/// No later rename, verification, or readmission can change the byline.
struct ChatParticipant: Sendable, Equatable, Identifiable {
    let entry: Data
    let account: Data
    let device: Data
    let identity: RoomIdentity
    let fingerprint: Data
    let platform: String
    var id: String { entry.hexString }

    func matches(_ member: RoomMember) -> Bool {
        member.entry == entry && member.account == account && member.device == device
    }
}

struct ChatScope: Sendable, Equatable {
    let audience: RoomAudience
    let author: ChatParticipant
    let recipients: [ChatParticipant]
}

struct DraftReview: Identifiable, Sendable {
    let id = UUID()
    let text: String
    let audience: RoomAudience
    func matches(_ draft: String, audience: RoomAudience?) -> Bool {
        self.audience == audience && text.utf8.elementsEqual(draft.utf8)
    }
}

struct ChatMessage: Identifiable, Sendable, Equatable {
    enum Delivery: Sendable, Equatable { case sending, sent, failed, received }
    let messageID: UUID
    let sender: String
    let identity: RoomIdentity
    let text: String
    let time: Date
    var attachment: AttachmentInfo? = nil
    var delivery: Delivery
    var scope: ChatScope? = nil
    var id: String { sender + ":" + messageID.uuidString }
}

struct RoomChat {
    static let maxTextBytes = 4096
    static let maxMessages = 1000
    private(set) var admission: RoomAdmission?
    var isReady = false
    private(set) var messages = [ChatMessage]()
    private(set) var pendingID: UUID?
    private var rejectedEdit = false
    private var sendError: ClientFailure?
    var error: ClientFailure? { rejectedEdit ? ClientFailure(.chatTextTooLong) : sendError }
    private(set) var draft = ""
    private(set) var draftAudience: RoomAudience?
    var isVisible: Bool { admission != nil }

    // Keep this per admission, including while the chat view is closed. Track
    // the read prefix so evicting an old row never counts outgoing messages.
    private var readPrefixCount = 0
    private(set) var unreadCount = 0

    mutating func markRead(through id: String) {
        guard messages.last?.id == id else { return }
        readPrefixCount = messages.count
        unreadCount = 0
    }

    // Rejecting a large paste leaves the previous draft in the field. Require
    // another edit before Return can accidentally send the old text.
    var canSend: Bool { isReady && pendingID == nil && !rejectedEdit && Self.validText(draft) }

    static func validText(_ text: String) -> Bool {
        !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && text.utf8.count <= maxTextBytes
            && !text.unicodeScalars.contains { scalar in
                scalar.properties.generalCategory == .control && scalar != "\n" && scalar != "\t"
            }
    }

    mutating func setDraft(_ text: String, entryID: String, audience: RoomAudience? = nil) {
        guard isVisible, admission?.entryID == entryID else { return }
        if draft.isEmpty && !text.isEmpty { ClientLog.shared.record(.chat, "compose") }
        if !draft.isEmpty && text.isEmpty { ClientLog.shared.record(.chat, "discardDraft") }
        // Also bound pasted input; do not hold an arbitrarily large draft.
        rejectedEdit = text.utf8.count > Self.maxTextBytes
        guard !rejectedEdit else { return }
        if draft.isEmpty || text.isEmpty { draftAudience = text.isEmpty ? nil : audience }
        draft = text
        sendError = nil
    }

    func canRestoreFailed(_ id: UUID, entryID: String) -> Bool {
        guard isVisible, admission?.entryID == entryID, draft.isEmpty, let identity = admission?.entryID else { return false }
        return messages.contains { $0.messageID == id && $0.sender == identity && $0.delivery == .failed
            && $0.attachment == nil && Self.validText($0.text) }
    }

    @discardableResult
    mutating func restoreFailed(_ id: UUID, entryID: String) -> Bool {
        guard canRestoreFailed(id, entryID: entryID),
              let message = messages.first(where: { $0.messageID == id && $0.sender == admission?.entryID }) else { return false }
        ClientLog.shared.record(.chat, "restoreDraft")
        draftAudience = message.scope?.audience
        draft = message.text; rejectedEdit = false; sendError = nil
        return true
    }

    mutating func begin(_ admission: RoomAdmission) {
        self = RoomChat()
        self.admission = admission
    }

    mutating func end() { self = RoomChat() }

    mutating func recipientsChanged() { sendError = ClientFailure(.recipientsChanged) }

    private mutating func append(_ message: ChatMessage) {
        if messages.count == Self.maxMessages {
            let removed = messages.removeFirst()
            if readPrefixCount > 0 { readPrefixCount -= 1 }
            else if removed.delivery == .received { unreadCount -= 1 }
        }
        messages.append(message)
        if message.delivery == .received { unreadCount += 1 }
    }

    mutating func prepare(core: MLSClient, file: AttachmentDescriptor? = nil, scope: ChatScope? = nil) throws -> (UUID, Data) {
        guard isReady, pendingID == nil, let admission else { throw ClientFailure(.chatNotReady) }
        let packet: Data
        let text: String
        if let file {
            guard file.info.sender == admission.entryID, file.info.roomID == admission.roomID else { throw MLSError.invalid }
            packet = try core.sealFile(file.encode())
            text = ""
        } else {
            guard canSend else { throw ClientFailure(.chatNotReady) }
            text = draft
            packet = try core.sealText(text)
            draft = ""
            draftAudience = nil
        }
        let id = UUID()
        append(ChatMessage(messageID: id, sender: admission.entryID, identity: .own, text: text,
                           time: Date(), attachment: file?.info, delivery: .sending, scope: scope))
        pendingID = id
        sendError = nil
        return (id, packet)
    }

    mutating func finish(_ id: UUID, succeeded: Bool) {
        guard pendingID == id else { return }
        if let index = messages.firstIndex(where: { $0.messageID == id && $0.sender == admission?.entryID }) {
            ClientLog.shared.record(.chat, messages[index].attachment == nil ? "sendMessage" : "sendAttachment",
                                    outcome: succeeded ? .succeeded : .failed)
            messages[index].delivery = succeeded ? .sent : .failed
        }
        pendingID = nil
        if !succeeded { sendError = ClientFailure(.chatSendFailed) }
    }

    mutating func receive(sender: String, identity: RoomIdentity, text: String, attachment: AttachmentInfo?, scope: ChatScope? = nil) throws {
        guard identity.isPeer, let admission, sender != admission.entryID,
              attachment == nil ? Self.validText(text) : (text.isEmpty && attachment?.sender == sender && attachment?.roomID == admission.roomID)
        else { throw MLSError.invalid }
        append(ChatMessage(messageID: UUID(), sender: sender, identity: identity, text: text,
                           time: Date(), attachment: attachment, delivery: .received, scope: scope))
    }
}

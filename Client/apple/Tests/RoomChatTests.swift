import ChirpMLS
import Foundation
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

@Test func chatLimitsUseUTF8AndRejectControls() {
    #expect(RoomChat.validText(String(repeating: "🌲", count: 1024)))
    #expect(!RoomChat.validText(String(repeating: "🌲", count: 1024) + "a"))
    #expect(!RoomChat.validText("  \t\n"))
    #expect(!RoomChat.validText("a\u{0}b"))
    #expect(RoomChat.validText("a\tb\nc"))
}

@Test func rejectedPasteCannotSendAnOlderDraftByAccident() {
    let entry = RoomAdmission(roomID: "room", entry: Data(count: 32))
    var chat = RoomChat()
    chat.begin(entry)
    chat.isReady = true
    chat.setDraft("first", entryID: entry.entryID)
    chat.setDraft(String(repeating: "🌲", count: 1025), entryID: entry.entryID)
    #expect(chat.draft == "first")
    #expect(!chat.canSend)
    chat.setDraft("revised", entryID: entry.entryID)
    #expect(chat.canSend)
}

@Test func chatIsBoundToAdmissionAndClearsAllHistoryOnExit() throws {
    let entry = RoomAdmission(roomID: "room", entry: Data(count: 32))
    var chat = RoomChat()
    chat.begin(entry)
    chat.isReady = true
    chat.setDraft("old", entryID: "other")
    #expect(!chat.canSend)
    chat.setDraft("hello", entryID: entry.entryID)
    #expect(chat.canSend)
    for i in 0...RoomChat.maxMessages {
        try chat.receive(sender: String(repeating: "b", count: 64), identity: .friend(label: "peer", fingerprint: Data(count: 48), account: Data(count: 32)), text: String(i), attachment: nil)
    }
    #expect(chat.messages.count == RoomChat.maxMessages)
    #expect(chat.messages.first?.text == "1")
    #expect(chat.messages.last?.text == String(RoomChat.maxMessages))
    #expect(chat.unreadCount == RoomChat.maxMessages)
    chat.end()
    #expect(chat.unreadCount == 0)
    #expect(chat.admission == nil && chat.messages.isEmpty && chat.draft.isEmpty && !chat.isReady)
}

@Test func onlySeeingTheLatestMessageClearsThisAdmissionsUnreadCount() throws {
    var chat = RoomChat()
    let entry = RoomAdmission(roomID: "room", entry: Data(count: 32))
    let peer = RoomIdentity.friend(label: "peer", fingerprint: Data(count: 48), account: Data(count: 32))
    let sender = String(repeating: "b", count: 64)
    chat.begin(entry)
    try chat.receive(sender: sender, identity: peer, text: "first", attachment: nil)
    let first = try #require(chat.messages.last?.id)
    try chat.receive(sender: sender, identity: peer, text: "second", attachment: nil)
    chat.markRead(through: first)
    #expect(chat.unreadCount == 2)
    let latest = try #require(chat.messages.last?.id)
    chat.markRead(through: latest)
    #expect(chat.unreadCount == 0)

    for _ in 0..<(RoomChat.maxMessages - 1) {
        try chat.receive(sender: sender, identity: peer, text: "next", attachment: nil)
    }
    #expect(chat.unreadCount == RoomChat.maxMessages - 1)
    chat.begin(entry)
    try chat.receive(sender: sender, identity: peer, text: "new admission", attachment: nil)
    chat.markRead(through: latest)
    #expect(chat.unreadCount == 1)
}

@Test func microphoneCanAlwaysBeMutedDuringVerificationButCannotBeOpened() {
    for connected in [false, true] {
        for interrupted in [false, true] {
            for changingPreset in [false, true] {
                func action(muted: Bool, changing: Bool = false) -> MicrophoneAction? {
                    .available(isMuted: muted, connected: connected, interrupted: interrupted,
                               changingPreset: changingPreset, changingMicrophone: changing)
                }
                #expect(action(muted: false) == .mute)
                #expect(action(muted: true) == (connected && !interrupted && !changingPreset ? .unmute : nil))
                #expect(action(muted: true, changing: true) == nil)
                #expect(action(muted: false, changing: true) == .mute)
            }
        }
    }
}

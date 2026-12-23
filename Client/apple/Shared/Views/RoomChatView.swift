import SwiftUI
import UniformTypeIdentifiers
#if os(macOS)
import AppKit
#else
import PhotosUI
#endif

extension View {
    @ViewBuilder func roomActionTarget() -> some View {
        #if os(iOS)
        self.frame(minWidth: 44, minHeight: 44)
        #else
        self.frame(minWidth: 28, minHeight: 28)
        #endif
    }
}

struct RoomChatMessageRow: View, Equatable {
    let message: ChatMessage
    let isOwn: Bool
    var attachments: RoomAttachmentController? = nil
    var canRestore = false
    var restore: (() -> Void)? = nil
    var isClusterContinuation = false
    var inspect: (() -> Void)? = nil

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.message == rhs.message && lhs.isOwn == rhs.isOwn
            && lhs.canRestore == rhs.canRestore
            && lhs.isClusterContinuation == rhs.isClusterContinuation
    }

    #if os(iOS)
    @Environment(\.dynamicTypeSize) private var typeSize
    private var usesLargeText: Bool { typeSize.isAccessibilitySize }
    #else
    private var usesLargeText: Bool { false }
    #endif

    private var bubbleShape: UnevenRoundedRectangle {
        if isOwn {
            UnevenRoundedRectangle(
                topLeadingRadius: 18,
                bottomLeadingRadius: 18,
                bottomTrailingRadius: 5,
                topTrailingRadius: isClusterContinuation ? 8 : 18,
                style: .continuous
            )
        } else {
            UnevenRoundedRectangle(
                topLeadingRadius: isClusterContinuation ? 8 : 5,
                bottomLeadingRadius: 18,
                bottomTrailingRadius: 18,
                topTrailingRadius: 18,
                style: .continuous
            )
        }
    }

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            if isOwn { Spacer(minLength: usesLargeText ? 0 : 32) }
            if !isOwn && !usesLargeText {
                if isClusterContinuation {
                    Color.clear
                        .frame(width: 28, height: 1)
                        .accessibilityHidden(true)
                } else {
                    IdentityAvatar(identity: message.identity, size: 28)
                        #if os(iOS)
                        .padding(.top, 8)
                        #endif
                }
            }
            VStack(alignment: isOwn ? .trailing : .leading, spacing: 5) {
                // Keep the authenticated author inspectable even when the
                // preceding bubble has scrolled off screen.
                if !isClusterContinuation || !isOwn || inspect != nil {
                    ViewThatFits(in: .horizontal) {
                        HStack(alignment: .center, spacing: 6) { author }.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 2) { author }
                    }
                    #if os(macOS)
                    .frame(minHeight: 22)
                    #endif
                    .foregroundStyle(ChirpTheme.secondary)
                }
                if let info = message.attachment, let attachments {
                    RoomAttachmentRow(info: info, attachments: attachments)
                } else {
                    Text(verbatim: message.text)
                        #if os(macOS)
                        .font(.system(size: 14)).lineSpacing(3)
                        #else
                        .font(.body).lineSpacing(2)
                        #endif
                        .foregroundStyle(isOwn ? ChirpTheme.onAccent : ChirpTheme.ink)
                        .textSelection(.enabled)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(isOwn ? ChirpTheme.chatOwnBubble : ChirpTheme.surface, in: bubbleShape)
                        #if os(macOS)
                        .overlay {
                            if !isOwn {
                                bubbleShape
                                    .strokeBorder(ChirpTheme.separator, lineWidth: 0.6)
                                    .allowsHitTesting(false)
                            }
                        }
                        #endif
                }
                if message.delivery == .sending {
                    ProgressView().controlSize(.mini).messageAccessibilityLabel("正在发送")
                } else if message.delivery == .failed {
                    MessageLabel("发送失败", systemImage: "exclamationmark.circle")
                        .font(.caption.weight(.medium)).foregroundStyle(ChirpTheme.danger.foreground)
                    if message.attachment == nil, isOwn, let restore {
                        Button(action: restore) { MessageLabel("放回草稿", systemImage: "arrow.uturn.backward") }
                            #if os(macOS)
                            .macAction(.neutral, compact: true)
                            #else
                            .phoneAction()
                            #endif
                            .disabled(!canRestore)
                            .messageAccessibilityHint("仅放回当前房间的空草稿，不会自动发送")
                        if !canRestore {
                            Text("先处理输入框中的草稿。").font(.caption).foregroundStyle(ChirpTheme.muted)
                        }
                    }
                }
            }
            .frame(maxWidth: 480, alignment: isOwn ? .trailing : .leading)
            if !isOwn { Spacer(minLength: usesLargeText ? 0 : 32) }
        }
        .frame(maxWidth: .infinity, alignment: isOwn ? .trailing : .leading)
        .privacySensitive()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("room-chat-message")
    }

    @ViewBuilder private var author: some View {
        authorName
            #if os(macOS)
            .font(.callout.weight(.semibold))
            #else
            .font(.subheadline.weight(.semibold))
            #endif
            .foregroundStyle(ChirpTheme.ink)
        if let person = message.scope?.author, !isOwn {
            PlatformBadge(platform: person.platform, compact: true, subtle: true)
        }
        if !isClusterContinuation || isOwn {
            Text(message.time, style: .time).font(.caption)
                .monospacedDigit().foregroundStyle(ChirpTheme.muted)
        }
        if let inspect, message.scope != nil {
            Button(action: inspect) { Label("消息详情", systemImage: "info.circle").roomActionTarget() }
                .buttonStyle(.plain).labelStyle(.iconOnly)
                .foregroundStyle(ChirpTheme.secondary.opacity(0.8))
                .help("消息详情")
                .accessibilityIdentifier("room-chat-details")
        }
    }

    @ViewBuilder private var authorName: some View {
        switch message.identity {
        case .own:
            Text("你")
        case .pending(let account):
            Text(verbatim: String(account.prefix(6).hexString)).monospaced()
        case .friend(let label, _, _):
            Text(verbatim: label)
        case .guest(let name, let fingerprint, _, let isNew):
            HStack(spacing: 4) {
                if let name, !name.isEmpty {
                    Text(verbatim: name)
                } else {
                    Text(verbatim: String(fingerprint.prefix(6).hexString)).monospaced()
                }
                Image(systemName: "exclamationmark.shield.fill")
                    .font(.caption2)
                    .foregroundStyle(ChirpTheme.warning.foreground)
                    .accessibilityLabel(isNew ? "新设备 · 未核验" : "未核验")
            }
        }
    }
}

struct ChatRecipients: View {
    let recipients: [CallMember]
    @Binding var showsRecipients: Bool

    var body: some View {
        if recipients.isEmpty {
            #if os(macOS)
            MessageText("消息仅自己可见").font(.callout).foregroundStyle(ChirpTheme.secondary)
            #else
            MessageLabel("消息仅自己可见。有人加入后可发附件。", systemImage: "person")
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .accessibilityShowsLargeContentViewer()
            #endif
        } else {
            let names = recipients.compactMap { $0.identity.label ?? $0.identity.fingerprint?.prefix(6).hexString }.joined(separator: " · ")
            Button { showsRecipients = true } label: {
                HStack(spacing: 6) {
                    MessageLabel("发送到 \(recipients.count) 台设备", systemImage: "person.2")
                        #if os(iOS)
                        .fontWeight(.medium).foregroundStyle(ChirpTheme.link)
                        #endif
                        .layoutPriority(1)
                    if !names.isEmpty { Text(verbatim: names).lineLimit(1) }
                    Image(systemName: "chevron.down").imageScale(.small).accessibilityHidden(true)
                }
                #if os(macOS)
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                #else
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .accessibilityShowsLargeContentViewer()
                #endif
                .roomActionTarget()
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .chirpPlainHover(padding: 3)
            #if os(macOS)
            .help("消息接收人")
            #endif
            .accessibilityIdentifier("room-chat-recipients")
            .popover(isPresented: $showsRecipients) {
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("消息接收人").font(.headline)
                        ForEach(recipients) { RoomIdentityLabel(identity: $0.identity) }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading).padding()
                }
                .frame(width: 300, height: 280)
                .presentationCompactAdaptation(.popover)
                .privacySensitive()
            }
        }
    }
}

struct RoomChatComposer: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject var call: CallController
    @ObservedObject private var attachments: RoomAttachmentController
    let compact: Bool
    @FocusState.Binding var draftFocused: Bool

    init(call: CallController, compact: Bool, draftFocused: FocusState<Bool>.Binding) {
        self.call = call
        self.attachments = call.attachments
        self.compact = compact
        self._draftFocused = draftFocused
    }
    @State private var showsAttachmentPicker = false
    @State private var filePicker: AttachmentSelection?
    @State private var review: DraftReview?
    @State private var selectionError: ClientFailure?
    @State private var selectionExpired = false
    @State private var showsRecipients = false
    #if os(macOS)
    @State private var showsSoloHint = false
    @Environment(\.locale) private var locale
    @ScaledMetric(relativeTo: .body) private var editorFontSize: CGFloat = 14
    #else
    @State private var photoPicker: AttachmentSelection?
    @State private var pickedPhoto: PendingAttachment?
    @State private var pending: PendingAttachment?
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.phoneChatVisible) private var visible
    @Environment(\.scenePhase) private var phase

    private var sendShortcut: KeyboardShortcut? {
        guard visible, phase == .active else { return nil }
        return draftFocused ? KeyboardShortcut(.return, modifiers: .command) : nil
    }
    #endif

    private var prompt: LocalizedStringKey {
        #if os(iOS)
        if typeSize.isAccessibilitySize { return "消息" }
        #endif
        return "发条消息…"
    }

    #if os(macOS)
    static let returnKeys: Set<KeyEquivalent> = [
        .return, KeyEquivalent(Character(NSEvent.SpecialKey.enter.unicodeScalar))
    ]

    static func handleReturn(modifiers: EventModifiers, editor: NSTextView?, send: () -> Void) -> KeyPress.Result {
        // An input method can clear marked text before onSubmit runs. Decide
        // while the key is still being handled, before the editor commits it.
        guard modifiers.isDisjoint(with: [.command, .control, .option]), let editor,
              !editor.hasMarkedText() else { return .ignored }
        if modifiers.contains(.shift) {
            editor.insertNewlineIgnoringFieldEditor(nil)
        } else {
            send()
        }
        return .handled
    }

    static func sendPickedFile(_ url: URL, selection: AttachmentSelection, in call: CallController, expired: () -> Void) {
        // The picker is the send action. Never retarget a file to a new roster.
        let attachments = call.attachments
        guard selection.isCurrent(revision: attachments.selectionRevision, audience: call.chatAudience),
              call.canSendAttachment else {
            expired()
            return
        }
        attachments.send(source: url, selection: selection)
    }
    #endif

    private var invalidDraft: Bool {
        !call.chat.draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !RoomChat.validText(call.chat.draft)
    }

    private var composerStatus: some View {
        VStack(alignment: .leading, spacing: 6) {
            if selectionExpired {
                HStack {
                    Label("房间状态已变化，附件未发送。请重新选择。", systemImage: "exclamationmark.circle")
                        .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                    Button("关闭") { selectionExpired = false }.roomActionTarget()
                        #if os(macOS)
                        .macAction(.neutral, compact: true)
                        #endif
                }
            }
            if let selectionError {
                ChirpFailureNotice(selectionError) { self.selectionError = nil }
            }
            if let error = call.chat.error {
                ChirpFailureNotice(error)
            } else if invalidDraft {
                Label("消息包含不支持的字符，请检查粘贴的内容。", systemImage: "exclamationmark.circle")
                    .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
            }
            if call.chat.draft.utf8.count >= 3500 {
                MessageText("\(call.chat.draft.utf8.count)/4096 字节").font(.footnote.monospacedDigit())
            }
            if call.canSendChat && call.chat.draftAudience != call.chatAudience {
                Text("发送前请核对当前房间成员。").font(.footnote).foregroundStyle(ChirpTheme.warning.foreground)
            }
            AttachmentComposerStatus(attachments: attachments)
            #if os(macOS)
            if let sendingNotice {
                MessageText(sendingNotice)
                    .font(.callout).foregroundStyle(ChirpTheme.muted)
                    .padding(.horizontal, 4)
            }
            #endif
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            // A queue of stalled transfers must leave the text field and send button reachable.
            ViewThatFits(in: .vertical) {
                composerStatus.fixedSize(horizontal: false, vertical: true)
                ScrollView { composerStatus }
            }
            .frame(maxHeight: compact ? 72 : 112, alignment: .top)
            .fixedSize(horizontal: false, vertical: true)
            let audience = call.chatAudience
            compose(entryID: call.chat.admission?.entryID, audience: audience)
        }
        .fileImporter(isPresented: $showsAttachmentPicker, allowedContentTypes: [.item], allowsMultipleSelection: false) { result in
            guard let filePicker else { return }
            self.filePicker = nil
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                #if os(macOS)
                Self.sendPickedFile(url, selection: filePicker, in: call) { selectionExpired = true }
                #else
                stage(.file(url), for: filePicker)
                #endif
            case .failure(let error):
                if (error as? CocoaError)?.code != .userCancelled {
                    selectionError = .capture(error, fallback: .attachmentTransferFailed)
                }
            }
        } onCancellation: {
            filePicker = nil
        }
        #if os(macOS)
        .fileDialogConfirmationLabel(LocalizedMessage("发送").localized(in: locale))
        #else
        .sheet(item: $photoPicker, onDismiss: {
            // Present the review only after the system photo picker has closed.
            guard let pickedPhoto else { return }
            self.pickedPhoto = nil
            stage(pickedPhoto.source, for: pickedPhoto.context)
        }) { context in
            RoomPhotoPicker { photo in
                pickedPhoto = PendingAttachment(source: .photo(photo), context: context)
            }
        }
        #endif
        .sheet(item: $review) { item in
            ReviewDraftSheet(call: call, review: item).chirpSheet()
        }
        #if os(iOS)
        .sheet(item: $pending) { item in
            AttachmentReview(call: call, attachments: attachments, item: item,
                             cancel: { pending = nil }, send: { send(item) }).chirpSheet()
        }
        .onChange(of: pending == nil ? nil : call.chatAudience) { _, audience in
            guard let audience, let pending, pending.context.audience != audience else { return }
            self.pending = nil
            selectionExpired = true
        }
        #endif
        .onChange(of: call.chat.admission?.entryID) {
            #if os(macOS)
            showsSoloHint = false
            #endif
            review = nil
            draftFocused = false
            dismissPickers()
        }
        .onChange(of: call.chatAudience) { showsRecipients = false }
        #if os(macOS)
        .onChange(of: call.members.count) { showsSoloHint = false }
        #endif
        .onChange(of: attachments.selectionRevision) {
            let needsReselection = choosingAttachment || selectionExpired
            dismissPickers()
            selectionExpired = needsReselection
        }
        .background { AttachmentPreviewPresenter(attachments: call.attachments) }
        #if os(iOS)
        .preference(key: PhoneChatCover.self, value: showsRecipients || choosingAttachment || review != nil || attachments.preview != nil)
        #endif
        .privacySensitive()
    }

    @ViewBuilder private func compose(entryID: String?, audience: RoomAudience?) -> some View {
        // A key switch briefly pauses sending. Keep the same local editor
        // and its input method alive for the entire room admission.
        let canEdit = entryID != nil
        let invalid = invalidDraft || call.chat.error?.code == ClientErrorCode.chatTextTooLong.rawValue
        HStack(alignment: .bottom, spacing: 10) {
            #if os(iOS)
            RoomAttachmentMenu(choosePhoto: {
                photoPicker = beginAttachmentSelection()
            }, chooseFile: chooseFile)
            .disabled(attachments.maintenanceActive)
            #else
            Button {
                if call.members.count == 1 { showsSoloHint = true }
                else { chooseFile() }
            } label: {
                MessageLabel("发送图片或文件", systemImage: "paperclip")
                    .font(.system(size: 17, weight: .medium))
                    .frame(width: 34, height: 34).contentShape(.circle)
            }
            .labelStyle(.iconOnly)
            .buttonStyle(.plain)
            .background { MacHoverHighlight(shape: Circle(), fill: ChirpTheme.hover) }
            .foregroundStyle(ChirpTheme.icon)
            .messageHelp("发送图片或文件")
            .accessibilityIdentifier("room-chat-attach")
            .disabled(attachments.maintenanceActive || attachments.isSending || (call.members.count != 1 && !call.canSendAttachment))
            .popover(isPresented: $showsSoloHint, arrowEdge: .top) {
                Text("目前只有你。其他成员加入后才能发送附件。")
                    .environment(\.locale, locale)
                    .font(.callout).foregroundStyle(ChirpTheme.ink)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: 250, alignment: .leading)
                    .padding(.horizontal, 14).padding(.vertical, 10)
                    .accessibilityIdentifier("room-chat-solo-hint")
            }
            #endif
            TextField(prompt, text: Binding(
                get: { call.chat.admission?.entryID == entryID ? call.chat.draft : "" },
                set: { if let entryID { call.setChatDraft($0, entryID: entryID) } }),
                      prompt: Text(prompt).foregroundColor(ChirpTheme.muted), axis: .vertical)
                .focused($draftFocused)
                .accessibilityLabel("发条消息…")
                .lineLimit(1...(compact ? 2 : 4))
                .textFieldStyle(.plain)
                .foregroundStyle(canEdit ? ChirpTheme.ink : ChirpTheme.disabledForeground)
                #if os(macOS)
                // A 13 pt field clips the last line of an unfocused multiline Chinese draft.
                .font(.system(size: editorFontSize))
                .padding(.vertical, 8)
                .frame(minHeight: 34)
                #else
                .font(.body)
                .padding(.horizontal, 14).padding(.vertical, 10)
                .frame(minHeight: 44)
                #endif
                .contentShape(.rect)
                .simultaneousGesture(TapGesture().onEnded {
                    if canEdit { draftFocused = true }
                })
                #if os(iOS)
                .background(canEdit ? ChirpTheme.controlFill : ChirpTheme.disabledBackground, in: .rect(cornerRadius: 22))
                .chirpInputOutline(radius: 22, focused: draftFocused && canEdit,
                                   invalid: invalid && canEdit, showIdleBorder: contrast == .increased)
                .animation(reduceMotion ? nil : .easeOut(duration: 0.16), value: draftFocused)
                #endif
                .autocorrectionDisabled()
                .disabled(!canEdit)
                #if os(macOS)
                .onKeyPress(keys: Self.returnKeys, phases: .down) { key in
                    Self.handleReturn(modifiers: key.modifiers, editor: NSApp.keyWindow?.firstResponder as? NSTextView) {
                        post(to: audience)
                    }
                }
                .messageHelp("回车发送，Shift＋回车换行")
                #endif
                #if os(iOS)
                .toolbar {
                    if draftFocused {
                        ToolbarItem(placement: .topBarTrailing) {
                            Button { draftFocused = false } label: {
                                Label("收起键盘", systemImage: "keyboard.chevron.compact.down")
                            }
                            .accessibilityIdentifier("room-chat-hide-keyboard")
                        }
                    }
                }
                #endif
                .accessibilityIdentifier("room-chat-composer")
            Button {
                #if os(macOS)
                guard (NSApp.keyWindow?.firstResponder as? NSTextView)?.hasMarkedText() != true else { return }
                #endif
                post(to: audience)
            } label: {
                MessageLabel("发送", systemImage: "arrow.up")
                    .font(.body.weight(.semibold))
                    #if os(macOS)
                    .frame(width: 34, height: 34)
                    #else
                    .frame(width: 44, height: 44)
                    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    #endif
            }
            .labelStyle(.iconOnly)
            .buttonStyle(ChirpButtonStyle(shape: Circle(), tone: .primary))
            .messageHelp("发送")
            .disabled(!call.canSendChat)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: call.isSwitchingKeys)
            #if os(iOS)
            .keyboardShortcut(sendShortcut)
            #endif
            .accessibilityIdentifier("room-chat-send")
        }
        #if os(macOS)
        .padding(5)
        .background(canEdit ? ChirpTheme.surface : ChirpTheme.disabledBackground, in: .rect(cornerRadius: 14))
        .chirpInputOutline(radius: 14, focused: draftFocused && canEdit, invalid: invalid && canEdit)
        .animation(reduceMotion ? nil : .easeOut(duration: 0.16), value: draftFocused)
        #endif
        #if os(iOS)
        if !draftFocused, let sendingNotice {
            MessageText(sendingNotice)
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .center)
                .accessibilityShowsLargeContentViewer()
        }
        #endif
    }

    private func post(to audience: RoomAudience?) {
        guard call.canSendChat else { return }
        if let audience, audience == call.chatAudience, call.chat.draftAudience != audience {
            draftFocused = false
            review = DraftReview(text: call.chat.draft, audience: audience)
        } else {
            call.sendChat(to: audience)
        }
    }

    private var sendingNotice: LocalizedMessage? {
        if call.showsConnectionWarning { return "安全连接就绪后即可发送消息。" }
        if attachments.maintenanceActive { return "维护中，暂停发送新附件。" }
        #if os(iOS)
        if call.members.count == 1 { return "目前只有你。其他成员加入后才能发送附件。" }
        #endif
        return nil
    }

    private func beginAttachmentSelection() -> AttachmentSelection? {
        draftFocused = false
        guard !attachments.maintenanceActive else {
            selectionError = ClientFailure(.maintenance)
            return nil
        }
        selectionExpired = false
        guard let audience = call.chatAudience else {
            selectionError = ClientFailure(.chatNotReady)
            return nil
        }
        selectionError = nil
        return AttachmentSelection(revision: attachments.selectionRevision, audience: audience)
    }

    private func chooseFile() {
        guard let selection = beginAttachmentSelection() else { return }
        filePicker = selection
        showsAttachmentPicker = true
    }

    #if os(iOS)
    private func stage(_ source: PendingAttachment.Source, for context: AttachmentSelection) {
        guard context.isCurrent(revision: attachments.selectionRevision, audience: call.chatAudience) else {
            selectionExpired = true
            return
        }
        selectionExpired = false
        selectionError = nil
        pending = PendingAttachment(source: source, context: context)
    }

    private func send(_ item: PendingAttachment) {
        guard pending?.id == item.id else { return }
        guard item.context.isCurrent(revision: attachments.selectionRevision, audience: call.chatAudience) else {
            pending = nil
            selectionExpired = true
            return
        }
        guard call.canSendAttachment else { return }
        let accepted = switch item.source {
        case .file(let url): attachments.send(source: url, selection: item.context)
        case .photo(let photo): attachments.send(photo: photo, selection: item.context)
        }
        if accepted { pending = nil }
    }
    #endif

    private var choosingAttachment: Bool {
        #if os(iOS)
        filePicker != nil || photoPicker != nil || pickedPhoto != nil || pending != nil
        #else
        filePicker != nil
        #endif
    }

    private func dismissPickers() {
        showsAttachmentPicker = false
        filePicker = nil
        selectionError = nil
        selectionExpired = false
        #if os(iOS)
        pending = nil
        photoPicker = nil
        pickedPhoto = nil
        #endif
    }
}

#if os(iOS)
private struct PendingAttachment: Identifiable {
    enum Source {
        case file(URL)
        case photo(AttachmentPhotoSource)
    }
    let source: Source
    let context: AttachmentSelection
    var id: UUID { context.id }

    @MainActor var name: some View {
        Label {
            switch source {
            case .file(let url): Text(verbatim: url.lastPathComponent)
            case .photo(let photo):
                if let name = photo.suggestedName { Text(verbatim: name) }
                else { Text("所选照片") }
            }
        } icon: { Image(systemName: "paperclip") }
        .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
    }
}

private struct AttachmentReview: View {
    @ObservedObject var call: CallController
    @ObservedObject var attachments: RoomAttachmentController
    let item: PendingAttachment
    let cancel: () -> Void
    let send: () -> Void

    var body: some View {
        let current = item.context.isCurrent(revision: attachments.selectionRevision, audience: call.chatAudience)
        let recipients = call.recipients
        NavigationStack {
            List {
                Section {
                    item.name.font(.headline).chirpSectionIcon()
                }
                if current && !recipients.isEmpty {
                    Section {
                        ForEach(recipients) { member in
                            HStack(spacing: 12) {
                                IdentityAvatar(identity: member.identity)
                                RoomIdentityLabel(identity: member.identity)
                            }
                        }
                    } header: {
                        Text("附件接收人").foregroundStyle(ChirpTheme.secondary)
                    } footer: {
                        Text("每台接收设备单独列出。点名字可核对完整指纹。").foregroundStyle(ChirpTheme.secondary)
                    }
                }
                if !current || call.showsConnectionWarning {
                    Label("正在等待安全连接。连接恢复后，请再次核对接收设备。", systemImage: "lock.rotation")
                } else if recipients.isEmpty {
                    Label("目前只有你。其他成员加入后才能发送附件。", systemImage: "person")
                } else if attachments.isSending {
                    ProgressView("正在准备或上传附件")
                } else if call.chat.pendingID != nil {
                    ProgressView("正在发送")
                }
                if let error = attachments.error { ChirpFailureNotice(error, dismiss: attachments.dismissError) }
            }
            .chirpForm().privacySensitive()
            .navigationTitle("发送附件")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消", role: .cancel, action: cancel).accessibilityIdentifier("room-chat-cancel-attachment")
                }
                ToolbarItem(placement: .primaryAction) { CallMuteButton(call: call) }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                sendButton(recipients, current: current).phoneFooter()
            }
        }
    }

    private func sendButton(_ recipients: [CallMember], current: Bool) -> some View {
        Button(action: send) {
            if !current || recipients.isEmpty {
                MessageText("发送附件")
            } else {
                if recipients.count == 1 { MessageText("发送到这台设备") }
                else { MessageText("发送到 \(recipients.count) 台设备") }
            }
        }
        .chirpPrimaryAction()
        .disabled(!current || recipients.isEmpty || attachments.isSending || !call.canSendAttachment)
        .accessibilityIdentifier("room-chat-confirm-attachment")
    }
}

struct RoomAttachmentMenu: View {
    let choosePhoto: () -> Void
    let chooseFile: () -> Void

    var body: some View {
        Menu {
            Button("从照片选择", systemImage: "photo.on.rectangle", action: choosePhoto)
                .accessibilityIdentifier("room-chat-choose-photo")
            Button("选择文件", systemImage: "doc", action: chooseFile)
                .accessibilityIdentifier("room-chat-choose-file")
        } label: {
            MessageLabel("添加附件", systemImage: "plus")
                .font(.body.weight(.semibold))
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(width: 44, height: 44)
                .contentShape(.rect)
        }
        .labelStyle(.iconOnly)
        .buttonStyle(ChirpButtonStyle(shape: Circle(), tone: .secondary))
        .accessibilityIdentifier("room-chat-attach")
    }
}

/// PHPicker grants access to the selected image only; no library-wide authorization.
struct RoomPhotoPicker: UIViewControllerRepresentable {
    @Environment(\.dismiss) private var dismiss
    let onSelect: (AttachmentPhotoSource) -> Void

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var configuration = PHPickerConfiguration()
        configuration.filter = .images
        configuration.selectionLimit = 1
        configuration.preferredAssetRepresentationMode = .current
        let picker = PHPickerViewController(configuration: configuration)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ picker: PHPickerViewController, context: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(onSelect: onSelect, dismiss: dismiss) }

    @MainActor final class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let onSelect: (AttachmentPhotoSource) -> Void
        let dismiss: DismissAction
        init(onSelect: @escaping (AttachmentPhotoSource) -> Void, dismiss: DismissAction) {
            self.onSelect = onSelect; self.dismiss = dismiss
        }
        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            defer { dismiss() }
            if let result = results.first { onSelect(AttachmentPhotoSource(provider: result.itemProvider)) }
        }
    }
}
#endif

#if os(iOS)
struct PhoneChatCover: PreferenceKey {
    static let defaultValue = false
    static func reduce(value: inout Bool, nextValue: () -> Bool) { value = nextValue() || value }
}
#endif

struct RoomChatPanel: View {
    @ObservedObject var call: CallController
    @State private var inspected: ChatMessage?
    #if os(iOS)
    let showsTitle: Bool
    let compact: Bool
    @FocusState.Binding var draftFocused: Bool
    #endif

    var body: some View {
        VStack(spacing: 0) {
            #if os(iOS)
            if showsTitle {
                MessageLabel("房间聊天", systemImage: "bubble.left.and.bubble.right")
                    .font(.system(.headline, design: .rounded))
                    .foregroundStyle(ChirpTheme.ink)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 18).frame(minHeight: 48)
                    .accessibilityAddTraits(.isHeader)
                Divider()
            }
            #endif
            RoomChatTranscript(messages: call.chat.messages, localIdentity: call.chat.admission?.entryID, attachments: call.attachments,
                draftIsEmpty: call.chat.draft.isEmpty, unreadCount: call.chat.unreadCount, markRead: call.markChatRead, restore: { id in
                    if let entryID = call.chat.admission?.entryID { call.restoreFailedChat(id, entryID: entryID) }
                }, inspect: { inspected = $0 })
                .equatable()
                .sheet(item: $inspected) { message in
                    if let scope = message.scope { ChatDetails(call: call, message: message, scope: scope).chirpSheet() }
                }
                .onChange(of: call.chat.admission?.entryID) { inspected = nil }
                #if os(iOS)
                .preference(key: PhoneChatCover.self, value: inspected != nil)
                .contentShape(.rect)
                .simultaneousGesture(TapGesture().onEnded { draftFocused = false })
                #endif
            #if os(iOS)
            Divider().overlay(ChirpTheme.separator)
            RoomChatComposer(call: call, compact: compact, draftFocused: $draftFocused)
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(ChirpTheme.surface)
            #endif
        }
        #if os(iOS)
        .background(ChirpTheme.chatCanvas)
        #endif
    }
}

/// Audio activity and composer edits do not invalidate the message list.
struct RoomChatTranscript: View, Equatable {
    let messages: [ChatMessage]
    let localIdentity: String?
    var attachments: RoomAttachmentController? = nil
    var draftIsEmpty = true
    var unreadCount = 0
    var markRead: ((String) -> Void)? = nil
    var restore: ((UUID) -> Void)? = nil
    var inspect: ((ChatMessage) -> Void)? = nil
    #if os(macOS)
    @Environment(\.appearsActive) private var active
    #else
    @Environment(\.scenePhase) private var phase
    @Environment(\.phoneChatVisible) private var visible
    private var active: Bool { visible && phase == .active }
    #endif
    private struct Viewport: Equatable {
        let lastID: String?
        let atEnd: Bool
        var size: CGSize = .zero
    }
    @State private var viewport = Viewport(lastID: nil, atEnd: true)
    private var isNearBottom: Bool { viewport.atEnd }
    private var readID: String? { active && viewport.atEnd ? viewport.lastID : nil }

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.messages == rhs.messages && lhs.localIdentity == rhs.localIdentity && lhs.draftIsEmpty == rhs.draftIsEmpty
            && lhs.unreadCount == rhs.unreadCount
    }

    private func isContinuation(at index: Int) -> Bool {
        guard index > 0 else { return false }
        let previous = messages[index - 1]
        let current = messages[index]
        return current.sender == previous.sender
            && current.identity == previous.identity && current.scope?.author == previous.scope?.author
            && abs(current.time.timeIntervalSince(previous.time)) < 120
    }

    var body: some View {
        ScrollViewReader { proxy in
            transcript(
                scrollToEnd: {
                    if let id = messages.last?.id { proxy.scrollTo(id, anchor: .bottom) }
                },
                jumpToLatest: {
                    if let id = messages.last?.id {
                        proxy.scrollTo(id, anchor: .bottom)
                        Task { @MainActor in
                            if !viewport.atEnd, let last = messages.last?.id {
                                proxy.scrollTo(last, anchor: .bottom)
                            }
                        }
                    }
                }
            )
        }
    }

    private func transcript(scrollToEnd: @escaping () -> Void, jumpToLatest: @escaping () -> Void) -> some View {
        ScrollView {
            LazyVStack(spacing: 0) {
                #if os(iOS)
                if messages.isEmpty {
                    RoomChatEmptyState()
                        .padding(.horizontal, 16)
                }
                #endif
                ForEach(Array(messages.enumerated()), id: \.element.id) { index, message in
                    let continuation = isContinuation(at: index)
                    RoomChatMessageRow(
                        message: message,
                        isOwn: message.sender == localIdentity,
                        attachments: attachments,
                        canRestore: draftIsEmpty,
                        restore: restore.map { restore in { restore(message.messageID) } },
                        isClusterContinuation: continuation,
                        inspect: inspect.map { show in { show(message) } }
                    )
                    .equatable()
                    #if os(iOS)
                    // Keep both gutters inside each scroll target, including a single message.
                    .padding(.horizontal, 16)
                    #endif
                    // Align to the full bottom inset so pixel rounding cannot
                    // leave an automatically followed message just out of range.
                    .padding(.bottom, index == messages.count - 1 ? 18 : 0)
                    #if os(iOS)
                    .padding(.top, index == 0 ? 0 : (continuation ? 5 : 16))
                    #else
                    .padding(.top, continuation ? 5 : 16)
                    #endif
                    .id(message.id)
                }
            }
            #if os(iOS)
            .padding(.top, 18)
            .padding(.bottom, messages.isEmpty ? 18 : 0)
            #else
            .padding(.horizontal, 18)
            #endif
            .scrollTargetLayout()
        }
        #if os(iOS)
        .scrollDismissesKeyboard(.interactively)
        .defaultScrollAnchor(.bottom, for: .initialOffset)
        #else
        .onAppear(perform: scrollToEnd)
        .overlay {
            if messages.isEmpty {
                // The waiting list and a multiline draft can leave just a few
                // lines for the transcript. Never scroll a clipped empty state.
                ViewThatFits(in: .vertical) {
                    RoomChatEmptyState().fixedSize(horizontal: false, vertical: true)
                    Label("聊点什么吧", systemImage: "bubble.left.and.bubble.right")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Color.clear
                }
                .padding(.horizontal, 18)
                .allowsHitTesting(false)
            }
        }
        #endif
        .defaultScrollAnchor(messages.isEmpty ? .center : .top, for: .alignment)
        // A lazy row can stay mounted after it scrolls out of view. Measure the
        // end of the transcript itself, excluding its 18 pt bottom padding.
        .onScrollGeometryChange(for: Viewport.self) { [lastID = messages.last?.id] geometry in
            Viewport(lastID: lastID, atEnd: geometry.visibleRect.height > 0
                     && geometry.contentSize.height - geometry.visibleRect.maxY <= 18, size: geometry.containerSize)
        } action: { previous, current in
            viewport = current
            // Decide whether to follow using the position *before* the new row
            // changed the content height. Preserve the position while reading history.
            let newMessage = previous.lastID != current.lastID
            let followMessage = newMessage && (previous.lastID == nil || previous.atEnd || messages.last?.sender == localIdentity)
            let keepEndOnResize = previous.atEnd && previous.size != current.size
            if !current.atEnd && (followMessage || keepEndOnResize) {
                scrollToEnd()
            }
        }
        .onChange(of: readID) { _, id in
            if let id { markRead?(id) }
        }
        #if os(macOS)
        .modifier(MacChatHistoryFooter(visible: !isNearBottom && !messages.isEmpty,
                                       unreadCount: unreadCount, scrollToEnd: jumpToLatest))
        #else
        .overlay(alignment: .bottom) {
            if !isNearBottom && !messages.isEmpty {
                Button(action: jumpToLatest) {
                    if unreadCount > 0 {
                        MessageLabel("\(unreadCount) 条新消息", systemImage: "arrow.down")
                            .accessibilityHint("回到最新消息").roomActionTarget()
                    } else {
                        Label("回到最新消息", systemImage: "arrow.down").roomActionTarget()
                    }
                }
                .buttonStyle(.glass)
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .accessibilityShowsLargeContentViewer()
                .padding(.bottom, 8)
                .accessibilityIdentifier("room-chat-latest")
            }
        }
        #endif
        .accessibilityIdentifier("room-chat-transcript")
    }
}

#if os(macOS)
/// Reserve a row below the scroll view so the action never covers a message.
private struct MacChatHistoryFooter: ViewModifier {
    let visible: Bool
    let unreadCount: Int
    let scrollToEnd: () -> Void

    func body(content: Content) -> some View {
        VStack(spacing: 0) {
            content
            if visible {
                Button(action: scrollToEnd) {
                    MessageLabel(unreadCount > 0 ? "\(unreadCount) 条新消息" : "回到最新消息", systemImage: "arrow.down")
                        .labelStyle(.titleAndIcon)
                }
                .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: unreadCount > 0 ? .primary : .secondary,
                                              fullSize: true, compact: true))
                .shadow(color: ChirpTheme.shadow.opacity(0.28), radius: 5, y: 1)
                .accessibilityHint("回到最新消息")
                .accessibilityIdentifier("room-chat-latest")
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity)
                .overlay(alignment: .top) { Divider() }
            }
        }
    }
}
#endif

struct RoomChatEmptyState: View {
    var body: some View {
        VStack(spacing: 12) {
            #if os(macOS)
            GullArtwork(pose: .mail)
            #else
            GullArtwork(pose: .music)
            #endif
            MessageText("聊点什么吧")
                #if os(macOS)
                .font(.system(.title3, design: .rounded, weight: .bold))
                #else
                .font(.headline)
                #endif
                .foregroundStyle(ChirpTheme.ink)
            MessageText("这里只显示你本次加入后收到和发出的消息。")
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical, 24)
        .accessibilityIdentifier("room-chat-empty")
    }
}

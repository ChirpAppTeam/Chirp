import CoreTransferable
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

// Read the provider's file during the grant. Never request library-wide access.
extension PreparedAvatar: Transferable {
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { try await AvatarImage.load($0.file) }
    }
}

struct ProfileEditView: View {
    let app: ApplicationSession
    @Environment(\.dismiss) private var dismiss
    @Environment(\.locale) private var locale
    @State private var draft = ProfileDraft()
    @State private var showPhotos = false
    @State private var photo: PhotosPickerItem?
    @State private var showFiles = false
    #if os(macOS)
    @State private var showingAvatarOptions = false
    #endif
    @State private var preparing: Task<Void, Never>?
    @State private var discard = false
    @State private var selectionError: ClientFailure?
    @State private var saveError: ClientFailure?
    @State private var saved = false

    private var name: String? { NicknameInput.value(draft.nickname ?? app.name) }
    private var changed: Bool { draft.hasChanges(currentName: app.name) }
    private var busy: Bool { app.busy || preparing != nil }
    private var canSave: Bool { changed && !busy && name != nil && app.signedIn }

    var body: some View {
        NavigationStack {
            ChirpForm {
                #if os(macOS)
                MacPageHeading(title: "修改头像与昵称", symbol: "person.crop.circle")
                #endif
                Section {
                    picker
                    avatarStatus
                    if let selectionError {
                        FailureText(selectionError).foregroundStyle(ChirpTheme.danger.foreground)
                    }
                    #if os(macOS)
                    Text("请选择小于 5 MB 的 JPEG、PNG 或 HEIC 图片。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    #endif
                } header: {
                    #if os(macOS)
                    Label("房间名片预览", systemImage: "person.text.rectangle")
                    #endif
                } footer: {
                    #if os(iOS)
                    Text("支持小于 5 MB 的 JPEG、PNG 和 HEIC。上传的是居中裁剪的方图，包含圆形预览外的四角。")
                        .foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
                Section {
                    nicknameField
                    #if os(macOS)
                    Text("这台服务器上的成员可以看到你的头像和昵称。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    #endif
                } footer: {
                    #if os(iOS)
                    Text("空间成员可以看到你的头像和昵称。")
                        .foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
                if saved {
                    Section {
                        Label("保存成功", systemImage: "checkmark.circle.fill")
                            .foregroundStyle(ChirpTheme.success.foreground)
                            .onAppear { AccessibilityNotification.Announcement(LocalizedMessage("保存成功").localized(in: locale)).post() }
                    }
                }
            }
            #if os(iOS)
            .navigationTitle("编辑资料")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { closeButton }
                ToolbarItem(placement: .topBarLeading) { PhoneSheetMute().frame(maxWidth: 44) }
                ToolbarItem(placement: .confirmationAction) { saveButton }
            }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                HStack {
                    closeButton
                    saveButton.chirpPrimaryAction()
                }.macSheetFooter()
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 440, idealWidth: 500, minHeight: 460, idealHeight: 560)
        #endif
        .interactiveDismissDisabled(changed || busy)
        .alert("保存失败", isPresented: Binding(get: { saveError != nil }, set: { if !$0 { saveError = nil } }),
               presenting: saveError) { _ in
            Button("好", role: .cancel) {}
        } message: { error in
            let partial = LocalizedMessage("昵称已保存，头像更改仍待保存。").localized(in: locale)
            Text(verbatim: (draft.nicknameSaved ? partial + "\n" : "") + error.localized(in: locale))
        }
        .chirpConfirmation("放弃未保存的更改？", isPresented: $discard) {
            Button("放弃更改", role: .destructive) { dismiss() }
            Button("继续编辑", role: .cancel) {}
        } message: { Text("已经保存的更改会保留。") }
        .photosPicker(isPresented: $showPhotos, selection: $photo, matching: .images, preferredItemEncoding: .current)
        .onChange(of: photo) { _, item in
            guard let item else { return }
            prepare {
                guard let selected = try await item.loadTransferable(type: PreparedAvatar.self) else {
                    throw ClientFailure(.avatarInvalid)
                }
                return selected
            }
        }
        .fileImporter(isPresented: $showFiles, allowedContentTypes: AvatarImage.types) { result in
            switch result {
            case .success(let url): prepare { try await AvatarImage.load(url) }
            case .failure(let error): selectionFailed(error)
            }
        }
        .onDisappear { preparing?.cancel() }
    }

    private var picker: some View {
        Group {
            #if os(macOS)
            Button { showingAvatarOptions = true } label: { profilePreview }
                .buttonStyle(.plain)
                .help("更换头像")
            #else
            Menu { avatarActions } label: { profilePreview }
                .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
                .listRowInsets(EdgeInsets())
                .listRowBackground(Color.clear)
            #endif
        }
        #if os(macOS)
        .containerValue(\.macFormRole, .plain)
        #endif
        .accessibilityLabel("更换头像")
        .accessibilityValue(Text(verbatim: name ?? app.name))
        .accessibilityIdentifier("change-profile-avatar")
        .disabled(busy)
    }

    @ViewBuilder private var avatarActions: some View {
        #if os(macOS)
        let fileTitle: LocalizedStringKey = "从文件选择"
        #else
        let fileTitle: LocalizedStringKey = "选择图片文件"
        #endif
        avatarAction("从照片选择", symbol: "photo") { showPhotos = true }
            .accessibilityIdentifier("choose-avatar-photo")
        avatarAction(fileTitle, symbol: "folder") { showFiles = true }
            .accessibilityIdentifier("choose-avatar-file")
        if app.ownProfile?.avatarRevision != nil && !draft.avatar.removing {
            #if os(macOS)
            Divider().padding(.horizontal, 10)
            #endif
            avatarAction("移除头像", symbol: "trash", role: .destructive) { stage(.remove) }
                .accessibilityIdentifier("remove-profile-avatar")
        }
    }

    private func avatarAction(_ title: LocalizedStringKey, symbol: String, role: ButtonRole? = nil,
                              action: @escaping () -> Void) -> some View {
        Button(title, systemImage: symbol, role: role) {
            #if os(macOS)
            showingAvatarOptions = false
            #endif
            action()
        }
    }

    private var profilePreview: some View {
        #if os(macOS)
        HStack(spacing: 18) { preview; previewLabel }
            .padding(18)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background { TidePanorama(placement: .roomCover) }
            .background(ChirpTheme.sea)
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        #else
        let portrait = preview.padding(3).background(ChirpTheme.surface, in: .circle)
            .shadow(color: ChirpTheme.shadow, radius: 5, y: 2)
        return PhoneProfileHeader(portrait: portrait, identity: previewLabel)
            .phoneProfileCard()
        #endif
    }

    @ViewBuilder private var preview: some View {
        let account = app.device?.bundle.account
        #if os(macOS)
        let side: CGFloat = 78
        #else
        let side: CGFloat = 72
        #endif
        if let image = draft.avatar.preview(saved: account.flatMap { app.avatars.image(for: $0) }) {
            AvatarPhoto(image: image).frame(width: side, height: side)
                .clipShape(.circle)
                #if os(macOS)
                .overlay { Circle().strokeBorder(.white.opacity(0.85), lineWidth: 1.5) }
                #endif
        } else {
            ChirpInitial(name: name ?? app.name, key: account?.hexString ?? app.name, size: side)
                #if os(macOS)
                .padding(3)
                .background(.white.opacity(0.22), in: .circle)
                #endif
        }
    }

    private var previewLabel: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: name ?? app.name)
                .font(.system(.title2, design: .rounded, weight: .bold))
                .lineLimit(2).privacySensitive()
                #if os(macOS)
                .foregroundStyle(.white)
                #else
                .foregroundStyle(ChirpTheme.ink)
                #endif
            #if os(iOS)
            Label("更换头像", systemImage: "photo")
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(ChirpTheme.link)
            #else
            ChirpCoverBadge("更换头像", symbol: "photo")
                .popover(isPresented: $showingAvatarOptions, arrowEdge: .bottom) {
                    VStack(spacing: 1) { avatarActions }
                        .environment(\.locale, locale)
                        .buttonStyle(MacAvatarOptionStyle())
                        .fixedSize(horizontal: true, vertical: false)
                        .padding(5)
                        .onExitCommand { showingAvatarOptions = false }
                }
            #endif
        }
    }

    @ViewBuilder private var avatarStatus: some View {
        if preparing != nil {
            ProgressView("正在处理图片…")
        } else if draft.avatar.changed {
            HStack {
                if draft.avatar.removing { Text("保存后将使用昵称首字") }
                else { Text("已选择新头像") }
                Spacer()
                Button("撤销") { stage(.unchanged) }
                    #if os(macOS)
                    .macAction(.neutral, compact: true)
                    #endif
                    .disabled(app.busy).accessibilityIdentifier("undo-profile-avatar")
            }
        } else if let profile = app.ownProfile, profile.avatarRevision != nil, app.avatars.image(for: profile.id) == nil {
            switch app.avatars.failure(for: profile.id) {
            case .invalid:
                Text("已保存的头像格式无效，请重新选择或移除头像。").foregroundStyle(ChirpTheme.warning.foreground)
            case .retry:
                Text("暂时无法显示已保存的头像，稍后会自动重试。").foregroundStyle(ChirpTheme.warning.foreground)
            case nil:
                ProgressView("正在加载头像…")
            }
        }
    }

    @ViewBuilder private var nicknameField: some View {
        ChirpFormField(label: "昵称", invalid: name == nil) {
            TextField("昵称", text: Binding(get: { draft.nickname ?? app.name }, set: {
                draft.nickname = $0 == app.name ? nil : $0
                saved = false
            }))
            .autocorrectionDisabled()
            #if os(iOS)
            .textInputAutocapitalization(.never)
            #endif
            .privacySensitive()
            .accessibilityIdentifier("nickname-input")
        }
        .disabled(busy)
        if name == nil {
            Text("请输入 1 至 80 个字符的单行昵称。").foregroundStyle(ChirpTheme.danger.foreground)
        }
    }

    private var closeButton: some View {
        Button {
            if changed || preparing != nil { discard = true } else { dismiss() }
        } label: {
            if changed || preparing != nil { Text("取消") } else { Text("关闭") }
        }
        .disabled(app.busy)
        .accessibilityIdentifier("cancel-profile-edits")
    }

    private var saveButton: some View {
        Button {
            guard canSave else { return }
            app.run {
                saved = false
                do {
                    try await draft.save(currentName: app.name, rename: app.updateNickname, changeAvatar: app.updateAvatar)
                    selectionError = nil
                    saved = true
                } catch {
                    saveError = .capture(error)
                }
            }
        } label: {
            #if os(macOS)
            Text(app.busy ? "正在保存…" : "保存")
            #else
            if app.busy { ProgressView().accessibilityLabel("正在保存…") }
            else { Text("保存") }
            #endif
        }
        .disabled(!canSave)
        .accessibilityIdentifier("save-profile")
    }

    private func stage(_ change: ProfileDraft.Avatar) {
        draft.avatar = change
        saved = false
        selectionError = nil
    }

    private func prepare(_ load: @escaping () async throws -> PreparedAvatar) {
        guard !busy else { return }
        selectionError = nil
        preparing = Task {
            defer { preparing = nil; photo = nil }
            do {
                let selected = try await load()
                try Task.checkCancellation()
                stage(.replace(selected))
            } catch { selectionFailed(error) }
        }
    }

    private func selectionFailed(_ error: Error) {
        guard !Task.isCancelled, !(error is CancellationError), (error as? CocoaError)?.code != .userCancelled else { return }
        saved = false
        selectionError = .capture(error, fallback: .avatarInvalid)
    }
}

#if os(macOS)
private struct MacAvatarOptionStyle: ButtonStyle {
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let destructive = configuration.role == .destructive
        let shape = RoundedRectangle(cornerRadius: 9, style: .continuous)
        let highlight = destructive ? ChirpTheme.danger.background : ChirpTheme.hover
        configuration.label
            .labelStyle(.titleAndIcon)
            .labelReservedIconWidth(18).labelIconToTitleSpacing(8)
            .font(.body.weight(.medium))
            .foregroundStyle(destructive ? ChirpTheme.danger.foreground : ChirpTheme.ink)
            .padding(.horizontal, 10)
            .frame(maxWidth: .infinity, minHeight: 28, alignment: .leading)
            .background(hovered || configuration.isPressed ? highlight : .clear, in: shape)
            .contentShape([.interaction, .focusEffect], shape)
            .onHover { hovered = $0 }
    }
}
#endif

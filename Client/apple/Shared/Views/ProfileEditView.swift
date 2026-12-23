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
                    Text("请选择小于 5 MB 的 JPEG、PNG 或 HEIC 图片。上传内容是居中裁剪的方图，包含圆形外的四角。")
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
        Menu {
            Button("从照片选择", systemImage: "photo") { showPhotos = true }
                .accessibilityIdentifier("choose-avatar-photo")
            Button("选择图片文件", systemImage: "folder") { showFiles = true }
                .accessibilityIdentifier("choose-avatar-file")
            if app.ownProfile?.avatarRevision != nil && !draft.avatar.removing {
                Button("移除头像", systemImage: "trash", role: .destructive) { stage(.remove) }
                    .accessibilityIdentifier("remove-profile-avatar")
            }
        } label: {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 18) { preview; previewLabel }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 12) { preview; previewLabel }
            }
            .padding(18)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background { TidePanorama(placement: .roomCover) }
            .background(ChirpTheme.sea)
            .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        }
        .menuStyle(.button).buttonStyle(.plain).menuIndicator(.hidden)
        .accessibilityLabel("更换头像")
        #if os(macOS)
        .help("更换头像")
        .containerValue(\.macFormRole, .plain)
        #else
        .listRowInsets(EdgeInsets())
        .listRowBackground(Color.clear)
        #endif
        .accessibilityValue(Text(verbatim: name ?? app.name))
        .accessibilityIdentifier("change-profile-avatar")
        .disabled(busy)
    }

    @ViewBuilder private var preview: some View {
        let account = app.device?.bundle.account
        if let image = draft.avatar.preview(saved: account.flatMap { app.avatars.image(for: $0) }) {
            Image(decorative: image, scale: 1).resizable().frame(width: 78, height: 78)
                .mask { ZStack { Rectangle().opacity(0.45); Circle() } }
                .overlay { Circle().strokeBorder(.white.opacity(0.85), lineWidth: 1.5) }
                .privacySensitive()
        } else {
            ChirpInitial(name: name ?? app.name, key: account?.hexString ?? app.name, size: 78)
                .padding(3)
                .background(.white.opacity(0.22), in: .circle)
        }
    }

    private var previewLabel: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(verbatim: name ?? app.name)
                .font(.system(.title2, design: .rounded, weight: .bold))
                .foregroundStyle(.white).lineLimit(2).privacySensitive()
            ChirpCoverBadge("更换头像", symbol: "photo")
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
            if app.busy { ProgressView().accessibilityLabel("正在保存…") }
            else { Text("保存") }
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

import ChirpMLS
import SwiftUI
import UniformTypeIdentifiers

private struct BackupDocument: FileDocument {
    static let readableContentTypes = [UTType(exportedAs: "cn.youzifeile.chirp.chirpkey", conformingTo: .data)]
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws {
        guard let b = configuration.file.regularFileContents, b.count <= 4096 else { throw MLSError.invalid }; bytes = b
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: bytes) }
}

struct IdentitySetupView: View {
    enum Mode { case register, recover }
    private enum Field { case name, password, confirmation }

    let app: ApplicationSession
    let api: APIClient
    let mode: Mode
    let close: () -> Void
    @State private var name = ""
    @State private var password = ""
    @State private var repeatPassword = ""
    @State private var exporting = false
    @State private var exportFilename = ""
    @State private var importing = false
    @State private var confirmDiscard = false
    @State private var fileIssue: LocalizedStringKey?
    @State private var needsBackupPassword = false
    @FocusState private var focus: Field?

    private var nickname: String { NicknameInput.value(name) ?? "" }
    private var validName: Bool { !nickname.isEmpty }
    private var validPassword: Bool { (16...1024).contains(password.utf8.count) }
    private var passwordsMatch: Bool { password.utf8.elementsEqual(repeatPassword.utf8) }

    private var helpFont: Font {
        #if os(macOS)
        .callout
        #else
        .footnote
        #endif
    }

    private var stepTitle: LocalizedStringKey {
        if app.draft?.needsNicknameCorrection == true { return "重新填写昵称" }
        if let draft = app.draft {
            if draft.checked { return "提交申请" }
            return draft.backupExported ? "校验恢复文件" : "保存恢复文件"
        }
        return mode == .register ? "注册账号" : "恢复账号"
    }

    private var registrationStep: Int {
        guard let draft = app.draft, !draft.needsNicknameCorrection else { return 0 }
        return draft.checked ? 2 : 1
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            if mode == .register {
                let step = registrationStep
                let steps: [LocalizedStringKey] = ["填写资料", "保存并校验", "提交申请"]
                #if os(iOS)
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 6) {
                        ForEach(steps.indices, id: \.self) { index in
                            Capsule().fill(index <= step ? ChirpTheme.accent : ChirpTheme.separator).frame(height: 5)
                        }
                    }.accessibilityHidden(true)
                    ViewThatFits(in: .horizontal) {
                        HStack {
                            MessageText("第 \(String(step + 1)) 步，共 3 步").fixedSize()
                            Spacer()
                            Text(steps[step]).fixedSize()
                        }
                        VStack(alignment: .leading, spacing: 4) {
                            MessageText("第 \(String(step + 1)) 步，共 3 步")
                            Text(steps[step])
                        }
                    }
                    .font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.accent)
                }.accessibilityElement(children: .combine)
                #else
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) {
                        ForEach(steps.indices, id: \.self) { index in
                            if index != 0 {
                                Rectangle().fill(index <= step ? ChirpTheme.accent : ChirpTheme.separator)
                                    .frame(minWidth: 12, maxWidth: .infinity).frame(height: 1)
                            }
                            Group {
                                if index < step { Image(systemName: "checkmark") }
                                else { Text(verbatim: String(index + 1)).monospacedDigit() }
                            }
                            .foregroundStyle(index <= step ? ChirpTheme.onAccent : ChirpTheme.secondary)
                            .frame(width: 22, height: 22)
                            .background(index <= step ? ChirpTheme.accent : ChirpTheme.disabledBackground, in: .circle)
                            Text(steps[index]).fixedSize()
                                .foregroundStyle(index == step ? ChirpTheme.ink : ChirpTheme.secondary)
                        }
                    }.accessibilityHidden(true)
                    HStack(spacing: 12) {
                        MessageText("第 \(String(step + 1)) 步，共 3 步")
                        Text(steps[step]).foregroundStyle(ChirpTheme.accent)
                    }
                }
                .font(.callout.weight(.semibold))
                .accessibilityElement(children: .ignore)
                .messageAccessibilityLabel("第 \(String(step + 1)) 步，共 3 步")
                .accessibilityValue(Text(steps[step]))
                #endif
            }
            Text(stepTitle)
                .font(.system(.title, design: .rounded, weight: .bold))
                .foregroundStyle(ChirpTheme.ink)
                .accessibilityAddTraits(.isHeader)
            if let draft = app.draft {
                if draft.needsNicknameCorrection {
                    nicknameCorrection(draft)
                } else if draft.checked {
                    submission(draft)
                } else {
                    backup(draft)
                }
            } else {
                credentials
            }
            if let fileIssue {
                Label(fileIssue, systemImage: "exclamationmark.triangle")
                    .foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Button(role: .cancel) {
                if app.draft == nil { close() }
                else { confirmDiscard = true }
            } label: {
                Text("取消").frame(maxWidth: .infinity)
                    #if os(iOS)
                    .frame(minHeight: 44)
                    #endif
            }
            #if os(macOS)
            .macStandardAction()
            #else
            .buttonStyle(.borderless)
            .foregroundStyle(ChirpTheme.link)
            #endif
            .accessibilityIdentifier("cancel-account-setup")
            .chirpConfirmation("退出本次申请？", isPresented: $confirmDiscard) {
                Button("退出本次申请", role: .destructive) {
                    app.draft = nil
                    close()
                }
                Button("取消", role: .cancel) {}
            } message: {
                if app.draft?.staged == true {
                    Text("本机已保留申请。稍后可点“解锁并登录”查询结果或继续提交。")
                } else if app.draft?.backupExported == true {
                    Text("退出后需要重新开始。已导出的恢复文件仍保存在你选择的位置。")
                } else {
                    Text("退出后需要重新开始。")
                }
            }
        }
        .controlSize(.large)
        #if os(macOS)
        .onAppear {
            if app.draft == nil { focus = mode == .register ? .name : .password }
        }
        #endif
        .onChange(of: password) { fileIssue = nil }
        .fileExporter(isPresented: $exporting, document: app.draft?.backup.map(BackupDocument.init),
                      contentType: BackupDocument.readableContentTypes[0],
                      defaultFilename: exportFilename) { [request = app.draft?.device.pendingRequest] result in
            guard mode == .register, app.api === api, let request else { return }
            switch result {
            case .success:
                app.draft?.didExportBackup(for: request)
                fileIssue = nil
            case .failure(let error):
                if (error as? CocoaError)?.code != .userCancelled { app.failure = .capture(error) }
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { [request = app.draft?.device.pendingRequest] result in
            guard app.api === api, app.draft?.device.pendingRequest == request else { return }
            if case .failure(let error) = result, (error as? CocoaError)?.code == .userCancelled { return }
            fileIssue = nil
            app.run {
                let file: Data
                do { file = try RecoveryFile.read(result.get()) }
                catch {
                    fileIssue = "无法读取文件，请选择保存的 .chirpkey 文件。"
                    return
                }
                let verified: Enrollment
                do {
                    switch mode {
                    case .register:
                        guard var draft = app.draft, draft.backupExported, !draft.checked else { return }
                        try await draft.readBack(api.native, file: file, password: Data(password.utf8))
                        verified = draft
                    case .recover:
                        guard app.draft == nil else { return }
                        verified = try await Enrollment.recover(api.native, file: file, password: Data(password.utf8))
                    }
                } catch {
                    try Task.checkCancellation()
                    if error as? ClientFailure == ClientFailure(.identityChanged) {
                        fileIssue = "文件与本次申请不符。请选择刚保存的恢复文件。"
                    } else {
                        fileIssue = "无法校验恢复文件。请检查文件、恢复密码和所连接的服务器。"
                    }
                    return
                }
                try Task.checkCancellation()
                guard app.api === api, app.draft?.device.pendingRequest == request else { return }
                app.draft = verified
                password = ""
                repeatPassword = ""
            }
        }
    }

    @ViewBuilder private var credentials: some View {
        if mode == .register {
            Text("请为新账号设置恢复密码。Chirp 会用它创建新的恢复文件。")
                #if os(iOS)
                .font(.callout)
                #endif
                .foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
            nicknameField(correcting: false)
        } else {
            Text("输入备份时设置的密码，再选择保存的 .chirpkey 文件。")
                .foregroundStyle(ChirpTheme.secondary)
        }
        passwordField
        if mode == .register {
            VStack(alignment: .leading, spacing: 6) {
                Text("再次输入恢复密码").font(.subheadline.weight(.medium))
                SecureField("再次输入恢复密码", text: $repeatPassword, prompt: Text("请再输入一次").foregroundColor(ChirpTheme.muted))
                    .focused($focus, equals: .confirmation)
                    .submitLabel(.done)
                    .onSubmit { focus = nil }
                    .textContentType(.newPassword)
                    #if os(iOS)
                    .keyboardType(.asciiCapable)
                    .textInputAutocapitalization(.never)
                    #endif
                    .autocorrectionDisabled()
                    .accessibilityLabel("再次输入恢复密码")
                    .accessibilityIdentifier("recovery-confirm-password")
                    .chirpInput(isFocused: focus == .confirmation, invalid: !repeatPassword.isEmpty && !passwordsMatch) { focus = .confirmation }
                if !repeatPassword.isEmpty && !passwordsMatch {
                    Text("两次输入的密码不一致。").font(helpFont).foregroundStyle(ChirpTheme.danger.foreground)
                }
            }
            Button(action: register) {
                Text("创建恢复文件").frame(maxWidth: .infinity)
            }
            .chirpPrimaryAction()
            .accessibilityIdentifier("generate-backup")
            .disabled(!validName || !validPassword || !passwordsMatch)
        } else {
            Button { importing = true } label: {
                Label("选择恢复文件", systemImage: "folder").frame(maxWidth: .infinity)
            }
            .chirpPrimaryAction()
            .accessibilityIdentifier("import-recovery-file")
            .disabled(!validPassword)
        }
    }

    private func nicknameField(correcting: Bool) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("昵称").font(.subheadline.weight(.medium))
            TextField("昵称", text: $name, prompt: Text("其他成员看到的名字").foregroundColor(ChirpTheme.muted))
                .focused($focus, equals: .name)
                .submitLabel(correcting ? .done : .next)
                .onSubmit { focus = correcting ? nil : .password }
                .accessibilityLabel("昵称")
                .accessibilityIdentifier("register-name")
                .chirpInput(isFocused: focus == .name, invalid: !name.isEmpty && !validName) { focus = .name }
            if !name.isEmpty && !validName {
                Text("请输入 1 至 80 个字符的单行昵称。").font(helpFont).foregroundStyle(ChirpTheme.danger.foreground)
            }
            #if os(macOS)
            Text("这台服务器上的其他成员可以看到你的昵称。")
                .font(helpFont).foregroundStyle(ChirpTheme.secondary)
            #endif
        }
    }

    @ViewBuilder private func nicknameCorrection(_ draft: Enrollment) -> some View {
        Text("恢复文件已校验，无需重新创建。")
            .foregroundStyle(ChirpTheme.secondary)
        nicknameField(correcting: true)
            .onAppear {
                name = draft.name ?? ""
                focus = .name
            }
        Button {
            do {
                try app.draft?.correctNickname(name)
                focus = nil
                app.failure = nil
            } catch { app.failure = .capture(error) }
        } label: {
            Text("确认昵称").frame(maxWidth: .infinity)
        }
        .chirpPrimaryAction()
        .accessibilityIdentifier("confirm-registration-name")
        .disabled(!validName || nickname == draft.name)
    }

    private var passwordField: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("恢复密码").font(.subheadline.weight(.medium))
            let creating = mode == .register && !needsBackupPassword
            let prompt: LocalizedStringKey = mode == .recover ? "输入备份时设置的密码"
                : (creating ? "设置一段长密码" : "输入本次注册设置的恢复密码")
            SecureField("恢复密码", text: $password, prompt: Text(prompt).foregroundColor(ChirpTheme.muted))
                .focused($focus, equals: .password)
                .submitLabel(creating ? .next : .done)
                .onSubmit { focus = creating ? .confirmation : nil }
                .textContentType(creating ? .newPassword : .password)
                #if os(iOS)
                .keyboardType(.asciiCapable)
                .textInputAutocapitalization(.never)
                #endif
                .autocorrectionDisabled()
                .accessibilityLabel("恢复密码")
                .accessibilityIdentifier("recovery-password")
                .chirpInput(isFocused: focus == .password, invalid: !password.isEmpty && !validPassword) { focus = .password }
            if password.utf8.count > 1024 {
                Text("密码过长，请缩短至 1024 字节以内。").font(helpFont).foregroundStyle(ChirpTheme.danger.foreground)
            } else if creating && password.isEmpty {
                Text("至少 16 字节，例如 16 个英文字母或 6 个常用汉字。建议使用更长的独立密码。")
                    .font(helpFont).foregroundStyle(ChirpTheme.secondary)
            } else if !password.isEmpty && !validPassword {
                Text("密码太短。至少需要 16 字节，例如 16 个英文字母或 6 个常用汉字。")
                    .font(helpFont).foregroundStyle(ChirpTheme.danger.foreground)
            }
        }
    }

    private func register() {
        guard validName, validPassword, passwordsMatch else { return }
        focus = nil
        app.run {
            let draft = try await Enrollment.register(api.native, name: nickname, password: Data(password.utf8))
            try Task.checkCancellation()
            app.draft = draft
            repeatPassword = ""
        }
    }

    private func backup(_ draft: Enrollment) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            if draft.backupExported {
                Label("恢复文件已导出", systemImage: "checkmark.circle.fill").foregroundStyle(ChirpTheme.success.foreground)
                Text("重新打开刚保存的 .chirpkey 文件。校验通过后，才能提交申请。")
                if needsBackupPassword { passwordField }
                verifyButton.chirpPrimaryAction()
                #if os(iOS)
                exportButton.phoneAction(expand: true)
                #else
                exportButton.chirpBorderedButtons()
                #endif
            } else {
                Text("请将新生成的恢复文件保存到安全位置，和恢复密码分开保管。")
                exportButton.chirpPrimaryAction()
            }
        }
        .onAppear { if password.isEmpty { needsBackupPassword = true } }
    }

    private var exportButton: some View {
        Button {
            exportFilename = RecoveryFile.filename(nickname: app.draft?.name ?? nickname)
            exporting = true
        } label: {
            Label("导出恢复文件", systemImage: "square.and.arrow.up").frame(maxWidth: .infinity)
        }
        .accessibilityIdentifier("export-recovery-file")
    }

    private var verifyButton: some View {
        Button { importing = true } label: {
            Label("选择并校验已保存的文件", systemImage: "checkmark.seal").frame(maxWidth: .infinity)
        }
        .accessibilityIdentifier("read-recovery-file")
        .disabled(!validPassword)
    }

    @ViewBuilder private func submission(_ draft: Enrollment) -> some View {
        Label("恢复文件已校验", systemImage: "checkmark.shield.fill")
            .font(.headline).foregroundStyle(ChirpTheme.success.foreground)
        if let name = draft.name {
            HStack(alignment: .firstTextBaseline, spacing: 10) {
                Text("昵称")
                    .foregroundStyle(ChirpTheme.secondary)
                    .fixedSize()
                Text(verbatim: name)
                    .fontWeight(.medium)
                    .foregroundStyle(ChirpTheme.ink)
                    .fixedSize(horizontal: false, vertical: true)
                    .privacySensitive()
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("registration-name-summary")
        }
        if draft.awaitingReceipt {
            Text("申请结果尚未确认。可以原样重试，或退出后点“解锁并登录”查询。")
                .foregroundStyle(ChirpTheme.secondary)
        } else {
            Text("提交后，请联系管理员核对申请编号和设备指纹。").foregroundStyle(ChirpTheme.secondary)
        }
        let replacing = app.replacingFingerprint
        if let replacing { PendingIdentityWarning(fingerprint: replacing) }
        let title: LocalizedStringKey = replacing == nil ? "提交审批申请" : "替换暂存身份并提交申请"
        Button {
            app.run {
                // A confirmed rejection clears the draft too. A pending
                // identity or an unknown result still needs a decision.
                defer { if app.draft == nil { close() } }
                try await app.submit(replacing: replacing)
            }
        } label: {
            Text(title).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity)
        }
        .accessibilityIdentifier("submit-application")
        .chirpPrimaryAction(destructive: replacing != nil)
    }
}

struct PendingIdentityWarning: View {
    let fingerprint: Data
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label("本账号已有暂存身份。继续会覆盖下列指纹对应的本机密钥，服务器登记不会自动撤销。要保留它，请取消并先登录。",
                  systemImage: "exclamationmark.triangle.fill")
                .fixedSize(horizontal: false, vertical: true)
            #if os(macOS)
            MacReferenceValue(title: "完整指纹", value: fingerprint.hexString)
            #else
            PhoneReferenceValue(title: "完整指纹", value: fingerprint.hexString)
            #endif
        }
        .padding(16)
        .chirpNotice(ChirpTheme.danger, radius: 16)
    }
}

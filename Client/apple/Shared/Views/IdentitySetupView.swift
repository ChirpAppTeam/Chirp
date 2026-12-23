import ChirpMLS
import SwiftUI
import UniformTypeIdentifiers

struct IdentitySetupView: View {
    enum Mode { case register, recover }
    private enum Field { case name, password }

    let app: ApplicationSession
    let api: APIClient
    let mode: Mode
    let checkProgress: () -> Void
    let close: () -> Void
    @State private var name = ""
    @State private var password = ""
    @State private var keyFolder: URL?
    @State private var passwordFolder: URL?
    @State private var choosingPassword = false
    @State private var useSameFolder = false
    @State private var importing = false
    @State private var confirmDiscard = false
    @State private var fileIssue: LocalizedStringKey?
    @FocusState private var focus: Field?

    private var nickname: String { NicknameInput.value(name) ?? "" }
    private var validName: Bool { !nickname.isEmpty }
    private var validPassword: Bool { (16...1024).contains(password.utf8.count) }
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
            return "保存离线备份"
        }
        return mode == .register ? (keyFolder == nil ? "注册新账号" : "保存离线备份") : "恢复账号"
    }

    private var registrationStep: Int {
        guard let draft = app.draft, !draft.needsNicknameCorrection else { return keyFolder == nil ? 0 : 1 }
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
                                Rectangle().fill(index <= step ? ChirpTheme.success.border : ChirpTheme.separator)
                                    .frame(minWidth: 12, maxWidth: .infinity).frame(height: 1)
                            }
                            Group {
                                if index < step { Image(systemName: "checkmark") }
                                else { Text(verbatim: String(index + 1)).monospacedDigit() }
                            }
                            .foregroundStyle(index <= step ? ChirpTheme.teal.ink : ChirpTheme.secondary)
                            .frame(width: 22, height: 22)
                            .background(index <= step ? ChirpTheme.teal.fill : ChirpTheme.disabledBackground, in: .circle)
                            .overlay {
                                if index == step { Circle().strokeBorder(ChirpTheme.success.border) }
                            }
                            Text(steps[index]).fixedSize()
                                .foregroundStyle(index == step ? ChirpTheme.ink : ChirpTheme.secondary)
                        }
                    }.accessibilityHidden(true)
                    HStack(spacing: 12) {
                        MessageText("第 \(String(step + 1)) 步，共 3 步")
                        Text(steps[step]).foregroundStyle(ChirpTheme.teal.ink)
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
                    #if os(macOS)
                    cancel.frame(maxWidth: .infinity, alignment: .trailing)
                    #endif
                }
            } else if mode == .register, let keyFolder {
                backup(keyFolder)
            } else {
                credentials
            }
            if let fileIssue {
                Label(fileIssue, systemImage: "exclamationmark.triangle")
                    .foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            #if os(iOS)
            cancel
            #endif
        }
        .chirpConfirmation("退出本次申请？", isPresented: $confirmDiscard) {
            Button("退出本次申请", role: .destructive) {
                app.draft = nil
                close()
            }
            Button("取消", role: .cancel) {}
        } message: {
            if app.draft?.staged == true {
                Text("本机已保留申请。稍后可点“查看进度”查询结果或继续提交。")
            } else if app.draft?.saved != nil {
                Text("退出后需要重新开始。已保存的两份文件不会被删除，重新注册会生成另一个账号。")
            } else {
                Text("退出后需要重新开始。")
            }
        }
        .controlSize(.large)
        #if os(macOS)
        .onAppear {
            if app.draft == nil { focus = mode == .register ? .name : .password }
        }
        #endif
        .onChange(of: password) { fileIssue = nil }
        .fileImporter(isPresented: $importing, allowedContentTypes: mode == .register ? [.folder] : [.data]) { result in
            guard app.api === api, app.draft == nil else { return }
            fileIssue = nil
            do {
                let url = try result.get()
                if mode == .register {
                    if choosingPassword { passwordFolder = url }
                    else { keyFolder = url; passwordFolder = nil }
                } else { recover(url) }
            } catch {
                if (error as? CocoaError)?.code != .userCancelled { app.failure = .capture(error) }
            }
        }
        .chirpConfirmation("将两份文件保存在同一位置？", isPresented: $useSameFolder) {
            Button("暂时保存在一起") {
                if let keyFolder { save(key: keyFolder, secret: keyFolder, confirmedSameFolder: true) }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("拿到两份文件的人可以申请恢复你的账号。保存后请立即将它们分开保管，并检查同步盘上的副本。")
        }
    }

    private var cancel: some View {
        Button(role: .cancel) {
            if keyFolder != nil && app.draft == nil { keyFolder = nil; passwordFolder = nil }
            else if app.draft == nil { close() }
            else { confirmDiscard = true }
        } label: {
            #if os(macOS)
            if keyFolder != nil && app.draft == nil { Label("返回", systemImage: "chevron.backward") }
            else { Text("取消") }
            #else
            Text(keyFolder != nil && app.draft == nil ? "返回" : "取消")
                .frame(maxWidth: .infinity, minHeight: 44)
            #endif
        }
        #if os(macOS)
        .macStandardAction()
        #else
        .buttonStyle(.borderless)
        .foregroundStyle(ChirpTheme.link)
        #endif
        .accessibilityIdentifier("cancel-account-setup")
    }

    @ViewBuilder private func stepActions<Primary: View>(destructive: Bool = false, sameFolder: Bool = false,
                                                        @ViewBuilder primary: () -> Primary) -> some View {
        #if os(macOS)
        let tone: ChirpButtonStyle<RoundedRectangle>.Tone = if destructive { .quietDanger }
            else if sameFolder { .neutral }
            else { mode == .recover ? .violet : .teal }
        MacLoginActions {
            cancel
            primary().macAction(tone)
        }
        .padding(.top, 4)
        #else
        primary().chirpPrimaryAction(destructive: destructive)
        #endif
    }

    @ViewBuilder private var credentials: some View {
        if mode == .register {
            Text("先取一个朋友能认出的昵称。Chirp 会在本机生成恢复文件和 20 位随机恢复密码。")
                .foregroundStyle(ChirpTheme.secondary)
            nicknameField(correcting: false)
            stepActions {
                Button {
                    focus = nil
                    choosingPassword = false
                    importing = true
                } label: {
                    Label("选择恢复文件的保存位置", systemImage: "folder").frame(maxWidth: .infinity)
                }
                .accessibilityIdentifier("choose-backup-folder")
                .disabled(!validName)
            }
            #if os(iOS)
            Label("在“文件”中点“浏览”，进入要保存的文件夹，再点“打开”。“最近项目”不能用作保存位置。",
                  systemImage: "folder.badge.questionmark")
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
            #endif
        } else {
            Text("原设备还能登录时，建议先用它授权本机。否则，请输入原站点的恢复密码，选择配套的 .chirpkey 文件。")
                .foregroundStyle(ChirpTheme.secondary)
            passwordField
            stepActions {
                Button { importing = true } label: {
                    Label("选择恢复文件", systemImage: "folder").frame(maxWidth: .infinity)
                }
                .accessibilityIdentifier("import-recovery-file")
                .disabled(!validPassword)
            }
        }
    }

    private func recover(_ url: URL) {
        let pass = Data(password.utf8)
        password = ""
        app.run {
            let file: Data
            do { file = try RecoveryFile.read(url) }
            catch {
                fileIssue = "无法读取文件，请选择保存的 .chirpkey 文件。"
                return
            }
            do {
                let draft = try await Enrollment.recover(api.native, file: file, password: pass)
                try Task.checkCancellation()
                guard app.api === api, app.draft == nil else { return }
                app.draft = draft
            } catch {
                try Task.checkCancellation()
                fileIssue = "无法校验恢复文件。请检查文件、恢复密码和所连接的服务器。"
            }
        }
    }

    private func nicknameField(correcting: Bool) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("昵称").font(.subheadline.weight(.medium))
            TextField("昵称", text: $name, prompt: Text("其他成员看到的名字").foregroundColor(ChirpTheme.muted))
                .focused($focus, equals: .name)
                .submitLabel(.done)
                .onSubmit { focus = nil }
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
        stepActions {
            Button {
                do {
                    try app.draft?.correctNickname(name)
                    focus = nil
                    app.failure = nil
                } catch { app.failure = .capture(error) }
            } label: {
                #if os(macOS)
                Label("确认昵称", systemImage: "checkmark")
                #else
                Text("确认昵称").frame(maxWidth: .infinity)
                #endif
            }
            .accessibilityIdentifier("confirm-registration-name")
            .disabled(!validName || nickname == draft.name)
        }
    }

    private var passwordField: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("恢复密码").font(.subheadline.weight(.medium))
            SecureField("恢复密码", text: $password, prompt: Text("输入配套 .txt 文件中的恢复密码").foregroundColor(ChirpTheme.muted))
                .focused($focus, equals: .password)
                .submitLabel(.done)
                .onSubmit { focus = nil }
                .textContentType(.password)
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
            } else if !password.isEmpty && !validPassword {
                Text("密码太短。至少需要 16 字节，例如 16 个英文字母或 6 个常用汉字。")
                    .font(helpFont).foregroundStyle(ChirpTheme.danger.foreground)
            }
        }
    }

    private var needsPasswordFolder: Bool {
        passwordFolder == nil || passwordFolder?.standardizedFileURL == keyFolder?.standardizedFileURL
    }

    private func backup(_ folder: URL) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(verbatim: nickname).font(.headline).privacySensitive()
            backupFiles(key: folder.lastPathComponent, password: passwordFolder?.lastPathComponent, choosing: true)
            Label("请选择两个能分开保管的位置。文件名包含昵称，留意云盘同步。不要把文件或密码交给管理员。", systemImage: "exclamationmark.triangle")
                .fixedSize(horizontal: false, vertical: true)
                #if os(macOS)
                .frame(maxWidth: .infinity, alignment: .leading)
                #endif
                .padding(12).chirpNotice(ChirpTheme.warning)
            #if os(iOS)
            choosePasswordFolder
            #endif
            stepActions(sameFolder: needsPasswordFolder) {
                Button {
                    if let passwordFolder, passwordFolder.standardizedFileURL != folder.standardizedFileURL {
                        save(key: folder, secret: passwordFolder)
                    } else { useSameFolder = true }
                } label: {
                    #if os(macOS)
                    if needsPasswordFolder {
                        Label("暂存到同一文件夹", systemImage: "folder")
                    } else {
                        Label("生成并校验离线备份", systemImage: "checkmark.shield")
                    }
                    #else
                    Label(passwordFolder == nil ? "暂存到同一文件夹" : "生成并校验离线备份", systemImage: "checkmark.shield")
                        .frame(maxWidth: .infinity)
                    #endif
                }
                .accessibilityIdentifier("generate-backup")
            }
        }
    }

    private var choosePasswordFolder: some View {
        let title: LocalizedStringKey = passwordFolder == nil ? "选择密码文件的保存位置" : "更改密码文件的保存位置"
        return Button {
            choosingPassword = true
            importing = true
        } label: {
            #if os(macOS)
            Label(passwordFolder == nil ? "选择位置…" : "更改位置…", systemImage: "folder")
            #else
            Label(title, systemImage: "folder.badge.plus").frame(maxWidth: .infinity)
            #endif
        }
        #if os(macOS)
        .macAction(needsPasswordFolder ? .teal : .neutral, compact: true)
        .accessibilityLabel(title).help(title)
        #else
        .chirpBorderedButtons()
        #endif
        .accessibilityIdentifier("choose-password-folder")
    }

    @ViewBuilder private func backupFiles(key: String, password: String?, choosing: Bool = false) -> some View {
        #if os(macOS)
        VStack(spacing: 0) {
            backupItem("恢复文件（.chirpkey）", location: key)
            Divider().padding(.horizontal, 12)
            backupItem("明文恢复密码（.txt）", location: password, secret: true, choosing: choosing)
        }
        .macPanel()
        #else
        backupItem("恢复文件（.chirpkey）", location: key)
        backupItem("明文恢复密码（.txt）", location: password, secret: true)
        #endif
    }

    private func backupItem(_ title: LocalizedStringKey, location: String?, secret: Bool = false,
                            choosing: Bool = false) -> some View {
        HStack(spacing: 12) {
            #if os(macOS)
            MacSettingsArt(pose: secret ? .journal : .key,
                           tint: secret ? ChirpTheme.sand.fill : ChirpTheme.violet.fill, size: 40)
            #else
            Image(systemName: secret ? "doc.text" : "key.fill")
                .font(.body.weight(.medium))
                .foregroundStyle(location == nil ? ChirpTheme.secondary : ChirpTheme.accent)
                .frame(width: 34, height: 34)
                .background(location == nil ? ChirpTheme.surfaceSubtle : ChirpTheme.accentSubtle,
                            in: .rect(cornerRadius: 10, style: .continuous))
                .accessibilityHidden(true)
            #endif
            VStack(alignment: .leading, spacing: 3) {
                Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(ChirpTheme.ink)
                if let location {
                    Text(verbatim: location).font(helpFont).foregroundStyle(ChirpTheme.secondary).privacySensitive()
                } else { Text("未选择").font(helpFont).foregroundStyle(ChirpTheme.muted) }
            }
            Spacer(minLength: 0)
            #if os(macOS)
            if choosing { choosePasswordFolder.fixedSize() }
            #endif
        }
        .padding(12)
        #if os(iOS)
        .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 12, style: .continuous))
        #endif
    }

    private func save(key: URL, secret: URL, confirmedSameFolder: Bool = false) {
        app.run {
            let draft: Enrollment
            do {
                draft = try await RecoveryFile.register(api.native, name: nickname, keyFolder: key, passwordFolder: secret,
                                                        confirmedSameFolder: confirmedSameFolder)
            } catch RecoveryFile.LocationError.sameFolder {
                try Task.checkCancellation()
                if app.api === api && app.draft == nil { useSameFolder = true }
                return
            }
            try Task.checkCancellation()
            guard app.api === api, app.draft == nil else { return }
            app.draft = draft
            keyFolder = nil
            passwordFolder = nil
        }
    }

    @ViewBuilder private func submission(_ draft: Enrollment) -> some View {
        if let saved = draft.saved {
            Label("两份文件已保存并校验", systemImage: "checkmark.shield.fill")
                .font(.headline).foregroundStyle(ChirpTheme.success.foreground)
            backupFiles(key: saved.keyFolder + " / " + saved.key, password: saved.passwordFolder + " / " + saved.password)
            Text("请分开保管两份文件。登录后无法重新导出原备份。")
                #if os(macOS)
                .frame(maxWidth: .infinity, alignment: .leading)
                #endif
                .padding(12).chirpNotice(ChirpTheme.warning)
        } else {
            Label("恢复文件已校验", systemImage: "checkmark.shield.fill")
                .font(.headline).foregroundStyle(ChirpTheme.success.foreground)
        }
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
            Text("申请结果尚未确认。请查询原申请，只有服务器确认未收到时才需要补交。")
                .foregroundStyle(ChirpTheme.secondary)
        } else {
            Text("提交后，请联系管理员核对申请编号和设备指纹。").foregroundStyle(ChirpTheme.secondary)
        }
        let replacing = app.replacingFingerprint
        if let replacing { PendingIdentityWarning(fingerprint: replacing) }
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            let remaining = draft.reminder()
            let action: LocalizedMessage = if draft.awaitingReceipt { "查看进度" }
                else if draft.staged { "补交申请" }
                else if replacing != nil { "替换暂存身份并提交申请" }
                else if draft.name == nil { "提交恢复申请" }
                else { "提交注册申请" }
            let countdown: LocalizedMessage = "提交注册申请（\(remaining) 秒）"
            let waiting = !draft.staged && remaining > 0
            stepActions(destructive: replacing != nil) {
                Button {
                    if draft.awaitingReceipt { checkProgress(); return }
                    app.run {
                        defer { if app.draft == nil { close() } }
                        try await app.submit(replacing: replacing)
                    }
                } label: {
                    #if os(macOS)
                    let ready = MessageLabel(action, systemImage: draft.awaitingReceipt ? "doc.text.magnifyingglass" : "paperplane")
                    let timer = MessageLabel(countdown, systemImage: "clock")
                    ZStack {
                        // Measure both labels so the buttons stay put when the timer expires.
                        if draft.saved != nil && !draft.staged {
                            (waiting ? ready : timer).hidden()
                        }
                        waiting ? timer : ready
                    }
                    .monospacedDigit()
                    #else
                    MessageText(waiting ? countdown : action).fixedSize(horizontal: false, vertical: true).frame(maxWidth: .infinity)
                    #endif
                }
                .accessibilityIdentifier("submit-application")
                .disabled(remaining > 0)
            }
        }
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

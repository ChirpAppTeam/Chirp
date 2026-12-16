import ChirpMLS
import SwiftUI
import UniformTypeIdentifiers
#if os(macOS)
import AppKit
#endif
#if os(iOS)
import PhotosUI

/// Inspect the picker’s temporary file in place, with the same byte and pixel
/// limits as Files. Only the decoded string outlives the transfer.
private struct ScannedPhoto: Transferable {
    let code: String

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { file in
            ScannedPhoto(code: try DevicePairingImages.request(fromImage: file.file))
        }
    }
}

private struct CodeActionLabel: View {
    let title: LocalizedStringKey
    let systemImage: String

    var body: some View {
        Label(title, systemImage: systemImage)
            .font(.subheadline.weight(.semibold))
            .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 12).padding(.vertical, 10)
            .frame(maxWidth: .infinity, minHeight: 46)
            .contentShape(.rect)
    }
}
#endif

struct CodeInput: View {
    enum Purpose { case server, verification }

    let purpose: Purpose
    var requestCamera: Binding<Bool> = .constant(false)
    let use: (String) -> Void
    @State private var camera = false
    @State private var scannedCode: String?
    @State private var image = false
    @State private var importAfterCamera = false
    #if os(iOS)
    @State private var showingPhotos = false
    @State private var photo: PhotosPickerItem?
    @State private var showingManualEntry = false
    #endif
    @State private var failure: LocalizedStringKey?

    var body: some View {
        VStack(spacing: 10) {
            #if os(iOS)
            Button { failure = nil; camera = true } label: {
                Label("扫描二维码", systemImage: "qrcode.viewfinder")
            }
            .chirpPrimaryAction()
            .accessibilityIdentifier("scan-code")
            PhoneGridLayout { otherSources }
            if photo != nil { ProgressView("正在读取二维码…") }
            #else
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { sources }
                VStack(spacing: 10) { sources }
            }
            #endif
        }
        #if os(iOS)
        .disabled(photo != nil)
        .onChange(of: requestCamera.wrappedValue, initial: true) { _, requested in
            guard requested else { return }
            requestCamera.wrappedValue = false
            failure = nil
            camera = true
        }
        #endif
        .labelStyle(.titleAndIcon)
        .frame(maxWidth: purpose == .verification ? 460 : .infinity)
        #if os(iOS)
        .chirpBorderedButtons()
        #endif
        .controlSize(.large)
        .sheet(isPresented: $camera, onDismiss: {
            // A scan can open the verification sheet. Finish dismissing the camera first.
            if importAfterCamera {
                importAfterCamera = false
                scannedCode = nil
                #if os(iOS)
                showingPhotos = true
                #else
                image = true
                #endif
                return
            }
            if let scannedCode {
                self.scannedCode = nil
                accept(scannedCode)
            }
        }) {
            DevicePairingCameraView(onCode: scanned, choosePhoto: {
                importAfterCamera = true
                camera = false
            }).chirpSheet()
        }
        .fileImporter(isPresented: $image, allowedContentTypes: [.image]) { result in
            if case .failure(let error) = result, (error as? CocoaError)?.code == .userCancelled { return }
            do { accept(try DevicePairingImages.request(fromImage: result.get())) }
            catch { showFailure(error) }
        }
        if let failure {
            Label(failure, systemImage: "exclamationmark.triangle").foregroundStyle(ChirpTheme.danger.foreground)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    #if os(iOS)
    @ViewBuilder private var otherSources: some View {
        Menu {
            Button("从照片选择", systemImage: "photo.on.rectangle") { failure = nil; showingPhotos = true }
            Button("选择文件", systemImage: "folder") { failure = nil; image = true }
        } label: {
            CodeActionLabel(title: "导入二维码图片", systemImage: "photo")
        }
        .buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 15), tone: .neutral))
        .accessibilityIdentifier("import-code")
        .photosPicker(isPresented: $showingPhotos, selection: $photo, matching: .images, preferredItemEncoding: .current)
        .task(id: photo) {
            guard let photo else { return }
            defer { if self.photo == photo { self.photo = nil } }
            do {
                guard let result = try await photo.loadTransferable(type: ScannedPhoto.self) else {
                    throw DevicePairingError.noQRCode
                }
                guard !Task.isCancelled else { return }
                accept(result.code)
            } catch {
                guard !Task.isCancelled else { return }
                showFailure(error)
            }
        }
        if purpose == .server {
            Button {
                failure = nil
                showingManualEntry = true
            } label: {
                CodeActionLabel(title: "输入连接码", systemImage: "keyboard")
            }
            .buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 15), tone: .neutral))
            .accessibilityLabel("手动输入服务器连接码")
            .accessibilityIdentifier("manual-invite")
            .sheet(isPresented: $showingManualEntry) {
                ManualInviteSheet(use: accept)
            }
        }
    }
    #else
    @ViewBuilder private var sources: some View {
        Button { failure = nil; camera = true } label: {
            Label("扫描二维码", systemImage: "qrcode.viewfinder").frame(maxWidth: .infinity, minHeight: 24)
        }
        .macAction(purpose == .verification ? .primary : .neutral)
        .accessibilityIdentifier("scan-code")
        Button { failure = nil; image = true } label: {
            Label("导入二维码图片", systemImage: "photo").frame(maxWidth: .infinity, minHeight: 24)
        }
        .macStandardAction()
        .accessibilityIdentifier("import-code")
    }
    #endif

    private func scanned(_ code: String) {
        scannedCode = code
        camera = false
    }

    private func showFailure(_ error: Error) {
        if case DevicePairingError.imageTooLarge = error {
            failure = "二维码图片过大，请选择不超过 8 MB、4096 × 4096 像素的图片。"
        } else {
            failure = "请选择包含一个 Chirp 二维码的图片"
        }
    }

    private func accept(_ code: String) {
        failure = nil
        use(code)
    }
}

private struct ServerInviteField: View {
    @Binding var text: String
    let invalid: Bool
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 4) {
            TextField("服务器连接码", text: $text, prompt: Text(verbatim: "chirp://connect…").foregroundColor(ChirpTheme.muted))
                .autocorrectionDisabled()
                #if os(macOS)
                .font(.system(.body, design: .monospaced)).frame(minHeight: 24)
                #else
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                #endif
                .focused($focused)
                .submitLabel(.done)
                .privacySensitive()
                .accessibilityLabel("服务器连接码")
                .accessibilityIdentifier("server-invite")
            if !text.isEmpty {
                Button {
                    text = ""
                    focused = true
                } label: {
                    Label("清除连接码", systemImage: "xmark.circle.fill")
                        #if os(macOS)
                        .frame(width: 32, height: 32).contentShape(.rect)
                        #else
                        .frame(width: 44, height: 44).contentShape(.rect)
                        #endif
                }
                .help("清除连接码")
                .accessibilityIdentifier("clear-invite")
                .labelStyle(.iconOnly).buttonStyle(.plain)
                .chirpPlainHover()
                .foregroundStyle(ChirpTheme.secondary)
                .padding(.vertical, -9).padding(.trailing, -10)
            }
        }
        .chirpInput(isFocused: focused, invalid: invalid) { focused = true }
        .controlSize(.large)
        .onAppear { if text.isEmpty { focused = true } }
    }
}

private struct InvalidInviteNotice: View {
    var body: some View {
        Label("连接码无效。请向管理员索取完整连接码。", systemImage: "exclamationmark.triangle")
            #if os(macOS)
            .font(.callout)
            #else
            .font(.footnote)
            #endif
            .foregroundStyle(ChirpTheme.danger.foreground)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityIdentifier("invalid-invite")
    }
}

#if os(iOS)
private struct ManualInviteSheet: View {
    let use: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @ScaledMetric(relativeTo: .body) private var sheetHeight: CGFloat = 256
    @State private var draft = ""

    private var validInvite: String? {
        let input = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (try? ServerConnection(invite: input)) != nil else { return nil }
        return input
    }

    var body: some View {
        let valid = validInvite != nil
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text("输入或粘贴管理员提供的完整连接码。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    HStack(spacing: 10) {
                        ServerInviteField(text: $draft, invalid: !draft.isEmpty && !valid).onSubmit(submit)
                        if draft.isEmpty {
                            PasteButton(payloadType: String.self) { items in
                                guard draft.isEmpty, let text = items.first else { return }
                                draft = text.trimmingCharacters(in: .whitespacesAndNewlines)
                            }
                            // The system's text label follows the device language.
                            .labelStyle(.iconOnly)
                            .buttonBorderShape(.circle)
                            .frame(width: 48, height: 48)
                            .contentShape(.circle)
                            .accessibilityLabel("粘贴连接码")
                            .accessibilityIdentifier("paste-invite")
                        }
                    }
                    if !draft.isEmpty && !valid { InvalidInviteNotice() }
                }
                .padding(20)
            }
            .scrollBounceBehavior(.basedOnSize)
            .background(ChirpTheme.raised)
            .navigationTitle("输入连接码")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消", role: .cancel) { dismiss() }
                        .accessibilityIdentifier("cancel-invite")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成", action: submit)
                        .disabled(!valid)
                        .accessibilityIdentifier("submit-invite")
                }
            }
        }
        .chirpSheet()
        .presentationDetents([.height(sheetHeight), .large]).presentationDragIndicator(.visible)
    }

    private func submit() {
        guard let validInvite else { return }
        use(validInvite)
        dismiss()
    }
}
#endif

#if os(macOS)
/// Keep the gull fixed while long forms scroll independently.
private struct MacWelcomeArtwork: View {
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        GeometryReader { proxy in
            let inset = min(48, proxy.size.width * 0.095)
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 10) {
                    Image(systemName: "waveform").accessibilityHidden(true)
                    Text("Chirp").tracking(-0.9)
                }
                .font(.system(size: 27, weight: .semibold, design: .rounded))
                Spacer(minLength: 8)
                Text("为你的声音加一把锁。")
                    .font(.system(size: min(36, proxy.size.width * 0.08), weight: .semibold))
                    .lineLimit(1).minimumScaleFactor(0.85)
                VStack(alignment: .leading, spacing: 9) {
                    Label("语音和消息端到端加密", systemImage: "lock")
                    Label("基于后量子加密设计", systemImage: "shield")
                }
                .font(.body.weight(.medium))
                .fixedSize(horizontal: false, vertical: true)
            }
            .foregroundStyle(.white)
            .padding(inset)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
            .background { sea.ignoresSafeArea() }
        }
    }

    private var sea: some View {
        TidePanorama(placement: .welcomePanel)
            .opacity(contrast == .increased ? 0.68 : 1)
            .background(ChirpTheme.welcomeSea)
    }
}

struct MacConnectionEditor: View {
    @Binding var invite: String
    @State private var pasteFailed = false
    @State private var showError = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("服务器连接码").font(.body.weight(.medium))
            ServerInviteField(text: $invite, invalid: showError)
                .onSubmit { showError = !invite.isEmpty }
                .onChange(of: invite, initial: true) { previous, value in
                    pasteFailed = false
                    showError = !value.isEmpty && (previous == value || value.count > previous.count + 1)
                }
                .task(id: invite) {
                    guard !invite.isEmpty else { return }
                    do { try await Task.sleep(for: .milliseconds(650)) } catch { return }
                    showError = true
                }
            if pasteFailed {
                Label("剪贴板里没有可用的连接码。请先复制完整的连接码。", systemImage: "exclamationmark.circle")
                    .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            } else if showError {
                InvalidInviteNotice()
            }
            Button(action: paste) {
                Label("粘贴连接码", systemImage: "doc.on.clipboard")
                    .frame(maxWidth: .infinity, minHeight: 36)
            }
            .chirpPrimaryAction()
            .accessibilityIdentifier("paste-invite")
        }
        HStack(spacing: 14) {
            Rectangle().fill(ChirpTheme.separator).frame(height: 1)
            Text("或使用二维码").font(.callout).foregroundStyle(ChirpTheme.muted).fixedSize()
            Rectangle().fill(ChirpTheme.separator).frame(height: 1)
        }
        CodeInput(purpose: .server) { value in
            pasteFailed = false
            invite = value
            showError = true
        }
    }

    private func paste() {
        // Never echo unrelated clipboard contents into the invite field.
        guard let value = Self.pastedInvite(NSPasteboard.general.string(forType: .string)) else {
            pasteFailed = true
            return
        }
        invite = value
    }

    static func pastedInvite(_ text: String?) -> String? {
        guard let value = text?.trimmingCharacters(in: .whitespacesAndNewlines),
              (try? ServerConnection(invite: value)) != nil else { return nil }
        return value
    }
}
#endif

#if os(iOS)
/// Keep one scroll view and one copy of the form while rotating, zooming text
/// or raising the keyboard. Changing the artwork must never reset a draft.
private struct PhoneLoginLayout<Settings: View, Form: View>: View {
    let connecting: Bool
    let introducing: Bool
    @ViewBuilder let settings: () -> Settings
    @ViewBuilder let form: () -> Form
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass

    var body: some View {
        GeometryReader { geometry in
            let size = geometry.size
            let compact = heightClass == .compact || typeSize.isAccessibilitySize
            let split = size.width >= 780 && !compact
            let cover = split || compact ? 0 : connecting ? coverHeight(size) : min(198, size.height * 0.24)
            let top = geometry.safeAreaInsets.top
            HStack(spacing: 0) {
                if split {
                    sideArtwork.frame(width: size.width * 0.43)
                }
                ScrollView {
                    VStack(spacing: 0) {
                        header(split: split)
                            .padding(.top, top + 8)
                            .frame(minHeight: cover, alignment: .top)
                            .background {
                                if cover > 0 {
                                    PhoneTideArtwork(headingHeight: top + 56)
                                        .padding(.bottom, -34)
                                }
                            }
                        VStack(alignment: .leading, spacing: 26) {
                            form()
                            if introducing { privacy }
                        }
                        .frame(maxWidth: 460, alignment: .leading)
                        .padding(.horizontal, compact ? 20 : 26)
                        .padding(.top, cover > 0 ? 32 : 18)
                        .padding(.bottom, 24)
                        .frame(maxWidth: .infinity, minHeight: max(0, size.height + top - max(cover, top + 52)),
                               alignment: cover > 0 ? .top : .center)
                        .background(ChirpTheme.surface, in: .rect(cornerRadius: cover > 0 ? 32 : 0))
                    }
                }
                .scrollDismissesKeyboard(.interactively)
                .scrollBounceBehavior(.basedOnSize)
                .ignoresSafeArea(.container, edges: .top)
                .background(ChirpTheme.surface.ignoresSafeArea())
            }
        }
    }

    private func coverHeight(_ size: CGSize) -> CGFloat {
        let preferred = size.height * (introducing ? 0.60 : 0.50)
        return min(480, max(196, min(preferred, size.height - (typeSize >= .xxLarge ? 434 : 335))))
    }

    private func header(split: Bool) -> some View {
        HStack {
            if !split { mark }
            Spacer(minLength: 12)
            settings()
                .labelStyle(.iconOnly)
                .font(.title3.weight(.medium))
                .dynamicTypeSize(...DynamicTypeSize.xxLarge)
                .buttonStyle(ChirpButtonStyle(shape: Circle(), tone: .neutral))
        }
        .foregroundStyle(ChirpTheme.ink)
        .padding(.horizontal, 24)
    }

    private var mark: some View {
        HStack(spacing: 8) {
            Image(systemName: "waveform").accessibilityHidden(true)
            Text("Chirp").tracking(-0.8)
        }
        .font(.system(.title, design: .rounded, weight: .bold))
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityElement(children: .combine)
    }

    private var sideArtwork: some View {
        VStack(alignment: .leading, spacing: 12) {
            mark
            Spacer(minLength: 24)
            Text("为你的声音加一把锁。")
                .font(.system(.largeTitle, design: .rounded, weight: .bold))
                .lineLimit(1).minimumScaleFactor(0.6)
        }
        .foregroundStyle(.white)
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .background {
            TidePanorama(placement: .welcomePanel)
                .background(ChirpTheme.sea)
                .ignoresSafeArea()
        }
    }

    private var privacy: some View {
        VStack(alignment: .leading, spacing: 9) {
            Label("语音和消息端到端加密", systemImage: "lock")
            Label("基于后量子加密设计", systemImage: "shield")
        }
        .font(.footnote.weight(.medium))
        .foregroundStyle(ChirpTheme.secondary)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.horizontal, 2)
    }
}

/// The bright sky behind the status bar is opaque in both appearances.
private struct PhoneTideArtwork: View {
    let headingHeight: CGFloat

    var body: some View {
        GeometryReader { proxy in
            let size = proxy.size
            let height = max(size.height, size.width / 2)
            let width = height * 3
            Image(.chirpTidePanorama)
                .resizable().interpolation(.high)
                .frame(width: width, height: height)
                .mask {
                    LinearGradient(stops: [.init(color: .clear, location: 0),
                                           .init(color: .black, location: 0.12)],
                                   startPoint: .top, endPoint: .bottom)
                }
                .position(x: size.width * 0.54 - width * 0.18, y: size.height * 0.59 + height * 0.04)
        }
        .clipped()
        .overlay(alignment: .top) {
            LinearGradient(stops: [
                .init(color: ChirpTheme.hero, location: 0),
                .init(color: ChirpTheme.hero.opacity(0.97), location: 0.26),
                .init(color: ChirpTheme.hero.opacity(0.76), location: 0.51),
                .init(color: ChirpTheme.hero.opacity(0.20), location: 0.79),
                .init(color: .clear, location: 1)
            ], startPoint: .top, endPoint: .bottom)
            .frame(height: min(headingHeight * 1.94, headingHeight + 90))
        }
        .background(ChirpTheme.hero)
        .accessibilityHidden(true)
        .allowsHitTesting(false)
    }
}
#endif

struct LoginView: View {
    @Bindable var app: ApplicationSession
    @State private var destination: ServerConnection?
    @State private var showingSettings = false

    var body: some View {
        Group {
            #if os(macOS)
            HStack(spacing: 0) {
                MacWelcomeArtwork()
                    .containerRelativeFrame(.horizontal) { width, _ in
                        min(width * 0.46, max(0, width - 408))
                    }
                ScrollView {
                    form
                        .frame(maxWidth: app.api == nil ? 396 : 460)
                        .padding(.horizontal, 30).padding(.vertical, 28)
                        .frame(maxWidth: .infinity)
                }
                .defaultScrollAnchor(.center, for: .alignment)
                .background(ChirpTheme.surface.ignoresSafeArea())
            }
            .toolbar {
                ToolbarSpacer(.flexible, placement: .primaryAction)
                MacToolbarIconItem { settingsButton }
            }
            .toolbarBackgroundVisibility(.hidden, for: .windowToolbar)
            .toolbar(removing: .title)
            #else
            PhoneLoginLayout(connecting: app.api == nil, introducing: app.api == nil && destination == nil) {
                settingsButton
            } form: {
                if app.needsManualSignIn {
                    Text(app.api == nil ? "连接服务器后，请手动登录。" : "请手动解锁登录，或选择其他登录方式。")
                        .foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
                }
                form
            }
            #endif
        }
        #if os(macOS)
        .focusedSceneValue(\.chirpLoginSettings, $showingSettings)
        #endif
        .sheet(isPresented: $showingSettings) { LoginSettingsView(app: app).chirpSheet() }
        .onChange(of: app.invite, initial: true) { _, value in
            // Preview only a fully parsed link. Connecting still performs all pin checks.
            destination = try? ServerConnection(invite: value.trimmingCharacters(in: .whitespacesAndNewlines))
        }
        .onChange(of: app.invite) { if app.api == nil && !app.busy { app.failure = nil } }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if app.busy && app.pairing == nil {
                ChirpProgressNotice(connecting: app.api == nil)
            }
        }
    }

    private var settingsButton: some View {
        Button { showingSettings = true } label: {
            Label("设置", systemImage: "gearshape")
                #if os(iOS)
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(.rect)
                #endif
        }
        .accessibilityIdentifier("login-settings")
        #if os(macOS)
        .help("设置…")
        #endif
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 20) {
            #if os(macOS)
            if app.needsManualSignIn {
                Text(app.api == nil ? "连接服务器后，请手动登录。" : "请手动解锁登录，或选择其他登录方式。")
                    .foregroundStyle(ChirpTheme.secondary)
            }
            if app.api != nil { NetworkClockNotice(clock: app.networkClock) }
            #else
            NetworkClockNotice(clock: app.networkClock)
            #endif
            if let api = app.api {
                AccountAccessView(app: app, api: api).id(api.site.sid)
            } else {
                connection
            }
            #if os(macOS)
            if app.api == nil { NetworkClockNotice(clock: app.networkClock) }
            #endif
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .disabled(app.busy)
    }

    @ViewBuilder private var connection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Group {
                #if os(iOS)
                Text(destination == nil ? "连接服务器" : "确认服务器")
                    .font(.system(.title, design: .rounded, weight: .bold))
                #else
                Text(destination == nil ? "连接服务器" : "确认服务器")
                    .font(.system(size: 29, weight: .semibold))
                #endif
            }.foregroundStyle(ChirpTheme.ink).accessibilityAddTraits(.isHeader)
            if destination == nil {
                #if os(macOS)
                Text("使用管理员发来的连接码或二维码。")
                    .font(.system(size: 14)).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                #else
                Text("扫描管理员发来的二维码，或输入连接码。")
                    .foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
                #endif
            }
        }
        if let destination {
            VStack(alignment: .leading, spacing: 8) {
                Label("请确认这是管理员提供的服务器", systemImage: "server.rack")
                    .font(.body).foregroundStyle(ChirpTheme.secondary)
                Text(verbatim: destination.authority)
                    .font(.title3.weight(.semibold)).textSelection(.enabled)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("connection-destination")
                DisclosureGroup {
                    #if os(macOS)
                    MacReferenceValue(title: "服务器根指纹", value: destination.pin.base64URL, showsHeading: false)
                        .accessibilityIdentifier("connection-fingerprint")
                    #else
                    Text(verbatim: destination.pin.base64URL)
                        .font(.callout.monospaced()).textSelection(.enabled)
                        .fixedSize(horizontal: false, vertical: true)
                        .privacySensitive()
                        .accessibilityIdentifier("connection-fingerprint")
                        .padding(.top, 6)
                    #endif
                } label: {
                    Text("核对服务器根指纹")
                        #if os(iOS)
                        .frame(minHeight: 44)
                        #endif
                }
            }
            #if os(macOS)
            .frame(maxWidth: .infinity, alignment: .leading)
            .disclosureGroupStyle(MacFormDisclosureStyle())
            .padding(18).background(ChirpTheme.canvas, in: .rect(cornerRadius: 14))
            #else
            .foregroundStyle(ChirpTheme.ink)
            .padding(18).background(ChirpTheme.controlFill, in: .rect(cornerRadius: 20))
            #endif
            connectButton
            Button {
                app.invite = ""
                app.failure = nil
            } label: {
                Text("更换连接码")
                    #if os(iOS)
                    .frame(maxWidth: .infinity, minHeight: 44)
                    #endif
            }
            #if os(macOS)
            .macAction(.link)
            #else
            .buttonStyle(.borderless)
            .chirpPlainHover(padding: 5)
            #endif
            .controlSize(.large)
            #if os(macOS)
            .help("更换连接码")
            #endif
            .accessibilityIdentifier("change-invite")
            .frame(maxWidth: .infinity)
        } else {
            #if os(iOS)
            CodeInput(purpose: .server) { app.invite = $0 }
            if !app.invite.isEmpty { InvalidInviteNotice() }
            #else
            MacConnectionEditor(invite: $app.invite)
            #endif
        }
    }

    private var connectButton: some View {
        Button { [expected = destination] in
            // A new deep link can arrive while the previous preview is on screen.
            guard let expected else { return }
            app.run {
                let input = app.invite.trimmingCharacters(in: .whitespacesAndNewlines)
                guard try ServerConnection(invite: input) == expected else { return }
                try await app.connect()
            }
        } label: {
            Label("连接服务器", systemImage: "arrow.right").frame(maxWidth: .infinity, minHeight: 24)
        }
        .controlSize(.large)
        .chirpPrimaryAction()
        .accessibilityIdentifier("connect-server")
        .disabled(destination == nil)
    }
}

private struct LoginSettingsView: View {
    let app: ApplicationSession
    @Environment(\.dismiss) private var dismiss
    @State private var confirmingClear = false
    @State private var clearing = false
    @State private var clearFailed = false

    var body: some View {
        NavigationStack {
            ChirpForm {
                #if os(macOS)
                MacPageHeading(title: "设置", symbol: "gearshape")
                #endif
                Section { LanguagePicker().chirpSectionIcon() }
                LogManagementSections()
                AboutChirpSection()
                Section {
                    Button(role: .destructive) { confirmingClear = true } label: {
                        #if os(iOS)
                        Label("清空本机所有账号数据", systemImage: "person.crop.circle.badge.minus")
                            .phoneDestructiveLabel()
                        #else
                        Label("清空本机所有账号数据", systemImage: "trash")
                            .fixedSize(horizontal: false, vertical: true)
                        #endif
                    }
                    #if os(macOS)
                    .macDestructiveAction()
                    .containerValue(\.macFormRole, .plain)
                    #endif
                    .disabled(!app.canClearLocalAccounts)
                    .accessibilityIdentifier("clear-local-data-before-login")
                    .chirpConfirmation("清空本机所有账号数据？", isPresented: $confirmingClear) {
                        Button("确认清空", role: .destructive, action: clear)
                            .accessibilityIdentifier("confirm-clear-local-data")
                        Button("取消", role: .cancel) {}
                    } message: {
                        Text("此操作无法撤销。将删除所有服务器的连接码、钥匙串中的设备身份和信任记录、本机申请与配对记录及附件缓存。服务器上的账号和设备、其他设备、已导出的文件和本机日志会保留。")
                    }
                    if clearing { ProgressView("正在清空账号数据…") }
                } footer: {
                    Text("清空后需要重新配对或恢复账号。请先确认每个账号都有可授权的设备，或有可用的恢复文件和密码。")
                        .foregroundStyle(ChirpTheme.secondary)
                }
            }
            #if os(iOS)
            .navigationTitle("设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { done } }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                done.macSheetFooter()
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 440, idealWidth: 540, minHeight: 420, idealHeight: 660)
        #endif
        .disabled(clearing)
        .interactiveDismissDisabled(clearing)
        .alert("账号数据未完全清空", isPresented: $clearFailed) {
            Button("关闭", role: .cancel) {}
        } message: {
            Text("部分数据可能已删除。请解锁设备后重试，确保钥匙串和附件缓存都已清空。")
        }
    }

    private var done: some View {
        Button("完成") { dismiss() }.accessibilityIdentifier("close-login-settings")
    }

    private func clear() {
        guard app.canClearLocalAccounts, !clearing else { return }
        clearing = true
        Task {
            defer { clearing = false }
            do {
                try await app.clearLocalAccounts()
                dismiss()
            } catch { clearFailed = true }
        }
    }
}

#Preview("Login settings") { LoginSettingsView(app: ApplicationSession(savedInvite: "")) }

private struct AccountAccessView: View {
    let app: ApplicationSession
    let api: APIClient
    @State private var setup: IdentitySetupView.Mode?
    @State private var showAlternatives = false

    private var activeSetup: IdentitySetupView.Mode? {
        // A draft can outlive the main window on macOS.
        if let draft = app.draft { return draft.name == nil ? .recover : .register }
        return setup
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            Label {
                Text(verbatim: api.site.authority).textSelection(.enabled)
            } icon: {
                Image(systemName: "lock.shield.fill")
            }
            .font(.subheadline.weight(.medium))
            .foregroundStyle(ChirpTheme.accent)
            .frame(maxWidth: .infinity, alignment: .leading)

            if let activeSetup {
                IdentitySetupView(app: app, api: api, mode: activeSetup) { setup = nil }
            } else {
                SignInOptions(app: app, api: api, showAlternatives: $showAlternatives) { setup = $0 }
                #if os(iOS)
                Divider()
                #endif
                Button {
                    app.disconnect()
                    app.invite = ""
                    app.failure = nil
                } label: {
                    Text("更换服务器")
                        #if os(iOS)
                        .frame(maxWidth: .infinity, minHeight: 44)
                        #endif
                }
                .controlSize(.large)
                #if os(macOS)
                .macAction(.link)
                .frame(maxWidth: .infinity)
                #endif
            }
        }
    }
}

private struct SignInOptions: View {
    let app: ApplicationSession
    let api: APIClient
    @Binding var showAlternatives: Bool
    let setup: (IdentitySetupView.Mode) -> Void
    @State private var hasLocalAccount = false
    @State private var choices = [DeviceIdentityStore.AccountChoice]()
    @State private var selectedAccount: Data?
    @State private var choosingAccount = false
    @State private var confirmDismissal = false

    private var heading: LocalizedStringKey {
        guard let receipt = app.receipt else { return "登录空间" }
        return receipt.approved ? "申请已获批" : "申请已提交"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            #if os(iOS)
            if let receipt = app.receipt {
                Label(heading, systemImage: "checkmark.circle.fill")
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .foregroundStyle(ChirpTheme.success.foreground)
                    .accessibilityAddTraits(.isHeader)
                let instructions: LocalizedStringKey = receipt.approved
                    ? "请在本机解锁并登录，完成设备验证。"
                    : "请让管理员核对下方的申请编号和完整指纹。审批通过后，在本机解锁登录。"
                Text(instructions)
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                Text(heading).font(.system(.title, design: .rounded, weight: .bold))
                    .accessibilityAddTraits(.isHeader)
            }
            #else
            Text(heading).font(.system(size: 26, weight: .semibold))
                .accessibilityAddTraits(.isHeader)
            #endif

            if choices.count > 1 || (!choices.isEmpty && !hasLocalAccount) {
                DisclosureGroup(isExpanded: $choosingAccount) {
                    ForEach(choices) { account in
                        Button {
                            do {
                                if account.id != selectedAccount {
                                    try app.selectLocalAccount(account.id, on: api)
                                    checkLocalAccount()
                                }
                                choosingAccount = false
                            } catch { app.failure = .capture(error) }
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 4) {
                                    let identifier = ReferenceIdentifier(value: account.id.hexString)
                                    IdentifierLayout(groups: identifier.hexGroups) {
                                        Text(identifier.displayValue)
                                            #if os(macOS)
                                            .font(.callout.monospaced()).lineSpacing(3)
                                            #else
                                            .font(.footnote.monospaced()).lineSpacing(4)
                                            .accessibilityLabel(Text(verbatim: account.id.hexString).speechSpellsOutCharacters())
                                            #endif
                                            .foregroundStyle(ChirpTheme.ink)
                                            .multilineTextAlignment(.leading)
                                            .fixedSize(horizontal: false, vertical: true)
                                    }
                                    .environment(\.layoutDirection, .leftToRight)
                                    Text(account.hasPendingIdentity ? "含待登录的暂存身份" : "已保存的身份")
                                        .font(.caption).foregroundStyle(ChirpTheme.secondary)
                                }
                                Spacer(minLength: 8)
                                Image(systemName: "checkmark.circle.fill")
                                    .font(.title3).foregroundStyle(ChirpTheme.accent)
                                    .opacity(selectedAccount == account.id ? 1 : 0)
                                    .accessibilityHidden(true)
                            }
                            .padding(.vertical, 6).frame(minHeight: 44).contentShape(.rect)
                            #if os(macOS)
                            .padding(.horizontal, 12)
                            #else
                            .padding(10)
                            .background(selectedAccount == account.id ? ChirpTheme.accentSubtle : ChirpTheme.controlFill,
                                        in: .rect(cornerRadius: 14))
                            #endif
                        }
                        #if os(macOS)
                        .buttonStyle(MacCardButtonStyle(surface: .navigation(selected: selectedAccount == account.id)))
                        #else
                        .buttonStyle(ChirpInteractiveCardStyle(radius: 14))
                        .padding(.top, 8)
                        #endif
                        .accessibilityAddTraits(selectedAccount == account.id ? .isSelected : [])
                    }
                } label: {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("选择本机账号").font(.headline)
                        if let selectedAccount {
                            Text(verbatim: String(selectedAccount.hexString.prefix(12)))
                                #if os(iOS)
                                .font(.subheadline.monospaced()).foregroundStyle(ChirpTheme.secondary)
                                #else
                                .font(.caption.monospaced()).foregroundStyle(ChirpTheme.secondary)
                                #endif
                        }
                    }
                }
                #if os(macOS)
                .disclosureGroupStyle(MacFormDisclosureStyle())
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(ChirpTheme.canvas, in: .rect(cornerRadius: 14))
                #else
                .padding(14)
                .background(ChirpTheme.canvas, in: .rect(cornerRadius: 18))
                #endif
                .privacySensitive()
                .accessibilityIdentifier("select-saved-account")
            }
            if let attempt = app.pairingAttempt {
                pairingReminder(attempt)
            }
            #if os(macOS)
            if let receipt = app.receipt {
                VStack(alignment: .leading, spacing: 12) {
                    let instructions: LocalizedStringKey = receipt.approved
                        ? "请在本机解锁并登录，完成设备验证。" : "请让管理员核对申请编号与完整指纹"
                    Label(instructions, systemImage: "checkmark.circle.fill")
                        .foregroundStyle(ChirpTheme.success.foreground).font(.headline)
                    identifier("申请编号", receipt.id)
                    identifier("完整指纹", receipt.fingerprint)
                    if !receipt.approved { Text("审批通过后，在本机解锁登录。").foregroundStyle(ChirpTheme.secondary) }
                }
                .privacySensitive()
                .padding(16)
                .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 16))
            }
            #endif
            if hasLocalAccount || app.receipt != nil {
                if app.pairingAttempt == nil {
                    unlockButton.chirpPrimaryAction()
                } else {
                    unlockButton.chirpBorderedButtons()
                }
                #if os(iOS)
                if let receipt = app.receipt {
                    identifier("申请编号", receipt.id)
                    identifier("完整指纹", receipt.fingerprint)
                }
                #endif
                Divider()
            }

            if hasLocalAccount || app.receipt != nil || app.pairingAttempt != nil {
                DisclosureGroup(isExpanded: $showAlternatives) {
                    #if os(macOS)
                    alternatives
                    #else
                    alternatives.padding(.top, 12)
                    #endif
                } label: {
                    Text("其他登录方式").font(.headline)
                        #if os(iOS)
                        .frame(minHeight: 44)
                        #endif
                }
                #if os(macOS)
                .disclosureGroupStyle(MacFormDisclosureStyle())
                .padding(.vertical, 4)
                #endif
            } else {
                alternatives
            }
        }
        .onAppear { checkLocalAccount() }
        .onChange(of: app.busy) { if !app.busy { checkLocalAccount() } }
        .onChange(of: app.pairingAttempt) { checkLocalAccount() }
        .onChange(of: app.pairing == nil) { if app.pairing == nil { checkLocalAccount() } }
    }

    private var alternatives: some View {
        VStack(alignment: .leading, spacing: 8) {
            option("由已有设备授权本机", hint: "用已登录的设备扫码，再核对两端的数字。", icon: "qrcode") {
                app.run { try await app.requestDevicePairing() }
            }
            .accessibilityIdentifier("pair-this-device")
            .disabled(app.networkClock.status != .ready)
            #if os(iOS)
            Divider()
            #endif
            option("注册账号", hint: "首次使用时创建账号，保存恢复文件并申请加入。", icon: "person.badge.plus", colors: ChirpTheme.teal) {
                setup(.register)
            }
            .accessibilityIdentifier("start-registration")
            #if os(iOS)
            Divider()
            #endif
            option("恢复账号", hint: "使用之前保存的恢复文件和恢复密码。", icon: "key.fill", colors: ChirpTheme.violet) {
                setup(.recover)
            }
            .accessibilityIdentifier("start-recovery")
        }
    }

    private var unlockButton: some View {
        Button {
            app.run { try await app.login() }
        } label: {
            Label("解锁并登录", systemImage: "lock.open.fill").frame(maxWidth: .infinity)
        }
        .controlSize(.large)
        .disabled(app.networkClock.status != .ready)
    }

    private func checkLocalAccount() {
        // A temporary Keychain read error must still allow an explicit unlock attempt.
        do {
            let index = try DeviceIdentityStore.accountIndex(api.site)
            selectedAccount = index.selected
            choices = index.choices
            hasLocalAccount = selectedAccount != nil
        } catch {
            choices = []
            selectedAccount = nil
            hasLocalAccount = true
        }
    }

    private func option(_ title: LocalizedStringKey, hint: LocalizedStringKey, icon: String,
                        colors: ChirpTheme.Swatch = (ChirpTheme.accentSubtle, ChirpTheme.accent),
                        action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                Image(systemName: icon)
                    #if os(macOS)
                    .font(.system(size: 18, weight: .medium))
                    .foregroundStyle(ChirpTheme.accent)
                    .frame(width: 32, height: 32)
                    .accessibilityHidden(true)
                    #else
                    .font(.title3)
                    .foregroundStyle(colors.ink)
                    .frame(width: 42, height: 42)
                    .background(colors.fill, in: .rect(cornerRadius: 13))
                    .accessibilityHidden(true)
                    #endif
                VStack(alignment: .leading, spacing: 5) {
                    Text(title).font(.headline).foregroundStyle(ChirpTheme.ink)
                    Text(hint)
                        #if os(macOS)
                        .font(.callout)
                        #else
                        .font(.subheadline)
                        #endif
                        .foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .multilineTextAlignment(.leading)
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold))
                    .foregroundStyle(ChirpTheme.icon).accessibilityHidden(true)
            }
            .frame(minHeight: 48)
            #if os(macOS)
            .padding(.vertical, 10).padding(.horizontal, 14)
            #else
            .padding(8)
            #endif
        }
        #if os(macOS)
        .buttonStyle(MacCardButtonStyle(surface: .signIn))
        #else
        .buttonStyle(ChirpInteractiveCardStyle())
        #endif
    }

    private func identifier(_ title: LocalizedStringKey, _ value: String) -> some View {
        #if os(macOS)
        MacReferenceValue(title: title, value: value, share: true)
        #else
        PhoneReferenceValue(title: title, value: value, share: true)
        #endif
    }

    private func pairingReminder(_ attempt: PairingAttempt) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            if let selectedAccount, selectedAccount != attempt.account {
                identifier("账号编号", attempt.account.hexString)
            }
            identifier("最近配对的设备编号", attempt.device.hexString)
            if app.pairingSaved == true {
                Text("本机已保存配对身份。请继续登录，无需重新配对。")
            } else if app.pairingSaved == false {
                #if os(macOS)
                Text("这台 Mac 没有保存完整的配对身份。请在旧设备上刷新「个人设备」。如果这台 Mac 已登记，先核对编号和完整指纹，再撤销这台 Mac 并重新配对。")
                #else
                Text("本机没有保存这台设备的完整身份，无法续办。请在旧设备的「我的」中刷新「个人设备」。如已登记，核对编号和完整指纹，撤销这台设备后重新配对。")
                #endif
            } else {
                Text("配对中断后，服务器可能已登记。请先解锁检查本机，已保存的设备可以继续登录。")
            }
            Button {
                app.run { try await app.login(paired: attempt) }
            } label: {
                Text("检查这次配对并登录").frame(maxWidth: .infinity)
            }
            .chirpPrimaryAction().controlSize(.large)
            .disabled(app.networkClock.status != .ready)
            if app.pairingSaved == false {
                Button("仅移除本机提醒") { confirmDismissal = true }
                    #if os(macOS)
                    .macStandardAction()
                    #endif
                    .chirpConfirmation("移除此配对提醒？", isPresented: $confirmDismissal) {
                        Button("仅移除本机提醒") {
                            guard app.pairingAttempt == attempt else { return }
                            app.run { try app.dismissPairingAttempt() }
                        }
                        Button("取消", role: .cancel) {}
                    } message: {
                        Text("请先核对新设备。移除提醒不会撤销设备的登录权限。")
                    }
            }
        }
        .privacySensitive()
        .padding(16)
        .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 16))
    }
}

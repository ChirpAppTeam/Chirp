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
    #if os(macOS)
    let onPaste: () -> Void
    let onCheck: () -> Void
    #endif
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 4) {
            TextField("服务器连接码", text: $text, prompt: Text(verbatim: "chirp://connect?…").foregroundColor(ChirpTheme.muted))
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
                .padding(.vertical, -9)
                #if os(iOS)
                .padding(.trailing, -10)
                #endif
            }
            #if os(macOS)
            if text.isEmpty {
                Button(action: onPaste) {
                    Label("粘贴连接码", systemImage: "doc.on.clipboard")
                        .frame(width: 32, height: 32).contentShape(.rect)
                }
                .help("粘贴连接码")
                .accessibilityIdentifier("paste-invite")
                .labelStyle(.iconOnly).buttonStyle(.plain)
                .chirpPlainHover()
                .foregroundStyle(ChirpTheme.secondary)
                .padding(.vertical, -9).padding(.trailing, -10)
            } else if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Button(action: onCheck) {
                    Label("检查连接码", systemImage: "arrow.right")
                        .labelStyle(.iconOnly).font(.body.bold())
                        .frame(width: 28, height: 28)
                }
                .buttonStyle(ChirpButtonStyle(shape: Circle(), tone: .teal))
                .help("检查连接码")
                .accessibilityIdentifier("check-invite")
                .padding(.vertical, -2).padding(.trailing, -5)
            }
            #endif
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
/// Keep related actions at their natural width, in reading order, even when
/// the translated titles need a second row at the split-window breakpoint.
struct MacLoginActions<Content: View>: View {
    var centered = false
    @ViewBuilder let content: Content

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 10) { content }.fixedSize()
            VStack(alignment: centered ? .center : .trailing, spacing: 10) { content }
        }
        .frame(maxWidth: .infinity, alignment: centered ? .center : .trailing)
    }
}

/// Centre the form independently of its feedback. On short windows the two
/// blocks scroll together instead of clipping the message or covering actions.
struct MacLoginLayout: Layout {
    let availableHeight: CGFloat

    static func formOffset(height: CGFloat, form: CGFloat, feedback: CGFloat) -> CGFloat {
        max(0, min((height - form) / 2, height - form - feedback))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let size = ProposedViewSize(width: proposal.width, height: nil)
        let form = subviews[0].sizeThatFits(size)
        let feedback = subviews[1].sizeThatFits(size)
        return CGSize(width: proposal.width ?? max(form.width, feedback.width),
                      height: max(availableHeight, form.height + feedback.height))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let size = ProposedViewSize(width: bounds.width, height: nil)
        let form = subviews[0].sizeThatFits(size).height
        let feedback = subviews[1].sizeThatFits(size).height
        let y = bounds.minY + Self.formOffset(height: bounds.height, form: form, feedback: feedback)
        subviews[0].place(at: CGPoint(x: bounds.minX, y: y), proposal: size)
        subviews[1].place(at: CGPoint(x: bounds.minX, y: y + form), proposal: size)
    }
}

/// Keep the gull fixed while long forms scroll independently.
private struct MacWelcomeArtwork: View {
    @Environment(\.colorSchemeContrast) private var contrast

    var body: some View {
        GeometryReader { proxy in
            let inset = min(44, proxy.size.width * 0.09)
            VStack(alignment: .leading, spacing: 20) {
                HStack(spacing: 11) {
                    Image(.chirpBrandMark)
                        .resizable().scaledToFit()
                        .frame(width: 34, height: 34)
                        .background(ChirpTheme.markBackground)
                        .clipShape(.rect(cornerRadius: 10, style: .continuous))
                        .overlay {
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .strokeBorder(.white.opacity(0.22), lineWidth: 0.75)
                        }
                        .accessibilityHidden(true)
                    Text("Chirp").tracking(-0.9)
                }
                .font(.system(size: 27, weight: .bold, design: .rounded))
                Spacer(minLength: 8)
                Text("为你的声音加一把锁。")
                    .font(.system(size: min(36, max(26, proxy.size.width * 0.075)), weight: .semibold))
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
        WelcomePainting()
            .opacity(contrast == .increased ? 0.68 : 1)
            .background(ChirpTheme.welcomeSea)
    }
}

struct MacConnectionEditor: View {
    @Binding var invite: String
    let scan: () -> Void
    let chooseImage: () -> Void
    let settings: () -> Void
    @State private var draft = ""
    @State private var pasteFailed = false
    @State private var showError = false

    private var trimmed: String { draft.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("服务器连接码").font(.body.weight(.medium))
            ServerInviteField(text: $draft, invalid: showError, onPaste: paste, onCheck: submit)
                .onSubmit(submit)
                .onChange(of: draft) {
                    pasteFailed = false
                    showError = false
                }
                .onChange(of: invite, initial: true) { _, value in
                    if !value.isEmpty && value != draft {
                        draft = value
                        showError = (try? ServerConnection(invite: value.trimmingCharacters(in: .whitespacesAndNewlines))) == nil
                    } else if value.isEmpty && (try? ServerConnection(invite: trimmed)) != nil {
                        draft = ""
                        showError = false
                    }
                }
            if pasteFailed {
                Label("剪贴板里没有可用的连接码。请先复制完整的连接码。", systemImage: "exclamationmark.circle")
                    .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            } else if showError {
                InvalidInviteNotice()
            }
            tools.frame(maxWidth: .infinity).padding(.top, 12)
        }
    }

    private var tools: some View {
        HStack(spacing: 0) {
            Menu {
                Button("扫描二维码", systemImage: "camera", action: scan)
                    .accessibilityIdentifier("scan-code")
                Button("导入二维码图片", systemImage: "photo", action: chooseImage)
                    .accessibilityIdentifier("import-code")
            } label: {
                toolIcon("使用二维码", systemImage: "qrcode.viewfinder")
            }
            .menuStyle(.button)
            .menuIndicator(.hidden)
            .help("扫描或导入服务器二维码")
            .accessibilityLabel("使用二维码")
            .accessibilityIdentifier("site-qr-menu")

            Rectangle().fill(ChirpTheme.separator).frame(width: 1, height: 16)
            Button(action: settings) {
                toolIcon("设置", systemImage: "gearshape")
            }
            .help("设置…")
            .accessibilityIdentifier("login-settings")
        }
        .buttonStyle(.plain)
        .foregroundStyle(ChirpTheme.ink)
        .padding(.horizontal, 4)
        .glassEffect(.regular.tint(ChirpTheme.controlFill.opacity(0.42)), in: .capsule)
        .overlay {
            Capsule().strokeBorder(ChirpTheme.separator, lineWidth: 0.75).allowsHitTesting(false)
        }
    }

    private func toolIcon(_ title: LocalizedStringKey, systemImage: String) -> some View {
        Label(title, systemImage: systemImage)
            .labelStyle(.iconOnly)
            .font(.system(size: 16, weight: .medium))
            .frame(width: 40, height: 36)
            .background { MacHoverHighlight(shape: Circle()).padding(3) }
            .contentShape([.interaction, .focusEffect], Circle())
    }

    private func submit() {
        let value = trimmed
        guard !value.isEmpty else { return }
        if (try? ServerConnection(invite: value)) != nil {
            pasteFailed = false
            showError = false
            invite = value
        } else {
            showError = true
        }
    }

    private func paste() {
        // Never echo unrelated clipboard contents into the invite field.
        guard let value = Self.pastedInvite(NSPasteboard.general.string(forType: .string)) else {
            pasteFailed = true
            return
        }
        pasteFailed = false
        showError = false
        draft = value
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
            let cover = split || compact ? 0 : connecting ? coverHeight(size) : min(186, size.height * 0.22)
            let top = geometry.safeAreaInsets.top
            HStack(spacing: 0) {
                if split {
                    sideArtwork(statusBarHeight: top).frame(width: size.width * 0.43)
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
                        VStack(alignment: .leading, spacing: 22) {
                            form()
                            if introducing { privacy }
                        }
                        .frame(maxWidth: 460, alignment: .leading)
                        .padding(.horizontal, compact ? 20 : 24)
                        .padding(.top, cover > 0 ? 26 : 16)
                        .padding(.bottom, 24)
                        .frame(maxWidth: .infinity, minHeight: max(0, size.height + top - max(cover, top + 52)),
                               alignment: cover > 0 ? .top : .center)
                        .background(ChirpTheme.surface, in: .rect(cornerRadius: cover > 0 ? 30 : 0, style: .continuous))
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
        let preferred = size.height * (introducing ? 0.56 : 0.46)
        return min(440, max(190, min(preferred, size.height - (typeSize >= .xxLarge ? 434 : 335))))
    }

    private func header(split: Bool) -> some View {
        HStack {
            if !split { mark }
            Spacer(minLength: 12)
            settings()
                .font(.title3.weight(.medium))
                .dynamicTypeSize(...DynamicTypeSize.xxLarge)
                .buttonStyle(ChirpGlassCircleStyle(side: 44))
        }
        .foregroundStyle(ChirpTheme.ink)
        .padding(.horizontal, 22)
    }

    private var mark: some View {
        HStack(spacing: 10) {
            Image(.chirpBrandMark)
                .resizable().scaledToFit()
                .frame(width: 34, height: 34)
                .background(ChirpTheme.markBackground)
                .clipShape(.rect(cornerRadius: 10, style: .continuous))
                .accessibilityHidden(true)
            Text("Chirp").tracking(-0.8)
        }
        .font(.system(.title, design: .rounded, weight: .bold))
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityElement(children: .combine)
    }

    private func sideArtwork(statusBarHeight: CGFloat) -> some View {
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
            WelcomePainting()
                .background(ChirpTheme.sea)
                .overlay(alignment: .top) {
                    // The system clock and date use dark ink in light mode.
                    if statusBarHeight > 0 {
                        LinearGradient(colors: [ChirpTheme.hero, ChirpTheme.hero.opacity(0.94), .clear],
                                       startPoint: .top, endPoint: .bottom)
                            .frame(height: statusBarHeight + 32)
                    }
                }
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
    @State private var recent = [RecentServers.Entry]()
    @State private var returningToLogin = false
    #if os(macOS)
    @Environment(MacWindowNavigation.self) private var navigation
    @State private var showingCamera = false
    @State private var scannedCode: String?
    @State private var importAfterCamera = false
    @State private var showingImagePicker = false
    @State private var qrFailure: LocalizedStringKey?
    #endif

    #if os(macOS)
    private var showsMacConnectionTools: Bool {
        app.api == nil && destination == nil && !(app.savedLogin != nil && !app.needsManualSignIn)
    }
    #endif

    var body: some View {
        Group {
            #if os(macOS)
            GeometryReader { proxy in
                let wide = proxy.size.width >= 820
                let inset: CGFloat = proxy.size.height < 560 ? 16 : 32
                HStack(spacing: 0) {
                    if wide {
                        MacWelcomeArtwork()
                            .frame(width: WelcomePainting.panelWidth(in: proxy.size))
                    }
                    ScrollViewReader { reader in
                        ScrollView {
                            MacLoginLayout(availableHeight: proxy.size.height - 2 * inset) {
                                macLoginForm(wide: wide)
                                macLoginFeedback
                            }
                            .frame(maxWidth: app.api == nil ? 452 : 476)
                            .padding(.horizontal, 40).padding(.vertical, inset)
                            .frame(maxWidth: .infinity)
                            .id("login-column")
                        }
                        .clipped()
                        .onChange(of: app.showingPairing ? nil : app.bannerFailure, initial: true) { _, failure in
                            if failure != nil { reader.scrollTo("login-column", anchor: .bottom) }
                        }
                        .background(ChirpTheme.canvas.ignoresSafeArea())
                    }
                }
            }
            .sheet(isPresented: $showingCamera, onDismiss: {
                if importAfterCamera {
                    importAfterCamera = false
                    scannedCode = nil
                    showingImagePicker = true
                    return
                }
                if let scannedCode {
                    self.scannedCode = nil
                    qrFailure = nil
                    app.invite = scannedCode
                }
            }) {
                DevicePairingCameraView(onCode: { code in
                    scannedCode = code
                    showingCamera = false
                }, choosePhoto: {
                    importAfterCamera = true
                    showingCamera = false
                }).chirpSheet()
            }
            .fileImporter(isPresented: $showingImagePicker, allowedContentTypes: [.image]) { result in
                if case .failure(let error) = result, (error as? CocoaError)?.code == .userCancelled { return }
                do {
                    qrFailure = nil
                    app.invite = try DevicePairingImages.request(fromImage: result.get())
                } catch {
                    if case DevicePairingError.imageTooLarge = error {
                        qrFailure = "二维码图片过大，请选择不超过 8 MB、4096 × 4096 像素的图片。"
                    } else {
                        qrFailure = "请选择包含一个 Chirp 二维码的图片"
                    }
                }
            }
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
        .toolbar(removing: .title)
        .focusedSceneValue(\.chirpLoginSettings, $showingSettings)
        .onChange(of: navigation.pending, initial: true) { _, requested in
            guard let requested else { return }
            navigation.pending = nil
            if requested == .account { showingSettings = true }
        }
        #endif
        .sheet(isPresented: $showingSettings) { LoginSettingsView(app: app).chirpSheet() }
        .onChange(of: app.invite, initial: true) { _, value in
            // Preview only a fully parsed link. Connecting still performs all pin checks.
            destination = try? ServerConnection(invite: value.trimmingCharacters(in: .whitespacesAndNewlines))
            if value.isEmpty {
                recent = (try? DeviceIdentityStore.recentServers().entries) ?? []
            } else {
                returningToLogin = false
            }
            #if os(macOS)
            if destination != nil { qrFailure = nil }
            #endif
        }
        .onChange(of: app.busy) {
            // Clearing local data while already on the chooser must also
            // remove any rows that were rendered before the Keychain wipe.
            if !app.busy && app.api == nil && app.invite.isEmpty {
                recent = (try? DeviceIdentityStore.recentServers().entries) ?? []
                if recent.isEmpty { returningToLogin = false }
            }
        }
        .onChange(of: app.invite) { if app.api == nil && !app.busy { app.failure = nil } }
        #if os(iOS)
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if app.busy && app.pairing == nil {
                HStack {
                    ChirpProgressNotice(connecting: app.api == nil)
                    if app.resumingLaunch {
                        Button("手动登录") { app.signInManually() }.padding(.trailing)
                    }
                }
            }
        }
        #endif
    }

    #if os(macOS)
    private func macLoginForm(wide: Bool) -> some View {
        VStack(spacing: wide ? 26 : 16) {
            if !wide {
                HStack(spacing: 10) {
                    Image(.chirpBrandMark)
                        .resizable().scaledToFit()
                        .frame(width: 34, height: 34)
                        .background(ChirpTheme.markBackground)
                        .clipShape(.rect(cornerRadius: 10, style: .continuous))
                        .accessibilityHidden(true)
                    Text("Chirp")
                        .font(.system(size: 24, weight: .bold, design: .rounded))
                        .tracking(-0.7)
                        .foregroundStyle(ChirpTheme.ink)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            // The escape from automatic sign-in must stay enabled while the
            // session is busy. Don't present an inactive account picker behind it.
            if app.busy && app.resumingLaunch && app.pairing == nil {
                if let choice = app.savedLogin, let site = destination {
                    savedProfile(choice, site: site).privacySensitive()
                }
                MacLoginActions(centered: true) {
                    HStack(spacing: 8) {
                        ProgressView().controlSize(.small)
                        Text(app.savedLogin == nil ? "正在连接服务器…" : "正在自动登录…")
                            .foregroundStyle(ChirpTheme.secondary)
                    }
                    Button("手动登录", systemImage: "person.crop.circle") { app.signInManually() }
                        .macSecondaryAction()
                        .accessibilityIdentifier("manual-sign-in")
                }
            } else {
                form
            }
        }
    }

    private var macLoginFeedback: some View {
        VStack(spacing: 10) {
            if showsMacConnectionTools, let qrFailure {
                Label(qrFailure, systemImage: "exclamationmark.triangle")
                    .font(.callout).foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            }
            MacSessionNotices(app: app)
            if app.needsManualSignIn {
                Text(app.api == nil ? "连接服务器后，请手动登录。" : "请手动解锁登录，或选择其他登录方式。")
                    .foregroundStyle(ChirpTheme.secondary)
            }
            NetworkClockNotice(clock: app.networkClock).disabled(app.busy)
        }
        .padding(.top, 16)
        .frame(maxWidth: .infinity)
    }

    #else
    private var settingsButton: some View {
        Button { showingSettings = true } label: {
            Label("设置", systemImage: "gearshape")
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(.rect)
        }
        .accessibilityIdentifier("login-settings")
    }
    #endif

    private var form: some View {
        VStack(alignment: .leading, spacing: 20) {
            #if os(iOS)
            NetworkClockNotice(clock: app.networkClock)
            #endif
            if let api = app.api {
                AccountAccessView(app: app, api: api).id(api.site.sid)
            } else if let choice = app.savedLogin, let site = destination, !app.needsManualSignIn {
                savedIdentity(choice, site: site)
            } else {
                connection
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .disabled(app.busy)
    }

    private func savedProfile(_ choice: SavedSignIn, site: ServerConnection) -> some View {
        VStack(spacing: 16) {
            SavedLoginPortrait(choice: choice, size: 86)
                .padding(5)
                .background(ChirpTheme.accentSubtle, in: .circle)
            VStack(spacing: 5) {
                Text(verbatim: choice.name)
                    .font(.system(.title2, design: .rounded, weight: .bold))
                    .foregroundStyle(ChirpTheme.ink)
                    .multilineTextAlignment(.center)
                    .lineLimit(2)
                HStack(spacing: 5) {
                    Image(systemName: "lock.fill").font(.caption2).accessibilityHidden(true)
                    Text(verbatim: site.authority)
                }
                .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
            }
        }
    }

    private func savedIdentity(_ choice: SavedSignIn, site: ServerConnection) -> some View {
        VStack(spacing: 20) {
            savedProfile(choice, site: site)
            #if os(macOS)
            MacLoginActions(centered: true) {
                switchAccount.macStandardAction()
                continueLogin(choice, site: site).macAction(.teal)
            }
            #else
            VStack(spacing: 10) {
                continueLogin(choice, site: site).chirpPrimaryAction()
                switchAccount.buttonStyle(.borderless).foregroundStyle(ChirpTheme.link)
            }
            #endif
        }
        .frame(maxWidth: .infinity)
        .privacySensitive()
    }

    private func continueLogin(_ choice: SavedSignIn, site: ServerConnection) -> some View {
        Button {
            app.run { try await app.continueSaved(site, choice: choice) }
        } label: {
            Label("继续登录", systemImage: "lock.open.fill")
                #if os(iOS)
                .frame(maxWidth: .infinity)
                #endif
        }
        .controlSize(.large)
        .disabled(app.networkClock.status != .ready)
        .accessibilityIdentifier("continue-saved-login")
    }

    private var switchAccount: some View {
        Button {
            returningToLogin = true
            app.invite = ""
        } label: {
            #if os(macOS)
            Label("切换服务器或账号", systemImage: "arrow.left.arrow.right")
            #else
            Text("切换服务器或账号").frame(maxWidth: .infinity, minHeight: 44)
            #endif
        }
        .accessibilityIdentifier("choose-server")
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
            if destination == nil && recent.isEmpty {
                #if os(macOS)
                Text("请向管理员索取完整的连接码或二维码。")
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
                Label("请通过可信渠道核对服务器地址和根指纹。", systemImage: "server.rack")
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
            .padding(18).macPanel()
            #else
            .foregroundStyle(ChirpTheme.ink)
            .padding(18).background(ChirpTheme.controlFill, in: .rect(cornerRadius: 20))
            #endif
            #if os(macOS)
            MacLoginActions {
                changeInvite.macStandardAction()
                connectButton.macAction(.teal)
            }
            #else
            connectButton.chirpPrimaryAction()
            changeInvite.buttonStyle(.borderless).chirpPlainHover(padding: 5).frame(maxWidth: .infinity)
            #endif
        } else {
            if app.invite.isEmpty, let last = recent.first {
                VStack(alignment: .leading, spacing: 8) {
                    Text("最近使用").font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.secondary)
                    serverButton(last, last: true)
                    if recent.count > 1 {
                        DisclosureGroup("其他服务器") {
                            ForEach(recent.dropFirst()) { server in serverButton(server, last: false) }
                        }
                        #if os(macOS)
                        .disclosureGroupStyle(MacFormDisclosureStyle())
                        #endif
                        .padding(.top, 4)
                    }
                }
            }
            #if os(iOS)
            CodeInput(purpose: .server) { app.invite = $0 }
            if !app.invite.isEmpty { InvalidInviteNotice() }
            #else
            MacConnectionEditor(invite: $app.invite, scan: {
                qrFailure = nil
                showingCamera = true
            }, chooseImage: {
                qrFailure = nil
                showingImagePicker = true
            }, settings: { showingSettings = true })
            #endif
            if returningToLogin && app.invite.isEmpty && !recent.isEmpty {
                Button {
                    do { try app.showSavedSignIn() }
                    catch { app.failure = .capture(error) }
                } label: {
                    Label("返回上次登录", systemImage: "arrow.backward")
                        #if os(iOS)
                        .frame(maxWidth: .infinity)
                        #endif
                }
                #if os(macOS)
                .macAction(.link).frame(maxWidth: .infinity)
                #else
                .controlSize(.large).chirpBorderedButtons()
                #endif
                .accessibilityIdentifier("back-to-saved-login")
            }
        }
    }

    private func serverButton(_ server: RecentServers.Entry, last: Bool) -> some View {
        Button {
            app.run { try await app.connect(to: server) }
        } label: {
            HStack(spacing: 12) {
                Image(systemName: "server.rack").foregroundStyle(ChirpTheme.accent)
                Text(verbatim: server.site.authority).font(.headline)
                    .multilineTextAlignment(.leading).fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Image(systemName: "arrow.right").foregroundStyle(ChirpTheme.accent)
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .frame(minHeight: 52)
            #if os(iOS)
            .background(ChirpTheme.controlFill, in: .rect(cornerRadius: 14))
            .contentShape(.rect)
            #endif
        }
        #if os(macOS)
        .buttonStyle(MacCardButtonStyle(surface: .signIn))
        #else
        .buttonStyle(.plain)
        #endif
        .privacySensitive()
        .accessibilityIdentifier(last ? "recent-server" : "other-server")
    }

    private var changeInvite: some View {
        Button {
            app.invite = ""
            app.failure = nil
        } label: {
            #if os(macOS)
            Label("更换连接码", systemImage: "arrow.left.arrow.right")
            #else
            Text("更换连接码").frame(maxWidth: .infinity, minHeight: 44)
            #endif
        }
        .controlSize(.large)
        .accessibilityIdentifier("change-invite")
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
            Label("确认并连接", systemImage: "arrow.right")
                #if os(iOS)
                .frame(maxWidth: .infinity, minHeight: 24)
                #endif
        }
        .controlSize(.large)
        .accessibilityIdentifier("connect-server")
        .disabled(destination == nil)
    }
}

struct SavedLoginPortrait: View {
    let choice: SavedSignIn
    var size: CGFloat = 72
    @State private var image: CGImage?

    var body: some View {
        Group {
            if let image {
                AvatarPhoto(image: image)
                    .frame(width: size, height: size).clipShape(.circle)
            } else {
                ChirpInitial(name: choice.name, key: choice.pin.account.hexString, size: size)
            }
        }
        .accessibilityHidden(true)
        .task(id: choice.portrait) {
            image = nil
            guard let portrait = choice.portrait else { return }
            let preview = try? await AvatarImage.openPortrait(portrait, png: DeviceIdentityStore.portraitPNG(for: portrait))
            if !Task.isCancelled { image = preview }
        }
    }
}

private struct LoginSettingsView: View {
    let app: ApplicationSession
    @Environment(\.dismiss) private var dismiss
    #if os(macOS)
    @State private var systemScheme: ColorScheme?
    #endif
    @State private var confirmingClear = false
    @State private var clearing = false
    @State private var clearFailed = false

    var body: some View {
        Group {
            #if os(macOS)
            ChirpForm {
                Text("设置").font(.title.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                    .containerValue(\.macFormRole, .heading)
                Section {
                    macAppearanceRows
                    LabeledContent {
                        clearButton
                    } label: {
                        Label("本机数据", systemImage: "cylinder.split.1x2").chirpSectionIcon()
                    }
                }
                Section {
                    MacSettingsTools().containerValue(\.macFormRole, .plain)
                }
                AboutChirpSection()
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                done.macAction(.teal).keyboardShortcut(.defaultAction).macSheetFooter()
            }
            .frame(minWidth: 440, idealWidth: 500, minHeight: 380, idealHeight: 500)
            .presentationSizing(.fitted)
            #else
            NavigationStack {
                ChirpForm {
                    Section {
                        LanguagePicker().chirpSectionIcon()
                        AppearancePicker().chirpSectionIcon()
                    }
                    LogManagementSections()
                    AboutChirpSection()
                    Section {
                        clearButton
                        if clearing { ProgressView("正在清空账号数据…") }
                    } footer: {
                        recoveryHint.foregroundStyle(ChirpTheme.secondary)
                    }
                }
                .navigationTitle("设置")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { done } }
            }
            #endif
        }
        #if os(macOS)
        // A nil preference restores the scheme the sheet had when it opened.
        // Use the app's current appearance when the user selects System here.
        .withPresentationPreferences(systemScheme: systemScheme)
        .onReceive(NSApplication.shared.publisher(for: \.effectiveAppearance)) { appearance in
            systemScheme = appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? .dark : .light
        }
        #else
        .withPresentationPreferences()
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

    private var recoveryHint: Text {
        Text("清空后需要重新配对或恢复账号。请先确认每个账号都有可授权的设备，或有可用的恢复文件和密码。")
    }

    private var clearButton: some View {
        Button(role: .destructive) { confirmingClear = true } label: {
            #if os(macOS)
            Text(clearing ? "正在清空账号数据…" : "清空数据").frame(minWidth: 88)
            #else
            Label("清空本机所有账号数据", systemImage: "person.crop.circle.badge.minus")
                .phoneDestructiveLabel()
            #endif
        }
        #if os(macOS)
        .buttonStyle(ChirpButtonStyle(shape: Capsule(), tone: .quietDanger, compact: true))
        .accessibilityLabel("清空本机所有账号数据")
        .help("清空本机所有账号数据")
        #endif
        .disabled(!app.canClearLocalAccounts)
        .accessibilityIdentifier("clear-local-data-before-login")
        .chirpConfirmation("清空本机所有账号数据？", isPresented: $confirmingClear) {
            Button("确认清空", role: .destructive, action: clear)
                .accessibilityIdentifier("confirm-clear-local-data")
            Button("取消", role: .cancel) {}
        } message: {
            let scope = Text("此操作无法撤销。将删除所有服务器的连接码、钥匙串中的设备身份和信任记录、本机申请与配对记录及附件缓存。服务器上的账号和设备、其他设备、已导出的文件和本机日志会保留。")
            #if os(macOS)
            Text("\(scope)\n\n\(recoveryHint)")
            #else
            scope
            #endif
        }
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
    @State private var showingServerDetails = false
    #if os(macOS)
    @State private var applicationCheck: MacApplicationSheet.Request?
    #endif

    private var activeSetup: IdentitySetupView.Mode? {
        // A draft can outlive the main window on macOS.
        if let draft = app.draft { return draft.name == nil ? .recover : .register }
        return setup
    }

    private func checkProgress(_ target: LoginTarget?) {
        #if os(macOS)
        applicationCheck = .init(target: target)
        #else
        app.run {
            defer { if app.draft == nil { setup = nil } }
            try await app.checkApplication(target)
        }
        #endif
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            #if os(macOS)
            HStack(spacing: 8) {
                serverDetails
                if activeSetup == nil {
                    Button("更换服务器", systemImage: "arrow.left.arrow.right", action: changeServer)
                        .macAction(.neutral, compact: true).fixedSize()
                        .padding(.trailing, 8)
                }
            }
            .padding(4).macPanel()
            #else
            serverDetails
            #endif

            if let activeSetup {
                IdentitySetupView(app: app, api: api, mode: activeSetup, checkProgress: { checkProgress(nil) }) {
                    setup = nil
                }
            } else {
                SignInOptions(app: app, api: api, showAlternatives: $showAlternatives, checkProgress: checkProgress) {
                    setup = $0
                }
                #if os(iOS)
                Divider()
                Button(action: changeServer) {
                    Text("更换服务器").frame(maxWidth: .infinity, minHeight: 44)
                }
                .controlSize(.large)
                .buttonStyle(.borderless)
                .foregroundStyle(ChirpTheme.link)
                #endif
            }
        }
        #if os(macOS)
        // A successful lookup replaces the draft with the account picker. Keep
        // its sheet here so the result survives that transition.
        .modifier(MacApplicationSheet(request: $applicationCheck, app: app) { target in
            let result = try await app.checkApplication(target)
            setup = nil
            return result
        })
        #endif
    }

    private func changeServer() {
        app.disconnect()
        app.invite = ""
        app.failure = nil
    }

    private var serverDetails: some View {
        Button { showingServerDetails = true } label: {
            HStack(spacing: 10) {
                Image(systemName: "checkmark.shield.fill")
                    .font(.body.weight(.semibold))
                    .foregroundStyle(ChirpTheme.success.foreground)
                    .frame(width: 30, height: 30)
                    .background(ChirpTheme.success.foreground.opacity(0.14), in: .circle)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: api.site.authority)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(ChirpTheme.ink)
                        .lineLimit(1)
                    Text("服务器已验证")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(ChirpTheme.success.foreground)
                }
                #if os(iOS)
                Spacer(minLength: 4)
                #endif
                Image(systemName: "info.circle")
                    .font(.body)
                    .foregroundStyle(ChirpTheme.success.foreground)
                    .accessibilityHidden(true)
            }
            #if os(macOS)
            .padding(.horizontal, 10).padding(.vertical, 6)
            .frame(maxWidth: .infinity, alignment: .leading)
            #else
            .padding(.horizontal, 12).padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ChirpTheme.success.background, in: .rect(cornerRadius: 14, style: .continuous))
            .overlay {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(ChirpTheme.success.border.opacity(0.28), lineWidth: 0.75)
                    .allowsHitTesting(false)
            }
            .contentShape(.rect(cornerRadius: 14, style: .continuous))
            #endif
        }
        #if os(macOS)
        .buttonStyle(MacCardButtonStyle(surface: .navigation(selected: false)))
        #else
        .buttonStyle(.plain)
        #endif
        .privacySensitive()
        .accessibilityIdentifier("site-identity")
        #if os(macOS)
        .help("查看服务器信息")
        .popover(isPresented: $showingServerDetails) {
            VStack(alignment: .leading, spacing: 12) {
                Label("服务器信息", systemImage: "checkmark.shield.fill")
                    .font(.headline).foregroundStyle(ChirpTheme.success.foreground)
                Text(verbatim: api.site.authority).font(.subheadline.weight(.semibold)).textSelection(.enabled)
                DeviceReference(title: "服务器编号", value: api.site.sid.base64URL)
                DeviceReference(title: "根指纹", value: api.site.pin.base64URL)
            }
            .padding(18)
            .frame(width: 360)
            .background(ChirpTheme.raised)
            .privacySensitive()
        }
        #else
        .sheet(isPresented: $showingServerDetails) {
            NavigationStack {
                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        Text(verbatim: api.site.authority).font(.headline).textSelection(.enabled)
                        DeviceReference(title: "服务器编号", value: api.site.sid.base64URL)
                        DeviceReference(title: "根指纹", value: api.site.pin.base64URL)
                    }
                    .padding(20)
                    .privacySensitive()
                }
                .background(ChirpTheme.canvas)
                .navigationTitle("服务器信息").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { showingServerDetails = false } } }
            }
            .chirpSheet()
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
        #endif
    }
}

private struct SignInOptions: View {
    let app: ApplicationSession
    let api: APIClient
    @Binding var showAlternatives: Bool
    let checkProgress: (LoginTarget) -> Void
    let setup: (IdentitySetupView.Mode) -> Void
    @State private var accountsUnavailable = false
    @State private var choices = [DeviceIdentityStore.AccountChoice]()
    @State private var selectedAccount: Data?
    @State private var confirmDismissal = false
    @State private var confirmDiscardPickup = false
    @State private var discardPending: Enrollment.Removal?
    @State private var recent: SavedSignIn?
    @State private var review: LoginTarget?
    @State private var inspectedIdentity: LoginTarget?

    private var firstAccount: Bool {
        !accountsUnavailable && choices.isEmpty && app.pairingAttempt == nil
    }
    private func receipt(for pending: LoginIdentity) -> Enrollment.Receipt? {
        guard app.api === api else { return nil }
        return app.receipts[api.site, pending]
    }
    private var primaryReceipt: Enrollment.Receipt? {
        for choice in choices {
            if let pending = choice.pending, let found = receipt(for: pending) { return found }
        }
        return nil
    }
    private var pairedTarget: LoginTarget? {
        guard let pair = app.pairingAttempt, let row = choices.first(where: { $0.id == pair.account }) else { return nil }
        for pending in [true, false] {
            if let target = row.target(site: api.site, pending: pending),
               target.id.device == pair.device, target.identity.request == nil { return target }
        }
        return nil
    }

    private var heading: LocalizedStringKey {
        if let found = primaryReceipt {
            if found.rejected { return "申请已被拒绝" }
            return found.approved ? "申请已获批" : "申请已提交"
        }
        return firstAccount ? "选择登录方式" : "登录账号"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            if let found = primaryReceipt {
                #if os(macOS)
                MacApplicationHeader(state: found.state)
                #else
                HStack(spacing: 12) {
                    GullArtwork(pose: .mail, size: 60)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(heading)
                            .font(.system(.title2, design: .rounded, weight: .bold))
                            .foregroundStyle(found.rejected ? ChirpTheme.danger.foreground : ChirpTheme.success.foreground)
                            .accessibilityAddTraits(.isHeader)
                        let instructions: LocalizedStringKey = found.rejected ? "请删除本机的申请记录，再重新申请。" : found.approved
                            ? "请在本机解锁并登录，完成设备验证。"
                            : "请让管理员核对申请编号与完整指纹，审批通过后在本机登录。"
                        Text(instructions)
                            .font(.callout).foregroundStyle(ChirpTheme.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }
                #endif
            } else {
                Text(heading)
                    #if os(macOS)
                    .font(.system(size: 26, weight: .semibold))
                    #else
                    .font(.system(.title, design: .rounded, weight: .bold))
                    #endif
                    .foregroundStyle(ChirpTheme.ink)
                    .accessibilityAddTraits(.isHeader)
            }

            if accountsUnavailable {
                Label("无法读取本机账号。请解锁设备后重试。", systemImage: "exclamationmark.triangle")
                    .foregroundStyle(ChirpTheme.warning.foreground)
                #if os(macOS)
                Button("重新读取账号", systemImage: "arrow.clockwise", action: checkLocalAccount)
                    .macSecondaryAction().frame(maxWidth: .infinity, alignment: .trailing)
                #else
                Button("重新读取账号", action: checkLocalAccount).chirpBorderedButtons()
                #endif
            }

            if let attempt = app.pairingAttempt {
                pairingReminder(attempt)
            }

            if !choices.isEmpty {
                ForEach(choices) { account in
                    accountCards(for: account)
                }
            }

            if firstAccount {
                #if os(macOS)
                alternatives
                #else
                firstAccountOptions
                #endif
            } else {
                Divider()
                DisclosureGroup(isExpanded: $showAlternatives) {
                    #if os(macOS)
                    alternatives
                    #else
                    alternatives.padding(.top, 10)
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
            }
        }
        .onAppear { checkLocalAccount() }
        .sheet(item: $review) { target in
            LoginConfirmation(app: app, target: target, recent: recent,
                              paired: target == pairedTarget ? app.pairingAttempt : nil)
        }
        .sheet(item: $discardPending) { choice in
            PendingRemovalConfirmation(review: choice) {
                app.run { try await app.discardPending(choice) }
            }
        }
        .sheet(item: $inspectedIdentity) { target in
            identityDetailsSheet(target)
        }
        .onChange(of: selectedAccount) { review = nil; discardPending = nil }
        .onChange(of: app.busy) { if !app.busy { checkLocalAccount() } }
        .onChange(of: app.pairingAttempt) { checkLocalAccount() }
        .onChange(of: app.pairing == nil) { if app.pairing == nil { checkLocalAccount() } }
    }

    @ViewBuilder private func accountCards(for account: DeviceIdentityStore.AccountChoice) -> some View {
        if let pending = account.target(site: api.site, pending: true), pending != pairedTarget {
            let found = receipt(for: pending.identity)
            #if os(iOS)
            let application = pending.identity.request != nil
            #endif
            VStack(alignment: .leading, spacing: 12) {
                #if os(macOS)
                MacPendingIdentity(identity: pending.identity, state: found?.state) {
                    identityInfoButton(pending)
                }
                .padding(.bottom, 4)
                #else
                HStack(alignment: .top, spacing: 12) {
                    LoginIdentitySummary(identity: pending.identity, recent: nil, size: 46)
                    Spacer(minLength: 4)
                    identityInfoButton(pending)
                }
                HStack(spacing: 6) {
                    if let found {
                        ChirpStatusPill(found.rejected ? "已拒绝" : found.approved ? "已通过，请登录" : "审批中",
                                        tone: found.rejected ? ChirpTheme.danger : found.approved ? ChirpTheme.success : ChirpTheme.warning)
                    } else if application {
                        ChirpStatusPill(pending.identity.registering ? "注册申请" : "恢复申请", tone: ChirpTheme.warning)
                    } else {
                        ChirpStatusPill("含待登录的暂存身份", tone: ChirpTheme.warning)
                    }
                }
                if let found {
                    identifier("申请编号", found.id)
                    identifier("完整指纹", found.fingerprint)
                }
                #endif
                #if os(macOS)
                Divider()
                MacLoginActions {
                    if !(pending.identity.registering && found?.approved == true) {
                        discardButton(pending, account: account)
                    }
                    pendingAction(pending, account: account, receipt: found)
                }
                #else
                pendingAction(pending, account: account, receipt: found)
                if !(pending.identity.registering && found?.approved == true) {
                    discardButton(pending, account: account)
                }
                #endif
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            #if os(macOS)
            .macPanel()
            #else
            .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 16, style: .continuous))
            #endif
            .privacySensitive()
        }
        if let active = account.target(site: api.site, pending: false), active != pairedTarget {
            let alternate = account.pending != nil || app.pairingAttempt != nil
            let primary = !alternate && (account.id == recent?.pin.account || choices.count == 1 || account.id == selectedAccount)
            let action = loginButton(active, account: account, label: alternate ? "使用原有身份登录" : "登录",
                                     identifier: "login-existing", primary: primary)
            #if os(macOS)
            action.macActionRow {
                HStack(spacing: 8) {
                    LoginIdentitySummary(identity: active.identity, recent: recent, size: 48)
                    identityInfoButton(active)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16).macPanel()
            .privacySensitive()
            #else
            VStack(alignment: .leading, spacing: 12) {
                HStack(alignment: .top, spacing: 12) {
                    LoginIdentitySummary(identity: active.identity, recent: recent, size: 48)
                    Spacer(minLength: 4)
                    identityInfoButton(active)
                }
                action
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 16, style: .continuous))
            .privacySensitive()
            #endif
        }
    }

    @ViewBuilder private func pendingAction(_ pending: LoginTarget, account: DeviceIdentityStore.AccountChoice,
                                            receipt: Enrollment.Receipt?) -> some View {
        if pending.identity.request != nil && receipt == nil || receipt?.state == .pending {
            Button {
                select(account)
                checkProgress(pending)
            } label: {
                #if os(macOS)
                Label("查看进度", systemImage: "doc.text.magnifyingglass")
                #else
                Label("查看进度", systemImage: "arrow.clockwise").frame(maxWidth: .infinity)
                #endif
            }
            .controlSize(.large)
            #if os(macOS)
            .macSecondaryAction()
            #else
            .chirpPrimaryAction()
            #endif
            .accessibilityIdentifier("check-application")
        } else if receipt?.rejected != true {
            loginButton(pending, account: account, label: pending.identity.registering ? "激活并登录" : "登录",
                        identifier: "login-pending")
        }
    }

    private func discardButton(_ pending: LoginTarget, account: DeviceIdentityStore.AccountChoice) -> some View {
        let title: LocalizedStringKey = pending.identity.request != nil ? "放弃本机申请" : "放弃暂存身份"
        return Button(role: .destructive) {
            select(account)
            app.run { discardPending = try await app.reviewRemoval(pending) }
        } label: {
            #if os(macOS)
            Label(title, systemImage: "trash")
            #else
            Text(title).frame(maxWidth: .infinity)
            #endif
        }
        #if os(macOS)
        .macDestructiveAction()
        #else
        .phoneAction(.quietDanger, expand: true)
        #endif
        .accessibilityIdentifier("review-discard")
    }

    private func identityInfoButton(_ target: LoginTarget) -> some View {
        Button { inspectedIdentity = target } label: {
            Image(systemName: "info.circle")
                .font(.body)
                .foregroundStyle(ChirpTheme.secondary)
                #if os(iOS)
                .frame(width: 36, height: 36)
                #else
                .frame(width: 28, height: 28)
                #endif
                .contentShape(.circle)
        }
        .buttonStyle(.plain)
        .chirpPlainHover()
        .accessibilityLabel("身份详情")
        #if os(macOS)
        .help(target.identity.request == nil ? "身份详情" : "查看申请编号和完整指纹")
        #endif
    }

    private func identityDetailsSheet(_ target: LoginTarget) -> some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    LoginIdentitySummary(identity: target.identity, recent: recent, size: 52)
                    #if os(macOS)
                    if let request = target.identity.request {
                        MacReferenceValue(title: "申请编号", value: request, share: true)
                        MacReferenceValue(title: "完整指纹", value: target.id.fingerprint.hexString, share: true)
                        Divider()
                    }
                    #else
                    if let request = target.identity.request {
                        DeviceReference(title: "申请编号", value: request)
                    }
                    #endif
                    DeviceReference(title: "账号编号", value: target.id.account.hexString)
                    DeviceReference(title: "设备编号", value: target.id.device.hexString)
                    #if os(macOS)
                    if target.identity.request == nil {
                        DeviceReference(title: "完整指纹", value: target.id.fingerprint.hexString)
                    }
                    #else
                    DeviceReference(title: "完整指纹", value: target.id.fingerprint.hexString)
                    #endif
                }
                .padding(20)
                .privacySensitive()
            }
            .background(ChirpTheme.canvas)
            .navigationTitle("身份详情")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { inspectedIdentity = nil } } }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                Button("完成") { inspectedIdentity = nil }.macSheetFooter()
            }
            #endif
        }
        #if os(macOS)
        .frame(width: 440, height: target.identity.request == nil ? 420 : 472)
        .withPresentationPreferences()
        #endif
        .chirpSheet()
    }

    #if os(iOS)
    private var firstAccountOptions: some View {
        VStack(alignment: .leading, spacing: 14) {
            Button { setup(.register) } label: {
                Label("注册新账号", systemImage: "person.badge.plus").frame(maxWidth: .infinity)
            }
            .controlSize(.large)
            .chirpPrimaryAction()
            .accessibilityIdentifier("start-registration")

            HStack(spacing: 12) {
                Rectangle().fill(ChirpTheme.separator).frame(height: 1)
                Text("已有账号？").font(.footnote.weight(.medium)).foregroundStyle(ChirpTheme.secondary).fixedSize()
                Rectangle().fill(ChirpTheme.separator).frame(height: 1)
            }
            .padding(.top, 4)

            VStack(alignment: .leading, spacing: 8) { existingAccountOptions }
        }
    }
    #endif

    private var alternatives: some View {
        #if os(macOS)
        VStack(spacing: 0) { allOptions }
            .padding(4).macPanel()
        #else
        VStack(alignment: .leading, spacing: 8) { allOptions }
        #endif
    }

    @ViewBuilder private var allOptions: some View {
        option("注册新账号", hint: "首次使用时，先生成离线备份，再提交申请。", method: .register) {
            setup(.register)
        }
        .accessibilityIdentifier("start-registration")
        optionDivider
        existingAccountOptions
    }

    @ViewBuilder private var existingAccountOptions: some View {
        option("由已有设备授权本机", hint: "用已登录的设备扫码，再核对两端的数字。", method: .pair) {
            app.run { try await app.requestDevicePairing() }
        }
        .accessibilityIdentifier("pair-this-device")
        .disabled(app.networkClock.status != .ready || app.pairingAttempt != nil)
        optionDivider
        option("恢复账号", hint: "使用之前保存的恢复文件和恢复密码。", method: .recover) {
            setup(.recover)
        }
        .accessibilityIdentifier("start-recovery")
    }

    private var optionDivider: some View {
        Divider()
            #if os(macOS)
            .padding(.horizontal, 10)
            #endif
    }

    private enum LoginMethod {
        case register, pair, recover

        var colors: ChirpTheme.Swatch {
            switch self {
            case .register: ChirpTheme.teal
            case .pair: (ChirpTheme.accentSubtle, ChirpTheme.accent)
            case .recover: ChirpTheme.violet
            }
        }

        var icon: some View {
            #if os(macOS)
            let pose: GullArtwork.Pose = switch self {
            case .register: .identity
            case .pair: .laptop
            case .recover: .key
            }
            return MacSettingsArt(pose: pose, tint: colors.fill)
            #else
            let symbol = switch self {
            case .register: "person.badge.plus"
            case .pair: "qrcode"
            case .recover: "key.fill"
            }
            return Image(systemName: symbol)
                .font(.title3)
                .foregroundStyle(colors.ink)
                .frame(width: 42, height: 42)
                .background(colors.fill, in: .rect(cornerRadius: 13))
                .accessibilityHidden(true)
            #endif
        }
    }

    private func select(_ account: DeviceIdentityStore.AccountChoice) {
        if account.id != selectedAccount {
            try? app.selectLocalAccount(account.id, on: api)
            selectedAccount = account.id
        }
    }

    @ViewBuilder private func loginButton(_ target: LoginTarget, account: DeviceIdentityStore.AccountChoice? = nil,
                                          label: LocalizedStringKey, identifier: String, primary: Bool = true) -> some View {
        let button = Button {
            if let account { select(account) }
            review = target
        } label: {
            Label(label, systemImage: "lock.open.fill")
                #if os(iOS)
                .frame(maxWidth: .infinity)
                #endif
        }
        .controlSize(.large)
        .accessibilityIdentifier(identifier)
        .disabled(app.networkClock.status != .ready)
        #if os(macOS)
        button.macAction(primary ? .teal : .neutral)
        #else
        if primary { button.chirpPrimaryAction() }
        else { button.chirpBorderedButtons() }
        #endif
    }

    private func checkLocalAccount() {
        do {
            let index = try DeviceIdentityStore.accountIndex(api.site)
            accountsUnavailable = false
            selectedAccount = index.selected
            recent = try? DeviceIdentityStore.recentSignIn(for: api.site)
            let last = recent?.pin.account
            func priority(_ row: DeviceIdentityStore.AccountChoice) -> Int {
                if row.id == last { return 0 }
                if row.id == index.selected { return 1 }
                return row.pending != nil ? 2 : 3
            }
            choices = index.choices.sorted { priority($0) < priority($1) }
        } catch {
            accountsUnavailable = true
            choices = []
            recent = nil
            selectedAccount = nil
        }
    }

    private func option(_ title: LocalizedStringKey, hint: LocalizedStringKey, method: LoginMethod,
                        action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                method.icon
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
                #if os(iOS)
                Spacer(minLength: 0)
                Image(systemName: "chevron.forward").font(.footnote.weight(.semibold))
                    .foregroundStyle(ChirpTheme.icon).accessibilityHidden(true)
                #endif
            }
            .frame(minHeight: 48)
            #if os(macOS)
            .padding(.vertical, 6)
            #else
            .padding(8)
            #endif
        }
        #if os(macOS)
        .buttonStyle(MacNavigationRowStyle())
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
            if attempt.awaitingPickup {
                Text("继续设备配对").font(.headline)
                Text("原设备已授权。请在授权后 5 分钟内领取证书，然后在本机登录。")
            } else if app.pairingSaved == true {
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
            #if os(macOS)
            MacLoginActions {
                if app.pairingSaved == false { removeReminder(attempt) }
                if attempt.awaitingPickup { discardPickup(attempt).macDestructiveAction() }
                pairingAction(attempt)
            }
            #else
            pairingAction(attempt)
            if attempt.awaitingPickup { discardPickup(attempt).chirpBorderedButtons() }
            if app.pairingSaved == false { removeReminder(attempt) }
            #endif
        }
        .privacySensitive()
        .padding(16)
        #if os(macOS)
        .macPanel()
        #else
        .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 16))
        #endif
    }

    @ViewBuilder private func pairingAction(_ attempt: PairingAttempt) -> some View {
        if attempt.awaitingPickup {
            Button {
                app.run { try await app.reviewPairing(attempt, action: .collect) }
            } label: {
                Label("领取证书", systemImage: "person.badge.key.fill")
                    #if os(iOS)
                    .frame(maxWidth: .infinity)
                    #endif
            }
            .controlSize(.large)
            #if os(macOS)
            .macAction(.teal)
            #else
            .chirpPrimaryAction()
            #endif
            .accessibilityIdentifier("collect-certificate")
            .disabled(app.networkClock.status != .ready)
        } else if let pairedTarget {
            loginButton(pairedTarget, label: "检查这次配对并登录", identifier: "login-paired")
        } else {
            Button("检查本机配对身份") { app.run { try await app.reviewPairing(attempt) } }
                .controlSize(.large)
                #if os(macOS)
                .macSecondaryAction()
                #else
                .chirpBorderedButtons()
                #endif
        }
    }

    private func discardPickup(_ attempt: PairingAttempt) -> some View {
        Button("放弃领取", role: .destructive) { confirmDiscardPickup = true }
            .chirpConfirmation("放弃领取？", isPresented: $confirmDiscardPickup) {
                Button("放弃领取", role: .destructive) {
                    app.run { try await app.reviewPairing(attempt, action: .discard) }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("本机将删除待领取记录，服务器上的设备登记会保留。请用原设备核对并撤销这台设备，再重新配对。")
            }
    }

    private func removeReminder(_ attempt: PairingAttempt) -> some View {
        Button("仅移除本机提醒") { confirmDismissal = true }
            #if os(macOS)
            .macStandardAction()
            #endif
            .chirpConfirmation("移除此配对提醒？", isPresented: $confirmDismissal) {
                Button("仅移除本机提醒") {
                    guard app.pairingAttempt == attempt else { return }
                    app.run { try await app.reviewPairing(attempt, action: .dismiss) }
                }
                Button("取消", role: .cancel) {}
            } message: {
                Text("请先核对新设备。移除提醒不会撤销设备的登录权限。")
            }
    }
}

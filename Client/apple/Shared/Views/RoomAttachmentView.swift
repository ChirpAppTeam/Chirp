import SwiftUI
import UniformTypeIdentifiers

private extension View {
    /// On iOS the enclosing phoneAction provides the entire 44 pt target.
    @ViewBuilder func attachmentActionLabel() -> some View {
        #if os(macOS)
        self.roomActionTarget()
        #else
        self
        #endif
    }
}

private extension AttachmentTransferState {
    var title: LocalizedMessage {
        switch phase {
        case .waiting: remoteState == .completed ? "附件可下载" : remoteState == .paused ? "发送方上传已暂停" : "等待发送方上传"
        case .reserving: "正在准备上传"
        case .uploading: "正在上传"
        case .waitingForUpload: "等待发送方完成上传"
        case .downloading: "正在下载"
        case .verifying: "正在校验附件"
        case .completed:
            if remoteState == .expired { "服务器副本已过期，本地仍可用" }
            else if remoteState == .delivered || receipt == .unavailable { "分发已结束，本地仍可用" }
            else if receipt == .sending { "本机已收到，正在发送回执" }
            else if receipt == .retry { "本机已收到，回执未确认" }
            else { "附件已就绪" }
        case .retryableFailure: "传输中断，可以继续"
        case .failed: "附件校验或权限检查失败"
        case .cancelling: "正在确认取消结果"
        case .cancelled: "发送方已取消附件"
        case .expired: "附件已过期"
        case .downloadPaused: "下载已暂停"
        }
    }
}

struct AttachmentComposerStatus: View {
    @ObservedObject var attachments: RoomAttachmentController
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if attachments.isSending {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.mini)
                    MessageText("正在准备或上传附件")
                    Spacer(minLength: 4)
                    Button { attachments.cancelPreparation() } label: { MessageText("取消").attachmentActionLabel() }
                        #if os(macOS)
                        .macAction(.neutral, compact: true)
                        #else
                        .phoneAction(.neutral)
                        #endif
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 12, style: .continuous))
            }
            ForEach(attachments.unpublished) { info in
                VStack(alignment: .leading, spacing: 6) {
                    Text(verbatim: info.name).font(.caption.weight(.medium)).foregroundStyle(ChirpTheme.ink)
                        .lineLimit(2).truncationMode(.middle)
                    if let state = attachments.states[info.id] { MessageText(state.title) }
                    AttachmentTransferActions(info: info, attachments: attachments)
                }
                .padding(.horizontal, 12).padding(.vertical, 8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(ChirpTheme.surfaceSubtle, in: .rect(cornerRadius: 12, style: .continuous))
            }
            if attachments.states.values.contains(where: \.busy) {
                if attachments.networkPolicy == .paused { MessageText("语音优先：附件传输已暂停") }
                else if attachments.networkPolicy == .constrained { MessageText("语音优先：附件正在低速传输") }
            }
            if let error = attachments.error { ChirpFailureNotice(error, dismiss: attachments.dismissError) }
        }
        .font(.caption).foregroundStyle(ChirpTheme.secondary)
    }
}

private struct AttachmentTransferActions: View {
    let info: AttachmentInfo
    @ObservedObject var attachments: RoomAttachmentController
    private var state: AttachmentTransferState? { attachments.states[info.id] }
    private var hasActions: Bool {
        attachments.canRetry(info) || attachments.canCancel(info) || (state?.pendingUpload != true && state?.busy == true)
    }
    var body: some View {
        if hasActions {
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { buttons }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 6) { buttons }
            }
            .font(.callout.weight(.medium))
            #if os(macOS)
            .macAction(.neutral, compact: true)
            #else
            .phoneAction(.neutral)
            #endif
        }
    }
    @ViewBuilder private var buttons: some View {
        if attachments.canRetry(info) {
            Button { attachments.retry(info) } label: {
                let action: LocalizedMessage = state?.receipt == .retry ? "重试回执" : state?.pendingUpload == true ? "重试上传" : "继续下载"
                MessageLabel(action, systemImage: "arrow.clockwise").attachmentActionLabel()
            }
        }
        if attachments.canCancel(info) {
            Button { attachments.cancelUpload(info) } label: {
                MessageLabel(state?.phase == .cancelling ? "重试取消" : "取消上传", systemImage: "xmark").attachmentActionLabel()
            }
        }
        if state?.pendingUpload != true, state?.busy == true {
            Button { attachments.pauseDownload(info) } label: { MessageLabel("暂停下载", systemImage: "pause").attachmentActionLabel() }
        }
    }
}

struct AttachmentThumbnailButton: View {
    let image: CGImage
    let canOpen: Bool
    let open: () -> Void
    #if os(iOS)
    private let style = ChirpInteractiveCardStyle(radius: 12, showsIdleBorder: true)
    #endif

    var body: some View {
        Button(action: open) {
            Image(decorative: image, scale: 1)
                .resizable().scaledToFit()
                #if os(macOS)
                .clipShape(MacCardButtonStyle.shape)
                #else
                .clipShape(style.shape)
                #endif
                .overlay(alignment: .bottomTrailing) {
                    if canOpen {
                        ViewThatFits {
                            expandIcon.fixedSize()
                            Color.clear
                        }
                        .allowsHitTesting(false)
                    }
                }
        }
        #if os(macOS)
        .buttonStyle(MacCardButtonStyle(surface: .thumbnail))
        #else
        .buttonStyle(style)
        #endif
        .disabled(!canOpen)
        .messageAccessibilityLabel("查看图片")
        .help("查看图片")
    }

    private var expandIcon: some View {
        Image(systemName: "arrow.up.left.and.arrow.down.right")
            .font(.caption2.weight(.semibold))
            .foregroundStyle(ChirpTheme.ink)
            .frame(width: 28, height: 28)
            .glassEffect(.regular, in: .circle)
            .padding(8)
            .accessibilityHidden(true)
    }
}

struct RoomAttachmentRow: View {
    private var detailFont: Font {
        #if os(macOS)
        .callout
        #else
        .footnote
        #endif
    }

    let info: AttachmentInfo
    @ObservedObject var attachments: RoomAttachmentController
    @State private var thumbnail: AttachmentImage?
    @State private var showsExportFolder = false
    @State private var saving = false
    @State private var saved = false
    @State private var folderError: ClientFailure?
    private var state: AttachmentTransferState? { attachments.states[info.id] }
    private var number: Int { Int((state?.progress ?? 0) * 100) }
    private var canOpen: Bool {
        attachments.available(info) && state?.busy != true && state?.phase != .cancelling
            && state?.phase != .failed && state?.phase != .retryableFailure && state?.phase != .downloadPaused
            && (state?.cached == true || state?.remoteState == .completed)
    }
    private var fileSymbol: String {
        if info.isImage { return "photo.fill" }
        switch (info.name as NSString).pathExtension.lowercased() {
        case "pdf": return "doc.richtext.fill"
        case "zip", "gz", "tar", "7z", "rar": return "archivebox.fill"
        case "mp3", "m4a", "wav", "flac", "aac", "ogg": return "waveform"
        case "mp4", "mov", "mkv", "webm": return "film"
        case "txt", "md", "json", "csv", "log": return "doc.text.fill"
        default: return "doc.fill"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 11) {
            if let thumbnail, attachments.available(info) {
                AttachmentThumbnailButton(image: thumbnail.image, canOpen: canOpen) {
                    Task { await attachments.showPreview(info) }
                }
                // Limit the space offered to the button so its outline follows the fitted image.
                .frame(maxWidth: 256, maxHeight: 184)
            }
            HStack(spacing: 11) {
                Image(systemName: fileSymbol)
                    #if os(iOS)
                    .font(.body.weight(.semibold))
                    #else
                    .font(.system(size: 16, weight: .semibold))
                    #endif
                    .foregroundStyle(ChirpTheme.accent)
                    .frame(width: 38, height: 38)
                    .background(ChirpTheme.accentSubtle, in: .rect(cornerRadius: 11, style: .continuous))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    Text(verbatim: info.name)
                        #if os(iOS)
                        .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
                        #else
                        .lineLimit(2)
                        .truncationMode(.middle).textSelection(.enabled)
                        #endif
                        .help(Text(verbatim: info.name))
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(ChirpTheme.ink)
                    #if os(iOS)
                    Text(info.size, format: .byteCount(style: .file, spellsOutZero: false))
                        .font(detailFont.monospacedDigit()).foregroundStyle(ChirpTheme.secondary)
                    #else
                    Text(verbatim: ByteCountFormatter.string(fromByteCount: info.size, countStyle: .file))
                        .font(detailFont.monospacedDigit())
                        .foregroundStyle(ChirpTheme.secondary)
                    #endif
                }
                Spacer(minLength: 0)
            }
            if let state {
                let completedReady = state.phase == .completed && attachments.available(info)
                MessageText(state.title)
                    .font(detailFont)
                    .foregroundStyle(state.receipt == .retry ? ChirpTheme.warning.foreground :
                        state.failed ? ChirpTheme.danger.foreground : (completedReady ? ChirpTheme.success.foreground : ChirpTheme.secondary))
                if state.busy, state.phase != .cancelling {
                    VStack(alignment: .leading, spacing: 5) {
                        ProgressView(value: state.progress)
                            .tint(ChirpTheme.accent)
                        MessageText(state.pendingUpload ? "本机上传 · \(number)%" : "传输中 · \(number)%")
                            #if os(macOS)
                            .font(detailFont.monospacedDigit())
                            #else
                            .font(.caption.monospacedDigit())
                            #endif
                            .foregroundStyle(ChirpTheme.secondary)
                    }
                }
                if state.delivery != nil || (state.remoteState?.distributionEnded == false && state.expiresAt != nil) {
                    AttachmentDeliveryView(info: info, attachments: attachments, state: state)
                }
            }
            if !attachments.available(info), state?.phase != .cancelled, state?.phase != .expired {
                MessageText("附件缓存已清理").font(detailFont).foregroundStyle(ChirpTheme.secondary)
            }
            AttachmentTransferActions(info: info, attachments: attachments)
            if canOpen {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { openButtons }.fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 6) { openButtons }
                }
                .font(.callout.weight(.medium))
                #if os(macOS)
                .macAction(.secondary, compact: true)
                #else
                .phoneAction()
                #endif
                .tint(ChirpTheme.accent)
                if saving {
                    ProgressView("正在保存…").controlSize(.small)
                } else if saved {
                    Label("已保存到所选文件夹", systemImage: "checkmark.circle")
                        .font(detailFont).foregroundStyle(ChirpTheme.accent)
                } else {
                    Text("另存的文件不受房间加密保护，离开后仍会保留。")
                        .font(detailFont).foregroundStyle(ChirpTheme.secondary)
                }
                if let folderError { ChirpFailureNotice(folderError) { self.folderError = nil } }
            } else if attachments.available(info), state?.phase == .waiting, state?.outgoing != true {
                Button { Task { await attachments.download(info) } } label: {
                    MessageLabel("下载附件", systemImage: "arrow.down").attachmentActionLabel()
                }
                .font(.callout.weight(.medium))
                #if os(macOS)
                .macAction(.secondary, compact: true)
                #else
                .phoneAction()
                #endif
                .tint(ChirpTheme.accent)
            }
        }
        .padding(13)
        .frame(maxWidth: 310, alignment: .leading)
        #if os(macOS)
        .macPanel()
        #else
        .phonePanel(radius: 16)
        #endif
        .task(id: attachments.revision) {
            thumbnail = nil
            guard info.hasThumbnail else { return }
            let token = attachments.revision
            let image = await attachments.thumbnail(info)
            if !Task.isCancelled, attachments.revision == token, attachments.available(info) { thumbnail = image }
        }
        .onDisappear { thumbnail = nil }
        #if os(iOS)
        .preference(key: PhoneChatCover.self, value: showsExportFolder)
        #endif
        .fileImporter(isPresented: $showsExportFolder, allowedContentTypes: [.folder]) { result in
            switch result {
            case .success(let directory):
                saving = true
                Task {
                    saved = await attachments.export(info, to: directory)
                    saving = false
                }
            case .failure(let error):
                if (error as? CocoaError)?.code != .userCancelled {
                    folderError = .capture(error, fallback: .attachmentTransferFailed)
                }
            }
        }
        .privacySensitive()
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("room-chat-attachment")
    }

    @ViewBuilder private var openButtons: some View {
        if info.isImage {
            Button { Task { await attachments.showPreview(info) } } label: {
                MessageLabel("查看图片", systemImage: "arrow.up.left.and.arrow.down.right").attachmentActionLabel()
            }
        }
        Button {
            saved = false
            folderError = nil
            Task { if await attachments.prepareExport(info) { showsExportFolder = true } }
        } label: {
            MessageLabel("保存到文件夹", systemImage: "square.and.arrow.down").attachmentActionLabel()
        }
        .disabled(saving)
    }
}

private struct AttachmentDeliveryView: View {
    let info: AttachmentInfo
    @ObservedObject var attachments: RoomAttachmentController
    let state: AttachmentTransferState
    @Environment(\.locale) private var locale
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.isEnabled) private var enabled
    @State private var expanded = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if state.remoteState?.distributionEnded == false, let expires = state.expiresAt {
                TimelineView(.periodic(from: .now, by: 1)) { time in
                    let remaining = max(0, expires - Int64(time.date.timeIntervalSince1970))
                    MessageText(remaining > 0 ? "附件有效期还剩 \(Duration.seconds(remaining).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated).locale(locale)))" : "已到有效期，等待更新")
                }
            }
            if let delivery = state.delivery {
                let reading = expanded && enabled && scenePhase == .active && state.remoteState?.distributionEnded == true
                DisclosureGroup(isExpanded: $expanded) {
                    VStack(alignment: .leading, spacing: 6) {
                        MessageText("确认表示接收端已校验并写入本机。离线或失去接收资格等情况会计入跳过。")
                    }
                    .fixedSize(horizontal: false, vertical: true)
                } label: {
                    MessageText("已确认 \(String(delivery.received)) · 等待 \(String(delivery.pending)) · 跳过 \(String(delivery.skipped))")
                        .fixedSize(horizontal: false, vertical: true)
                        #if os(iOS)
                        .frame(minHeight: 44)
                        #endif
                }
                #if os(macOS)
                .disclosureGroupStyle(MacFormDisclosureStyle())
                #endif
                .accessibilityIdentifier("attachment-delivery")
                .task(id: reading) {
                    if reading { await attachments.watchDelivery(info) }
                }
            }
        }
        .font(.caption.monospacedDigit())
        .foregroundStyle(ChirpTheme.secondary)
    }

}

struct AttachmentPreviewPresenter: View {
    @ObservedObject var attachments: RoomAttachmentController
    var body: some View {
        Color.clear.frame(width: 0, height: 0)
            .sheet(item: $attachments.preview) { preview in
                AttachmentPreviewView(preview: preview).chirpSheet()
            }
    }
}

private struct AttachmentPreviewView: View {
    let preview: AttachmentPreview
    @Environment(\.dismiss) private var dismiss
    @State private var zoom: CGFloat = 1
    @GestureState private var magnification: CGFloat = 1

    private func bounded(_ scale: CGFloat) -> CGFloat { min(max(scale, 1), 6) }

    #if os(macOS)
    @ViewBuilder private var zoomControls: some View {
        Button { zoom = bounded(zoom / 2) } label: {
            Label("缩小", systemImage: "minus.magnifyingglass").labelStyle(.iconOnly).frame(width: 36, height: 36)
        }
        .buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 10, style: .continuous), tone: .neutral))
        .disabled(zoom == 1).help("缩小")
        let scale = Text(bounded(zoom * magnification), format: .percent.precision(.fractionLength(0)))
        scale
            .monospacedDigit().foregroundStyle(ChirpTheme.secondary)
            .frame(minWidth: 44)
            .accessibilityLabel("相对窗口的缩放比例").accessibilityValue(scale)
        Button("适合窗口") { zoom = 1 }
            .disabled(zoom == 1).help("适合窗口")
        Button { zoom = bounded(zoom * 2) } label: {
            Label("放大", systemImage: "plus.magnifyingglass").labelStyle(.iconOnly).frame(width: 36, height: 36)
        }
        .buttonStyle(ChirpButtonStyle(shape: RoundedRectangle(cornerRadius: 10, style: .continuous), tone: .neutral))
        .disabled(zoom == 6).help("放大")
    }

    private var done: some View {
        Button("完成") { dismiss() }
    }
    #endif

    var body: some View {
        NavigationStack {
            GeometryReader { proxy in
                let scale = bounded(zoom * magnification)
                let image = preview.image.image
                let fit = min(proxy.size.width / CGFloat(image.width), proxy.size.height / CGFloat(image.height))
                ScrollView([.horizontal, .vertical]) {
                    Image(decorative: image, scale: 1).resizable()
                        .frame(width: CGFloat(image.width) * fit * scale, height: CGFloat(image.height) * fit * scale)
                        .accessibilityLabel(Text(verbatim: preview.info.name))
                        .onTapGesture(count: 2) { zoom = zoom == 1 ? 2 : 1 }
                }
                .defaultScrollAnchor(.center)
                .simultaneousGesture(MagnifyGesture()
                    .updating($magnification) { value, state, _ in state = value.magnification }
                    .onEnded { zoom = bounded(zoom * $0.magnification) })
            }
            .navigationTitle(Text(verbatim: preview.info.name))
            .background(ChirpTheme.roomDetailCanvas)
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) { PhoneSheetMute() }
                ToolbarItemGroup(placement: .bottomBar) {
                    Button("缩小", systemImage: "minus.magnifyingglass") { zoom = bounded(zoom / 2) }
                        .disabled(zoom == 1).help("缩小")
                    Spacer()
                    let scale = Text(bounded(zoom * magnification), format: .percent.precision(.fractionLength(0)))
                    Button { zoom = 1 } label: {
                        HStack(spacing: 6) {
                            Image(systemName: "arrow.down.right.and.arrow.up.left")
                            scale.monospacedDigit()
                        }
                        .font(.subheadline.weight(.medium))
                    }
                    .disabled(zoom == 1)
                    .accessibilityLabel("适应屏幕")
                    .accessibilityValue(scale)
                    .help("适应屏幕")
                    Spacer()
                    Button("放大", systemImage: "plus.magnifyingglass") { zoom = bounded(zoom * 2) }
                        .disabled(zoom == 6).help("放大")
                }
                ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
            }
            #else
            .safeAreaInset(edge: .top, spacing: 0) {
                Text(verbatim: preview.info.name).font(.headline).lineLimit(2).truncationMode(.middle)
                    .textSelection(.enabled).help(Text(verbatim: preview.info.name))
                    .frame(maxWidth: .infinity, alignment: .leading).padding(16).background(ChirpTheme.raised)
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) {
                        MacSheetMute()
                        zoomControls
                        Spacer(minLength: 0)
                        done
                    }
                    VStack(spacing: 12) {
                        HStack(spacing: 10) { zoomControls }
                        HStack { MacSheetMute(); Spacer(); done }
                    }
                }.macSheetFooter()
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 360, idealWidth: 720, minHeight: 320, idealHeight: 540)
        #endif
        .privacySensitive()
    }
}

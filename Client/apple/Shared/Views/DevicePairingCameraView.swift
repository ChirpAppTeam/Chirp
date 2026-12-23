@preconcurrency import AVFoundation
import ChirpMLS
import Observation
import SwiftUI
import Vision

struct DevicePairingCameraView: View {
    var serverInvite = false
    let onCode: @MainActor (String) -> Void
    let choosePhoto: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    #if os(iOS)
    @Environment(\.openURL) private var openURL
    #endif
    @State private var camera = PairingCameraModel()
    @State private var delivered = false
    @State private var retry = 0

    private func importPhoto() {
        guard !delivered else { return }
        delivered = true
        camera.stop()
        choosePhoto()
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 18) {
                    if let session = camera.session {
                        MessageText("请将一个 Chirp 二维码放入取景框")
                            #if os(iOS)
                            .font(.headline).foregroundStyle(ChirpTheme.ink)
                            #endif
                        PairingCameraPreview(session: session)
                            .aspectRatio(1, contentMode: .fit)
                            .frame(maxWidth: 380)
                            .clipShape(.rect(cornerRadius: 18))
                            .overlay {
                                // Give the white guide a dark edge even over a white QR code.
                                RoundedRectangle(cornerRadius: 14)
                                    .strokeBorder(ChirpTheme.overlay, lineWidth: 6)
                                    .overlay {
                                        RoundedRectangle(cornerRadius: 12)
                                            .strokeBorder(.white, lineWidth: 2).padding(2)
                                    }
                                    .padding(16).allowsHitTesting(false)
                            }
                            .messageAccessibilityLabel("二维码取景框")
                    } else if camera.failed {
                        #if os(iOS)
                        Image(systemName: "camera.fill").font(.largeTitle).foregroundStyle(ChirpTheme.accent)
                            .frame(width: 76, height: 76).background(ChirpTheme.hero, in: .circle)
                            .accessibilityHidden(true)
                        Text("无法使用摄像头").font(.title2.bold()).foregroundStyle(ChirpTheme.ink)
                        if AVCaptureDevice.authorizationStatus(for: .video) == .denied {
                            Text("请在系统设置中允许 Chirp 使用摄像头。")
                                .foregroundStyle(ChirpTheme.secondary)
                            Button("打开系统设置") {
                                if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                            }
                            .loginAction(serverInvite ? .teal : .primary)
                        } else {
                            Text("可以从照片中选择一张含有二维码的图片。")
                                .foregroundStyle(ChirpTheme.secondary)
                        }
                        if !serverInvite {
                            Button(action: choosePhoto) {
                                Label("从照片选择", systemImage: "photo.on.rectangle")
                                    .frame(maxWidth: .infinity).contentShape(.rect)
                            }
                            .loginAction(AVCaptureDevice.authorizationStatus(for: .video) == .denied ? .secondary : .primary)
                            .accessibilityIdentifier("camera-choose-photo")
                        }
                        if AVCaptureDevice.authorizationStatus(for: .video) == .authorized {
                            Button("重试") { retry += 1 }.phoneAction(.neutral, expand: true)
                        }
                        #else
                        Image(systemName: "camera.fill").font(.largeTitle).foregroundStyle(ChirpTheme.accent)
                            .frame(width: 68, height: 68).background(ChirpTheme.hero, in: .circle)
                            .accessibilityHidden(true)
                        Text("无法使用摄像头").font(.title2.bold())
                        let denied = AVCaptureDevice.authorizationStatus(for: .video) == .denied
                        if denied {
                            MacPermissionHelp(message: "在「隐私与安全性」→「摄像头」中允许 Chirp 访问。")
                        } else {
                            Text("请检查摄像头是否已连接，或是否被其他应用占用。")
                                .foregroundStyle(ChirpTheme.secondary)
                        }
                        Button("重试", systemImage: "arrow.clockwise") { retry += 1 }
                            .macAction(denied ? .neutral : .secondary)
                        #endif
                    } else {
                        ProgressView("正在准备摄像头…")
                    }
                }
                .controlSize(.large)
                .multilineTextAlignment(.center)
                .padding(24)
                #if os(iOS)
                .frame(maxWidth: 460)
                #endif
                .frame(maxWidth: .infinity)
            }
            .defaultScrollAnchor(.center, for: .alignment)
            .background(ChirpTheme.canvas)
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .messageNavigationTitle("扫描二维码")
            #if os(macOS)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                LoginActions {
                    Button("取消", role: .cancel) { dismiss() }
                        .keyboardShortcut(.cancelAction)
                    Button(action: importPhoto) {
                        Label("导入二维码图片", systemImage: "photo")
                    }
                    .macAction(.teal)
                    .accessibilityIdentifier("camera-import-code")
                }.macSheetFooter()
            }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if serverInvite {
                    Button(action: importPhoto) {
                        Label("从照片选择", systemImage: "photo.on.rectangle")
                    }
                    .loginAction(.teal)
                    .accessibilityIdentifier("camera-choose-photo")
                    .phoneFooter()
                }
            }
            .toolbar {
                ToolbarItem(placement: .primaryAction) { PhoneSheetMute() }
                ToolbarItem(placement: .cancellationAction) {
                    Button { dismiss() } label: { MessageText("取消") }.keyboardShortcut(.cancelAction)
                }
            }
            #endif
        }
        #if os(macOS)
        .frame(minWidth: 420, idealWidth: 480, minHeight: 400, idealHeight: 540)
        #endif
        // The system camera permission prompt can temporarily make the scene inactive.
        .task(id: scenePhase == .background ? nil : retry) {
            guard scenePhase != .background else { camera.stop(); return }
            guard !delivered else { return }
            await camera.start { value in
                guard !delivered else { return }
                delivered = true; camera.stop(); onCode(value)
            }
        }
        .onDisappear { camera.stop() }
    }
}

@MainActor @Observable
private final class PairingCameraModel {
    private(set) var failed = false
    private(set) var session: AVCaptureSession?
    @ObservationIgnored private var capture: PairingCameraCapture?
    @ObservationIgnored private var generation = UUID()

    func start(onCode: @escaping @MainActor @Sendable (String) -> Void) async {
        guard capture == nil else { return }
        failed = false
        let token = UUID()
        generation = token
        let allowed = await AVCaptureDevice.requestAccess(for: .video)
        guard !Task.isCancelled, generation == token else { return }
        guard allowed else { failed = true; return }
        let value = PairingCameraCapture { [weak self] value in
            Task { @MainActor [weak self] in
                guard self?.generation == token else { return }
                onCode(value)
            }
        }
        capture = value
        do {
            try await value.start()
            guard generation == token else { return }
            try Task.checkCancellation()
            // Attaching the preview adds a connection to the session.
            session = value.session
        } catch {
            guard generation == token else { return }
            if !Task.isCancelled {
                failed = true
            }
            stop()
        }
    }

    func stop() {
        generation = UUID()
        session = nil
        capture?.stop()
        capture = nil
    }
}

// All capture configuration and lifecycle writes run on controlQueue. Frame
// state is confined to frameQueue; only decoded public request text leaves it.
private final class PairingCameraCapture: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate, @unchecked Sendable {
    let session = AVCaptureSession()
    private static let controlQueue = DispatchQueue(label: "cn.youzifeile.chirp.pairing-camera")
    private let frameQueue = DispatchQueue(label: "cn.youzifeile.chirp.pairing-qr")
    private let onCode: @Sendable (String) -> Void
    private var delivered = false
    private var lastFrame: TimeInterval = 0

    init(onCode: @escaping @Sendable (String) -> Void) {
        self.onCode = onCode
    }

    func start() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            Self.controlQueue.async { [self] in
                do {
                    try configure()
                    session.startRunning()
                    guard session.isRunning else { throw DevicePairingError.cameraUnavailable }
                    continuation.resume()
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    private func configure() throws {
        guard let device = AVCaptureDevice.default(for: .video) else { throw DevicePairingError.cameraUnavailable }
        let input = try AVCaptureDeviceInput(device: device)
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.setSampleBufferDelegate(self, queue: frameQueue)
        session.beginConfiguration()
        defer { session.commitConfiguration() }
        #if os(iOS)
        session.automaticallyConfiguresApplicationAudioSession = false
        #endif
        session.sessionPreset = .medium
        guard session.canAddInput(input) else { throw DevicePairingError.cameraUnavailable }
        session.addInput(input)
        guard session.canAddOutput(output) else { throw DevicePairingError.cameraUnavailable }
        session.addOutput(output)
    }

    func stop() {
        Self.controlQueue.async { [self] in
            session.stopRunning()
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        let now = Date.timeIntervalSinceReferenceDate
        guard !delivered, now - lastFrame >= 0.25, let image = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        lastFrame = now
        let request = VNDetectBarcodesRequest(); request.symbologies = [.qr]
        do {
            try VNImageRequestHandler(cvPixelBuffer: image).perform([request])
            let values = (request.results ?? []).compactMap(\.payloadStringValue)
            guard values.count == 1, let value = values.first, value.utf8.count <= 4096, value.hasPrefix("chirp://") else { return }
            delivered = true; onCode(value)
        } catch { /* A blurred frame can be retried without authorizing anything. */ }
    }
}

#if os(iOS)
private struct PairingCameraPreview: UIViewRepresentable {
    let session: AVCaptureSession
    func makeUIView(context: Context) -> PairingPreviewUIView {
        let view = PairingPreviewUIView(); view.preview.session = session; view.preview.videoGravity = .resizeAspectFill
        return view
    }
    func updateUIView(_ uiView: PairingPreviewUIView, context: Context) {
        if uiView.preview.session !== session { uiView.preview.session = session }
    }
}
private final class PairingPreviewUIView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var preview: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
}
#elseif os(macOS)
private struct PairingCameraPreview: NSViewRepresentable {
    let session: AVCaptureSession
    func makeNSView(context: Context) -> NSView {
        let view = NSView(); view.wantsLayer = true
        let preview = AVCaptureVideoPreviewLayer(session: session); preview.videoGravity = .resizeAspectFill
        view.layer = preview
        return view
    }
    func updateNSView(_ nsView: NSView, context: Context) {
        if let preview = nsView.layer as? AVCaptureVideoPreviewLayer, preview.session !== session {
            preview.session = session
        }
    }
}
#endif

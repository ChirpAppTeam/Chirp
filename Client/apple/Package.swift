// swift-tools-version: 6.4
import PackageDescription

// Tests compile the same models and MLS coordinator used by both app targets.
// Run scripts/prepare-mls.sh before resolving this package.
let package = Package(
    name: "ChirpCoreChecks",
    defaultLocalization: "en",
    platforms: [.macOS("27.0"), .iOS("27.0")],
    dependencies: [.package(path: "MLS")],
    targets: [
        .target(name: "ChirpCore", dependencies: [.product(name: "ChirpMLS", package: "MLS")], path: "Shared",
                exclude: ["Brand.xcassets", "ChirpApp.swift", "LiveKitCallMedia.swift", "LiveKitAudioHardware.swift", "ContentView.swift", "CaptureAudioProcessor.swift", "AudioPreset+LiveKit.swift", "AudioPresetSettingsView.swift", "Views"],
                sources: ["ClientLog.swift", "ChirpLogStore.swift", "AuthorizationAuthority.swift", "LicenseNotices.swift", "LoginIdentity.swift", "RoomReports.swift", "RoomSecurity.swift", "TrustBook.swift", "StatusDirectory.swift", "DevicePairingProtocol.swift", "DevicePairingSession.swift", "DevicePairingImages.swift", "IdentitySetup.swift", "RecoveryFile.swift", "RoomIdentity.swift", "SocialIdentity.swift", "DeviceIdentityStore.swift", "ClientStateSync.swift", "AvatarImage.swift", "MemberAvatars.swift", "ProfileDraft.swift", "HTTPEventStream.swift", "GroupTransport.swift", "RoomRotation.swift", "SmoothRoomJoin.swift", "MicrophoneAuthorization.swift", "MicrophoneSample.swift", "CallAudio.swift", "CallTrackDiagnostics.swift", "CallState.swift", "CallDependencies.swift", "CallController.swift", "ApplicationSession.swift", "Localization.swift", "ClientError.swift", "ServerConnection.swift", "ClientVersion.swift", "APIClient.swift", "NativeAdministration.swift", "AudioPreset.swift", "VoiceActivation.swift", "ClientLogin.swift", "NetworkClock.swift", "MediaLease.swift", "GroupSession.swift", "RoomChat.swift", "RoomAudioPlayback.swift", "RoomPresenceSounds.swift", "AttachmentCrypto.swift", "AttachmentCache.swift", "AttachmentImages.swift", "AttachmentTransport.swift", "AttachmentBandwidth.swift", "AttachmentTransfer.swift", "AttachmentPhotoSource.swift", "RoomAttachmentController.swift"],
                resources: [.process("Resources")]),
        .testTarget(name: "ChirpCoreTests", dependencies: ["ChirpCore", .product(name: "ChirpMLS", package: "MLS")], path: "Tests",
                    resources: [.process("RoomFixtures/adding.json"), .process("RoomFixtures/switch.json"),
                                .process("RoomFixtures/waiting.json"),
                                .process("SecurityFixtures/trust-store.json"),
                                .process("SecurityFixtures/three.json"),
                                .process("SecurityFixtures/rotation.json"),
                                .process("SecurityFixtures/rotation-clock.json"),
                                .process("SecurityFixtures/reports.json"),
                                .process("SecurityFixtures/relay.json"),
                                .process("SecurityFixtures/directory.json")]),
    ]
)

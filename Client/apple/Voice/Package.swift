// swift-tools-version: 6.4
import PackageDescription

let package = Package(
    name: "VoiceCore",
    platforms: [.macOS("27.0"), .iOS("27.0")],
    products: [.library(name: "VoiceCore", targets: ["VoiceCore"])],
    dependencies: [.package(path: "../MLS")],
    targets: [
        .target(name: "VoiceCore", dependencies: [.product(name: "ChirpMLS", package: "MLS")], path: ".",
                exclude: ["ChirpVoiceReceiver.mm", "include", "LiveKitAdapter", "Tests"],
                sources: ["VoiceSession.swift"]),
        .testTarget(name: "VoiceCoreTests", dependencies: ["VoiceCore", .product(name: "ChirpMLS", package: "MLS")], path: "Tests"),
    ]
)

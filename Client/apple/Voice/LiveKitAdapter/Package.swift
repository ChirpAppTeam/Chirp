// swift-tools-version: 6.4
import PackageDescription

let package = Package(
    name: "ChirpVoiceAdapter",
    platforms: [.macOS("27.0"), .iOS("27.0")],
    products: [.library(name: "ChirpVoiceAdapter", targets: ["ChirpVoiceAdapter"])],
    dependencies: [
        .package(path: ".."),
        .package(path: "../../Vendor/client-sdk-swift-2.21.0"),
    ],
    targets: [
        .target(name: "ChirpVoiceAdapter", dependencies: [
            .product(name: "VoiceCore", package: "Voice"),
            .product(name: "LiveKit", package: "client-sdk-swift-2.21.0"),
        ]),
    ]
)

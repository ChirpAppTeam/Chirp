// swift-tools-version: 6.4
import PackageDescription

let package = Package(
    name: "ChirpMLS",
    platforms: [.macOS("27.0"), .iOS("27.0")],
    products: [.library(name: "ChirpMLS", targets: ["ChirpMLS"])],
    dependencies: [
        .package(url: "https://github.com/apple/swift-nio-http2.git", exact: "1.46.1"),
        .package(url: "https://github.com/apple/swift-nio.git", from: "2.106.0"),
    ],
    targets: [
        .binaryTarget(name: "ChirpMLSNative", path: "Artifacts/ChirpMLSNative.xcframework"),
        .target(name: "ChirpMLS", dependencies: [
            "ChirpMLSNative", .product(name: "NIOCore", package: "swift-nio"), .product(name: "NIOEmbedded", package: "swift-nio"),
            .product(name: "NIOHPACK", package: "swift-nio-http2"), .product(name: "NIOHTTP2", package: "swift-nio-http2"),
        ], resources: [.copy("Resources/ThirdPartyNotices.txt")]),
        .testTarget(name: "ChirpMLSTests", dependencies: ["ChirpMLS"], resources: [.copy("Fixtures")]),
    ]
)

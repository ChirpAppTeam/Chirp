import CoreGraphics
import CryptoKit
import Foundation
import ImageIO
import UniformTypeIdentifiers

struct PreparedAvatar: Sendable {
    let data: Data
    let image: CGImage
}

// New sign-ins reference the normalized PNG by its revision. Keep accepting
// inline JPEGs until the next verified download replaces the old preview.
struct SignInPortrait: Equatable, Sendable {
    let revision: Data
    let legacyJPEG: Data?

    init?(revision: Data, legacyJPEG: Data? = nil) {
        guard revision.count == 48 else { return nil }
        if let legacyJPEG, !(1...3_072).contains(legacyJPEG.count) { return nil }
        self.revision = revision
        self.legacyJPEG = legacyJPEG
    }
}

enum AvatarImage {
    static let fileLimit = 5_000_000
    // Covers the 78 pt preview at 3×. Even uncompressed RGBA fits the tunnel.
    static let size = 240
    static let byteLimit = 240 * 1024
    static let types: [UTType] = [.jpeg, .png, .heic, .heif]

    @concurrent static func load(_ url: URL) async throws -> PreparedAvatar {
        guard url.isFileURL else { throw ClientFailure(.avatarInvalid) }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
            throw ClientFailure(.avatarInvalid)
        }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var bytes = Data()
        while let chunk = try handle.read(upToCount: min(64 * 1024, fileLimit - bytes.count)), !chunk.isEmpty {
            try Task.checkCancellation()
            bytes.append(chunk)
            guard bytes.count < fileLimit else { throw ClientFailure(.avatarTooLarge) }
        }
        return try prepare(bytes)
    }

    static func prepare(_ data: Data) throws -> PreparedAvatar {
        guard data.count < fileLimit else { throw ClientFailure(.avatarTooLarge) }
        let (source, width, height) = try inspect(data, allowed: types)
        guard width <= 8192, height <= 8192, width * height <= 32_000_000 else {
            throw ClientFailure(.avatarDimensions)
        }
        // Apply orientation before cropping. Never use a possibly unrelated embedded preview.
        let longest = max(width, height)
        let image = try thumbnail(source, limit: min(longest, longest * size / min(width, height)))
        try Task.checkCancellation()
        // Clip the oriented image directly into a fresh sRGB bitmap. A CGImage
        // subimage can address the wrong pixels in a rotated HEIC on iOS.
        guard let rgb = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: rgb, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else {
            throw ClientFailure(.avatarInvalid)
        }
        let edge = CGFloat(size)
        let scale = edge / CGFloat(min(image.width, image.height))
        let w = CGFloat(image.width) * scale, h = CGFloat(image.height) * scale
        context.setBlendMode(.copy)
        context.interpolationQuality = .high
        context.draw(image, in: CGRect(x: (edge - w) / 2, y: (edge - h) / 2, width: w, height: h))

        guard let preview = context.makeImage() else { throw ClientFailure(.avatarInvalid) }
        return try PreparedAvatar(data: encodePNG(preview), image: preview)
    }

    private static func encodePNG(_ image: CGImage) throws -> Data {
        let output = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(output, UTType.png.identifier as CFString, 1, nil) else {
            throw ClientFailure(.avatarInvalid)
        }
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination), output.length <= byteLimit else { throw ClientFailure(.avatarInvalid) }
        return output as Data
    }

    @concurrent static func downloaded(_ data: Data, revision: Data, limit: Int, cachePixels: Bool = true) async throws -> CGImage {
        guard data.count <= byteLimit else { throw ClientFailure(.avatarInvalid) }
        guard Data(SHA384.hash(data: data)) == revision else {
            throw ClientFailure(.invalidResponse)
        }
        // Once the digest matches, a malformed image cannot improve on retry.
        let (source, width, height) = try inspect(data, allowed: [.png])
        guard width == size, height == size else { throw ClientFailure(.avatarInvalid) }
        let image = try thumbnail(source, limit: limit)
        if cachePixels { return image }

        // For very large directories keep just a lossless, display-sized PNG
        // in memory. ImageIO can decode it on demand without another download.
        let options = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let compact = CGImageSourceCreateWithData(try encodePNG(image) as CFData, options),
              let deferred = CGImageSourceCreateImageAtIndex(compact, 0, options) else {
            throw ClientFailure(.avatarInvalid)
        }
        return deferred
    }

    @concurrent static func openPortrait(_ portrait: SignInPortrait, png: Data?) async throws -> CGImage {
        if let jpeg = portrait.legacyJPEG {
            let (source, width, height) = try inspect(jpeg, allowed: [.jpeg])
            guard width == height, [48, 64, 96].contains(width) else { throw ClientFailure(.avatarInvalid) }
            return try thumbnail(source, limit: width)
        }
        guard let png else { throw ClientFailure(.avatarInvalid) }
        return try await downloaded(png, revision: portrait.revision, limit: size)
    }

    private static func inspect(_ data: Data, allowed: [UTType]) throws -> (CGImageSource, Int, Int) {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let type = CGImageSourceGetType(source) as String?, allowed.contains(where: { $0.identifier == type }),
              CGImageSourceGetCount(source) == 1,
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int, width > 0,
              let height = properties[kCGImagePropertyPixelHeight] as? Int, height > 0 else {
            throw ClientFailure(.avatarInvalid)
        }
        return (source, width, height)
    }

    private static func thumbnail(_ source: CGImageSource, limit: Int) throws -> CGImage {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: limit,
            kCGImageSourceShouldCacheImmediately: true,
        ]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete,
              image.width > 0, image.height > 0, image.width <= limit, image.height <= limit else { throw ClientFailure(.avatarInvalid) }
        return image
    }
}

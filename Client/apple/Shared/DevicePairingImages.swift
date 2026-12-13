import CoreImage
import CoreImage.CIFilterBuiltins
import Foundation
import ImageIO
import UniformTypeIdentifiers
import Vision

enum DevicePairingImages {
    static let maxBytes = 8 * 1024 * 1024

    static func png(_ code: String) throws -> Data {
        guard code.utf8.count <= 2048 else { throw DevicePairingError.invalidQR }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(code.utf8); filter.correctionLevel = "M"
        guard let image = filter.outputImage else { throw DevicePairingError.invalidQR }
        let border = image.extent.insetBy(dx: -4, dy: -4)
        let background = CIImage(color: .white).cropped(to: border)
        let framed = image.composited(over: background).transformed(by: CGAffineTransform(scaleX: 6, y: 6))
        guard let bitmap = CIContext().createCGImage(framed, from: framed.extent) else { throw DevicePairingError.invalidQR }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil) else { throw DevicePairingError.invalidQR }
        CGImageDestinationAddImage(destination, bitmap, nil)
        guard CGImageDestinationFinalize(destination) else { throw DevicePairingError.invalidQR }
        return data as Data
    }

    static func request(fromImage data: Data) throws -> String {
        guard data.count <= maxBytes else { throw DevicePairingError.imageTooLarge }
        let decodeOptions = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithData(data as CFData, decodeOptions),
              let identifier = CGImageSourceGetType(source) as String?,
              UTType(identifier)?.conforms(to: .image) == true,
              CGImageSourceGetCount(source) > 0 else { throw DevicePairingError.invalidQR }
        let index = CGImageSourceGetPrimaryImageIndex(source)
        guard let properties = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int else { throw DevicePairingError.invalidQR }
        guard (1...4096).contains(width), (1...4096).contains(height) else { throw DevicePairingError.imageTooLarge }
        guard let image = CGImageSourceCreateImageAtIndex(source, index, decodeOptions) else { throw DevicePairingError.invalidQR }
        let orientation = (properties[kCGImagePropertyOrientation] as? UInt32)
            .flatMap(CGImagePropertyOrientation.init(rawValue:)) ?? .up
        let scan = VNDetectBarcodesRequest()
        scan.symbologies = [.qr]
        let payloads: [String?]
        let handler = VNImageRequestHandler(cgImage: image, orientation: orientation)
        if (try? handler.perform([scan])) != nil, let results = scan.results, !results.isEmpty {
            payloads = results.map(\.payloadStringValue)
        } else {
            // Core Image can read QR codes when Vision's detector is unavailable.
            let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                      options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
            let oriented = CIImage(cgImage: image).oriented(orientation)
            payloads = (detector?.features(in: oriented) ?? []).map { ($0 as? CIQRCodeFeature)?.messageString }
        }
        guard payloads.count == 1, let value = payloads[0] else { throw DevicePairingError.noQRCode }
        return value
    }

    static func request(fromImage url: URL) throws -> String {
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
        guard values.isRegularFile == true, let size = values.fileSize, size <= maxBytes else { throw DevicePairingError.imageTooLarge }
        let file = try FileHandle(forReadingFrom: url); defer { try? file.close() }
        guard let data = try file.read(upToCount: maxBytes + 1) else { throw DevicePairingError.invalidQR }
        return try request(fromImage: data)
    }
}

enum DevicePairingError: LocalizedError {
    case cameraUnavailable, imageTooLarge, invalidQR, noQRCode
    var errorDescription: String? {
        let message: LocalizedMessage = switch self {
        case .cameraUnavailable: "无法使用摄像头。请检查系统的摄像头权限。"
        case .imageTooLarge: "二维码图片过大，请选择不超过 8 MB、4096 × 4096 像素的图片。"
        case .invalidQR, .noQRCode: "请选择包含一个 Chirp 二维码的图片"
        }
        return message.localized(in: AppLanguage.load().locale)
    }
}

import QuickLookThumbnailing
import UIKit

final class ThumbnailProvider: QLThumbnailProvider {
    override func provideThumbnail(for request: QLFileThumbnailRequest,
                                   _ handler: @escaping (QLThumbnailReply?, Error?) -> Void) {
        // Show the supplied artwork without opening a recovery file or reading any log entries.
        let name: String
        switch request.fileURL.pathExtension.lowercased() {
        case "chirplog": name = "ChirpLog"
        case "chirpkey": name = "ChirpKey"
        default:
            handler(nil, CocoaError(.featureUnsupported))
            return
        }
        guard let path = Bundle.main.path(forResource: "\(name)Badge", ofType: "png"),
              let badge = UIImage(contentsOfFile: path) else {
            handler(nil, CocoaError(.fileNoSuchFile))
            return
        }

        // Files outlines the entire thumbnail, including transparent margins.
        // Make the canvas itself the page and let Files draw its only edge.
        let aspect: CGFloat = 3 / 4
        let height = min(request.maximumSize.height, request.maximumSize.width / aspect)
        let width = height * aspect
        let size = CGSize(width: width, height: height)
        let reply = QLThumbnailReply(contextSize: size, currentContextDrawing: {
            UIColor.white.setFill()
            UIRectFill(CGRect(origin: .zero, size: size))

            let showLabel = height >= 48
            let top = showLabel ? height * 0.04 : (height - width) / 2
            badge.draw(in: CGRect(x: 0, y: top, width: width, height: width))
            if showLabel {
                let label = NSAttributedString(string: name.uppercased(), attributes: [
                    .font: UIFont.systemFont(ofSize: height * 0.11, weight: .bold),
                    .foregroundColor: UIColor(white: 0.2, alpha: 1)
                ])
                let textSize = label.size()
                label.draw(at: CGPoint(x: (width - textSize.width) / 2,
                                       y: height * 0.85 - textSize.height / 2))
            }
            return true
        })
        handler(reply, nil)
    }
}

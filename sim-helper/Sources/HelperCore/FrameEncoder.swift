import CoreImage
import Foundation
import IOSurface
import ImageIO

/// Encodes framebuffer surfaces to JPEG, scaled down to fit the requested viewport.
public final class FrameEncoder {
    private let context = CIContext(options: [.cacheIntermediates: false])
    private let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
    public var maxWidth = 0
    public var maxHeight = 0
    public var quality = 0.75

    public init() {}

    public func encode(_ surface: IOSurfaceRef) -> (width: Int, height: Int, jpeg: Data)? {
        encode(image: CIImage(ioSurface: surface))
    }

    public func encode(image: CIImage) -> (width: Int, height: Int, jpeg: Data)? {
        let extent = image.extent
        guard extent.width > 0, extent.height > 0 else { return nil }
        let scale = Self.scale(width: extent.width, height: extent.height, maxWidth: maxWidth, maxHeight: maxHeight)
        let scaled = scale < 1 ? image.transformed(by: CGAffineTransform(scaleX: scale, y: scale)) : image
        let width = Int((extent.width * scale).rounded())
        let height = Int((extent.height * scale).rounded())
        let options: [CIImageRepresentationOption: Any] = [
            CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String): quality,
        ]
        guard let data = context.jpegRepresentation(of: scaled, colorSpace: colorSpace, options: options) else { return nil }
        return (width, height, data)
    }

    /// Scale factor (never above 1) that fits `width`x`height` into the viewport; 0 means unbounded.
    public static func scale(width: CGFloat, height: CGFloat, maxWidth: Int, maxHeight: Int) -> CGFloat {
        var scale: CGFloat = 1
        if maxWidth > 0 { scale = min(scale, CGFloat(maxWidth) / width) }
        if maxHeight > 0 { scale = min(scale, CGFloat(maxHeight) / height) }
        return max(scale, 0.05)
    }
}

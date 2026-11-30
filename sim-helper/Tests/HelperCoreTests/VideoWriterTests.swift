import AVFoundation
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers
import XCTest
@testable import HelperCore

final class VideoWriterTests: XCTestCase {
    private func jpeg(width: Int, height: Int, shade: CGFloat) -> Data {
        let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        context.setFillColor(CGColor(red: shade, green: 0.4, blue: 1 - shade, alpha: 1))
        context.fill(CGRect(x: 0, y: 0, width: width, height: height))
        let data = NSMutableData()
        let destination = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(destination, context.makeImage()!, nil)
        CGImageDestinationFinalize(destination)
        return data as Data
    }

    func testWritesPlayableMp4() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("dockside-test-\(UUID().uuidString).mp4")
        defer { try? FileManager.default.removeItem(at: url) }
        let writer = try VideoWriter(output: url)
        for i in 0..<30 {
            try writer.append(jpeg: jpeg(width: 301, height: 601, shade: CGFloat(i) / 30), timestampMicros: UInt64(1_000_000 + i * 66_000))
        }
        try writer.finish()
        XCTAssertEqual(writer.frameCount, 30)
        let asset = AVURLAsset(url: url)
        let duration = CMTimeGetSeconds(asset.duration)
        XCTAssertEqual(duration, 1.9, accuracy: 0.2)
        let track = try XCTUnwrap(asset.tracks(withMediaType: .video).first)
        XCTAssertEqual(track.naturalSize, CGSize(width: 300, height: 600))
    }
}

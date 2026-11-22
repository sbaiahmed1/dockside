import AVFoundation
import CoreGraphics
import CoreVideo
import Foundation
import ImageIO

/**
 Encodes timestamped JPEG frames into an H.264 MP4 with AVAssetWriter.

 Input protocol (stdin), repeated until EOF: `[length:u32 BE][timestampMicros:u64 BE][jpeg bytes]`
 where `length` counts the timestamp and the JPEG. Frames are scaled to the first frame's size.
 */
public final class VideoWriter {
    private let writer: AVAssetWriter
    private var input: AVAssetWriterInput?
    private var adaptor: AVAssetWriterInputPixelBufferAdaptor?
    private var firstTimestamp: UInt64?
    private var lastTime = CMTime.invalid
    private var size = CGSize.zero
    public private(set) var frameCount = 0

    public init(output: URL) throws {
        try? FileManager.default.removeItem(at: output)
        writer = try AVAssetWriter(outputURL: output, fileType: .mp4)
    }

    private func start(width: Int, height: Int) throws {
        // H.264 needs even dimensions.
        let w = width & ~1, h = height & ~1
        size = CGSize(width: w, height: h)
        let settings: [String: Any] = [
            AVVideoCodecKey: AVVideoCodecType.h264,
            AVVideoWidthKey: w,
            AVVideoHeightKey: h,
            AVVideoCompressionPropertiesKey: [AVVideoAverageBitRateKey: max(w * h * 4, 1_000_000)],
        ]
        let input = AVAssetWriterInput(mediaType: .video, outputSettings: settings)
        input.expectsMediaDataInRealTime = false
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: input, sourcePixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey as String: w,
            kCVPixelBufferHeightKey as String: h,
        ])
        guard writer.canAdd(input) else { throw HelperError("Cannot add a video input") }
        writer.add(input)
        guard writer.startWriting() else { throw HelperError("Cannot start writing: \(writer.error.map { "\($0)" } ?? "unknown")") }
        writer.startSession(atSourceTime: .zero)
        self.input = input
        self.adaptor = adaptor
    }

    public func append(jpeg: Data, timestampMicros: UInt64) throws {
        guard let source = CGImageSourceCreateWithData(jpeg as CFData, nil),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return }
        if input == nil { try start(width: image.width, height: image.height) }
        guard let input, let adaptor, let pool = adaptor.pixelBufferPool else { return }
        let base = firstTimestamp ?? timestampMicros
        firstTimestamp = base
        var time = CMTime(value: CMTimeValue(timestampMicros &- base), timescale: 1_000_000)
        // Presentation times must increase strictly.
        if lastTime.isValid && time <= lastTime { time = lastTime + CMTime(value: 1, timescale: 1000) }

        var buffer: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &buffer)
        guard let buffer else { return }
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let context = CGContext(
            data: CVPixelBufferGetBaseAddress(buffer),
            width: Int(size.width), height: Int(size.height), bitsPerComponent: 8,
            bytesPerRow: CVPixelBufferGetBytesPerRow(buffer),
            space: CGColorSpace(name: CGColorSpace.sRGB)!,
            bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
        ) else { return }
        context.interpolationQuality = .high
        context.draw(image, in: CGRect(origin: .zero, size: size))

        while !input.isReadyForMoreMediaData { Thread.sleep(forTimeInterval: 0.002) }
        if adaptor.append(buffer, withPresentationTime: time) {
            lastTime = time
            frameCount += 1
        }
    }

    public func finish() throws {
        guard let input else { throw HelperError("No frames were written") }
        input.markAsFinished()
        let done = DispatchSemaphore(value: 0)
        writer.finishWriting { done.signal() }
        done.wait()
        if writer.status != .completed {
            throw HelperError("Writing failed: \(writer.error.map { "\($0)" } ?? "unknown")")
        }
    }

    /** Reads the stdin protocol until EOF and writes the video. */
    public static func encode(from handle: FileHandle, to output: URL) throws -> Int {
        let writer = try VideoWriter(output: output)
        while true {
            guard let header = read(handle, count: 4) else { break }
            let length = header.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(as: UInt32.self)) }
            guard length > 8, let body = read(handle, count: Int(length)) else { break }
            let timestamp = body.prefix(8).withUnsafeBytes { UInt64(bigEndian: $0.loadUnaligned(as: UInt64.self)) }
            try writer.append(jpeg: body.dropFirst(8), timestampMicros: timestamp)
        }
        try writer.finish()
        return writer.frameCount
    }

    private static func read(_ handle: FileHandle, count: Int) -> Data? {
        var data = Data()
        while data.count < count {
            guard let chunk = try? handle.read(upToCount: count - data.count), !chunk.isEmpty else { return nil }
            data.append(chunk)
        }
        return data
    }
}

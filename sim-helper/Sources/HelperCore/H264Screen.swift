import CoreImage
import CoreMedia
import Foundation
import VideoToolbox

/// Splits an H.264 Annex B byte stream (`00 00 01` / `00 00 00 01` start codes) into NAL units.
public struct AnnexBParser {
    private var buffer = Data()

    public init() {}

    /// Adds bytes; returns the NAL units now complete (followed by another start code), without start codes.
    public mutating func append(_ data: Data) -> [Data] {
        buffer.append(data)
        let starts = Self.startCodes(in: buffer)
        guard let last = starts.last else {
            // No start code yet: keep at most the bytes that could begin one.
            // (Data(...) re-bases the indices: a slice keeps its parent's.)
            if buffer.count > 3 { buffer = Data(buffer.suffix(3)) }
            return []
        }
        var units: [Data] = []
        for i in 0..<(starts.count - 1) {
            let from = starts[i].index + starts[i].length
            let to = starts[i + 1].index
            if to > from { units.append(buffer.subdata(in: from..<to)) }
        }
        buffer = buffer.subdata(in: last.index..<buffer.count)
        return units
    }

    /// The unit still buffered. A stream that pauses has sent it whole (screenrecord writes a frame at once).
    public mutating func flush() -> Data? {
        guard let first = Self.startCodes(in: buffer).first else { return nil }
        let unit = buffer.subdata(in: (first.index + first.length)..<buffer.count)
        buffer = Data()
        return unit.isEmpty ? nil : unit
    }

    static func startCodes(in data: Data) -> [(index: Int, length: Int)] {
        var found: [(index: Int, length: Int)] = []
        data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            let bytes = raw.bindMemory(to: UInt8.self)
            var i = 0
            while i + 2 < bytes.count {
                if bytes[i] == 0, bytes[i + 1] == 0, bytes[i + 2] == 1 {
                    if i > 0, bytes[i - 1] == 0 { found.append((i - 1, 4)) } else { found.append((i, 3)) }
                    i += 3
                } else {
                    i += 1
                }
            }
        }
        return found
    }
}

/**
 * Shows an Android phone's screen from `adb exec-out screenrecord --output-format=h264 -` piped into
 * stdin: decoded with VideoToolbox, sent as frames on stdout like a simulator's. The phone's hardware
 * encoder does the work, which costs it far less than a PNG screenshot per frame. Ends with the input.
 */
public final class H264ScreenHelper {
    private let output = OutputWriter()
    private lazy var stream = FrameStream(output: output)
    private var sps: Data?
    private var pps: Data?
    private var format: CMVideoFormatDescription?
    private var session: VTDecompressionSession?
    public private(set) var decodedFrames = 0

    public init(maxWidth: Int = 0, maxHeight: Int = 0) {
        if maxWidth > 0 || maxHeight > 0 { stream.setMaxSize(width: maxWidth, height: maxHeight) }
    }

    /// Reads [fd] until it ends. A unit is complete at the next start code, or when nothing arrives for 20 ms.
    public func run(fd: Int32 = 0) {
        var parser = AnnexBParser()
        var poller = pollfd(fd: fd, events: Int16(POLLIN), revents: 0)
        var chunk = [UInt8](repeating: 0, count: 1 << 16)
        while true {
            let ready = poll(&poller, 1, 20)
            if ready == 0 {
                if let unit = parser.flush() { handle(unit) }
                continue
            }
            if ready < 0 { if errno == EINTR { continue } else { break } }
            let count = read(fd, &chunk, chunk.count)
            if count <= 0 { break }
            for unit in parser.append(Data(chunk[0..<count])) { handle(unit) }
        }
        if let unit = parser.flush() { handle(unit) }
        session.map(VTDecompressionSessionInvalidate)
    }

    public func handle(_ unit: Data) {
        guard let header = unit.first else { return }
        switch header & 0x1F {
        case 7: if unit != sps { sps = unit; format = nil }
        case 8: if unit != pps { pps = unit; format = nil }
        case 1, 5: decode(unit)
        default: break
        }
    }

    private func makeSession() -> Bool {
        guard let sps, let pps else { return false }
        var description: CMFormatDescription?
        let status = sps.withUnsafeBytes { (s: UnsafeRawBufferPointer) in
            pps.withUnsafeBytes { (p: UnsafeRawBufferPointer) in
                let pointers = [s.bindMemory(to: UInt8.self).baseAddress!, p.bindMemory(to: UInt8.self).baseAddress!]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: nil, parameterSetCount: 2, parameterSetPointers: pointers,
                    parameterSetSizes: [sps.count, pps.count], nalUnitHeaderLength: 4, formatDescriptionOut: &description)
            }
        }
        guard status == noErr, let description else {
            Log.info("Unreadable H.264 parameter sets (\(status))")
            return false
        }
        session.map(VTDecompressionSessionInvalidate)
        session = nil
        let attributes = [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA] as CFDictionary
        var created: VTDecompressionSession?
        let made = VTDecompressionSessionCreate(allocator: nil, formatDescription: description, decoderSpecification: nil,
                                                imageBufferAttributes: attributes, outputCallback: nil, decompressionSessionOut: &created)
        guard made == noErr, let created else {
            Log.info("Could not create the H.264 decoder (\(made))")
            return false
        }
        session = created
        format = description
        let size = CMVideoFormatDescriptionGetDimensions(description)
        output.event(["event": "ready", "width": Int(size.width), "height": Int(size.height), "scale": 1.0])
        return true
    }

    private func decode(_ unit: Data) {
        if format == nil, !makeSession() { return }
        guard let session, let format else { return }
        // Annex B to AVCC: the start code becomes a 4-byte big-endian length.
        var sample = Data(count: 4)
        let length = UInt32(unit.count).bigEndian
        withUnsafeBytes(of: length) { sample.replaceSubrange(0..<4, with: $0) }
        sample.append(unit)

        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: sample.count, blockAllocator: nil,
                                                 customBlockSource: nil, offsetToData: 0, dataLength: sample.count,
                                                 flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block) == noErr,
              let block else { return }
        let copied = sample.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: sample.count) }
        guard copied == noErr else { return }
        var buffer: CMSampleBuffer?
        var size = sample.count
        guard CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format, sampleCount: 1,
                                        sampleTimingEntryCount: 0, sampleTimingArray: nil, sampleSizeEntryCount: 1,
                                        sampleSizeArray: &size, sampleBufferOut: &buffer) == noErr, let buffer else { return }
        // Synchronous: the output handler runs before this returns.
        let status = VTDecompressionSessionDecodeFrame(session, sampleBuffer: buffer, flags: [], infoFlagsOut: nil) { [weak self] status, _, image, _, _ in
            guard let self, status == noErr, let image else { return }
            self.decodedFrames += 1
            self.stream.frameArrived { CIImage(cvPixelBuffer: image) }
        }
        if status != noErr { Log.info("H.264 frame not decoded (\(status))") }
    }
}

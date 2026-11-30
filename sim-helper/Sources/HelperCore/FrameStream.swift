import CoreImage
import Foundation

/**
 * Sends the latest screen image as JPEG frames on stdout, at most 60 per second: frames that arrive
 * while one is being encoded replace each other, so a slow consumer only sees fewer frames.
 */
final class FrameStream {
    let output: OutputWriter
    private let encoder = FrameEncoder()
    private let encodeQueue = DispatchQueue(label: "dev.dockside.encode", qos: .userInteractive)
    private let lock = NSLock()
    /// Makes the image of the latest frame (read when encoding, so a framebuffer updated in place is current).
    private var latest: (() -> CIImage?)?
    private var dirty = false
    private var encoding = false
    private var lastFrame = DispatchTime(uptimeNanoseconds: 0)
    private let minFrameInterval: UInt64 = 1_000_000_000 / 60

    init(output: OutputWriter) {
        self.output = output
    }

    func frameArrived(_ image: @escaping () -> CIImage?) {
        lock.lock()
        latest = image
        dirty = true
        let start = !encoding
        if start { encoding = true }
        lock.unlock()
        if start { encodeQueue.async { [weak self] in self?.drain() } }
    }

    /// Encodes the last frame again (after a size or quality change).
    private func reencode() {
        lock.lock()
        let current = latest
        lock.unlock()
        if let current { frameArrived(current) }
    }

    func setMaxSize(width: Int, height: Int) {
        encodeQueue.async { [weak self] in
            self?.encoder.maxWidth = width
            self?.encoder.maxHeight = height
            self?.reencode()
        }
    }

    func setQuality(_ value: Double) {
        encodeQueue.async { [weak self] in
            self?.encoder.quality = min(max(value, 0.1), 1)
            self?.reencode()
        }
    }

    private func drain() {
        while true {
            lock.lock()
            guard dirty, let latest else {
                encoding = false
                lock.unlock()
                return
            }
            dirty = false
            lock.unlock()

            let now = DispatchTime.now()
            let elapsed = now.uptimeNanoseconds &- lastFrame.uptimeNanoseconds
            if elapsed < minFrameInterval {
                Thread.sleep(forTimeInterval: Double(minFrameInterval - elapsed) / 1e9)
            }
            lastFrame = DispatchTime.now()
            if let image = latest(), let frame = encoder.encode(image: image) {
                output.send(.frame(width: frame.width, height: frame.height, jpeg: frame.jpeg), sync: true)
            }
        }
    }
}

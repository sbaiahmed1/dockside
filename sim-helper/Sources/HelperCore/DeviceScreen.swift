import AVFoundation
import CoreImage
import CoreMediaIO
import Foundation

/**
 * Streams the screen of a physical iPhone or iPad connected with a cable, view-only: the same
 * screen-capture device QuickTime Player shows ("New Movie Recording" with the device as camera).
 * Frames go to stdout like a simulator's; no input reaches the device.
 */
public final class DeviceScreenHelper: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    private let device: AVCaptureDevice
    private let output = OutputWriter()
    private lazy var stream = FrameStream(output: output)
    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "dev.dockside.capture", qos: .userInteractive)
    private var disconnected: NSObjectProtocol?

    public init(device: AVCaptureDevice) {
        self.device = device
    }

    // MARK: Finding the device

    /// iOS devices appear as capture devices only once an app allows screen-capture devices.
    public static func allowScreenCaptureDevices() {
        var address = CMIOObjectPropertyAddress(
            mSelector: CMIOObjectPropertySelector(kCMIOHardwarePropertyAllowScreenCaptureDevices),
            mScope: CMIOObjectPropertyScope(kCMIOObjectPropertyScopeGlobal),
            mElement: CMIOObjectPropertyElement(kCMIOObjectPropertyElementMain))
        var allow: UInt32 = 1
        CMIOObjectSetPropertyData(CMIOObjectID(kCMIOObjectSystemObject), &address, 0, nil, UInt32(MemoryLayout<UInt32>.size), &allow)
    }

    public static func captureDevices() -> [AVCaptureDevice] {
        AVCaptureDevice.DiscoverySession(deviceTypes: [.external], mediaType: .muxed, position: .unspecified).devices
    }

    /**
     * The capture device of the iOS device [udid]. Its unique ID is not always the UDID (an iPad mini
     * on iPadOS 26 reports another UUID), so the device's name comes next, then the only iOS device.
     */
    public static func find(udid: String, name: String?, in devices: [AVCaptureDevice]) -> AVCaptureDevice? {
        pick(udid: udid, name: name, in: devices.map { (id: $0.uniqueID, name: $0.localizedName, model: $0.modelID) }).map { devices[$0] }
    }

    /// The index in [devices] that [find] chooses (separate for tests).
    public static func pick(udid: String, name: String?, in devices: [(id: String, name: String, model: String)]) -> Int? {
        let wanted = normalized(udid)
        if let i = devices.firstIndex(where: { normalized($0.id) == wanted }) { return i }
        if let name, let i = devices.firstIndex(where: { $0.name == name }) { return i }
        let ios = devices.indices.filter { devices[$0].model == "iOS Device" }
        return ios.count == 1 ? ios[0] : nil
    }

    static func normalized(_ id: String) -> String {
        id.lowercased().filter { $0 != "-" }
    }

    /// Waits up to [timeout] seconds for the device to appear (they show up a moment after being allowed).
    public static func waitFor(udid: String, name: String?, timeout: TimeInterval) -> AVCaptureDevice? {
        allowScreenCaptureDevices()
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if let device = find(udid: udid, name: name, in: captureDevices()) { return device }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        } while Date() < deadline
        return nil
    }

    // MARK: Streaming

    public func start() throws {
        let input = try AVCaptureDeviceInput(device: device)
        guard session.canAddInput(input) else { throw HelperError("\(device.localizedName) cannot be captured now (is QuickTime Player showing it?)") }
        session.addInput(input)
        let video = AVCaptureVideoDataOutput()
        video.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        video.alwaysDiscardsLateVideoFrames = true
        video.setSampleBufferDelegate(self, queue: queue)
        guard session.canAddOutput(video) else { throw HelperError("Cannot read video from \(device.localizedName)") }
        session.addOutput(video)
        disconnected = NotificationCenter.default.addObserver(forName: AVCaptureDevice.wasDisconnectedNotification, object: device, queue: nil) { [weak self] _ in
            guard let self else { return }
            self.output.send(.event(["event": "fatal", "message": "\(self.device.localizedName) was disconnected."]), sync: true)
            exit(3)
        }
        session.startRunning()
        let size = CMVideoFormatDescriptionGetDimensions(device.activeFormat.formatDescription)
        output.event(["event": "ready", "name": device.localizedName, "width": Int(size.width), "height": Int(size.height), "scale": 1.0])
        output.event(["event": "input", "ready": false, "message": "view only"])
    }

    public func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        // Only the latest buffer is kept, so the capture pool is not starved.
        stream.frameArrived { CIImage(cvPixelBuffer: pixels) }
    }

    public func handle(_ command: Command) {
        switch command {
        case let .maxSize(width, height): stream.setMaxSize(width: width, height: height)
        case let .quality(value): stream.setQuality(value)
        default: break // view only
        }
    }

    public func stop() {
        session.stopRunning()
        disconnected.map(NotificationCenter.default.removeObserver)
    }
}

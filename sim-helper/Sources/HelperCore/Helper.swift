import Foundation
import IOSurface
import SimBridge

/// Serializes writes to stdout.
final class OutputWriter {
    private let queue = DispatchQueue(label: "dev.tandem.output")

    func send(_ message: OutputMessage, sync: Bool = false) {
        let data = message.encoded()
        let write = { FileHandle.standardOutput.write(data) }
        if sync { queue.sync(execute: write) } else { queue.async(execute: write) }
    }

    func event(_ body: [String: Any]) {
        send(.event(body))
    }
}

/// Streams one simulator's screen to stdout and applies input commands read from stdin.
public final class SimulatorHelper {
    private let simulator: TNDSimulator
    private let output = OutputWriter()
    private let encoder = FrameEncoder()
    private let frameQueue = DispatchQueue(label: "dev.tandem.frames", qos: .userInteractive)
    private let encodeQueue = DispatchQueue(label: "dev.tandem.encode", qos: .userInteractive)
    private let inputQueue = DispatchQueue(label: "dev.tandem.input", qos: .userInteractive)
    private let lock = NSLock()
    private var surface: IOSurfaceRef?
    private var dirty = false
    private var encoding = false
    private var lastFrame = DispatchTime(uptimeNanoseconds: 0)
    private let minFrameInterval: UInt64 = 1_000_000_000 / 60

    private var digitizer: DTUHIDConnection?
    private var vendor: DTUHIDConnection?

    public init(simulator: TNDSimulator) {
        self.simulator = simulator
    }

    public func start() throws {
        let size = simulator.mainScreenSize
        try simulator.startFrames(on: frameQueue) { [weak self] surface in
            self?.frameArrived(surface)
        }
        output.event([
            "event": "ready",
            "name": simulator.name,
            "width": Int(size.width),
            "height": Int(size.height),
            "scale": Double(simulator.mainScreenScale),
            "coreSimulatorVersion": simulator.coreSimulatorVersion,
        ])
        inputQueue.async { [weak self] in self?.connectInput() }
    }

    private func connectInput() {
        do {
            digitizer = try DTUHIDConnection.connect(simulator: simulator, service: DTUHIDService.digitizer)
            output.event(["event": "input", "ready": true, "transport": "dtuhid"])
        } catch {
            Log.info("Input unavailable: \(error)")
            output.event(["event": "input", "ready": false, "message": "\(error)"])
        }
    }

    // MARK: Frames

    private func frameArrived(_ surface: IOSurfaceRef) {
        lock.lock()
        self.surface = surface
        dirty = true
        let start = !encoding
        if start { encoding = true }
        lock.unlock()
        if start { encodeQueue.async { [weak self] in self?.drain() } }
    }

    private func requestReencode() {
        lock.lock()
        let hasSurface = surface != nil
        lock.unlock()
        guard let current = currentSurface(), hasSurface else { return }
        frameArrived(current)
    }

    private func currentSurface() -> IOSurfaceRef? {
        lock.lock()
        defer { lock.unlock() }
        return surface
    }

    private func drain() {
        while true {
            lock.lock()
            guard dirty, let surface else {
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
            if let frame = encoder.encode(surface) {
                output.send(.frame(width: frame.width, height: frame.height, jpeg: frame.jpeg), sync: true)
            }
        }
    }

    // MARK: Commands

    public func handle(_ command: Command) {
        switch command {
        case let .maxSize(width, height):
            encodeQueue.async { [weak self] in
                self?.encoder.maxWidth = width
                self?.encoder.maxHeight = height
                self?.requestReencode()
            }
        case let .quality(value):
            encodeQueue.async { [weak self] in
                self?.encoder.quality = min(max(value, 0.1), 1)
                self?.requestReencode()
            }
        default:
            inputQueue.async { [weak self] in self?.applyInput(command) }
        }
    }

    private func applyInput(_ command: Command) {
        guard let digitizer else {
            Log.info("Dropping input, no HID connection: \(command)")
            return
        }
        switch command {
        case let .touch(phase, points):
            guard let first = points.first else { return }
            let mapped: DTUHIDMessages.DigitizerPhase = switch phase {
            case .down: .start
            case .move: .position
            case .up: .end
            }
            let second = points.count > 1 ? (points[1].x, points[1].y) : nil
            digitizer.send(DTUHIDMessages.digitizer((first.x, first.y), second, phase: mapped))
        case let .key(usage, down):
            digitizer.send(DTUHIDMessages.keyboard(usage: usage, state: down ? .down : .up))
        case let .keyPress(usage, shift):
            let shiftUsage: UInt64 = 0xE1
            if shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .down)) }
            digitizer.send(DTUHIDMessages.keyboard(usage: usage, state: .down))
            digitizer.send(DTUHIDMessages.keyboard(usage: usage, state: .up))
            if shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .up)) }
        case let .type(text):
            let shiftUsage: UInt64 = 0xE1
            let optionUsage: UInt64 = 0xE2
            for character in text {
                guard let stroke = KeyboardLayout.stroke(for: character) else {
                    Log.info("No key types \(character) on this keyboard layout")
                    continue
                }
                if stroke.shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .down)) }
                if stroke.option { digitizer.send(DTUHIDMessages.keyboard(usage: optionUsage, state: .down)) }
                digitizer.send(DTUHIDMessages.keyboard(usage: stroke.usage, state: .down))
                digitizer.send(DTUHIDMessages.keyboard(usage: stroke.usage, state: .up))
                if stroke.option { digitizer.send(DTUHIDMessages.keyboard(usage: optionUsage, state: .up)) }
                if stroke.shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .up)) }
            }
        case let .button(name):
            guard let usage = DTUHIDMessages.buttonUsage(name) else {
                Log.info("Unknown button \(name)")
                return
            }
            digitizer.send(DTUHIDMessages.button(page: usage.page, usage: usage.usage, state: .down))
            Thread.sleep(forTimeInterval: 0.08)
            digitizer.send(DTUHIDMessages.button(page: usage.page, usage: usage.usage, state: .up))
        case let .orientation(value):
            // Runtimes that report device motion take the virtual machine's orientation control;
            // others take the legacy Purple event. Both set an absolute orientation, so both are sent.
            var applied = false
            var failures: [String] = []
            if let purple = DTUHIDMessages.purpleOrientation(value) {
                do {
                    try simulator.sendPurpleOrientation(purple)
                    applied = true
                } catch {
                    failures.append("\(error)")
                }
            }
            do {
                if vendor == nil {
                    vendor = try DTUHIDConnection.connect(simulator: simulator, service: DTUHIDService.vendorDefined, attempts: 1)
                }
                if let message = DTUHIDMessages.orientation(value) {
                    vendor?.send(message)
                    applied = true
                }
            } catch {
                failures.append("\(error)")
            }
            if applied {
                output.event(["event": "orientation", "value": value])
            } else {
                output.event(["event": "error", "message": "Rotation is unavailable: \(failures.joined(separator: "; "))"])
            }
        case .maxSize, .quality:
            break
        }
    }

    public func stop() {
        simulator.stopFrames()
        digitizer?.cancel()
        vendor?.cancel()
    }
}

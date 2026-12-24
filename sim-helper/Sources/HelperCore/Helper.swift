import CoreImage
import Foundation
import IOSurface
import SimBridge

/// Serializes writes to stdout.
final class OutputWriter {
    private let queue = DispatchQueue(label: "dev.dockside.output")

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
    private lazy var stream = FrameStream(output: output)
    private let frameQueue = DispatchQueue(label: "dev.dockside.frames", qos: .userInteractive)
    private let inputQueue = DispatchQueue(label: "dev.dockside.input", qos: .userInteractive)

    private var digitizer: DTUHIDConnection?
    private var vendor: DTUHIDConnection?

    private let keyboard: SimulatorKeyboard

    public init(simulator: TNDSimulator, keyboard: SimulatorKeyboard) {
        self.simulator = simulator
        self.keyboard = keyboard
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
        // The framebuffer is updated in place: the image is made when the frame is encoded.
        stream.frameArrived { CIImage(ioSurface: surface) }
    }

    // MARK: Commands

    public func handle(_ command: Command) {
        switch command {
        case let .maxSize(width, height):
            stream.setMaxSize(width: width, height: height)
        case let .quality(value):
            stream.setQuality(value)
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
            let language = keyboard.language
            for character in text {
                guard let strokes = KeyboardLayout.strokes(for: character, language: language) else {
                    Log.info("No key types \(character) on the keyboard layout of \(language)")
                    continue
                }
                for stroke in strokes {
                    if stroke.shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .down)) }
                    if stroke.option { digitizer.send(DTUHIDMessages.keyboard(usage: optionUsage, state: .down)) }
                    digitizer.send(DTUHIDMessages.keyboard(usage: stroke.usage, state: .down))
                    digitizer.send(DTUHIDMessages.keyboard(usage: stroke.usage, state: .up))
                    if stroke.option { digitizer.send(DTUHIDMessages.keyboard(usage: optionUsage, state: .up)) }
                    if stroke.shift { digitizer.send(DTUHIDMessages.keyboard(usage: shiftUsage, state: .up)) }
                }
            }
        case let .shortcut(character):
            let commandUsage: UInt64 = 0xE3
            // A layout that types it with Shift or Option, or not at all, takes the shortcuts of the US one.
            func plain(_ language: String) -> UInt64? {
                let strokes = KeyboardLayout.strokes(for: character, language: language) ?? []
                return strokes.count == 1 && !strokes[0].shift && !strokes[0].option ? strokes[0].usage : nil
            }
            guard let usage = plain(keyboard.language) ?? plain("en") else {
                Log.info("No key for the shortcut \(character)")
                return
            }
            digitizer.send(DTUHIDMessages.keyboard(usage: commandUsage, state: .down))
            digitizer.send(DTUHIDMessages.keyboard(usage: usage, state: .down))
            digitizer.send(DTUHIDMessages.keyboard(usage: usage, state: .up))
            digitizer.send(DTUHIDMessages.keyboard(usage: commandUsage, state: .up))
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

import CoreImage
import Foundation
import IOSurface
import SimBridge

/// Serializes writes to stdout.
final class OutputWriter {
    private let queue = DispatchQueue(label: "dev.dockside.output")

    /// [wanted] is asked when it is this message's turn.
    func send(_ message: OutputMessage, sync: Bool = false, if wanted: @escaping () -> Bool = { true }) {
        let data = message.encoded()
        let write = { if wanted() { FileHandle.standardOutput.write(data) } }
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
    /// Of a foldable, which has two; nil for any other device.
    private let panels: Panels?
    private let panelQueue = DispatchQueue(label: "dev.dockside.panels")
    private var checking = false
    /// Whether the panel that is lit is known, and its frames arrive. Used on the panel queue.
    private var capturing = false
    private var retryDelay = 1.0
    private var retrying = false

    public init(simulator: TNDSimulator, keyboard: SimulatorKeyboard, panels: Panels? = nil) {
        self.simulator = simulator
        self.keyboard = keyboard
        self.panels = panels
    }

    public func start() throws {
        let size = simulator.mainScreenSize
        if panels != nil { output.event(["event": "foldable"]) }
        let panel = panels?.active()
        if let panel {
            simulator.screenID = panel.id
            panelShown(panel)
        }
        try startFrames()
        if panels != nil {
            panelQueue.sync {
                capturing = panel != nil
                if !capturing { retry() }
            }
            do { try simulator.watchScreens(on: panelQueue) { [weak self] in self?.otherPanelChanged() } } catch {
                Log.info("The screens cannot be watched, so they are looked at every \(Int(Self.lookInterval)) seconds: \(error)")
                panelQueue.async { [weak self] in self?.look() }
            }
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

    // MARK: Panels

    private func panelShown(_ panel: Panels.Panel) {
        output.event(["event": "panel", "screen": panel.id, "inner": panel.inner])
    }

    /// The panel that is dark sends no frames: one from it means that the phone was folded, here or elsewhere.
    private func otherPanelChanged() {
        if checking { return }
        checking = true
        panelQueue.asyncAfter(deadline: .now() + 0.1) { [weak self] in
            guard let self else { return }
            self.checking = false
            self.followPanel()
        }
    }

    private static let lookInterval = 5.0

    /// Follows the panel without being told when it changes.
    private func look() {
        panelQueue.asyncAfter(deadline: .now() + Self.lookInterval) { [weak self] in
            guard let self else { return }
            self.followPanel()
            self.look()
        }
    }

    /// Shows the panel that is lit, on the panel queue.
    @discardableResult private func followPanel() -> Panels.Panel? {
        guard let panel = panels?.active() else { return nil }
        let changed = panel.id != simulator.screenID
        if changed || !capturing {
            capturing = frameQueue.sync {
                if changed {
                    simulator.stopFrames()
                    simulator.screenID = panel.id
                    // Its event comes after the last frame of the other panel, and before the first of this one.
                    stream.changeSource()
                    panelShown(panel)
                }
                do {
                    try startFrames()
                    return true
                } catch {
                    output.event(["event": "error", "message": "The other screen cannot be shown: \(error)"])
                    return false
                }
            }
            if capturing { retryDelay = 1 } else { retry() }
        }
        return panel
    }

    /// Nothing else would try again: only the panel that is dark is watched.
    private func retry() {
        if retrying { return }
        retrying = true
        panelQueue.asyncAfter(deadline: .now() + retryDelay) { [weak self] in
            guard let self else { return }
            self.retrying = false
            self.retryDelay = min(self.retryDelay * 2, 30)
            if !self.capturing, self.followPanel() == nil { self.retry() }
        }
    }

    /// Whether the panel that belongs to [angle] is lit, waiting for it a moment.
    private func settled(at angle: Double, within seconds: Double) -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        repeat {
            let panel = panelQueue.sync { followPanel() }
            if let panel, Panels.fits(angle: angle, inner: panel.inner) { return true }
            Thread.sleep(forTimeInterval: 0.1)
        } while Date() < deadline
        return false
    }

    private func fold(to angle: Double) throws {
        guard panels != nil else { throw HelperError("This device does not fold.") }
        func turn(_ degrees: Double) throws {
            if let message = DTUHIDMessages.hinge(degrees) { try vendorConnection().send(message) }
        }
        try turn(angle)
        // Which panel comes in between is up to iOS: give it the time to change.
        if Panels.nudge(angle) == nil { Thread.sleep(forTimeInterval: 1) }
        // iOS keeps the panel it shows when the hinge had just stopped half way: move it back a little and again.
        if !settled(at: angle, within: 1.5), let back = Panels.nudge(angle) {
            try turn(back)
            Thread.sleep(forTimeInterval: 0.5)
            try turn(angle)
            if !settled(at: angle, within: 3) { throw HelperError("The phone did not change to its other screen.") }
        }
    }

    private func vendorConnection() throws -> DTUHIDConnection {
        if let vendor { return vendor }
        let connection = try DTUHIDConnection.connect(simulator: simulator, service: DTUHIDService.vendorDefined, attempts: 1)
        vendor = connection
        return connection
    }

    // MARK: Frames

    private func startFrames() throws {
        try simulator.startFrames(on: frameQueue) { [weak self] surface in
            self?.frameArrived(surface)
        }
    }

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
            digitizer.send(DTUHIDMessages.digitizer((first.x, first.y), second, phase: mapped, target: panels == nil ? 0 : UInt64(simulator.screenID)))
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
                if let message = DTUHIDMessages.orientation(value) {
                    try vendorConnection().send(message)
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
        case let .hinge(angle, id):
            do {
                try fold(to: angle)
                output.event(["event": "hinge", "id": id])
            } catch {
                output.event(["event": "hinge", "id": id, "problem": "\(error)"])
            }
        case .maxSize, .quality:
            break
        }
    }

    public func stop() {
        simulator.stopWatchingScreens()
        simulator.stopFrames()
        digitizer?.cancel()
        vendor?.cancel()
    }
}

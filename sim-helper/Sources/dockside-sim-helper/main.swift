import AVFoundation
import Foundation
import HelperCore
import IOSurface
import SimBridge

// Usage:
//   dockside-sim-helper --udid <UDID> [--developer-dir <path>]
//       Streams frames to stdout and reads JSON-line commands from stdin. Exits when stdin closes.
//   dockside-sim-helper --udid <UDID> --snapshot <file.jpg>
//       Captures one frame to a file and exits (diagnostics).
//   dockside-sim-helper --capture-device <UDID> [--name <device name>]
//       Streams the screen of a physical iPhone/iPad connected with a cable (view only).
//   dockside-sim-helper --list-capture-devices
//       Prints the screen-capture devices macOS offers (diagnostics).

func argument(_ name: String) -> String? {
    let args = CommandLine.arguments
    guard let index = args.firstIndex(of: name), index + 1 < args.count else { return nil }
    return args[index + 1]
}

func developerDirectory() -> String {
    if let explicit = argument("--developer-dir") { return explicit }
    let process = Process()
    process.executableURL = URL(fileURLWithPath: "/usr/bin/xcode-select")
    process.arguments = ["-p"]
    let pipe = Pipe()
    process.standardOutput = pipe
    try? process.run()
    process.waitUntilExit()
    let path = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
        .trimmingCharacters(in: .whitespacesAndNewlines)
    return (path?.isEmpty == false ? path! : "/Applications/Xcode.app/Contents/Developer")
}

func fail(_ message: String) -> Never {
    Log.info(message)
    FileHandle.standardOutput.write(OutputMessage.event(["event": "fatal", "message": message]).encoded())
    exit(1)
}

// Video encoding mode (used for recordings and replays of any device):
//   dockside-sim-helper --encode <output.mp4>   reads timestamped JPEG frames from stdin.
if let output = argument("--encode") {
    do {
        let frames = try VideoWriter.encode(from: FileHandle.standardInput, to: URL(fileURLWithPath: output))
        FileHandle.standardOutput.write(Data("{\"frames\":\(frames)}\n".utf8))
        exit(0)
    } catch {
        Log.info("Encoding failed: \(error)")
        exit(1)
    }
}

// Notification permission mode (no simulator connection needed):
//   dockside-sim-helper --notification-permission <grant|deny|reset> --data-dir <simulator HOME>
//       --bundle-id <id> [--name <display name>]
// Updates BulletinBoard's settings store; restart SpringBoard afterwards for it to take effect.
if let actionName = argument("--notification-permission") {
    guard let action = NotificationSettings.Action(rawValue: actionName),
          let dataDir = argument("--data-dir"), let bundleId = argument("--bundle-id") else {
        Log.info("--notification-permission needs grant|deny|reset, --data-dir and --bundle-id")
        exit(2)
    }
    let path = NotificationSettings.storePath(dataDirectory: dataDir)
    do {
        let existing = FileManager.default.contents(atPath: path)
        let data = try NotificationSettings.updated(store: existing, bundleId: bundleId,
                                                    displayName: argument("--name") ?? bundleId, action: action)
        try FileManager.default.createDirectory(atPath: (path as NSString).deletingLastPathComponent, withIntermediateDirectories: true)
        try data.write(to: URL(fileURLWithPath: path), options: .atomic)
        let status = NotificationSettings.authorizationStatus(store: data, bundleId: bundleId).map(String.init) ?? "null"
        FileHandle.standardOutput.write(Data("{\"authorizationStatus\":\(status)}\n".utf8))
        exit(0)
    } catch {
        Log.info("Could not update notification settings: \(error)")
        exit(1)
    }
}

/// Applies JSON-line commands from stdin until the plugin closes it, then stops.
func readCommands(_ handle: @escaping (Command) -> Void, stop: @escaping () -> Void) -> Never {
    signal(SIGPIPE, SIG_IGN)
    DispatchQueue.global(qos: .userInitiated).async {
        while let line = readLine(strippingNewline: true) {
            if line.isEmpty { continue }
            do {
                handle(try Command.parse(line))
            } catch {
                Log.info("\(error)")
            }
        }
        stop()
        exit(0)
    }
    dispatchMain()
}

// Android phone screen mode:
//   adb exec-out screenrecord --output-format=h264 - | dockside-sim-helper --decode-h264 [--max-width W --max-height H]
//       Decodes the H.264 stream on stdin and sends frames to stdout until the input ends.
if CommandLine.arguments.contains("--decode-h264") {
    signal(SIGPIPE, SIG_IGN)
    let helper = H264ScreenHelper(maxWidth: Int(argument("--max-width") ?? "") ?? 0, maxHeight: Int(argument("--max-height") ?? "") ?? 0)
    helper.run()
    Log.info("H.264 input ended after \(helper.decodedFrames) frame(s)")
    exit(0)
}

if CommandLine.arguments.contains("--list-capture-devices") {
    DeviceScreenHelper.allowScreenCaptureDevices()
    RunLoop.current.run(until: Date().addingTimeInterval(2))
    let list = DeviceScreenHelper.captureDevices().map { ["name": $0.localizedName, "uniqueID": $0.uniqueID, "model": $0.modelID] }
    FileHandle.standardOutput.write(try! JSONSerialization.data(withJSONObject: ["devices": list], options: [.sortedKeys]))
    FileHandle.standardOutput.write(Data("\n".utf8))
    exit(0)
}

if let target = argument("--capture-device") {
    let name = argument("--name")
    let label = name ?? target
    // macOS treats the device's screen as a camera: the app running Dockside needs camera access.
    switch AVCaptureDevice.authorizationStatus(for: .video) {
    case .denied, .restricted:
        fail("Camera access is off for this IDE, and macOS treats \(label)'s screen as a camera. Turn it on in System Settings → Privacy & Security → Camera, then restart the IDE.")
    case .notDetermined:
        let answered = DispatchSemaphore(value: 0)
        var granted = false
        AVCaptureDevice.requestAccess(for: .video) { granted = $0; answered.signal() }
        while answered.wait(timeout: .now() + 0.1) == .timedOut { RunLoop.current.run(until: Date().addingTimeInterval(0.1)) }
        if !granted { fail("Camera access was not allowed, and macOS treats \(label)'s screen as a camera. Allow it in System Settings → Privacy & Security → Camera, then restart the IDE.") }
    default:
        break
    }
    guard let device = DeviceScreenHelper.waitFor(udid: target, name: name, timeout: 8) else {
        fail("No screen from \(label): connect it with a USB cable and unlock it (its screen cannot be shown over Wi-Fi). Run App, logs, the debugger and the inspectors work without it.")
    }
    let helper = DeviceScreenHelper(device: device)
    do {
        try helper.start()
    } catch {
        fail("Could not show \(label)'s screen: \(error)")
    }
    readCommands(helper.handle, stop: helper.stop)
}

guard let udid = argument("--udid") else { fail("--udid is required") }

let simulator: TNDSimulator
do {
    simulator = try TNDSimulator(udid: udid, developerDir: developerDirectory())
} catch {
    fail("Could not open simulator \(udid): \(error.localizedDescription)")
}
guard simulator.stateString == "Booted" else { fail("Simulator \(udid) is \(simulator.stateString), not Booted") }

let keyboard = SimulatorKeyboard(udid: udid)

// Keyboard mode: before an app is started, has it read keys with the layout of the Mac's language, and exits.
if CommandLine.arguments.contains("--keyboard") {
    let language = KeyboardLayout.macLanguage()
    do {
        try keyboard.set(language, on: simulator)
        print(language)
        exit(0)
    } catch {
        fail("Could not set the keyboard language to \(language): \(error.localizedDescription)")
    }
}

// Accessibility mode: prints the frontmost app's accessibility elements as JSON and exits.
if CommandLine.arguments.contains("--accessibility") {
    do {
        let elements = try simulator.accessibilityElements()
        let data = try JSONSerialization.data(withJSONObject: ["elements": elements], options: [])
        FileHandle.standardOutput.write(data)
        FileHandle.standardOutput.write(Data("\n".utf8))
        exit(0)
    } catch {
        fail("Could not read the accessibility tree: \(error.localizedDescription)")
    }
}

if let snapshotPath = argument("--snapshot") {
    let done = DispatchSemaphore(value: 0)
    let encoder = FrameEncoder()
    var written = false
    do {
        try simulator.startFrames(on: DispatchQueue(label: "snapshot")) { surface in
            guard !written, let frame = encoder.encode(surface) else { return }
            written = true
            try? frame.jpeg.write(to: URL(fileURLWithPath: snapshotPath))
            Log.info("Wrote \(frame.width)x\(frame.height) frame to \(snapshotPath)")
            done.signal()
        }
    } catch {
        fail("Could not capture frames: \(error.localizedDescription)")
    }
    if done.wait(timeout: .now() + 10) == .timedOut { fail("No frame within 10s") }
    simulator.stopFrames()
    exit(0)
}

// Something else may have set another one meanwhile: apps started from here on read keys like those Dockside started.
do { try keyboard.set(keyboard.language, on: simulator) } catch { Log.info("Could not set the keyboard language: \(error.localizedDescription)") }

let helper = SimulatorHelper(simulator: simulator, keyboard: keyboard, panels: simulator.panelIDs.count > 1 ? Panels(udid: udid, developerDir: developerDirectory()) : nil)
do {
    try helper.start()
} catch {
    fail("Could not capture frames: \(error.localizedDescription)")
}
readCommands(helper.handle, stop: helper.stop)

import Foundation
import HelperCore
import IOSurface
import SimBridge

// Usage:
//   tandem-sim-helper --udid <UDID> [--developer-dir <path>]
//       Streams frames to stdout and reads JSON-line commands from stdin. Exits when stdin closes.
//   tandem-sim-helper --udid <UDID> --snapshot <file.jpg>
//       Captures one frame to a file and exits (diagnostics).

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
//   tandem-sim-helper --encode <output.mp4>   reads timestamped JPEG frames from stdin.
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
//   tandem-sim-helper --notification-permission <grant|deny|reset> --data-dir <simulator HOME>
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

guard let udid = argument("--udid") else { fail("--udid is required") }

let simulator: TNDSimulator
do {
    simulator = try TNDSimulator(udid: udid, developerDir: developerDirectory())
} catch {
    fail("Could not open simulator \(udid): \(error.localizedDescription)")
}
guard simulator.stateString == "Booted" else { fail("Simulator \(udid) is \(simulator.stateString), not Booted") }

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

signal(SIGPIPE, SIG_IGN)
let helper = SimulatorHelper(simulator: simulator)
do {
    try helper.start()
} catch {
    fail("Could not capture frames: \(error.localizedDescription)")
}

// Read commands until the plugin closes stdin.
DispatchQueue.global(qos: .userInitiated).async {
    while let line = readLine(strippingNewline: true) {
        if line.isEmpty { continue }
        do {
            helper.handle(try Command.parse(line))
        } catch {
            Log.info("\(error)")
        }
    }
    helper.stop()
    exit(0)
}

dispatchMain()

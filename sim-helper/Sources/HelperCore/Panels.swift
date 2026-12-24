import Foundation

/// The two panels of a foldable iPhone: the cover, and the inner one it shows when it is unfolded. CoreSimulator offers
/// a framebuffer for each, but not which of them is lit; devicectl knows.
public struct Panels {
    public struct Panel: Equatable {
        public let id: UInt32
        public let inner: Bool
    }

    let udid: String
    let developerDir: String

    public init(udid: String, developerDir: String) {
        self.udid = udid
        self.developerDir = developerDir
    }

    /// The panel that is lit, nil when devicectl does not say.
    public func active() -> Panel? {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/xcrun")
        process.arguments = ["devicectl", "device", "info", "displays", "--device", udid, "--timeout", "5", "-q", "-j", "-"]
        process.environment = ProcessInfo.processInfo.environment.merging(["DEVELOPER_DIR": developerDir]) { $1 }
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = FileHandle.nullDevice
        do { try process.run() } catch {
            Log.info("devicectl did not start: \(error)")
            return nil
        }
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        return Panels.active(in: data)
    }

    static func active(in json: Data) -> Panel? {
        guard let root = try? JSONSerialization.jsonObject(with: json) as? [String: Any],
              let displays = (root["result"] as? [String: Any])?["displays"] as? [[String: Any]],
              let lit = displays.first(where: { $0["active"] as? Bool == true && ($0["type"] as? [String: Any])?["integrated"] != nil }),
              let id = lit["displayId"] as? NSNumber
        else { return nil }
        return Panel(id: id.uint32Value, inner: lit["primary"] as? Bool == false)
    }

    /// Whether a phone folded to [angle] may show that panel. In between, it keeps the one it showed or changes.
    static func fits(angle: Double, inner: Bool) -> Bool {
        angle <= 0 ? !inner : angle >= 180 ? inner : true
    }

    /// Where to move the hinge before it is moved to [angle] again, nil when any panel fits there.
    static func nudge(_ angle: Double) -> Double? {
        angle <= 0 ? 30 : angle >= 180 ? 150 : nil
    }
}

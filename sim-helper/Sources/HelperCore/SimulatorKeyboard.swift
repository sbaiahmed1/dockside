import Foundation
import SimBridge

/**
 * The language whose layout a simulator's apps read keys with. It can be set, not asked, and an app keeps the one there
 * was when it started, also when the Mac's layout is another one by now. So what was set is written down for each
 * simulator, for every program that runs a helper on it.
 */
public struct SimulatorKeyboard {
    private let file: URL

    public init(udid: String, folder: URL = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent(".dockside/keyboards")) {
        file = folder.appendingPathComponent(udid)
    }

    /** What was last set here, or nil. */
    public var known: String? {
        guard let text = try? String(contentsOf: file, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
        return text.range(of: "^[A-Za-z]{2,3}([_-][A-Za-z]+)?$", options: .regularExpression) == nil ? nil : text
    }

    /** What the apps that run read keys with, as far as known: else as if something like Simulator had set the Mac's. */
    public var language: String { known ?? KeyboardLayout.macLanguage() }

    /** Sets [language] for the apps started from now on, or leaves both the simulator and what is noted as they were. */
    public func set(_ language: String, on simulator: TNDSimulator) throws {
        try set(language) { try simulator.setKeyboardLanguage($0) }
    }

    func set(_ language: String, apply: (String) throws -> Void) throws {
        let before = known
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        // Noted first: a simulator that reads other keys than are noted gets the wrong letters.
        try language.write(to: file, atomically: true, encoding: .utf8)
        do {
            try apply(language)
        } catch {
            if let before { try? before.write(to: file, atomically: true, encoding: .utf8) } else { try? FileManager.default.removeItem(at: file) }
            throw error
        }
    }
}

import Foundation

public struct HelperError: Error, CustomStringConvertible {
    public let description: String
    public init(_ description: String) { self.description = description }
}

public enum Log {
    /// Diagnostics go to stderr; stdout carries the binary protocol.
    public static func info(_ message: String) {
        FileHandle.standardError.write(Data("[dockside-sim-helper] \(message)\n".utf8))
    }
}

/// Helper → plugin messages on stdout: `[type:u8][length:u32 BE][payload]`.
public enum OutputMessage {
    case frame(width: Int, height: Int, jpeg: Data)
    case event([String: Any])

    public static let frameType: UInt8 = 1
    public static let eventType: UInt8 = 2

    public func encoded() -> Data {
        var payload = Data()
        let type: UInt8
        switch self {
        case let .frame(width, height, jpeg):
            type = Self.frameType
            payload.appendUInt32(UInt32(width))
            payload.appendUInt32(UInt32(height))
            payload.append(jpeg)
        case let .event(body):
            type = Self.eventType
            payload = (try? JSONSerialization.data(withJSONObject: body, options: [.sortedKeys])) ?? Data("{}".utf8)
        }
        var data = Data([type])
        data.appendUInt32(UInt32(payload.count))
        data.append(payload)
        return data
    }
}

extension Data {
    mutating func appendUInt32(_ value: UInt32) {
        var big = value.bigEndian
        Swift.withUnsafeBytes(of: &big) { append(contentsOf: $0) }
    }
}

/// Plugin → helper commands, one JSON object per line on stdin.
public enum Command: Equatable {
    public enum TouchPhase: String { case down, move, up }

    case touch(phase: TouchPhase, points: [Point])
    /// A key press (down then up) for a HID keyboard usage, optionally with Shift held.
    case keyPress(usage: UInt64, shift: Bool)
    /** Text, typed with the keys of the Mac's current keyboard layout. */
    case type(String)
    /// Command and the key that types the character on the layout in use, such as "a" to select all the text of a field.
    case shortcut(Character)
    case key(usage: UInt64, down: Bool)
    case button(name: String)
    case orientation(String)
    /// The angle of a foldable's hinge, 0 (closed) to 180 (open). The answer has its id.
    case hinge(Double, id: Int)
    case maxSize(width: Int, height: Int)
    case quality(Double)

    public struct Point: Equatable {
        public let x: Double
        public let y: Double
    }

    public static func parse(_ line: String) throws -> Command {
        guard let data = line.data(using: .utf8),
              let object = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let cmd = object["cmd"] as? String
        else { throw HelperError("Malformed command: \(line)") }

        func number(_ key: String) throws -> Double {
            guard let value = object[key] as? NSNumber else { throw HelperError("Missing \(key) in \(cmd)") }
            return value.doubleValue
        }

        switch cmd {
        case "touch":
            guard let phase = (object["phase"] as? String).flatMap(TouchPhase.init(rawValue:)),
                  let raw = object["points"] as? [[NSNumber]], !raw.isEmpty
            else { throw HelperError("Invalid touch: \(line)") }
            let points = raw.compactMap { pair -> Point? in
                pair.count == 2 ? Point(x: pair[0].doubleValue, y: pair[1].doubleValue) : nil
            }
            return .touch(phase: phase, points: points)
        case "keypress":
            return .keyPress(usage: UInt64(try number("usage")), shift: (object["shift"] as? Bool) ?? false)
        case "type":
            guard let text = object["text"] as? String else { throw HelperError("Missing text") }
            return .type(text)
        case "shortcut":
            guard let key = object["key"] as? String, key.count == 1 else { throw HelperError("Missing key") }
            return .shortcut(Character(key))
        case "key":
            return .key(usage: UInt64(try number("usage")), down: (object["down"] as? Bool) ?? true)
        case "button":
            guard let name = object["name"] as? String else { throw HelperError("Missing name") }
            return .button(name: name)
        case "orientation":
            guard let value = object["value"] as? String else { throw HelperError("Missing value") }
            return .orientation(value)
        case "hinge":
            guard let id = Int(exactly: try number("id")) else { throw HelperError("Invalid id in \(cmd)") }
            return .hinge(try number("angle"), id: id)
        case "maxSize":
            return .maxSize(width: Int(try number("width")), height: Int(try number("height")))
        case "quality":
            return .quality(try number("value"))
        default:
            throw HelperError("Unknown command \(cmd)")
        }
    }
}

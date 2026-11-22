import Carbon
import Foundation

/**
 * Typing text the way the simulator reads keys: it applies the Mac's keyboard layout (Simulator's
 * "Use the Same Keyboard Language as macOS"), so a character is sent as the key that produces it on
 * that layout (on AZERTY, "a" is the key US keyboards call Q). Built from the current input source
 * with UCKeyTranslate.
 */
public struct KeyStroke: Equatable {
    public let usage: UInt64
    public let shift: Bool
    public let option: Bool
}

public enum KeyboardLayout {
    /** Mac virtual key codes (Events.h, kVK_*) of the typing keys, with their USB HID usages (page 7). */
    static let virtualToHID: [UInt16: UInt64] = [
        0x00: 0x04, 0x01: 0x16, 0x02: 0x07, 0x03: 0x09, 0x04: 0x0B, 0x05: 0x0A, 0x06: 0x1D, 0x07: 0x1B,
        0x08: 0x06, 0x09: 0x19, 0x0A: 0x64, 0x0B: 0x05, 0x0C: 0x14, 0x0D: 0x1A, 0x0E: 0x08, 0x0F: 0x15,
        0x10: 0x1C, 0x11: 0x17, 0x12: 0x1E, 0x13: 0x1F, 0x14: 0x20, 0x15: 0x21, 0x16: 0x23, 0x17: 0x22,
        0x18: 0x2E, 0x19: 0x26, 0x1A: 0x24, 0x1B: 0x2D, 0x1C: 0x25, 0x1D: 0x27, 0x1E: 0x30, 0x1F: 0x12,
        0x20: 0x18, 0x21: 0x2F, 0x22: 0x0C, 0x23: 0x13, 0x25: 0x0F, 0x26: 0x0D, 0x27: 0x34, 0x28: 0x0E,
        0x29: 0x33, 0x2A: 0x31, 0x2B: 0x36, 0x2C: 0x38, 0x2D: 0x11, 0x2E: 0x10, 0x2F: 0x37, 0x32: 0x35,
    ]

    /** Keys that do not depend on the layout. */
    static let fixed: [Character: UInt64] = ["\n": 0x28, "\r": 0x28, "\t": 0x2B, " ": 0x2C]

    nonisolated(unsafe) private static var cached: (id: String, map: [Character: KeyStroke])?

    /** The stroke for [c] on the Mac's current layout, or nil when no key (with Shift or Option) types it. */
    public static func stroke(for c: Character) -> KeyStroke? {
        if let usage = fixed[c] { return KeyStroke(usage: usage, shift: false, option: false) }
        return currentMap()[c]
    }

    static func currentMap() -> [Character: KeyStroke] {
        guard let source = TISCopyCurrentKeyboardLayoutInputSource()?.takeRetainedValue() else { return [:] }
        let id = (TISGetInputSourceProperty(source, kTISPropertyInputSourceID)).map { Unmanaged<CFString>.fromOpaque($0).takeUnretainedValue() as String } ?? ""
        if let cached, cached.id == id { return cached.map }
        guard let raw = TISGetInputSourceProperty(source, kTISPropertyUnicodeKeyLayoutData) else { return [:] }
        let data = Unmanaged<CFData>.fromOpaque(raw).takeUnretainedValue() as Data
        var map: [Character: KeyStroke] = [:]
        data.withUnsafeBytes { buffer in
            guard let layout = buffer.baseAddress?.assumingMemoryBound(to: UCKeyboardLayout.self) else { return }
            // Fewer modifiers first: the plainest key that types a character wins.
            let modifiers: [(UInt32, Bool, Bool)] = [(0, false, false), (UInt32(shiftKey >> 8), true, false), (UInt32(optionKey >> 8), false, true), (UInt32((shiftKey | optionKey) >> 8), true, true)]
            for (state, shift, option) in modifiers {
                for (virtualKey, usage) in virtualToHID.sorted(by: { $0.key < $1.key }) {
                    var deadKeys: UInt32 = 0
                    var length = 0
                    var chars = [UniChar](repeating: 0, count: 4)
                    let status = UCKeyTranslate(layout, virtualKey, UInt16(kUCKeyActionDown), state, UInt32(LMGetKbdType()),
                                                OptionBits(kUCKeyTranslateNoDeadKeysBit), &deadKeys, chars.count, &length, &chars)
                    guard status == noErr, length == 1 else { continue }
                    let character = Character(String(utf16CodeUnits: chars, count: 1))
                    if map[character] == nil { map[character] = KeyStroke(usage: usage, shift: shift, option: option) }
                }
            }
        }
        cached = (id, map)
        return map
    }
}

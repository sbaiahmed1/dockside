import Carbon
import Foundation

/**
 * Typing text the way the simulator reads keys: with the layout of a language, that of the Mac when an app like
 * Simulator sets it. A character is sent as the key that produces it on that layout (on AZERTY, "a" is the key US
 * keyboards call Q), found with UCKeyTranslate. The layout is the usual one of the language, as the simulator knows
 * no other, whichever variant the Mac has (Dvorak, British).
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

    private static let spaceKey: UInt16 = 0x31

    /** Keys that do not depend on the layout. */
    static let fixed: [Character: UInt64] = ["\n": 0x28, "\r": 0x28, "\t": 0x2B, " ": 0x2C]

    nonisolated(unsafe) private static var cached: (language: String, map: [Character: [KeyStroke]])?

    /** The language of the Mac's current layout, such as "fr". */
    public static func macLanguage() -> String {
        guard let source = TISCopyCurrentKeyboardLayoutInputSource()?.takeRetainedValue(),
              let raw = TISGetInputSourceProperty(source, kTISPropertyInputSourceLanguages) else { return "en" }
        let languages = Unmanaged<CFArray>.fromOpaque(raw).takeUnretainedValue() as? [String]
        return languages?.first ?? "en"
    }

    /**
     * The strokes for [c] on the layout of [language], or nil when no keys type it. One with Shift or Option, or two:
     * an accent that waits for its letter (a dead key), and the letter, or a space for the accent alone.
     */
    public static func strokes(for c: Character, language: String) -> [KeyStroke]? {
        if let usage = fixed[c] { return [KeyStroke(usage: usage, shift: false, option: false)] }
        return map(language: language)[Character(String(c).precomposedStringWithCanonicalMapping)]
    }

    /** The layout people of [language] usually have: the Mac's own list names it, installed or not. */
    private static func source(language: String) -> TISInputSource? {
        if let id = usual[language] {
            let filter = [kTISPropertyInputSourceID as String: id] as CFDictionary
            if let found = (TISCreateInputSourceList(filter, true)?.takeRetainedValue() as? [TISInputSource])?.first { return found }
        }
        return TISCopyInputSourceForLanguage(language as CFString)?.takeRetainedValue() ?? TISCopyCurrentKeyboardLayoutInputSource()?.takeRetainedValue()
    }

    /** Those for which the Mac may answer with a variant that the user added. */
    private static let usual = [
        "en": "com.apple.keylayout.US", "fr": "com.apple.keylayout.French", "de": "com.apple.keylayout.German",
        "es": "com.apple.keylayout.Spanish-ISO", "it": "com.apple.keylayout.Italian-Pro", "pt": "com.apple.keylayout.Portuguese",
    ]

    static func map(language: String) -> [Character: [KeyStroke]] {
        if let cached, cached.language == language { return cached.map }
        guard let source = source(language: language) else { return [:] }
        guard let raw = TISGetInputSourceProperty(source, kTISPropertyUnicodeKeyLayoutData) else { return [:] }
        let data = Unmanaged<CFData>.fromOpaque(raw).takeUnretainedValue() as Data
        var map: [Character: [KeyStroke]] = [:]
        data.withUnsafeBytes { buffer in
            guard let layout = buffer.baseAddress?.assumingMemoryBound(to: UCKeyboardLayout.self) else { return }
            /** What a key types after [dead], an accent that waits, the state after it, and whether an accent waits then. */
            func translate(_ key: UInt16, _ modifiers: UInt32, after dead: UInt32) -> (character: Character?, state: UInt32, waits: Bool) {
                var state = dead
                var length = 0
                var chars = [UniChar](repeating: 0, count: 4)
                let status = UCKeyTranslate(layout, key, UInt16(kUCKeyActionDown), modifiers, UInt32(LMGetKbdType()), 0, &state, chars.count, &length, &chars)
                // The upper half remembers the accent that was used up.
                let waits = status == noErr && state & 0xFFFF != 0
                guard status == noErr, length > 0 else { return (nil, state, waits) }
                let text = String(utf16CodeUnits: chars, count: length).precomposedStringWithCanonicalMapping
                return (text.count == 1 ? text.first : nil, state, waits)
            }
            // Fewer modifiers first: the plainest key that types a character wins.
            let modifiers: [(UInt32, Bool, Bool)] = [(0, false, false), (UInt32(shiftKey >> 8), true, false), (UInt32(optionKey >> 8), false, true), (UInt32((shiftKey | optionKey) >> 8), true, true)]
            let keys = virtualToHID.sorted { $0.key < $1.key }
            var accents: [(stroke: KeyStroke, dead: UInt32)] = []
            for (state, shift, option) in modifiers {
                for (key, usage) in keys {
                    let stroke = KeyStroke(usage: usage, shift: shift, option: option)
                    let typed = translate(key, state, after: 0)
                    if typed.waits { accents.append((stroke, typed.state)) } else if let c = typed.character, map[c] == nil { map[c] = [stroke] }
                }
            }
            for accent in accents {
                if let c = translate(spaceKey, 0, after: accent.dead).character, map[c] == nil { map[c] = [accent.stroke, KeyStroke(usage: fixed[" "]!, shift: false, option: false)] }
                for (state, shift, option) in modifiers {
                    for (key, usage) in keys {
                        let typed = translate(key, state, after: accent.dead)
                        if !typed.waits, let c = typed.character, map[c] == nil { map[c] = [accent.stroke, KeyStroke(usage: usage, shift: shift, option: option)] }
                    }
                }
            }
        }
        cached = (language, map)
        return map
    }
}

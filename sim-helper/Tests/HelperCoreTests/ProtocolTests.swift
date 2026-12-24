import XCTest
import XPC
@testable import HelperCore

final class ProtocolTests: XCTestCase {
    func testParsesTouch() throws {
        let command = try Command.parse(#"{"cmd":"touch","phase":"down","points":[[0.5,0.25],[0.1,0.9]]}"#)
        XCTAssertEqual(command, .touch(phase: .down, points: [.init(x: 0.5, y: 0.25), .init(x: 0.1, y: 0.9)]))
    }

    func testParsesKeyPressAndButton() throws {
        XCTAssertEqual(try Command.parse(#"{"cmd":"keypress","usage":4,"shift":true}"#), .keyPress(usage: 4, shift: true))
        XCTAssertEqual(try Command.parse(#"{"cmd":"button","name":"home"}"#), .button(name: "home"))
        XCTAssertEqual(try Command.parse(#"{"cmd":"maxSize","width":400,"height":800}"#), .maxSize(width: 400, height: 800))
    }

    func testRejectsUnknownCommand() {
        XCTAssertThrowsError(try Command.parse(#"{"cmd":"nope"}"#))
        XCTAssertThrowsError(try Command.parse("not json"))
    }

    func testFrameEncoding() {
        let data = OutputMessage.frame(width: 2, height: 3, jpeg: Data([0xFF, 0xD8])).encoded()
        XCTAssertEqual(Array(data), [1, 0, 0, 0, 10, 0, 0, 0, 2, 0, 0, 0, 3, 0xFF, 0xD8])
    }

    func testDigitizerMessageShape() {
        let message = DTUHIDMessages.digitizer((0.25, 0.75), nil, phase: .position)
        XCTAssertEqual(String(cString: xpc_dictionary_get_string(message, "messageType")!), "IndigoDigitizerEvent")
        XCTAssertEqual(String(cString: xpc_dictionary_get_string(message, "featureIdentifier")!), DTUHIDService.digitizer)
        let payload = xpc_dictionary_get_value(message, "payload")!
        XCTAssertEqual(xpc_dictionary_get_uint64(payload, "eventType"), 1)
        XCTAssertNil(xpc_dictionary_get_value(payload, "pointTwo"))
        let point = xpc_dictionary_get_value(payload, "pointOne")!
        XCTAssertEqual(xpc_dictionary_get_double(point, "x"), 0.25)
        XCTAssertEqual(xpc_dictionary_get_double(point, "y"), 0.75)
    }

    func testScaleNeverUpscales() {
        XCTAssertEqual(FrameEncoder.scale(width: 1000, height: 2000, maxWidth: 500, maxHeight: 0), 0.5)
        XCTAssertEqual(FrameEncoder.scale(width: 100, height: 200, maxWidth: 500, maxHeight: 900), 1)
        XCTAssertEqual(FrameEncoder.scale(width: 1000, height: 2000, maxWidth: 0, maxHeight: 0), 1)
    }

    func testParsesTypeAndMapsCharactersOnTheSimulatorsLayout() throws {
        XCTAssertEqual(try Command.parse(#"{"cmd":"type","text":"Ada"}"#), .type("Ada"))
        XCTAssertEqual(try Command.parse(#"{"cmd":"shortcut","key":"v"}"#), .shortcut("v"))
        XCTAssertThrowsError(try Command.parse(#"{"cmd":"shortcut","key":"ab"}"#))
        // Whatever the Mac's layout, the simulator's has a key for every letter (with Shift for capitals).
        for language in ["en", "fr", "de"] {
            for c in "abcdefghijklmnopqrstuvwxyz" {
                XCTAssertEqual(KeyboardLayout.strokes(for: c, language: language)?.count, 1, "\(language): no key for \(c)")
                XCTAssertEqual(KeyboardLayout.strokes(for: Character(c.uppercased()), language: language)?.first?.shift, true, "\(c) shifted")
            }
            for c in (33...126).map({ Character(UnicodeScalar($0)!) }) {
                XCTAssertNotNil(KeyboardLayout.strokes(for: c, language: language), "\(language) cannot type \(c)")
            }
            XCTAssertEqual(KeyboardLayout.strokes(for: " ", language: language), [KeyStroke(usage: 0x2C, shift: false, option: false)])
        }
        // "a" is the key that US keyboards call Q on a French one.
        XCTAssertEqual(KeyboardLayout.strokes(for: "a", language: "fr"), [KeyStroke(usage: 0x14, shift: false, option: false)])
        XCTAssertEqual(KeyboardLayout.strokes(for: "a", language: "en"), [KeyStroke(usage: 0x04, shift: false, option: false)])
        XCTAssertEqual(KeyboardLayout.strokes(for: "ê", language: "en")?.count, 2)
    }

    func testRemembersTheLanguageOfASimulator() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let keyboard = SimulatorKeyboard(udid: "A", folder: folder)
        XCTAssertNil(keyboard.known)
        XCTAssertEqual(keyboard.language, KeyboardLayout.macLanguage())
        struct Refused: Error {}
        XCTAssertThrowsError(try keyboard.set("de") { _ in throw Refused() })
        XCTAssertNil(keyboard.known)
        try keyboard.set("de") { XCTAssertEqual($0, "de") }
        XCTAssertThrowsError(try keyboard.set("en") { _ in throw Refused() })
        XCTAssertEqual(keyboard.known, "de", "as before what failed")
        // A folder in place of the file cannot be written: the simulator is left alone.
        let blocked = SimulatorKeyboard(udid: "B", folder: folder)
        try FileManager.default.createDirectory(at: folder.appendingPathComponent("B/x"), withIntermediateDirectories: true)
        XCTAssertThrowsError(try blocked.set("fr") { _ in XCTFail("set though it was not noted") })
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try "fr\n".write(to: folder.appendingPathComponent("A"), atomically: true, encoding: .utf8)
        XCTAssertEqual(keyboard.language, "fr")
        try "../x".write(to: folder.appendingPathComponent("A"), atomically: true, encoding: .utf8)
        XCTAssertNil(keyboard.known)
    }
}

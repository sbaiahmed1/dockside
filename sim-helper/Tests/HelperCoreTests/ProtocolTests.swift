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

    func testParsesTypeAndMapsLettersOnTheCurrentLayout() throws {
        XCTAssertEqual(try Command.parse(#"{"cmd":"type","text":"Ada"}"#), .type("Ada"))
        // Whatever the Mac's layout, every letter has a key (with Shift for capitals).
        for c in "abcdefghijklmnopqrstuvwxyz" {
            XCTAssertNotNil(KeyboardLayout.stroke(for: c), "no key for \(c)")
            XCTAssertEqual(KeyboardLayout.stroke(for: Character(c.uppercased()))?.shift, true, "\(c) shifted")
        }
        XCTAssertEqual(KeyboardLayout.stroke(for: " "), KeyStroke(usage: 0x2C, shift: false, option: false))
    }
}

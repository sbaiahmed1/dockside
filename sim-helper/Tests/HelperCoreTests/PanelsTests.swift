import XCTest
@testable import HelperCore

final class PanelsTests: XCTestCase {
    private func displays(inner: Bool) -> Data {
        Data("""
        {"result": {"displays": [
          {"active": \(!inner), "displayId": 1, "primary": true, "type": {"integrated": {}}},
          {"active": true, "displayId": 2, "primary": false, "type": {"external": {}}},
          {"active": \(inner), "displayId": 3, "primary": false, "type": {"integrated": {}}}
        ]}}
        """.utf8)
    }

    func testFindsThePanelThatIsLit() {
        XCTAssertEqual(Panels.active(in: displays(inner: false)), Panels.Panel(id: 1, inner: false))
        XCTAssertEqual(Panels.active(in: displays(inner: true)), Panels.Panel(id: 3, inner: true))
        XCTAssertNil(Panels.active(in: Data()))
        XCTAssertNil(Panels.active(in: Data(#"{"error": {}}"#.utf8)))
    }

    func testKnowsThePanelOfAnAngle() throws {
        XCTAssertTrue(Panels.fits(angle: 0, inner: false))
        XCTAssertFalse(Panels.fits(angle: 0, inner: true))
        XCTAssertFalse(Panels.fits(angle: 180, inner: false))
        XCTAssertTrue(Panels.fits(angle: 90, inner: false) && Panels.fits(angle: 90, inner: true))
        XCTAssertEqual(Panels.nudge(0), 30)
        XCTAssertNil(Panels.nudge(90))
        XCTAssertEqual(try Command.parse(#"{"cmd":"hinge","angle":90,"id":7}"#), .hinge(90, id: 7))
        for id in ["1.5", "1e300", "\"7\""] { XCTAssertThrowsError(try Command.parse("{\"cmd\":\"hinge\",\"angle\":90,\"id\":\(id)}"), id) }
    }
}

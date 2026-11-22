import XCTest
@testable import HelperCore

final class NotificationSettingsTests: XCTestCase {
    private func sections(_ store: Data) throws -> [String: Any] {
        let root = try XCTUnwrap(try PropertyListSerialization.propertyList(from: store, format: nil) as? [String: Any])
        return try XCTUnwrap(root["sectionInfo"] as? [String: Any])
    }

    func testGrantsDeniesAndResetsAnAppKeepingOtherEntries() throws {
        let other = try PropertyListSerialization.data(
            fromPropertyList: ["sectionInfoVersionNumber": 3, "sectionInfo": ["com.apple.MobileSMS": Data([1, 2, 3])]],
            format: .binary, options: 0)

        let granted = try NotificationSettings.updated(store: other, bundleId: "dev.example", displayName: "Example", action: .grant)
        XCTAssertEqual(NotificationSettings.authorizationStatus(store: granted, bundleId: "dev.example"), 2)
        XCTAssertEqual(try sections(granted)["com.apple.MobileSMS"] as? Data, Data([1, 2, 3]))

        let denied = try NotificationSettings.updated(store: granted, bundleId: "dev.example", displayName: "Example", action: .deny)
        XCTAssertEqual(NotificationSettings.authorizationStatus(store: denied, bundleId: "dev.example"), 1)

        let reset = try NotificationSettings.updated(store: denied, bundleId: "dev.example", displayName: "Example", action: .reset)
        XCTAssertNil(try sections(reset)["dev.example"])
        XCTAssertNil(NotificationSettings.authorizationStatus(store: reset, bundleId: "dev.example"))
    }

    func testArchivesBulletinBoardClasses() throws {
        let store = try NotificationSettings.updated(store: nil, bundleId: "dev.example", displayName: "Example", action: .grant)
        let blob = try XCTUnwrap(try sections(store)["dev.example"] as? Data)
        let archive = try XCTUnwrap(try PropertyListSerialization.propertyList(from: blob, format: nil) as? [String: Any])
        let classNames = (archive["$objects"] as? [Any] ?? []).compactMap { ($0 as? [String: Any])?["$classname"] as? String }
        XCTAssertTrue(Set(classNames).isSuperset(of: ["BBSectionInfo", "BBSectionInfoSettings"]), "\(classNames)")
        let strings = (archive["$objects"] as? [Any] ?? []).compactMap { $0 as? String }
        XCTAssertTrue(strings.contains("dev.example"))
        XCTAssertTrue(strings.contains("Example"))
    }

    func testRejectsAStoreThatIsNotAPropertyList() {
        XCTAssertThrowsError(try NotificationSettings.updated(store: Data("nope".utf8), bundleId: "a", displayName: "a", action: .grant))
    }
}

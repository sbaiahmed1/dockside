import XCTest
@testable import HelperCore

final class DeviceScreenTests: XCTestCase {
    private let ipad = (id: "65E56FF7-0544-46E0-8A55-33AA05C791A3", name: "TYRFR1761TA2", model: "iOS Device")
    private let camera = (id: "0x1420000046d0825", name: "FaceTime HD Camera", model: "UVC Camera")

    func testTheUdidMatchesWithOrWithoutTheDash() {
        let phone = (id: "000081200043de821eb401e", name: "iPhone", model: "iOS Device")
        XCTAssertEqual(DeviceScreenHelper.pick(udid: "00008120-0043DE821EB401E", name: nil, in: [ipad, phone]), 1)
    }

    func testTheNameIsUsedWhenTheIdIsAnotherUuid() {
        XCTAssertEqual(DeviceScreenHelper.pick(udid: "00008130-000A093A0292001C", name: "TYRFR1761TA2", in: [camera, ipad]), 1)
    }

    func testTheOnlyIosDeviceIsUsedWhenNothingElseMatches() {
        XCTAssertEqual(DeviceScreenHelper.pick(udid: "00008130-000A093A0292001C", name: "Renamed", in: [camera, ipad]), 1)
    }

    func testNothingIsChosenAmongSeveralIosDevicesOrOnlyCameras() {
        let other = (id: "B", name: "iPhone", model: "iOS Device")
        XCTAssertNil(DeviceScreenHelper.pick(udid: "00008130", name: "Renamed", in: [ipad, other]))
        XCTAssertNil(DeviceScreenHelper.pick(udid: "00008130", name: nil, in: [camera]))
    }
}

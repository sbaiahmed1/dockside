import XCTest
@testable import HelperCore

final class AnnexBParserTests: XCTestCase {
    func testUnitsAreSplitOnBothStartCodesAndTheLastWaitsForTheNext() {
        var parser = AnnexBParser()
        let stream = Data([0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 4, 5])
        XCTAssertEqual(parser.append(stream), [Data([0x67, 1, 2]), Data([0x68, 3])])
        XCTAssertEqual(parser.flush(), Data([0x65, 4, 5]))
        XCTAssertNil(parser.flush())
    }

    func testAStartCodeSplitAcrossReadsIsFound() {
        var parser = AnnexBParser()
        XCTAssertEqual(parser.append(Data([0, 0, 0, 1, 0x41, 9, 0, 0])), [])
        XCTAssertEqual(parser.append(Data([0, 1, 0x41, 8])), [Data([0x41, 9])])
        XCTAssertEqual(parser.flush(), Data([0x41, 8]))
    }

    func testBytesBeforeTheFirstStartCodeAreDropped() {
        var parser = AnnexBParser()
        XCTAssertEqual(parser.append(Data([7, 7, 7, 7, 7])), [])
        XCTAssertEqual(parser.append(Data([0, 0, 1, 0x41, 1, 0, 0, 1, 0x41, 2])), [Data([0x41, 1])])
    }
}

// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "TandemSimHelper",
    platforms: [.macOS(.v14)],
    products: [
        .executable(name: "tandem-sim-helper", targets: ["tandem-sim-helper"]),
    ],
    targets: [
        // Objective-C layer over the private CoreSimulator APIs: they raise Objective-C exceptions,
        // which Swift cannot catch.
        .target(
            name: "SimBridge",
            path: "Sources/SimBridge",
            linkerSettings: [.linkedFramework("IOSurface"), .linkedFramework("Foundation")]
        ),
        .target(
            name: "HelperCore",
            dependencies: ["SimBridge"],
            path: "Sources/HelperCore",
            linkerSettings: [.linkedFramework("CoreImage"), .linkedFramework("ImageIO"), .linkedFramework("AVFoundation"), .linkedFramework("Carbon"),
                            .linkedFramework("CoreMediaIO"), .linkedFramework("CoreMedia"), .linkedFramework("CoreVideo"), .linkedFramework("VideoToolbox")]
        ),
        .executableTarget(
            name: "tandem-sim-helper",
            dependencies: ["HelperCore"],
            path: "Sources/tandem-sim-helper"
        ),
        .testTarget(
            name: "HelperCoreTests",
            dependencies: ["HelperCore"],
            path: "Tests/HelperCoreTests"
        ),
    ]
)

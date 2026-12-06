// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "ODAIKitVideoBridge",
    platforms: [.iOS(.v15)],
    products: [
        .library(name: "ODAIKitVideoBridge", targets: ["ODAIKitVideoBridge"]),
        .library(name: "ODAIKitAppleVideo", targets: ["ODAIKitAppleVideo"]),
    ],
    targets: [
        .target(name: "ODAIKitCore"),
        .target(name: "ODAIKitVideo", dependencies: ["ODAIKitCore"]),
        .target(name: "ODAIKitAppleVideo", dependencies: ["ODAIKitCore", "ODAIKitVideo"]),
        .binaryTarget(name: "ODAIKitBinding", path: "Vendor/ODAIKitBinding.xcframework"),
        .target(
            name: "ODAIKitVideoBridge",
            dependencies: ["ODAIKitBinding", "ODAIKitCore", "ODAIKitVideo"],
            linkerSettings: [
                .linkedLibrary("c++"),
                .linkedLibrary("sqlite3"),
            ]
        ),
    ]
)

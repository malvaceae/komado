// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KomadoCore",
    platforms: [.macOS(.v13)],
    products: [
        .library(name: "KomadoCore", targets: ["KomadoCore"]),
        .executable(name: "KomadoHost", targets: ["KomadoHost"]),
    ],
    dependencies: [
        .package(path: "../protocol"),
        .package(url: "https://github.com/apple/swift-certificates.git", exact: "1.21.2"),
        .package(url: "https://github.com/livekit/webrtc-xcframework.git", exact: "150.7871.08"),
    ],
    targets: [
        .target(name: "KomadoCore", dependencies: [
            .product(name: "KomadoProtocol", package: "protocol"),
            .product(name: "X509", package: "swift-certificates"),
        ]),
        .executableTarget(name: "KomadoHost", dependencies: ["KomadoCore", .product(name: "LiveKitWebRTC", package: "webrtc-xcframework")],
                          linkerSettings: [.unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path/../Frameworks"])]),
        .testTarget(name: "KomadoCoreTests", dependencies: ["KomadoCore", .product(name: "X509", package: "swift-certificates")]),
        .testTarget(name: "KomadoHostTests", dependencies: ["KomadoHost", "KomadoCore"]),
    ]
)

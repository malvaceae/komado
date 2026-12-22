// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KomadoProtocol",
    platforms: [.macOS(.v13), .iOS(.v17)],
    products: [
        .library(name: "KomadoProtocol", targets: ["KomadoProtocol"]),
    ],
    targets: [
        .target(name: "KomadoProtocol"),
    ]
)

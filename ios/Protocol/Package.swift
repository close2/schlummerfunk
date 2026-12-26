// swift-tools-version:5.9
import PackageDescription

// The app compiles these sources as part of its own module. This package exists for the tests,
// which also run on Linux (there CryptoKit comes from swift-crypto).
let package = Package(
    name: "SchlummerfunkProtocol",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "SchlummerfunkProtocol", targets: ["SchlummerfunkProtocol"])],
    dependencies: [.package(url: "https://github.com/apple/swift-crypto.git", from: "3.0.0")],
    targets: [
        .target(
            name: "SchlummerfunkProtocol",
            dependencies: [.product(name: "Crypto", package: "swift-crypto", condition: .when(platforms: [.linux]))],
            swiftSettings: [.unsafeFlags(["-warnings-as-errors"], .when(configuration: .release))]),
        .testTarget(name: "SchlummerfunkProtocolTests", dependencies: ["SchlummerfunkProtocol"]),
    ],
    swiftLanguageVersions: [.v5]
)

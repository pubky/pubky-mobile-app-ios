// swift-tools-version: 6.0
//
// PubkyCoreKit wraps the prebuilt pubky-core-ffi iOS bindings.
//
// Everything under Vendor/ is fetched by scripts/bootstrap.sh at the revision pinned in
// Dependencies.lock and is git-ignored; this manifest does not resolve until bootstrap has run.
// The generated UniFFI bindings (uniffi 0.25) rely on nonisolated global state and non-Sendable
// types, so this package compiles in Swift 5 language mode and the app consumes it from Swift 6.
import PackageDescription

let package = Package(
    name: "PubkyCoreKit",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "PubkyCoreKit", targets: ["PubkyCoreKit"]),
    ],
    targets: [
        .binaryTarget(
            name: "PubkyCoreFFI",
            path: "Vendor/PubkyCore.xcframework"
        ),
        .target(
            name: "PubkyCoreKit",
            dependencies: ["PubkyCoreFFI"],
            path: "Vendor/Sources/PubkyCoreKit",
            linkerSettings: [
                .linkedLibrary("resolv"),
                .linkedFramework("Security"),
                .linkedFramework("SystemConfiguration"),
            ]
        ),
        .testTarget(
            name: "PubkyCoreKitTests",
            dependencies: ["PubkyCoreKit"],
            path: "Tests/PubkyCoreKitTests"
        ),
    ],
    swiftLanguageModes: [.v5]
)

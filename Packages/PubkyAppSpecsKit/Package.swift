// swift-tools-version: 6.0
//
// PubkyAppSpecsKit wraps the pubky-app-specs UniFFI bindings (write-object builders, URI helpers,
// validation limits). Spike: Vendor/ is produced by the pubky-app-specs-ffi-spike crate's
// build_ios.sh; the real artifact should be published by the pubky-app-specs repository and fetched
// by scripts/bootstrap.sh like PubkyCoreKit. The xcframework is a *dynamic* framework on purpose so
// its Rust runtime stays separate from PubkyCore's static library.
import PackageDescription

let package = Package(
    name: "PubkyAppSpecsKit",
    platforms: [.iOS(.v17)],
    products: [
        .library(name: "PubkyAppSpecsKit", targets: ["PubkyAppSpecsKit"]),
    ],
    targets: [
        .binaryTarget(
            name: "PubkyAppSpecsFFI",
            path: "Vendor/PubkyAppSpecs.xcframework"
        ),
        .target(
            name: "PubkyAppSpecsKit",
            dependencies: ["PubkyAppSpecsFFI"],
            path: "Vendor/Sources/PubkyAppSpecsKit"
        ),
    ],
    swiftLanguageModes: [.v5]
)

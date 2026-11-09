// swift-tools-version: 6.0
//
// PubkyAppSpecsKit wraps the pubky-app-specs UniFFI bindings (write-object builders, URI helpers,
// validation limits). Vendor/ is git-ignored and produced by rust/pubky-app-specs-ffi/build_ios.sh,
// which scripts/bootstrap.sh runs. The xcframework is a dynamic framework because that script wraps
// the crate's dylib in one and generates the bindings from it.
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

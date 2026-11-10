import Testing
import UIKit
@testable import PubkyApp

/// Guards the bundled design-system resources: the Inter Tight named instances must resolve and
/// every Figma `base/*` token must exist as a color set.
struct DesignSystemTests {
    @Test(arguments: [
        PubkyFont.Family.light,
        PubkyFont.Family.regular,
        PubkyFont.Family.medium,
        PubkyFont.Family.bold,
    ])
    func interTightInstanceIsRegistered(name: String) {
        #expect(UIFont(name: name, size: 16) != nil, "\(name) missing: check UIAppFonts and the bundled variable font")
    }

    @Test(arguments: [
        "BaseBackground", "BaseForeground", "BaseBrand", "BasePrimary", "BasePrimaryForeground",
        "BaseMutedForeground", "BaseSecondary", "BaseSecondaryForeground", "BaseBorder", "AccentColor",
    ])
    func colorTokenExists(name: String) {
        #expect(UIColor(named: name, in: .main, compatibleWith: nil) != nil, "\(name) color set missing")
    }

    @Test(arguments: ["PubkyLogo", "IconLogIn", "IconBitkit", "Swirl"])
    func imageAssetExists(name: String) {
        #expect(UIImage(named: name, in: .main, compatibleWith: nil) != nil, "\(name) image set missing")
    }

}

import Foundation
import UIKit

/// Opens an external URL (Ring). A `true` result only means iOS accepted the URL; it proves
/// neither that Ring handled it nor anything about authentication.
@MainActor
protocol URLOpener {
    func open(_ url: URL) async -> Bool
}

struct UIApplicationURLOpener: URLOpener {
    func open(_ url: URL) async -> Bool {
        await UIApplication.shared.open(url, options: [:])
    }
}

import Observation
import SwiftUI

/// Whether the keyboard is on screen, for the views that get out of its way (the floating bar, the "+"). It
/// is its own observable so that only the views that read `isVisible` re-evaluate when it changes.
@MainActor
@Observable
final class KeyboardState {
    private(set) var isVisible = false

    /// The keyboard shows up as a bottom safe-area inset far taller than the home indicator.
    func update(bottomInset: CGFloat) {
        let visible = bottomInset > 100
        if visible != isVisible { isVisible = visible }
    }
}

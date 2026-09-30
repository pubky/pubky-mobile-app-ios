import Observation
import SwiftUI

/// Whether the on-screen keyboard is up, for the views that get out of its way (the floating bar, the "+", the
/// space reserved for the bar). It is its own observable so that only the views that read `isVisible`
/// re-evaluate when it changes, and it goes by the system's keyboard notifications: the inset it leaves in
/// the safe area depends on the device and on the shortcut bar of a hardware keyboard, and no threshold on it
/// is right for all of them.
@MainActor
@Observable
final class KeyboardState {
    private(set) var isVisible = false

    @ObservationIgnored private var observers: NotificationObservers?

    init(center: NotificationCenter = .default) {
        observers = NotificationObservers(center: center, [
            .init(UIResponder.keyboardWillShowNotification) { [weak self] in self?.set(visible: true) },
            .init(UIResponder.keyboardWillHideNotification) { [weak self] in self?.set(visible: false) },
        ])
    }

    private func set(visible: Bool) {
        if visible != isVisible { isVisible = visible }
    }
}

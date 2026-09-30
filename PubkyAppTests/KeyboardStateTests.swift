import Foundation
import Observation
import Testing
import UIKit
@testable import PubkyApp

/// `keyboardVisible` was "the bottom safe-area inset is over 100": a hardware keyboard's shortcut bar (under 100)
/// left the bar riding on top of the keyboard, and every toggle re-ran the whole shell (review L4).
@MainActor
struct KeyboardStateTests {
    private let center = NotificationCenter()

    private func waitUntil(_ condition: () -> Bool) async throws {
        for _ in 0..<100 where !condition() { try await Task.sleep(for: .milliseconds(10)) }
    }

    @Test func followsTheKeyboardNotifications() async throws {
        let keyboard = KeyboardState(center: center)
        #expect(keyboard.isVisible == false)

        center.post(name: UIResponder.keyboardWillShowNotification, object: nil)
        try await waitUntil { keyboard.isVisible }
        #expect(keyboard.isVisible)

        center.post(name: UIResponder.keyboardWillHideNotification, object: nil)
        try await waitUntil { !keyboard.isVisible }
        #expect(keyboard.isVisible == false)
    }

    @Test func aRepeatedShowIsNotAChange() async throws {
        let keyboard = KeyboardState(center: center)
        center.post(name: UIResponder.keyboardWillShowNotification, object: nil)
        try await waitUntil { keyboard.isVisible }

        // Observers of `isVisible` are told about changes only: a second show (another input mode) is not one.
        let told = Told()
        withObservationTracking { _ = keyboard.isVisible } onChange: { told.count += 1 }
        center.post(name: UIResponder.keyboardWillShowNotification, object: nil)
        try await Task.sleep(for: .milliseconds(100))
        #expect(told.count == 0)
        center.post(name: UIResponder.keyboardWillHideNotification, object: nil)
        try await waitUntil { told.count > 0 }
        #expect(told.count == 1)
    }

    @Test func aStateThatIsGoneStopsListening() async throws {
        weak var weakKeyboard: KeyboardState?
        do {
            let keyboard = KeyboardState(center: center)
            weakKeyboard = keyboard
        }
        #expect(weakKeyboard == nil, "the observers do not keep it alive")
        // Posting to the gone observers neither crashes nor does anything.
        center.post(name: UIResponder.keyboardWillShowNotification, object: nil)
        try await Task.sleep(for: .milliseconds(50))
    }
}

private final class Told: @unchecked Sendable {
    var count = 0
}

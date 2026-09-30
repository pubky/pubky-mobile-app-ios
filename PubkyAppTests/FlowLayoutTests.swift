import SwiftUI
import Testing
import UIKit
@testable import PubkyApp

/// `FlowLayout` sized every chip with `.unspecified`, so a chip wider than the row (a long tag at a large text size)
/// overflowed the card instead of wrapping or truncating to the row's width.
@MainActor
struct FlowLayoutTests {
    private let width: CGFloat = 300

    private func size<Content: View>(@ViewBuilder _ content: () -> Content) -> CGSize {
        let host = UIHostingController(rootView: FlowLayout(spacing: 8) { content() }.fixedSize(horizontal: false, vertical: true).frame(width: width))
        host.view.frame = CGRect(x: 0, y: 0, width: width, height: 1000)
        return host.sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude))
    }

    private static let long = Array(repeating: "supercalifragilistic", count: 6).joined(separator: " ")

    @Test func chipsThatFitKeepTheirSizesAndWrapBetweenRows() {
        let one = size { Text("bitcoin") }
        let rows = size {
            Text("bitcoin")
            Text("pubky")
            Text(String(repeating: "x", count: 25))
            Text("keys")
        }
        #expect(one.height > 0)
        #expect(rows.height > one.height * 1.5, "a row filled up and the next chips went under it: \(rows) vs \(one)")
        #expect(rows.height < one.height * 3, "two rows, not one chip to a row: \(rows) vs \(one)")
    }

    @Test func aChipWiderThanTheRowIsGivenTheRowsWidthAndWraps() {
        let one = size { Text("bitcoin") }
        let wide = size { Text(Self.long) }
        #expect(wide.width <= width + 0.5, "never wider than the card: \(wide)")
        #expect(wide.height > one.height * 2.5, "its text wrapped within the row instead of running off one line: \(wide) vs \(one)")
    }

    @Test func aWideChipDoesNotDisturbTheOnesAroundIt() {
        let one = size { Text("bitcoin") }
        let rows = size {
            Text("bitcoin")
            Text(Self.long)
            Text("keys")
        }
        // The short chip, the wrapped long one alone on its rows, then the short one.
        #expect(rows.height > one.height * 4, "\(rows) vs \(one)")
        #expect(rows.width <= width + 0.5)
    }
}

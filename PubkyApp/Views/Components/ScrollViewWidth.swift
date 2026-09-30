import SwiftUI

extension View {
    /// At least as wide as the horizontal `ScrollView` it is the content of, and as wide as it needs to be when that is
    /// more: a row that fills the screen when it is short (its flexible children share the width) and scrolls when it
    /// is long. The width is the scroll view's, read through `containerRelativeFrame` from a zero-height strut, so
    /// nothing consults the process's screen.
    func atLeastScrollViewWidth(alignment: Alignment = .leading) -> some View {
        ZStack(alignment: alignment) {
            Color.clear
                .frame(height: 0)
                .containerRelativeFrame(.horizontal)
            self
        }
    }
}

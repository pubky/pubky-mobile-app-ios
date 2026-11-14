import SwiftUI

/// The Home screen's floating "+" (web `Fab`, Plus icon; Figma "Pubky / Bottombar"'s
/// "Drawer / Example Content / Button"): an 80pt circle of white at 12%, so the feed shows through, with a white 40pt
/// Plus and the `shadow/xl` drop shadow, at the bottom trailing corner. It opens the composer for a new post. Home places
/// it on top of the floating bottom bar.
///
/// The Plus is drawn with the web's hairline stroke (`strokeWidth={0.8}` on a 24pt grid, 1.33pt at 40pt); the bundled
/// icon is the usual 2pt Lucide stroke, three times as heavy at this size. There is no system material behind it: even
/// the thinnest one blurs the feed into a solid grey disc.
struct ComposeButton: View {
    static let size: CGFloat = 80

    @Environment(\.compose) private var compose

    var body: some View {
        Button {
            compose(.post)
        } label: {
            PlusGlyph()
                .stroke(Color.baseForeground, style: StrokeStyle(lineWidth: 0.8 * 40 / 24, lineCap: .round))
                .frame(width: 40, height: 40)
                .frame(width: Self.size, height: Self.size)
                .background(Color.white.opacity(0.12), in: Circle())
                .compositingGroup()
                .shadow(color: Color.baseBackground.opacity(0.25), radius: 5, x: 0, y: 8)
                .shadow(color: Color.baseBackground.opacity(0.5), radius: 12.5, x: 0, y: 20)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("New post")
        .accessibilityIdentifier(AccessibilityID.composeButton)
    }
}

/// Lucide's Plus (`M5 12h14`, `M12 5v14` on a 24pt grid), as a shape so its stroke can be set.
private struct PlusGlyph: Shape {
    func path(in rect: CGRect) -> Path {
        let unit = rect.width / 24
        var path = Path()
        path.move(to: CGPoint(x: rect.minX + 5 * unit, y: rect.midY))
        path.addLine(to: CGPoint(x: rect.minX + 19 * unit, y: rect.midY))
        path.move(to: CGPoint(x: rect.midX, y: rect.minY + 5 * unit))
        path.addLine(to: CGPoint(x: rect.midX, y: rect.minY + 19 * unit))
        return path
    }
}

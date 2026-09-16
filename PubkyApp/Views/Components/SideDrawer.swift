import SwiftUI

/// Figma "Pubky / Menu Slide": a panel that slides in from an edge over a dimmed backdrop, with a
/// `base/border` edge and the `shadow/2xl` drop shadow. Tap the backdrop or swipe to dismiss.
struct SideDrawer<Content: View>: View {
    @Binding var isPresented: Bool
    var edge: HorizontalEdge = .leading
    var width: CGFloat = 280
    @ViewBuilder var content: () -> Content

    @GestureState private var dragOffset: CGFloat = 0

    var body: some View {
        ZStack(alignment: edge == .leading ? .leading : .trailing) {
            if isPresented {
                Color.black.opacity(0.6)
                    .ignoresSafeArea()
                    .onTapGesture { isPresented = false }
                    .transition(.opacity)
                    .accessibilityLabel("Close menu")
                    .accessibilityAddTraits(.isButton)

                ScrollView {
                    content()
                        .padding(Spacing.s6)
                }
                .scrollIndicators(.hidden)
                .frame(width: width)
                .frame(maxHeight: .infinity)
                // The panel paints edge to edge, but its content stays inside the safe area so it
                // never sits under the status bar or the home indicator.
                .background(Color.baseBackground.ignoresSafeArea())
                .overlay(alignment: edge == .leading ? .trailing : .leading) {
                    Rectangle().fill(Color.baseBorder).frame(width: 1).ignoresSafeArea()
                }
                .shadow(color: Color.baseBackground.opacity(0.75), radius: 50, x: 0, y: 50)
                .offset(x: dragOffset)
                .gesture(
                    DragGesture()
                        .updating($dragOffset) { value, state, _ in
                            let translation = value.translation.width
                            state = edge == .leading ? min(0, translation) : max(0, translation)
                        }
                        .onEnded { value in
                            let translation = value.translation.width
                            if (edge == .leading && translation < -width / 3) || (edge == .trailing && translation > width / 3) {
                                isPresented = false
                            }
                        }
                )
                .transition(.move(edge: edge == .leading ? .leading : .trailing))
            }
        }
        .animation(.easeInOut(duration: 0.25), value: isPresented)
    }
}

/// Figma "Typography / H5" section heading in drawers: `text-2xl/light` muted.
struct DrawerSectionTitle: View {
    let title: String

    var body: some View {
        Text(title)
            .font(.custom(PubkyFont.Family.light, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseMutedForeground)
            .frame(maxWidth: .infinity, alignment: .leading)
    }
}

import SwiftUI

/// shadcn `Button` variants from the Pubky design library, as SwiftUI button styles.
///
/// Labels are expected to be `Label("Text", image:)` or plain `Text`; the style supplies the
/// capsule, colors, 8pt icon gap and 16pt icon size.
struct PubkyButtonStyle: ButtonStyle {
    enum Variant {
        /// `variant=Action`: brand fill, dark text. The primary call to action.
        case action
        /// `variant=Secondary`: `base/secondary` fill, light text.
        case secondary
        /// `variant=Outline`: translucent fill with a `base/border` stroke.
        case outline
    }

    enum Size {
        /// 60pt tall, 32pt horizontal padding (`Size=lg`).
        case large
        /// 40pt tall, 16pt horizontal padding (default).
        case regular
        /// 32pt tall, 14pt horizontal padding (`Size=sm`).
        case small
    }

    var variant: Variant
    var size: Size = .regular
    var fullWidth = true

    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .labelStyle(PubkyButtonLabelStyle())
            .font(PubkyFont.buttonLabel)
            .foregroundStyle(foreground)
            .padding(.horizontal, horizontalPadding)
            .frame(maxWidth: fullWidth ? .infinity : nil, minHeight: height, maxHeight: height)
            .background(background, in: Capsule())
            .overlay {
                if case .outline = variant {
                    Capsule().strokeBorder(Color.baseBorder, lineWidth: 1)
                }
            }
            .shadow(color: Color.baseBackground.opacity(0.2), radius: 1, x: 0, y: 1)
            .opacity(isEnabled ? (configuration.isPressed ? 0.9 : 1) : 0.5)
            .contentShape(Capsule())
            .animation(.easeOut(duration: 0.12), value: configuration.isPressed)
    }

    private var height: CGFloat {
        switch size {
        case .large: return 60
        case .regular: return 40
        case .small: return 32
        }
    }

    private var horizontalPadding: CGFloat {
        switch size {
        case .large: return Spacing.s8
        case .regular: return Spacing.s4
        case .small: return 14
        }
    }

    private var background: Color {
        switch variant {
        case .action: return .baseBrand
        case .secondary: return .baseSecondary
        case .outline: return .baseForeground.opacity(0.05)
        }
    }

    private var foreground: Color {
        switch variant {
        case .action: return .basePrimaryForeground
        case .secondary: return .baseSecondaryForeground
        case .outline: return .baseForeground
        }
    }
}

/// 16pt icon, 8pt gap, matching the Figma `Button` instance.
private struct PubkyButtonLabelStyle: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: Spacing.s2) {
            configuration.icon
                .frame(width: 16, height: 16)
            configuration.title
                .lineLimit(1)
        }
    }
}

extension ButtonStyle where Self == PubkyButtonStyle {
    static func pubky(_ variant: PubkyButtonStyle.Variant, size: PubkyButtonStyle.Size = .regular, fullWidth: Bool = true) -> PubkyButtonStyle {
        PubkyButtonStyle(variant: variant, size: size, fullWidth: fullWidth)
    }
}

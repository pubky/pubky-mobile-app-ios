import SwiftUI

/// Owns a `DeleteAccountModel` per dialog, made when the sheet first draws (the `LazyModel` pattern of the pushed
/// screens), so each time Settings opens the dialog it starts clean.
struct DeleteAccountScreen: View {
    let factory: DeleteAccountFactory
    @State private var lazyModel = LazyModel<DeleteAccountModel>()
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        DeleteAccountSheet(model: lazyModel { factory.make() }, cancel: { dismiss() })
    }
}

/// Web `DialogDeleteAccount` as a bottom sheet: the question, the destructive confirm (which counts "Deleting... N%"
/// while it works) and Cancel. While a deletion runs both buttons are off and the sheet cannot be dragged away. A failure
/// shows at the top of the sheet, because the app's own banners are underneath it. At accessibility text sizes the sheet
/// can also be pulled to full height, and its content scrolls.
struct DeleteAccountSheet: View {
    let model: DeleteAccountModel
    let cancel: () -> Void
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    var body: some View {
        ScrollView {
            content
                .padding(.horizontal, Spacing.s6)
                .padding(.top, Spacing.s8)
                .padding(.bottom, Spacing.s6)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .scrollBounceBehavior(.basedOnSize)
        .background(Color.baseBackground)
        .overlay(alignment: .top) { failureBanner }
        .animation(.default, value: model.failure)
        .presentationDetents(dynamicTypeSize.isAccessibilitySize ? [.medium, .large] : [.medium])
        .presentationBackground(Color.baseBackground)
        .interactiveDismissDisabled(model.isDeleting)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.deleteAccountScreen)
    }

    private var content: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                Text("Delete Account")
                    .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                    .foregroundStyle(Color.baseForeground)
                    .accessibilityAddTraits(.isHeader)
                Text("Are you sure? Your account information cannot be recovered.")
                    .font(PubkyFont.body)
                    .foregroundStyle(Color.baseForeground.opacity(0.8))
                    .fixedSize(horizontal: false, vertical: true)
            }
            VStack(spacing: Spacing.s3) {
                SettingsButton(title: model.confirmTitle, icon: .iconTrash2, destructive: true) { model.delete() }
                    .disabled(model.isDeleting)
                    .opacity(model.isDeleting ? 0.5 : 1)
                    .accessibilityIdentifier(AccessibilityID.deleteAccountConfirm)
                Button("Cancel", action: cancel)
                    .buttonStyle(.pubky(.outline))
                    .disabled(model.isDeleting)
                    .accessibilityIdentifier(AccessibilityID.deleteAccountCancel)
            }
        }
    }

    @ViewBuilder
    private var failureBanner: some View {
        if let failure = model.failure {
            WriteErrorBanner(message: failure.message) { model.dismissFailure(failure) }
                .padding(.top, Spacing.s2)
                .transition(.move(edge: .top).combined(with: .opacity))
                // Per failure: a second one while this shows is announced and gets its own five seconds.
                .task(id: failure.id) {
                    await BannerLifecycle.run(announcing: failure.message, lifetime: .seconds(5)) { model.dismissFailure(failure) }
                }
        }
    }
}

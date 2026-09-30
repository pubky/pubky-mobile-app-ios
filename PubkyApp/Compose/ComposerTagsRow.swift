import SwiftUI

/// The tags a post will get, under the text (web `PostInputTags`): the ones the user added as removable
/// chips, the hashtags found in the text as muted chips so it is clear they become tags too, and the
/// "add tag" field. Chips wrap like the tags on a post card.
struct ComposerTagsRow: View {
    @Bindable var model: ComposerModel
    /// Owned by the sheet so the toolbar's tag button can focus the field.
    var isFieldFocused: FocusState<Bool>.Binding

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            FlowLayout(spacing: Spacing.s2) {
                ForEach(model.explicitTags, id: \.self) { label in
                    ExplicitTagChip(label: label, isEnabled: model.isEditable) { model.removeTag(label) }
                }
                ForEach(model.derivedTags, id: \.self) { label in
                    DerivedTagChip(label: label)
                }
                tagField
            }
            if let message = model.tagMessage {
                Text(message)
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseDestructive)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier(AccessibilityID.composerTagMessage)
            }
        }
        .animation(.easeOut(duration: 0.15), value: model.explicitTags)
        .animation(.easeOut(duration: 0.15), value: model.derivedTags)
    }

    /// Figma "Pubky / Post / Tags / New Tag": 32pt bordered field; Return adds the tag.
    private var tagField: some View {
        TextField("add tag", text: $model.tagDraft)
            .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
            .foregroundStyle(Color.baseForeground)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .submitLabel(.done)
            .focused(isFieldFocused)
            .onSubmit {
                // A tag added, back to the text; a refused one stays in the field with its message.
                if model.addTag() { isFieldFocused.wrappedValue = false; model.isFocused = true }
            }
            .disabled(!model.isEditable)
            .padding(.horizontal, Spacing.s3)
            .frame(width: 128, height: 32)
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
            .accessibilityLabel("Add tag")
            .accessibilityIdentifier(AccessibilityID.composerTagField)
    }
}

/// A tag the user added: same chip as the post card's, with a remove mark. Tapping removes it.
private struct ExplicitTagChip: View {
    let label: String
    let isEnabled: Bool
    let remove: () -> Void

    var body: some View {
        Button(action: remove) {
            HStack(spacing: 6) {
                Text(label)
                    .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                    .lineLimit(1)
                Image(.iconX)
                    .resizable()
                    .frame(width: 12, height: 12)
                    .opacity(0.5)
            }
            .foregroundStyle(Color.baseForeground)
            .padding(.horizontal, Spacing.s3)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background {
                ZStack {
                    TagColor.color(for: label)
                    Color.baseBackground.opacity(0.7)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 8))
        }
        .buttonStyle(.plain)
        .disabled(!isEnabled)
        .accessibilityLabel("Tag \(label)")
        .accessibilityHint("Double tap to remove")
        .accessibilityIdentifier(AccessibilityID.composerTag(label))
    }
}

/// A hashtag in the text that will be written as a tag: muted, not interactive (delete it from the text).
private struct DerivedTagChip: View {
    let label: String

    var body: some View {
        Text("#\(label)")
            .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
            .foregroundStyle(Color.baseMutedForeground)
            .lineLimit(1)
            .padding(.horizontal, Spacing.s3)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background(Color.baseSecondary.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Tag \(label), from a hashtag in your text")
            .accessibilityIdentifier(AccessibilityID.composerDerivedTag(label))
    }
}

import SwiftUI

/// What rides above the keyboard while composing: the failure of the last publish, then either the mention
/// suggestions (when a mention is being typed) or the toolbar with `@`, the tag button and the counter.
struct ComposerAccessoryBar: View {
    @Bindable var model: ComposerModel
    let endpoints: NexusEndpoints
    let focusTagField: () -> Void

    @Environment(\.displayScale) private var displayScale

    var body: some View {
        VStack(spacing: 0) {
            if let error = model.errorMessage {
                Text(error)
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseDestructive)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, Spacing.s4)
                    .padding(.vertical, Spacing.s2)
                    .accessibilityIdentifier(AccessibilityID.composerError)
                    .transition(.opacity)
            }
            if model.mentions.suggestions.isEmpty {
                ComposerToolbar(model: model, focusTagField: focusTagField)
            } else {
                MentionSuggestionsView(suggestions: model.mentions.suggestions, endpoints: endpoints) { model.selectMention($0) }
            }
        }
        .frame(maxWidth: .infinity)
        .background(Color.baseBackground)
        .overlay(alignment: .top) {
            Rectangle().fill(Color.baseBorder).frame(height: 1 / displayScale)
        }
        .animation(.easeOut(duration: 0.15), value: model.errorMessage)
    }
}

/// `@`, tag and the character counter (web `PostInputActionBar`, minus the attachments and emoji that come
/// with later milestones). The counter shows when 200 or fewer characters remain and turns destructive over
/// the limit.
private struct ComposerToolbar: View {
    @Bindable var model: ComposerModel
    let focusTagField: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s1) {
            ToolbarIconButton(icon: .iconAtSign, label: "Mention someone", identifier: AccessibilityID.composerMentionButton) {
                model.insertAt()
            }
            ToolbarIconButton(icon: .iconTag, label: "Add tag", identifier: AccessibilityID.composerTagButton, action: focusTagField)
            Spacer(minLength: Spacing.s2)
            if model.showsCounter {
                Text("\(model.remaining)")
                    .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                    .monospacedDigit()
                    .foregroundStyle(model.isOverLimit ? Color.baseDestructive : Color.baseMutedForeground)
                    .padding(.trailing, Spacing.s3)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(model.counterAccessibilityLabel)
                    .accessibilityIdentifier(AccessibilityID.composerCounter)
            }
        }
        .padding(.horizontal, Spacing.s2)
        .frame(minHeight: 48)
        .disabled(!model.isEditable)
    }
}

/// A 44pt tap target with a 20pt Lucide icon.
private struct ToolbarIconButton: View {
    let icon: ImageResource
    let label: String
    let identifier: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(icon)
                .resizable()
                .frame(width: 20, height: 20)
                .foregroundStyle(Color.baseForeground)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
        .accessibilityIdentifier(identifier)
    }
}

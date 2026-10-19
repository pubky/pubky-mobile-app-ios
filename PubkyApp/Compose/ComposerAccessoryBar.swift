import SwiftUI

/// What rides above the keyboard while composing: the failure of the last publish (else what was not added from
/// the last pick of attachments), then either the mention suggestions (when a mention is being typed) or the toolbar
/// with `@`, the tag button, the Add image button and the counter.
struct ComposerAccessoryBar: View {
    @Bindable var model: ComposerModel
    let endpoints: NexusEndpoints
    let focusTagField: () -> Void
    let pickFiles: () -> Void
    let pickPhotos: () -> Void

    @Environment(\.displayScale) private var displayScale

    var body: some View {
        VStack(spacing: 0) {
            if let message = model.inlineMessage {
                Text(message)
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
                ComposerToolbar(model: model, focusTagField: focusTagField, pickFiles: pickFiles, pickPhotos: pickPhotos)
            } else {
                MentionSuggestionsView(suggestions: model.mentions.suggestions, endpoints: endpoints) { model.selectMention($0) }
            }
        }
        .frame(maxWidth: .infinity)
        .background(Color.baseBackground)
        .overlay(alignment: .top) {
            Rectangle().fill(Color.baseBorder).frame(height: 1 / displayScale)
        }
        .animation(.easeOut(duration: 0.15), value: model.inlineMessage)
    }
}

/// `@`, tag, Add image, Add article and the character counter (web `PostInputActionBar`, minus the emoji that come with
/// a later milestone). Add image is a menu of Photo Library and Choose File with `postFileAttachments` (the items of
/// iPhone Safari's own menu for the web's file input), else a plain photo button; it is off at the attachment limit, and
/// an article has neither it nor `@`. The counter shows when 200 or fewer characters remain and turns destructive over
/// the limit.
private struct ComposerToolbar: View {
    @Bindable var model: ComposerModel
    let focusTagField: () -> Void
    let pickFiles: () -> Void
    let pickPhotos: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s1) {
            if !model.isArticle {
                ToolbarIconButton(icon: .iconAtSign, label: "Mention someone", identifier: AccessibilityID.composerMentionButton) {
                    model.insertAt()
                }
            }
            if model.isTaggable {
                ToolbarIconButton(icon: .iconTag, label: "Add tag", identifier: AccessibilityID.composerTagButton, action: focusTagField)
            }
            if FeatureFlags.postAttachments && model.showsPhotoButton {
                if FeatureFlags.postFileAttachments {
                    Menu {
                        Button(action: pickPhotos) { Label("Photo Library", systemImage: "photo.on.rectangle") }
                            .accessibilityIdentifier(AccessibilityID.composerPickPhotos)
                        Button(action: pickFiles) { Label("Choose File", systemImage: "folder") }
                            .accessibilityIdentifier(AccessibilityID.composerPickFiles)
                    } label: {
                        Image(.iconPicture)
                            .resizable()
                            .frame(width: 20, height: 20)
                            .foregroundStyle(Color.baseForeground)
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Add image")
                    .accessibilityIdentifier(AccessibilityID.composerPhotoButton)
                    .disabled(!model.canAddAttachments)
                } else {
                    ToolbarIconButton(icon: .iconPicture, label: "Add image", identifier: AccessibilityID.composerPhotoButton, action: pickPhotos)
                        // `maxSelectionCount: 0` would mean no limit: at the limit the picker does not open at all.
                        .disabled(!model.canAddAttachments)
                }
            }
            if FeatureFlags.articleWriting && model.canStartArticle {
                ToolbarIconButton(icon: .iconNewspaper, label: "Add article", identifier: AccessibilityID.composerArticleButton) {
                    model.startArticle()
                }
            }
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

import SwiftUI

/// Web `CustomFeedDialog` as a sheet: "Create Feed" / "Edit Feed" with the title, Reach, Sort, Layout and Content menus,
/// the post tags and, under Tagged as, the profile tags, then "Delete Feed" (edit only) and "Save Feed". Owns its
/// `CustomFeedFormModel`, made when the sheet first draws (the `LazyModel` pattern: a sheet's content closure runs again
/// whenever the screen under it updates). `onFinish` is told what was written; the sheet closes itself after it.
struct CustomFeedSheet: View {
    let mode: CustomFeedFormModel.Mode
    let feeds: CustomFeedsModel
    let onFinish: (CustomFeedOutcome) -> Void

    @State private var lazyModel = LazyModel<CustomFeedFormModel>()

    var body: some View {
        CustomFeedForm(model: lazyModel { CustomFeedFormModel(mode: mode, feeds: feeds) }, onFinish: onFinish)
    }
}

private struct CustomFeedForm: View {
    @Bindable var model: CustomFeedFormModel
    let onFinish: (CustomFeedOutcome) -> Void

    @Environment(\.dismiss) private var dismiss
    @FocusState private var tagFieldFocused: Bool

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                header
                FormField(label: "FEED TITLE", error: nil, height: 56) {
                    TextField("Name your feed", text: $model.name)
                        .autocorrectionDisabled()
                        .disabled(model.isWorking)
                        .accessibilityLabel("Feed Title")
                        .accessibilityIdentifier(AccessibilityID.feedName)
                }
                menus
                postTags
                profileTags
                if let message = model.errorMessage {
                    FormError(text: message)
                        .accessibilityIdentifier(AccessibilityID.feedError)
                }
                footer
            }
            .padding(Spacing.s6)
        }
        .scrollBounceBehavior(.basedOnSize)
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground)
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .interactiveDismissDisabled(model.isWorking)
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.feedSheet)
    }

    private var header: some View {
        HStack {
            Text(model.mode == .create ? "Create Feed" : "Edit Feed")
                .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                .foregroundStyle(Color.baseForeground)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: Spacing.s3)
            Button {
                dismiss()
            } label: {
                Image(.iconX)
                    .resizable()
                    .frame(width: 20, height: 20)
                    .foregroundStyle(Color.baseForeground)
                    .frame(width: 44, height: 44)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .disabled(model.isWorking)
            .accessibilityLabel("Close")
            .accessibilityIdentifier(AccessibilityID.feedClose)
        }
    }

    // MARK: Menus

    private var menus: some View {
        FlowLayout(spacing: Spacing.s4) {
            FeedMenu(label: "Reach", title: model.reachTitle, icon: reachIcon, identifier: AccessibilityID.feedReach) {
                // A stored reach this form cannot offer: shown as what is set, not pickable.
                if model.reach == .taggedAs {
                    entry("Tagged as", icon: .iconCheck)
                } else if model.isUnsupportedReach {
                    entry(CustomFeedFormModel.unsupportedTitle, icon: .iconCheck)
                }
                ForEach(CustomFeedFormModel.reachOptions) { option in
                    pick(option, isCurrent: model.reach == .reach(option.value)) { model.pick(reach: option.value) }
                }
            }
            FeedMenu(label: "Sort", title: model.sortTitle, icon: icon(model.sort, in: CustomFeedFormModel.sortOptions), identifier: AccessibilityID.feedSort) {
                ForEach(CustomFeedFormModel.sortOptions) { option in
                    pick(option, isCurrent: model.sort == option.value) { model.sort = option.value }
                }
            }
            FeedMenu(label: "Layout", title: model.layoutTitle, icon: icon(model.layout, in: CustomFeedFormModel.layoutOptions), identifier: AccessibilityID.feedLayout) {
                ForEach(CustomFeedFormModel.layoutOptions) { option in
                    pick(option, isCurrent: model.layout == option.value) { model.layout = option.value }
                }
            }
            FeedMenu(label: "Content", title: model.contentTitle, icon: icon(model.content ?? CustomFeedFormModel.allContent, in: CustomFeedFormModel.contentOptions), identifier: AccessibilityID.feedContent) {
                if model.isUnsupportedContent {
                    entry(CustomFeedFormModel.unsupportedTitle, icon: .iconCheck)
                }
                ForEach(model.contentChoices) { option in
                    pick(option, isCurrent: (model.content ?? CustomFeedFormModel.allContent) == option.value) { model.pick(content: option.value) }
                }
            }
        }
    }

    private var reachIcon: ImageResource? {
        switch model.reach {
        case .taggedAs: return .iconTags
        case .reach(let value): return icon(value, in: CustomFeedFormModel.reachOptions) ?? .iconCircleQuestionMark
        }
    }

    private func icon(_ value: String, in options: [CustomFeedFormModel.Option]) -> ImageResource? {
        options.first { $0.value == value }?.icon
    }

    /// A choice: its icon, or a check when it is the current one.
    private func pick(_ option: CustomFeedFormModel.Option, isCurrent: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label { Text(option.title) } icon: { Image(isCurrent ? .iconCheck : option.icon) }
        }
        .disabled(model.isWorking)
    }

    /// An entry that only says what is set.
    private func entry(_ title: String, icon: ImageResource) -> some View {
        Button {} label: {
            Label { Text(title) } icon: { Image(icon) }
        }
        .disabled(true)
    }

    // MARK: Tags

    private var postTags: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            FeedSectionLabel(text: "POST TAGS")
            FeedSectionHint(text: "Filter by what posts are about.")
            FlowLayout(spacing: Spacing.s2) {
                ForEach(model.tags, id: \.self) { tag in
                    FeedTagChip(label: tag, isEnabled: !model.isWorking) { model.removeTag(tag) }
                }
                tagField
            }
            .animation(.easeOut(duration: 0.15), value: model.tags)
            if let message = model.tagMessage {
                FormError(text: message)
            }
        }
    }

    /// Figma "Pubky / Post / Tags / New Tag", as the composer's: 32pt bordered field, Return adds the tag.
    private var tagField: some View {
        TextField(model.tagPlaceholder, text: $model.tagDraft)
            .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
            .foregroundStyle(Color.baseForeground)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .submitLabel(.done)
            .focused($tagFieldFocused)
            // A tag added closes the keyboard, so Save is in reach; a refused one stays in the field with its message.
            .onSubmit { if model.addTag() { tagFieldFocused = false } }
            .disabled(!model.canAddTag)
            .padding(.horizontal, Spacing.s3)
            .frame(width: 128, height: 32)
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
            .accessibilityLabel("Add tag")
            .accessibilityIdentifier(AccessibilityID.feedTagField)
    }

    /// Profile tags are shown, never authored here: a feed made elsewhere keeps them, and picking a reach drops them.
    @ViewBuilder
    private var profileTags: some View {
        if model.reach == .taggedAs || !model.domainTags.isEmpty {
            VStack(alignment: .leading, spacing: Spacing.s2) {
                FeedSectionLabel(text: "PROFILE TAGS")
                FeedSectionHint(text: "Filter by how people are tagged.")
                FlowLayout(spacing: Spacing.s2) {
                    ForEach(model.domainTags, id: \.self) { tag in
                        FeedTagChip(label: tag, isEnabled: false) {}
                    }
                }
            }
        }
    }

    // MARK: Footer

    private var footer: some View {
        VStack(spacing: Spacing.s3) {
            if case .edit = model.mode {
                Button(action: delete) {
                    HStack(spacing: Spacing.s2) {
                        Image(.iconTrash2).resizable().frame(width: 16, height: 16)
                        Text("Delete Feed")
                    }
                    .foregroundStyle(Color.baseDestructive)
                }
                .buttonStyle(.pubky(.outline, size: .large))
                .disabled(model.isWorking)
                .accessibilityIdentifier(AccessibilityID.feedDelete)
            }
            Button(action: save) {
                HStack(spacing: Spacing.s2) {
                    if model.isWorking {
                        ProgressView().tint(Color.baseSecondaryForeground)
                    } else {
                        Image(.iconCheck).resizable().frame(width: 16, height: 16)
                    }
                    Text("Save Feed")
                }
            }
            .buttonStyle(.pubky(.secondary, size: .large))
            .disabled(!model.canSave)
            .accessibilityIdentifier(AccessibilityID.feedSave)
        }
    }

    private func save() {
        Task {
            guard let feed = await model.save() else { return }
            switch model.mode {
            case .create: onFinish(.created(feed))
            case .edit(let old): onFinish(.updated(old: old, feed: feed))
            }
            dismiss()
        }
    }

    private func delete() {
        Task {
            guard await model.delete(), case .edit(let feed) = model.mode else { return }
            onFinish(.deleted(feed))
            dismiss()
        }
    }
}

// MARK: - Pieces

/// A labelled menu button: the web's `Label` over a `Select` trigger. `choices` are the menu's entries.
private struct FeedMenu<Choices: View>: View {
    let label: String
    let title: String
    let icon: ImageResource?
    let identifier: String
    @ViewBuilder let choices: Choices

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s2) {
            FeedSectionLabel(text: label.uppercased())
            Menu {
                choices
            } label: {
                HStack(spacing: Spacing.s2) {
                    if let icon {
                        Image(icon).resizable().frame(width: 16, height: 16)
                    }
                    Text(title)
                        .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                        .lineLimit(1)
                    Image(.iconChevronDown).resizable().frame(width: 16, height: 16).opacity(0.5)
                }
                .foregroundStyle(Color.baseForeground)
                .padding(.horizontal, Spacing.s3)
                .frame(minHeight: 40)
                .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, lineWidth: 1))
                .contentShape(RoundedRectangle(cornerRadius: 8))
            }
            .menuOrder(.fixed)
            .accessibilityLabel(label)
            .accessibilityValue(title)
            .accessibilityIdentifier(identifier)
        }
    }
}

/// The small uppercase label over a field.
private struct FeedSectionLabel: View {
    let text: String

    var body: some View {
        Text(text)
            .font(PubkyFont.label)
            .tracking(1.2)
            .foregroundStyle(Color.baseMutedForeground)
            .accessibilityHidden(true)
    }
}

/// The line under a tags label ("Filter by what posts are about.").
private struct FeedSectionHint: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
            .foregroundStyle(Color.baseSecondaryForeground)
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// A tag as the post card's chip. While `isEnabled` it is a button that removes the tag; otherwise it only says it
/// (a profile tag of a feed made elsewhere).
private struct FeedTagChip: View {
    let label: String
    let isEnabled: Bool
    let remove: () -> Void

    var body: some View {
        if isEnabled {
            Button(action: remove) {
                chip
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Tag \(label)")
            .accessibilityHint("Double tap to remove")
            .accessibilityIdentifier(AccessibilityID.feedTag(label))
        } else {
            chip
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("Tag \(label)")
                .accessibilityIdentifier(AccessibilityID.feedTag(label))
        }
    }

    private var chip: some View {
        HStack(spacing: 6) {
            Text(label)
                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                .lineLimit(1)
            if isEnabled {
                Image(.iconX).resizable().frame(width: 12, height: 12).opacity(0.5)
            }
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
}

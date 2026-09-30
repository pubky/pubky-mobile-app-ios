import SwiftUI

/// Tags on a post or profile, editable by the viewer (web `PostTags` / `TaggedSection`): tapping
/// a chip toggles the viewer's own tag (highlighted when it's theirs) and the "+" pill opens an
/// inline field to add a new label. Like the web, chips never navigate; tag feeds are reached from
/// Hot, Search and the profile's Tagged tab. Without a `TagModel` in the environment (previews)
/// the chips fall back to opening the tag feed.
struct TagsEditor: View {
    /// `pubky://` URI of the tagged post or profile (`SocialWriteService.postURI` / `.profileURI`).
    let uri: String
    let nexusTags: [NexusTag]
    /// How many chips to show before the rest is folded (nil shows all).
    var limit: Int? = nil
    var showsAdd = true

    @Environment(TagModel.self) private var tags: TagModel?
    @Environment(\.postLinkHandler) private var linkHandler
    @State private var isAdding = false
    @State private var draft = ""
    @FocusState private var focused: Bool

    private var merged: [NexusTag] { tags?.tags(for: uri, nexus: nexusTags) ?? nexusTags }

    var body: some View {
        FlowLayout(spacing: Spacing.s2) {
            ForEach(visible, id: \.label) { tag in
                TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tag.relationship) {
                    if let tags {
                        Task { await tags.toggle(uri: uri, label: tag.label, nexusRelationship: nexusRelationship(tag.label)) }
                    } else {
                        linkHandler.open(.tag(label: tag.label))
                    }
                }
                .opacity(tags?.isPending(uri: uri, label: tag.label) == true ? 0.5 : 1)
                .accessibilityIdentifier(AccessibilityID.tagChip(tag.label))
                .accessibilityHint(tags == nil ? "Opens the tag feed" : (tag.relationship ? "Double tap to remove your tag" : "Double tap to add your tag"))
            }
            if let limit, merged.count > limit {
                Text("+\(merged.count - limit)")
                    .font(.custom(PubkyFont.Family.medium, size: 14, relativeTo: .subheadline))
                    .foregroundStyle(Color.baseMutedForeground)
                    .frame(minHeight: 32)
            }
            if showsAdd, tags != nil {
                if isAdding {
                    addField
                } else {
                    Button {
                        isAdding = true
                        focused = true
                    } label: {
                        Image(.iconPlus)
                            .resizable()
                            .frame(width: 16, height: 16)
                            .foregroundStyle(Color.baseMutedForeground)
                            .frame(width: 32, height: 32)
                            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, style: StrokeStyle(lineWidth: 1, dash: [3])))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Add tag")
                    .accessibilityIdentifier(AccessibilityID.addTagButton)
                }
            }
        }
    }

    private var visible: [NexusTag] {
        guard let limit else { return merged }
        return Array(merged.prefix(limit))
    }

    private func nexusRelationship(_ label: String) -> Bool {
        nexusTags.first { $0.label == label }?.relationship ?? false
    }

    /// Figma "Pubky / Post / Tags / New Tag": 32pt bordered field, Return commits, up to 20 chars.
    private var addField: some View {
        HStack(spacing: Spacing.s1) {
            TextField("add tag", text: $draft)
                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                .foregroundStyle(Color.baseForeground)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.done)
                .focused($focused)
                .onSubmit { commit() }
                .onChange(of: draft) { _, value in if value.count > 20 { draft = String(value.prefix(20)) } }
                .onChange(of: focused) { _, isFocused in if !isFocused, draft.isEmpty { isAdding = false } }
                .frame(width: 112)
                .accessibilityIdentifier(AccessibilityID.addTagField)
            Button {
                draft = ""
                isAdding = false
            } label: {
                Image(.iconX).resizable().frame(width: 12, height: 12).foregroundStyle(Color.baseMutedForeground)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Cancel")
        }
        .padding(.horizontal, Spacing.s3)
        .padding(.vertical, 6)
        .frame(minHeight: 32)
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
    }

    private func commit() {
        guard let tags else { return }
        let label = draft
        draft = ""
        isAdding = false
        guard !label.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        Task { _ = await tags.add(uri: uri, rawLabel: label) }
    }
}

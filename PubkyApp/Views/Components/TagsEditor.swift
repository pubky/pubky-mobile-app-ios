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
    /// The chips on one row that scrolls sideways, instead of wrapping onto more rows.
    var singleRow = false
    /// When set, the expanded form a post card's tag pill reveals, in place of the chips (web `PostTagsPanel`).
    var panel: PostTagsPanelModel? = nil

    @Environment(TagModel.self) private var tags: TagModel?
    @Environment(\.postLinkHandler) private var linkHandler
    @State private var isAdding = false
    @State private var draft = ""
    @FocusState private var focused: Bool

    private var merged: [NexusTag] { tags?.tags(for: uri, nexus: nexusTags) ?? nexusTags }

    var body: some View {
        Group {
            if let panel {
                expanded(panel)
            } else {
                chips
            }
        }
        // Only the "+" opens the field focused: what it left open does not carry over to the other form.
        .onChange(of: panel != nil) { _, _ in
            isAdding = false
            focused = false
            draft = ""
        }
    }

    @ViewBuilder
    private var chips: some View {
        if singleRow {
            ScrollView(.horizontal) {
                HStack(spacing: Spacing.s2) { chipItems }
            }
            .scrollIndicators(.hidden)
            .scrollBounceBehavior(.basedOnSize, axes: .horizontal)
        } else {
            FlowLayout(spacing: Spacing.s2) { chipItems }
        }
    }

    @ViewBuilder
    private var chipItems: some View {
        ForEach(visible, id: \.label) { tag in
            let tagged = isTaggedByViewer(tag)
            TagChipView(label: tag.label, count: tag.taggersCount, isHighlighted: tagged) {
                if let tags {
                    Task { await tags.toggle(uri: uri, label: tag.label, nexusRelationship: nexusRelationship(tag.label)) }
                } else {
                    linkHandler.open(.tag(label: tag.label))
                }
            }
            .opacity(tags?.isPending(uri: uri, label: tag.label) == true ? 0.5 : 1)
            .accessibilityIdentifier(AccessibilityID.tagChip(tag.label))
            .accessibilityHint(tags == nil ? "Opens the tag feed" : (tagged ? "Double tap to remove your tag" : "Double tap to add your tag"))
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

    /// The field over one row per tag. The pill only reveals the tags, so the field is not focused and no keyboard comes
    /// up (web `PostInlineTagsActions`: the "+" owns autofocus). The rows scroll inside a cap, like the web's `max-h-80`:
    /// the card stays short, and a row asks for the next page when it is really scrolled into view.
    @ViewBuilder
    private func expanded(_ panel: PostTagsPanelModel) -> some View {
        // The post view's five until the first page arrives.
        let nexus = panel.tags.hasLoaded ? panel.tags.tags : nexusTags
        let shown = tags?.tags(for: uri, nexus: nexus) ?? nexus
        VStack(alignment: .leading, spacing: Spacing.s2) {
            addField
            if !shown.isEmpty {
                CappedHeight(maxHeight: 320) {
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: Spacing.s2) {
                            ForEach(shown, id: \.label) { tag in
                                TaggedTagRow(tag: tag, toggle: { Task { await tags?.toggle(uri: uri, label: tag.label, nexusRelationship: nexus.first { $0.label == tag.label }.map(isTaggedByViewer) ?? false) } }, taggers: panel.taggers, endpoints: panel.endpoints)
                                    .task { await panel.tags.loadMoreIfNeeded(currentLabel: tag.label) }
                            }
                            if panel.tags.isLoadingMore && panel.tags.hasLoaded {
                                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                            } else if panel.tags.pagingError != nil {
                                PagingRetryRow { Task { await panel.tags.loadMore() } }
                            }
                        }
                    }
                    .scrollBounceBehavior(.basedOnSize)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        // A tap between the controls stays on the panel instead of opening the post (web: `event.stopPropagation()`).
        .background { Color.clear.contentShape(Rectangle()).onTapGesture {}.accessibilityHidden(true) }
        .task { await panel.tags.onAppear() }
        .task(id: nexus.flatMap(\.taggers)) {
            await panel.taggers.load(ids: nexus.flatMap { $0.taggers.prefix(5) })
        }
    }

    private var visible: [NexusTag] {
        guard let limit else { return merged }
        return Array(merged.prefix(limit))
    }

    private func isTaggedByViewer(_ tag: NexusTag) -> Bool {
        if let viewer = tags?.pubky { return tag.isTagged(by: viewer) }
        return tag.relationship
    }

    private func nexusRelationship(_ label: String) -> Bool {
        nexusTags.first { $0.label == label }.map(isTaggedByViewer) ?? false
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
            // The panel's field stays open, there is nothing to cancel.
            if isAdding {
                Button {
                    draft = ""
                    isAdding = false
                } label: {
                    Image(.iconX).resizable().frame(width: 12, height: 12).foregroundStyle(Color.baseMutedForeground)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Cancel")
            }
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

/// Gives its one subview the height it asks for, up to `maxHeight`: a `ScrollView` that stops at the end of short
/// content instead of filling the cap.
private struct CappedHeight: Layout {
    let maxHeight: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        guard let content = subviews.first else { return .zero }
        let size = content.sizeThatFits(ProposedViewSize(width: proposal.width, height: nil))
        return CGSize(width: proposal.width ?? size.width, height: min(size.height, maxHeight))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, proposal: ProposedViewSize(bounds.size))
    }
}

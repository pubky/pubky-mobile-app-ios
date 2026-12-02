import SwiftUI

/// A short message inside the Save post sheet. The banners `MainView` shows are behind a sheet, so the sheet shows its
/// own, at the bottom where the web's toasts float over its dialogs, clear of the sheet's Close button and rows.
struct SheetNotice: Identifiable, Equatable {
    /// Distinguishes one notice from the next so the auto-dismiss timer restarts for each.
    let id = UUID()
    let message: String
    let isError: Bool

    init(message: String, isError: Bool = false) {
        self.message = message
        self.isError = isError
    }

    /// What a bookmark toggle says; nil when the toggle was ignored.
    init?(_ outcome: BookmarkOutcome) {
        switch outcome {
        case .added(let message), .removed(let message):
            self.init(message: message)
        case .failed(let message):
            self.init(message: message, isError: true)
        case .ignored:
            return nil
        }
    }

    /// What a collection write says; nil when it was ignored.
    init?(_ outcome: CollectionWriteOutcome) {
        switch outcome {
        case .added(let message), .removed(let message), .created(let message):
            self.init(message: message)
        case .failed(let message):
            self.init(message: message, isError: true)
        case .ignored:
            return nil
        }
    }
}

/// The rows of Save post's "Add to collection" list, one per collection of the viewer (web `usePostSaveTargets`). Pure,
/// so the rules are tested without a view.
enum PostSaveRows {
    struct Row: Equatable, Identifiable {
        /// The collection as `LocalCollectionsModel.ownCollections` lists it: what the row toggles the post in.
        let collection: TimelinePost
        /// Its name, from the envelope shown for it.
        let name: String
        /// The envelope holds the post.
        let isSaved: Bool

        var id: String { collection.details.id }
    }

    /// In `collections`' order, without the deleted ones and the ones whose content is not a collection; `content`
    /// is the envelope to read for each (the one the viewer last wrote, else the snapshot's).
    /// Membership is compared by composite id, so an item in either layout's spelling, or a v1 `{uri, note}` object,
    /// counts. Accepted deviation: the web's picker reads a normalising parser, so an envelope that fails normalisation
    /// (only a non-web writer makes one) is a row here, whose toggle fails with "Collection content is invalid".
    static func make(post: TimelinePost, collections: [TimelinePost], isDeleted: (TimelinePost) -> Bool, content: (TimelinePost) -> String) -> [Row] {
        collections.compactMap { collection in
            guard !isDeleted(collection), let envelope = CollectionContent.parse(content(collection)) else { return nil }
            let name = envelope.name.trimmingCharacters(in: .whitespacesAndNewlines)
            return Row(collection: collection, name: name, isSaved: envelope.memberIDs.contains(post.id))
        }
    }
}

/// The card's save pill (web `PostSavePicker` trigger, "Save post"): opens the Save post sheet. `SquareLibrary` in brand
/// colour once the viewer saved the post (bookmarked it, or one of their collections holds it), in the foreground colour
/// when only other people's collections hold it, else `Library`; with the number of collections that hold it next to it
/// (`FeatureFlags.collectionWrites`). It acts on the card's own post, not the displayed original of a flattened repost
/// (web `PostMain`, `savePostId={postId}`).
struct PostSavePill: View {
    let post: TimelinePost

    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?
    @State private var isPresented = false

    private var isSaved: Bool {
        (FeatureFlags.bookmarks && bookmarks?.isBookmarked(post) == true)
            || (FeatureFlags.collectionWrites && localCollections?.isInOwnCollection(post) == true)
    }

    /// How many collections hold the post: Nexus's count with the viewer's own changes laid over it.
    private var collectionsCount: Int {
        guard FeatureFlags.collectionWrites else { return 0 }
        return localCollections?.displayedCollectionsCount(for: post) ?? 0
    }

    private func iconTint(saved: Bool) -> Color {
        if saved { return .baseBrand }
        return collectionsCount > 0 ? .baseForeground : .baseMutedForeground
    }

    var body: some View {
        // Read once: it parses every collection of the viewer's.
        let saved = isSaved
        Button {
            isPresented = true
        } label: {
            HStack(spacing: 6) {
                Image(saved || collectionsCount > 0 ? .iconSquareLibrary : .iconLibrary)
                    .resizable()
                    .frame(width: 16, height: 16)
                    .foregroundStyle(iconTint(saved: saved))
                if collectionsCount > 0 {
                    Text("\(collectionsCount)")
                        .font(.custom(PubkyFont.Family.bold, size: 12, relativeTo: .caption))
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                        // Never squeezed into "1…": the row around it wraps instead (`PostCardView.interactRow`).
                        .fixedSize()
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background(Color.baseSecondary, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(collectionsCount > 0 ? "Save post (\(collectionsCount))" : "Save post")
        .accessibilityValue(saved ? "Saved" : "")
        .accessibilityHint("Choose where to save this post")
        .accessibilityIdentifier(AccessibilityID.savePill)
        .sheet(isPresented: $isPresented) {
            PostSaveSheet(post: post)
                .presentationDetents([.medium, .large])
                .presentationBackground(Color.baseBackground)
                .preferredColorScheme(.dark)
                .tint(Color.baseBrand)
        }
    }
}

/// The web's mobile "Save post" bottom sheet (`PostSavePicker`): "Add to collection" over a Bookmarks row
/// (`FeatureFlags.bookmarks`) and one row per collection of the viewer, then "New Collection" to make one holding the
/// post (`FeatureFlags.collectionWrites`).
///
/// While it is open the post stays in a list that would drop it, as the web's card does until the picker closes
/// (`BookmarkModel.retain`, `LocalCollectionsModel.retain`).
struct PostSaveSheet: View {
    let post: TimelinePost

    @Environment(\.dismiss) private var dismiss
    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @Environment(LocalCollectionsModel.self) private var localCollections: LocalCollectionsModel?
    @Environment(DeletedPostsModel.self) private var deletedPosts: DeletedPostsModel?
    @State private var notice: SheetNotice?
    /// The "New Collection" field.
    @State private var newCollectionName = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            ScrollView {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    SaveSectionLabel(text: "Add to collection")
                    if FeatureFlags.bookmarks, let bookmarks {
                        bookmarksRow(bookmarks)
                    }
                    if FeatureFlags.collectionWrites, let localCollections {
                        collectionRows(localCollections)
                        newCollectionField(localCollections)
                    }
                }
                .padding(.horizontal, Spacing.s4)
                .padding(.bottom, Spacing.s6)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .background(Color.baseBackground)
        .safeAreaInset(edge: .bottom, spacing: 0) { banner }
        .task {
            guard FeatureFlags.collectionWrites, let localCollections else { return }
            if await !localCollections.loadOwnList() { notice = SheetNotice(message: "Failed to load collections.", isError: true) }
        }
        .onAppear {
            bookmarks?.retain(post.id)
            localCollections?.retain(post.id)
        }
        .onDisappear {
            bookmarks?.release(post.id)
            localCollections?.release(post.id)
        }
        .onChange(of: newCollectionName) { _, name in
            let capped = String(String.UnicodeScalarView(name.unicodeScalars.prefix(CollectionRules.nameMaxLength)))
            if capped != name { newCollectionName = capped }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.saveSheet)
    }

    private var header: some View {
        HStack {
            Text("Save post")
                .font(.custom(PubkyFont.Family.bold, size: 20, relativeTo: .title3))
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
            .accessibilityLabel("Close")
            .accessibilityIdentifier(AccessibilityID.saveClose)
        }
        .padding(.leading, Spacing.s4)
        .padding(.trailing, Spacing.s2)
        .padding(.top, Spacing.s3)
        .padding(.bottom, Spacing.s2)
    }

    // MARK: Bookmarks

    private func bookmarksRow(_ bookmarks: BookmarkModel) -> some View {
        SaveTargetRow(
            icon: .iconBookmark,
            title: "Bookmarks",
            isSaved: bookmarks.isBookmarked(post),
            isBusy: bookmarks.isPending(post),
            identifier: AccessibilityID.saveBookmarksRow
        ) {
            Task {
                let outcome = await bookmarks.toggle(post)
                notice = SheetNotice(outcome)
            }
        }
    }

    // MARK: Collections

    @ViewBuilder
    private func collectionRows(_ localCollections: LocalCollectionsModel) -> some View {
        let rows = PostSaveRows.make(
            post: post,
            collections: localCollections.ownCollections,
            isDeleted: { deletedPosts?.isDeleted($0) ?? $0.isTombstone },
            content: { localCollections.content(of: $0) }
        )
        if rows.isEmpty, localCollections.ownList.phase.isLoading {
            HStack(spacing: Spacing.s2) {
                ProgressView().tint(Color.baseMutedForeground)
                Text("Loading collections...")
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseMutedForeground)
            }
        }
        ForEach(rows) { row in
            SaveTargetRow(
                icon: .iconLibrary,
                title: row.name,
                isSaved: row.isSaved,
                isBusy: localCollections.isPending(post, in: row.collection),
                identifier: AccessibilityID.saveCollection(row.id)
            ) {
                Task {
                    let outcome = await localCollections.toggle(post, in: row.collection)
                    notice = SheetNotice(outcome)
                }
            }
        }
        if localCollections.ownList.phase == .loaded, !localCollections.ownList.reachedEnd {
            SaveTargetRow(icon: nil, title: "Load more", isSaved: false, isBusy: localCollections.ownList.isLoadingMore, identifier: AccessibilityID.saveLoadMore) {
                Task { await localCollections.ownList.loadMore() }
            }
        }
    }

    /// "New Collection": a dashed field and a "+" button that makes a collection holding the post (web
    /// `createCollectionWithPost`: the name only, Cards).
    private func newCollectionField(_ localCollections: LocalCollectionsModel) -> some View {
        let isCreating = localCollections.isCreating
        let canCreate = !newCollectionName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !isCreating
        return VStack(alignment: .leading, spacing: Spacing.s2) {
            Divider().overlay(Color.baseBorder).padding(.vertical, Spacing.s2)
            SaveSectionLabel(text: "New Collection")
            HStack(spacing: Spacing.s2) {
                TextField("Collection name", text: $newCollectionName)
                    .font(.custom(PubkyFont.Family.regular, size: 16, relativeTo: .body))
                    .foregroundStyle(Color.baseForeground)
                    .submitLabel(.done)
                    .onSubmit { if canCreate { create(in: localCollections) } }
                    .disabled(isCreating)
                    .accessibilityLabel("Collection name")
                    .accessibilityIdentifier(AccessibilityID.saveNewCollectionName)
                Button {
                    create(in: localCollections)
                } label: {
                    Group {
                        if isCreating {
                            ProgressView().tint(Color.baseSecondaryForeground)
                        } else {
                            Image(.iconPlus).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseSecondaryForeground)
                        }
                    }
                    .frame(width: 32, height: 32)
                    .background(Color.baseSecondary, in: Circle())
                    .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .disabled(!canCreate)
                .opacity(canCreate || isCreating ? 1 : 0.5)
                .accessibilityLabel("Create collection")
                .accessibilityIdentifier(AccessibilityID.saveNewCollectionCreate)
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s3)
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4])))
        }
    }

    /// Makes a collection of the typed name holding the post; the field clears once it exists.
    private func create(in localCollections: LocalCollectionsModel) {
        let name = newCollectionName
        Task {
            let result = await localCollections.create(name: name, description: "", layout: .grid, cover: nil, with: [post])
            switch result.outcome {
            case .created:
                newCollectionName = ""
                notice = SheetNotice(message: "Collection created and post saved.")
            case .failed(let message):
                notice = SheetNotice(message: message, isError: true)
            case .added, .removed, .ignored:
                break
            }
        }
    }

    // MARK: Banner

    @ViewBuilder
    private var banner: some View {
        if let notice {
            Group {
                if notice.isError {
                    WriteErrorBanner(message: notice.message) { dismissNotice(notice) }
                } else {
                    PublishNoticeBanner(notice: .text(notice.message), view: {}) { dismissNotice(notice) }
                }
            }
            .padding(.vertical, Spacing.s2)
            .transition(.move(edge: .bottom).combined(with: .opacity))
            // Per notice: a second one while this shows is announced and gets its own seconds.
            .task(id: notice.id) {
                await BannerLifecycle.run(announcing: notice.message, lifetime: .seconds(notice.isError ? 5 : 4)) { dismissNotice(notice) }
            }
        }
    }

    /// Dismisses `shown` only if it is still the notice on screen: a newer one has its own timer.
    private func dismissNotice(_ shown: SheetNotice) {
        if notice?.id == shown.id { notice = nil }
    }
}

// MARK: - Pieces

/// A row of Save post: an icon, a title, and a spinner while its write runs or a check once saved (web
/// `SavePickerRow` and `SaveTargetIcon`).
private struct SaveTargetRow: View {
    let icon: ImageResource?
    let title: String
    let isSaved: Bool
    let isBusy: Bool
    let identifier: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: Spacing.s3) {
                if let icon {
                    Image(icon).resizable().frame(width: 20, height: 20)
                }
                Text(title)
                    .font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                    .lineLimit(1)
                Spacer(minLength: Spacing.s3)
                if isBusy {
                    ProgressView().tint(Color.baseMutedForeground)
                } else if isSaved {
                    Image(.iconCheck).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseBrand)
                }
            }
            .foregroundStyle(Color.baseForeground)
            .padding(.horizontal, Spacing.s4)
            .frame(maxWidth: .infinity, minHeight: 52, alignment: .leading)
            .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
            .contentShape(RoundedRectangle(cornerRadius: 8))
        }
        .buttonStyle(.plain)
        .disabled(isBusy)
        .accessibilityAddTraits(isSaved ? .isSelected : [])
        .accessibilityIdentifier(identifier)
    }
}

/// The small uppercase label over a group of rows ("Add to collection", "New Collection").
private struct SaveSectionLabel: View {
    let text: String

    var body: some View {
        Text(text)
            .font(PubkyFont.label)
            .tracking(1.2)
            .textCase(.uppercase)
            .foregroundStyle(Color.baseMutedForeground)
            .accessibilityAddTraits(.isHeader)
    }
}

private extension LoadPhase {
    /// The list has not answered yet.
    var isLoading: Bool {
        switch self {
        case .idle, .loading: return true
        case .loaded, .failed: return false
        }
    }
}

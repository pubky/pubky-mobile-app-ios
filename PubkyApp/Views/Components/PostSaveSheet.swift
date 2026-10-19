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
}

/// The card's save pill (web `PostSavePicker` trigger, `Library` icon, "Save post"): opens the Save post sheet. The
/// icon is `SquareLibrary` in brand colour once the viewer saved the post. It acts on the card's own post, not the
/// displayed original of a flattened repost (web `PostMain`, `savePostId={postId}`).
struct PostSavePill: View {
    let post: TimelinePost

    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @State private var isPresented = false

    private var isSaved: Bool {
        FeatureFlags.bookmarks && (bookmarks?.isBookmarked(post) ?? false)
    }

    var body: some View {
        Button {
            isPresented = true
        } label: {
            HStack(spacing: 6) {
                Image(isSaved ? .iconSquareLibrary : .iconLibrary)
                    .resizable()
                    .frame(width: 16, height: 16)
                    .foregroundStyle(isSaved ? Color.baseBrand : Color.baseMutedForeground)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .frame(minHeight: 32)
            .background(Color.baseSecondary, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Save post")
        .accessibilityValue(isSaved ? "Saved" : "")
        .accessibilityHint("Choose where to save this post")
        .accessibilityIdentifier(AccessibilityID.savePill)
        .sheet(isPresented: $isPresented) {
            PostSaveSheet(post: post)
                .presentationDetents([.medium, .large])
                .presentationBackground(Color.baseBackground)
        }
    }
}

/// The web's mobile "Save post" bottom sheet (`PostSavePicker`): "Add to collection" over a Bookmarks row.
///
/// While it is open the post stays in a list that would drop it, as the web's card does until the picker closes
/// (`BookmarkModel.retain`).
struct PostSaveSheet: View {
    let post: TimelinePost

    @Environment(\.dismiss) private var dismiss
    @Environment(BookmarkModel.self) private var bookmarks: BookmarkModel?
    @State private var notice: SheetNotice?

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
            ScrollView {
                VStack(alignment: .leading, spacing: Spacing.s3) {
                    Text("Add to collection")
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .textCase(.uppercase)
                        .foregroundStyle(Color.baseMutedForeground)
                        .accessibilityAddTraits(.isHeader)
                    if FeatureFlags.bookmarks, let bookmarks {
                        bookmarksRow(bookmarks)
                    }
                }
                .padding(.horizontal, Spacing.s4)
                .padding(.bottom, Spacing.s6)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .background(Color.baseBackground)
        .safeAreaInset(edge: .bottom, spacing: 0) { banner }
        .onAppear { bookmarks?.retain(post.id) }
        .onDisappear { bookmarks?.release(post.id) }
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
        let isSaved = bookmarks.isBookmarked(post)
        let isPending = bookmarks.isPending(post)
        return Button {
            Task {
                let outcome = await bookmarks.toggle(post)
                notice = SheetNotice(outcome)
            }
        } label: {
            HStack(spacing: Spacing.s3) {
                Image(.iconBookmark).resizable().frame(width: 20, height: 20)
                Text("Bookmarks").font(.custom(PubkyFont.Family.medium, size: 16, relativeTo: .body))
                Spacer(minLength: Spacing.s3)
                if isPending {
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
        .disabled(isPending)
        .accessibilityAddTraits(isSaved ? .isSelected : [])
        .accessibilityIdentifier(AccessibilityID.saveBookmarksRow)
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

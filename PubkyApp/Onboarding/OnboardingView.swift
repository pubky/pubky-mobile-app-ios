import SwiftUI

extension AccessibilityID {
    static let onboardingInterestsScreen = "screen.onboardingInterests"
    static let onboardingSuggestionsScreen = "screen.onboardingSuggestions"
    static let onboardingContinue = "onboarding.continue"
    static let onboardingFinish = "onboarding.finish"
    static let onboardingInterestField = "onboarding.interestField"
    /// A popular or own interest's chip (its canonical label).
    static func onboardingInterest(_ label: String) -> String { "onboarding.interest.\(label)" }
    static let onboardingFollowAll = "onboarding.followAll"
    static let onboardingSuggestionsEmpty = "onboarding.suggestionsEmpty"
    /// The card of a suggested person, and one of the display-only tag chips on it.
    static func onboardingSuggestion(_ pubky: String) -> String { "onboarding.suggestion.\(pubky)" }
    static func onboardingSuggestionTag(pubky: String, label: String) -> String { "onboarding.suggestionTag.\(pubky).\(label)" }
    static let onboardingNotice = "onboarding.notice"
    static let welcomeScreen = "screen.welcome"
    static let welcomeName = "welcome.name"
    static let welcomeExplore = "welcome.explore"
}

/// Owns the onboarding's model and puts the follow and local-profile models in the environment, where `FollowButton` and
/// `AvatarView` read them. The model is made when the screen first appears (the `MainView` pattern), and its `onFinish`
/// hands the session to the signed-in shell.
struct OnboardingScreen: View {
    let nexus: NexusRepository
    @State private var model: OnboardingModel

    init(
        pubky: String,
        nexus: NexusRepository,
        writes: SocialWriteService,
        backgroundActivity: any BackgroundActivity,
        blobTransport: any BlobTransport,
        onFinish: @escaping @MainActor (SessionCarryOver) -> Void
    ) {
        self.nexus = nexus
        _model = State(initialValue: OnboardingModel(
            viewer: pubky,
            nexus: nexus,
            writes: writes,
            media: MediaWriteService(writes: writes, transport: blobTransport, files: nexus.cache),
            backgroundActivity: backgroundActivity,
            onFinish: onFinish
        ))
    }

    var body: some View {
        OnboardingView(model: model, endpoints: nexus.endpoints)
            .environment(model.follows)
            .environment(model.localProfile)
    }
}

/// The three steps of a new account's onboarding (web `/onboarding/profile`, `/tags`, `/follow`) under the Pubky logo,
/// with the notices (web toasts) over them. Renders `OnboardingModel`; every decision is the model's.
struct OnboardingView: View {
    let model: OnboardingModel
    let endpoints: NexusEndpoints

    var body: some View {
        VStack(spacing: 0) {
            Image(.pubkyLogo)
                .resizable()
                .scaledToFit()
                .frame(width: 109, height: 36)
                .accessibilityLabel("Pubky")
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, Spacing.s4)
                .padding(.top, Spacing.s6)
            step
        }
        .background(Color.baseBackground.ignoresSafeArea())
        .overlay(alignment: .top) { banner }
        .animation(.default, value: model.notice)
        .animation(.default, value: model.follows.lastError)
    }

    @ViewBuilder
    private var step: some View {
        switch model.step {
        case .profile:
            EditProfileView(
                model: model.profile,
                onboarding: OnboardingProfileNavigation(
                    back: model.hasCreatedProfile ? { model.backFromProfile() } : nil,
                    submit: { model.continueFromProfile() }
                )
            )
        case .interests:
            InterestsStepView(model: model)
        case .suggestions:
            SuggestionsStepView(model: model, endpoints: endpoints)
        }
    }

    /// A follow that failed while on the suggestions, else the notice. Per message: a second one that replaces the first
    /// is announced and gets its own time.
    @ViewBuilder
    private var banner: some View {
        if model.step == .suggestions, let error = model.follows.lastError {
            let dismiss: @MainActor () -> Void = { model.follows.dismissError() }
            WriteErrorBanner(error: error, dismiss: dismiss)
                .padding(.top, Spacing.s2)
                .transition(.move(edge: .top).combined(with: .opacity))
                .task(id: error) {
                    await BannerLifecycle.run(announcing: WriteErrorBanner.message(for: error, undone: true), lifetime: .seconds(5), dismiss: dismiss)
                }
        } else if let notice = model.notice {
            let dismiss: @MainActor () -> Void = { model.dismiss(notice) }
            Group {
                if notice.isError {
                    WriteErrorBanner(message: notice.message, dismiss: dismiss)
                } else {
                    OnboardingNoticeBanner(message: notice.message, dismiss: dismiss)
                }
            }
            .padding(.top, Spacing.s2)
            .transition(.move(edge: .top).combined(with: .opacity))
            .task(id: notice.id) {
                await BannerLifecycle.run(announcing: notice.message, lifetime: .seconds(notice.isError ? 5 : 4), dismiss: dismiss)
            }
        }
    }
}

/// A confirmation (web toast), in the shape of `WriteErrorBanner`.
private struct OnboardingNoticeBanner: View {
    let message: String
    let dismiss: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s3) {
            Text(message)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            Button(action: dismiss) {
                Image(.iconX).resizable().frame(width: 16, height: 16).foregroundStyle(Color.baseMutedForeground)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Dismiss")
        }
        .padding(Spacing.s4)
        .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
        .padding(.horizontal, Spacing.s4)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.onboardingNotice)
    }
}

// MARK: - Pieces the steps share

/// A step's title with its last words in the brand colour (web `Heading` with a brand span), and the subtitle.
private struct StepHeader: View {
    let lead: String
    let highlight: String
    let subtitle: String

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("\(Text(lead).foregroundStyle(Color.baseForeground))\(Text(highlight).foregroundStyle(Color.baseBrand))")
                .font(.custom(PubkyFont.Family.bold, size: 48, relativeTo: .largeTitle))
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text(subtitle)
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

/// Web `Heading level={3} size="xl"` over a muted line, as the card's sections have.
private struct SectionHeader: View {
    let title: Text
    let detail: String

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            title
                .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text(detail)
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
        }
    }
}

/// Back and Continue (or Finish) under a step's card: text-only, as Edit profile's are.
private struct StepNavigation: View {
    let continueTitle: String
    let continueID: String
    var isBusy = false
    var isDisabled = false
    var isBackDisabled = false
    let back: () -> Void
    let next: () -> Void

    var body: some View {
        HStack(spacing: Spacing.s4) {
            Button("Back", action: back)
                .buttonStyle(.pubky(.outline, size: .large, fullWidth: false))
                .disabled(isBackDisabled)
                .accessibilityIdentifier(AccessibilityID.onboardingBack)
            Spacer(minLength: 0)
            Button(action: next) {
                HStack(spacing: Spacing.s2) {
                    if isBusy { ProgressView().tint(Color.basePrimaryForeground) }
                    Text(continueTitle)
                }
            }
            .buttonStyle(.pubky(.action, size: .large, fullWidth: false))
            .disabled(isDisabled)
            .accessibilityIdentifier(continueID)
        }
    }
}

// MARK: - Tags of interest

/// Web `/onboarding/tags` (`TagsOfInterestForm`) in its narrow layout: the popular interests as chips, then the field for
/// the viewer's own, in one card, then Back and Continue.
private struct InterestsStepView: View {
    let model: OnboardingModel

    private var interests: InterestsModel { model.interests }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                StepHeader(lead: "Tags of", highlight: " interest.", subtitle: "Select topics to get suggestions on who to follow.")
                VStack(alignment: .leading, spacing: Spacing.s6) {
                    popular
                    own
                }
                .padding(Spacing.s6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                StepNavigation(
                    continueTitle: "Continue",
                    continueID: AccessibilityID.onboardingContinue,
                    back: { model.backFromInterests() },
                    next: { model.continueFromInterests() }
                )
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color.baseBackground)
        // Once: coming back to the step does not fetch again.
        .task { await interests.loadPopular() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.onboardingInterestsScreen)
    }

    /// "Popular interests (N selected)": the month's hot tags.
    private var popular: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            SectionHeader(title: popularTitle, detail: "Select which topics you find interesting.")
            if interests.isLoadingPopular {
                HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                    .frame(height: 80)
            } else if interests.popular.isEmpty {
                Text("Popular interests are unavailable. You can still add your own.")
                    .font(PubkyFont.caption)
                    .foregroundStyle(Color.baseMutedForeground)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                FlowLayout(spacing: Spacing.s2) {
                    ForEach(interests.popular, id: \.self) { label in
                        // At the limit only the unselected chips lock; a selected one can still be deselected.
                        let selected = interests.isSelected(label)
                        TagChipView(
                            label: label,
                            count: 0,
                            isHighlighted: selected,
                            onTap: interests.isAtLimit && !selected ? nil : { interests.toggle(label) }
                        )
                        .accessibilityLabel(label)
                        .accessibilityAddTraits(selected ? [.isSelected] : [])
                        .accessibilityIdentifier(AccessibilityID.onboardingInterest(label))
                    }
                }
            }
        }
    }

    private var popularTitle: Text {
        let title = Text("Popular interests")
        guard !interests.isLoadingPopular else { return title }
        let count = Text(" (\(interests.selectedPopularCount) selected)")
            .font(.custom(PubkyFont.Family.regular, size: 24, relativeTo: .title2))
            .foregroundStyle(Color.baseMutedForeground)
        return Text("\(title)\(count)")
    }

    /// "Your interests": a field for others, and the ones picked that are not popular as removable chips.
    private var own: some View {
        VStack(alignment: .leading, spacing: Spacing.s6) {
            SectionHeader(title: Text("Your interests"), detail: "Add other topics you like.")
            VStack(alignment: .leading, spacing: Spacing.s3) {
                TextField(
                    "",
                    text: Binding(get: { interests.draft }, set: { interests.draft = $0 }),
                    // At the limit the web's placeholder turns destructive.
                    prompt: interests.isAtLimit
                        ? Text("\(OnboardingPolicy.maxInterests) tags max").foregroundStyle(Color.baseDestructive)
                        : Text("add tag")
                )
                .font(PubkyFont.body)
                .foregroundStyle(Color.baseForeground)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .submitLabel(.done)
                .onSubmit { _ = interests.addDraft() }
                .disabled(interests.isAtLimit)
                .padding(.horizontal, Spacing.s3)
                .padding(.vertical, Spacing.s2)
                .frame(minHeight: 48)
                .overlay(
                    RoundedRectangle(cornerRadius: 8)
                        .strokeBorder(Color.baseInput, style: StrokeStyle(lineWidth: 1, dash: [4]))
                )
                .accessibilityLabel("Add tag")
                .accessibilityIdentifier(AccessibilityID.onboardingInterestField)
                if !interests.customTags.isEmpty {
                    FlowLayout(spacing: Spacing.s2) {
                        ForEach(interests.customTags, id: \.self) { label in
                            TagChipView(label: label, count: 0, isHighlighted: true) { interests.remove(label) }
                                .accessibilityLabel(label)
                                .accessibilityHint("Double tap to remove")
                                .accessibilityAddTraits([.isSelected])
                                .accessibilityIdentifier(AccessibilityID.onboardingInterest(label))
                        }
                    }
                }
            }
        }
    }
}

// MARK: - Follow suggestions

/// Web `/onboarding/follow` (`FollowBestMatchesForm`) in its narrow layout: "Suggested people" with Follow all, a card
/// per person, then Back and Finish. Back and Finish wait while anything is settling (`isSuggestionsLocked`).
private struct SuggestionsStepView: View {
    let model: OnboardingModel
    let endpoints: NexusEndpoints

    private var suggestions: SuggestionsModel { model.suggestions }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                StepHeader(lead: "Follow", highlight: " your best matches.", subtitle: "Add people you like to build your feed.")
                VStack(alignment: .leading, spacing: Spacing.s6) {
                    titleRow
                    content
                }
                .padding(Spacing.s6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                StepNavigation(
                    continueTitle: "Finish",
                    continueID: AccessibilityID.onboardingFinish,
                    isBusy: model.isFinishing,
                    isDisabled: model.isSuggestionsLocked,
                    isBackDisabled: model.isSuggestionsLocked,
                    back: { model.backFromSuggestions() },
                    next: { Task { await model.finish() } }
                )
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.vertical, Spacing.s6)
        }
        .background(Color.baseBackground)
        // The interests are the stream's key: it loads again only when they changed.
        .task(id: model.interests.selected) { await suggestions.load(interests: model.interests.selected) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.onboardingSuggestionsScreen)
    }

    private var titleRow: some View {
        HStack(alignment: .center, spacing: Spacing.s3) {
            Text("Suggested people")
                .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                .foregroundStyle(Color.baseForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            if showsFollowAll { followAll }
        }
    }

    /// Web `showFollowAll`: once loaded, while someone is left to follow or Follow all is running.
    private var showsFollowAll: Bool {
        guard suggestions.phase == .loaded else { return false }
        return !suggestions.unfollowed(model.follows).isEmpty || suggestions.isFollowingAll
    }

    private var followAll: some View {
        Button {
            Task { await model.followAll() }
        } label: {
            if suggestions.isFollowingAll {
                HStack(spacing: Spacing.s2) {
                    ProgressView().tint(Color.basePrimaryForeground)
                    Text("Following \(suggestions.progress.completed)/\(suggestions.progress.total)")
                }
            } else {
                Label {
                    Text("Follow all (\(suggestions.unfollowed(model.follows).count))")
                } icon: {
                    Image(.iconUserRoundPlus).resizable()
                }
            }
        }
        .buttonStyle(.pubky(.action, size: .small, fullWidth: false))
        .disabled(suggestions.isFollowingAll || !model.follows.pending.isEmpty || model.isFinishing)
        .accessibilityIdentifier(AccessibilityID.onboardingFollowAll)
    }

    @ViewBuilder
    private var content: some View {
        switch suggestions.phase {
        case .idle, .loading:
            HStack { Spacer(); ProgressView().tint(Color.baseBrand); Spacer() }
                .frame(height: 120)
        case .loaded where !suggestions.suggestions.isEmpty:
            VStack(spacing: Spacing.s3) {
                ForEach(suggestions.suggestions) { suggestion in
                    SuggestedUserCard(
                        suggestion: suggestion,
                        endpoints: endpoints,
                        isLocked: suggestions.isFollowingAll || model.isFinishing
                    )
                }
            }
        case .loaded, .failed:
            Text(suggestions.phase == .failed
                ? "Suggestions are unavailable right now. You can still finish and explore."
                : "No suggestions yet. You can still finish and explore.")
                .font(PubkyFont.caption)
                .foregroundStyle(Color.baseMutedForeground)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier(AccessibilityID.onboardingSuggestionsEmpty)
        }
    }
}

/// Web `SuggestedUserCard`: avatar, name (or the short key), the short key in capitals, the TAGS and POSTS counts, up to
/// two display-only chips of the person's tags that are among the interests, and the icon follow toggle. Not a link to
/// the profile: the onboarding does not leave the flow.
private struct SuggestedUserCard: View {
    let suggestion: SuggestionsModel.Suggestion
    let endpoints: NexusEndpoints
    let isLocked: Bool

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    private var details: NexusUserDetails { suggestion.user.details }

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.s3) {
            HStack(alignment: .top, spacing: Spacing.s2) {
                AvatarView(
                    url: details.image?.isEmpty == false ? endpoints.avatarURL(pubky: details.id, indexedAt: details.indexedAt) : nil,
                    name: details.name,
                    size: 32,
                    pubky: details.id
                )
                VStack(alignment: .leading, spacing: 0) {
                    Text(details.name.isEmpty ? details.id.shortPubky : details.name)
                        .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                        .foregroundStyle(Color.baseForeground)
                        .lineLimit(dynamicTypeSize.isAccessibilitySize ? 2 : 1)
                    Text(details.id.shortPubky.uppercased())
                        .font(PubkyFont.label)
                        .tracking(1.2)
                        .foregroundStyle(Color.baseMutedForeground)
                        .lineLimit(1)
                }
                Spacer(minLength: 0)
                HStack(spacing: Spacing.s3) {
                    stat("TAGS", suggestion.user.counts.tags)
                    stat("POSTS", suggestion.user.counts.posts)
                }
            }
            HStack(alignment: .center, spacing: Spacing.s3) {
                FlowLayout(spacing: Spacing.s2) {
                    ForEach(suggestion.matchingTags, id: \.self) { label in
                        TagChipView(label: label, count: 0)
                            // Display-only (no tap): VoiceOver reads the tag as text, not as a dimmed button.
                            .accessibilityRepresentation { Text(label) }
                            .accessibilityIdentifier(AccessibilityID.onboardingSuggestionTag(pubky: details.id, label: label))
                    }
                }
                Spacer(minLength: 0)
                FollowButton(target: details.id, nexusFollowing: suggestion.user.relationship.following)
                    .disabled(isLocked)
            }
        }
        .padding(Spacing.s4)
        .background(Color.baseBackground, in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.onboardingSuggestion(details.id))
    }

    private func stat(_ title: String, _ count: Int) -> some View {
        VStack(alignment: .trailing, spacing: 0) {
            Text(title)
                .font(PubkyFont.label)
                .tracking(1.2)
                .foregroundStyle(Color.baseMutedForeground)
            Text("\(count)")
                .font(.custom(PubkyFont.Family.bold, size: 14, relativeTo: .subheadline))
                .foregroundStyle(Color.baseForeground)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("\(title.capitalized) \(count)")
    }
}

// MARK: - Welcome

/// Web `DialogWelcome`: "Welcome to Pubky!", a card with the viewer's avatar, name, bio and pubky, and "Explore Pubky",
/// which closes it for good. Shown by the signed-in shell over Home, so it reads the profile the shell has: what was
/// saved in the onboarding, until Nexus indexes it.
struct WelcomeView: View {
    let pubky: String
    let explore: () -> Void

    @Environment(LocalProfileModel.self) private var localProfile: LocalProfileModel?
    @State private var copiedPubky = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Spacing.s6) {
                VStack(alignment: .leading, spacing: Spacing.s2) {
                    Text("Welcome to Pubky!")
                        .font(.custom(PubkyFont.Family.bold, size: 24, relativeTo: .title2))
                        .foregroundStyle(Color.baseForeground)
                        .accessibilityAddTraits(.isHeader)
                    Text("Your keys, your content, your rules.")
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseMutedForeground)
                }
                .fixedSize(horizontal: false, vertical: true)
                VStack(spacing: Spacing.s4) {
                    AvatarView(url: nil, name: entry?.name, size: 96, pubky: pubky)
                    VStack(spacing: Spacing.s1) {
                        Text(entry?.name ?? "")
                            .font(.custom(PubkyFont.Family.bold, size: 18, relativeTo: .headline))
                            .foregroundStyle(Color.baseForeground)
                            .multilineTextAlignment(.center)
                            .accessibilityIdentifier(AccessibilityID.welcomeName)
                        if let bio = entry?.bio, !bio.isEmpty {
                            Text(bio)
                                .font(PubkyFont.caption)
                                .foregroundStyle(Color.baseMutedForeground)
                                .multilineTextAlignment(.center)
                        }
                    }
                    HeaderPill(icon: .iconKeyRound, title: copiedPubky ? "Copied" : pubky.shortPubky.uppercased()) {
                        UIPasteboard.general.string = pubky.prefixedPubky
                        copiedPubky = true
                        Task { try? await Task.sleep(for: .seconds(1.5)); copiedPubky = false }
                    }
                    .fixedSize(horizontal: true, vertical: false)
                    .accessibilityLabel("Copy pubky")
                }
                .padding(Spacing.s6)
                .frame(maxWidth: .infinity)
                .background(Color.baseCard, in: RoundedRectangle(cornerRadius: 8))
                Button("Explore Pubky", action: explore)
                    .buttonStyle(.pubky(.action, size: .large))
                    .accessibilityIdentifier(AccessibilityID.welcomeExplore)
            }
            .padding(Spacing.s6)
        }
        .scrollBounceBehavior(.basedOnSize)
        .background(Color.baseBackground)
        .presentationDetents([.large])
        .presentationBackground(Color.baseBackground)
        .preferredColorScheme(.dark)
        .tint(Color.baseBrand)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.welcomeScreen)
    }

    /// What the viewer saved in the onboarding.
    private var entry: LocalProfileModel.Entry? {
        guard let localProfile, localProfile.viewer == pubky else { return nil }
        return localProfile.entry
    }
}

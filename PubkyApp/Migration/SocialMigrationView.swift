import SwiftUI

/// Blocking social v1 account migration screen (mirrors web `SocialMigration.tsx` + `SocialMigrationProgress.tsx`).
struct SocialMigrationView: View {
    let model: SocialMigrationModel

    var body: some View {
        ZStack {
            Color.baseBackground
                .ignoresSafeArea()

            VStack(alignment: .leading, spacing: Spacing.s6) {
                Image(.pubkyLogo)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 109, height: 36)
                    .accessibilityLabel("Pubky")
                    .padding(.top, Spacing.s6)

                Spacer(minLength: Spacing.s4)

                switch model.stage {
                case .checking:
                    checkingContent
                case .confirm:
                    confirmContent
                case .running:
                    runningContent
                case .blocked(let reason):
                    blockedContent(reason)
                case .summary(let summary):
                    summaryContent(summary)
                }

                Spacer(minLength: Spacing.s6)
            }
            .padding(.horizontal, Spacing.s4)
            .padding(.bottom, Spacing.s6)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AccessibilityID.migrationScreen)
    }

    private var checkingContent: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            ProgressView()
                .controlSize(.large)
                .tint(Color.baseBrand)
            Text("Checking your account")
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
                .accessibilityIdentifier(AccessibilityID.migrationTitle)
            Text("Preparing your account update.")
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityIdentifier(AccessibilityID.migrationSubtitle)
        }
    }

    private var confirmContent: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("Ready to update your account.")
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
                .accessibilityIdentifier(AccessibilityID.migrationTitle)
            Text("We’ll automatically transfer your posts, tags, follows, and media.")
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityIdentifier(AccessibilityID.migrationSubtitle)

            VStack(alignment: .leading, spacing: Spacing.s2) {
                Text("This process may take a few minutes, or longer if you have lots of media.")
                Text("Keep Pubky open and stay connected until it’s done.")
            }
            .font(PubkyFont.caption)
            .foregroundStyle(Color.baseMutedForeground)
            .padding(Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.baseForeground.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))

            VStack(spacing: Spacing.s3) {
                Button("Start update") {
                    model.startUpdate()
                }
                .buttonStyle(.pubky(.action, size: .large))
                .accessibilityIdentifier(AccessibilityID.migrationStartButton)

                Button("Sign out") {
                    model.requestSignOut()
                }
                .buttonStyle(.pubky(.secondary, size: .large))
                .accessibilityIdentifier(AccessibilityID.migrationSignOutButton)
            }
            .padding(.top, Spacing.s4)
        }
    }

    private var runningContent: some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("Updating your account")
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
                .accessibilityIdentifier(AccessibilityID.migrationTitle)
            Text("Copying your posts, tags, follows and media to the new format. Keep Pubky open.")
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityIdentifier(AccessibilityID.migrationSubtitle)

            VStack(alignment: .leading, spacing: Spacing.s3) {
                HStack {
                    Text(phaseLabel)
                        .font(PubkyFont.body)
                        .foregroundStyle(Color.baseForeground)
                        .accessibilityIdentifier(AccessibilityID.migrationProgressPhase)
                    Spacer()
                    if model.progress.total > 0 {
                        Text("\(model.progress.done) of \(model.progress.total)")
                            .font(PubkyFont.caption)
                            .foregroundStyle(Color.baseMutedForeground)
                            .accessibilityIdentifier(AccessibilityID.migrationProgressCount)
                    }
                }

                if model.progress.total > 0 {
                    ProgressView(
                        value: Double(min(model.progress.done, model.progress.total)),
                        total: Double(model.progress.total)
                    )
                    .tint(Color.baseBrand)
                } else {
                    ProgressView()
                        .tint(Color.baseBrand)
                }

                if model.resumedFrom != nil {
                    Text("Continuing from an earlier run")
                        .font(PubkyFont.caption)
                        .foregroundStyle(Color.baseMutedForeground)
                }
            }
            .padding(Spacing.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.baseForeground.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
            .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Color.baseBorder, lineWidth: 1))
        }
    }

    private func blockedContent(_ reason: SocialMigrationBlockedReason) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text(blockedTitle(reason))
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
                .accessibilityIdentifier(AccessibilityID.migrationTitle)
            Text(blockedBody(reason))
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityIdentifier(AccessibilityID.migrationSubtitle)

            VStack(spacing: Spacing.s3) {
                Button("Retry") {
                    model.retry()
                }
                .buttonStyle(.pubky(.action, size: .large))
                .accessibilityIdentifier(AccessibilityID.migrationRetryButton)

                Button("Sign out") {
                    model.requestSignOut()
                }
                .buttonStyle(.pubky(.secondary, size: .large))
                .accessibilityIdentifier(AccessibilityID.migrationSignOutButton)
            }
            .padding(.top, Spacing.s4)
        }
    }

    private func summaryContent(_ summary: SocialMigrationSummary) -> some View {
        VStack(alignment: .leading, spacing: Spacing.s4) {
            Text("Your account is up to date")
                .font(PubkyFont.heading)
                .foregroundStyle(Color.baseForeground)
                .accessibilityIdentifier(AccessibilityID.migrationTitle)
            Text(summaryDetail(summary))
                .font(PubkyFont.lead)
                .foregroundStyle(Color.baseMutedForeground)
                .accessibilityIdentifier(AccessibilityID.migrationSubtitle)

            Button("Continue") {
                model.acknowledgeSummary()
            }
            .buttonStyle(.pubky(.action, size: .large))
            .accessibilityIdentifier(AccessibilityID.migrationContinueButton)
            .padding(.top, Spacing.s4)
        }
    }

    private var phaseLabel: String {
        if model.progress.phase == "migrating", let pass = model.progress.pass {
            switch pass {
            case "files": return "Media details"
            case "blobs": return "Media"
            case "posts": return "Posts"
            case "tags": return "Tags"
            case "follows": return "Follows"
            case "feeds": return "Feeds"
            case "bookmarks": return "Bookmarks"
            case "mutes": return "Muted users"
            case "profile": return "Profile"
            default: return "Copying your data"
            }
        }
        switch model.progress.phase {
        case "probe": return "Checking your account"
        case "listing": return "Listing your data"
        case "flag": return "Finishing up"
        default: return "Preparing…"
        }
    }

    private func blockedTitle(_ reason: SocialMigrationBlockedReason) -> String {
        switch reason {
        case .incomplete: return "We could not reach your homeserver for some of your data"
        case .quota: return "Your homeserver is out of space"
        case .homeserverUnsupported: return "Your homeserver needs an upgrade"
        case .unexpected: return "Something went wrong"
        }
    }

    private func blockedBody(_ reason: SocialMigrationBlockedReason) -> String {
        switch reason {
        case .incomplete:
            return "Nothing was lost. Retry to continue where it stopped."
        case .quota(let needBytes):
            let megabytes = max(1.0, ceil(Double(needBytes ?? 0) / 100_000.0) / 10.0)
            let formatted = megabytes.truncatingRemainder(dividingBy: 1) == 0 ? "\(Int(megabytes)) MB" : String(format: "%.1f MB", megabytes)
            return "About \(formatted) more is needed for your media. Free up space or contact your homeserver operator, then retry."
        case .homeserverUnsupported:
            return "It does not support private storage yet, which the update needs. Ask its operator to upgrade, then retry."
        case .unexpected:
            return "Retry, or sign out and try again later."
        }
    }

    private func summaryDetail(_ summary: SocialMigrationSummary) -> String {
        var sentences: [String] = []
        if summary.skippedCount > 0 {
            sentences.append("Some items could not be carried over: \(summary.skippedCount) skipped.")
        }
        if summary.droppedProfileImage > 0, summary.droppedProfileLinks > 0 {
            let linkWord = summary.droppedProfileLinks == 1 ? "profile link" : "profile links"
            sentences.append("Your profile picture and \(summary.droppedProfileLinks) \(linkWord) need to be set again in Settings.")
        } else if summary.droppedProfileImage > 0 {
            sentences.append("Your profile picture needs to be set again in Settings.")
        } else if summary.droppedProfileLinks > 0 {
            let phrase = summary.droppedProfileLinks == 1
                ? "1 profile link needs"
                : "\(summary.droppedProfileLinks) profile links need"
            sentences.append("\(phrase) to be set again in Settings.")
        }
        return sentences.joined(separator: " ")
    }
}

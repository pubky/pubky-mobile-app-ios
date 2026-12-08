import Foundation
import Observation

/// Blocking social v1 migration gate state machine (mirrors web `SocialMigrationController` / ADR-0026).
///
/// Runs against an explicit `AuthenticatedSession` BEFORE `SessionHolder.install(session)`, so no background
/// sync or write service can act on the account until migration finishes cleanly.
@MainActor
@Observable
final class SocialMigrationModel {
    static let flagReadFailedMessage = "Couldn't reach your homeserver to check the account update."

    let pubky: String
    private(set) var stage: SocialMigrationStage = .checking
    private(set) var progress: SocialMigrationProgress = .initial
    private(set) var resumedFrom: (done: UInt64, total: UInt64)?
    private(set) var attempt = 0

    private let records: SocialMigrationRecordStore
    private let retryDelays: [Duration]
    private let sleep: @Sendable (Duration) async throws -> Void
    private let onShowGate: (SocialMigrationModel) -> Void
    private let onUserSignOut: () -> Void

    @ObservationIgnored private var waitContinuation: CheckedContinuation<UserAction, Never>?
    @ObservationIgnored private var engineTask: Task<SocialMigrationReport, any Error>?
    @ObservationIgnored private var cancelled = false

    private enum UserAction {
        case proceed
        case retry
        case cancel
    }

    init(
        pubky: String,
        records: SocialMigrationRecordStore = SocialMigrationRecordStore(),
        retryDelays: [Duration] = SocialMigrationConstants.autoRetryDelays,
        sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
        onShowGate: @escaping (SocialMigrationModel) -> Void = { _ in },
        onUserSignOut: @escaping () -> Void = {}
    ) {
        self.pubky = pubky
        self.records = records
        self.retryDelays = retryDelays
        self.sleep = sleep
        self.onShowGate = onShowGate
        self.onUserSignOut = onUserSignOut
    }

    // MARK: User actions

    /// "Start update" on the confirm screen.
    func startUpdate() {
        guard case .confirm = stage else { return }
        resumeWait(with: .proceed)
    }

    /// "Retry" on a blocked screen.
    func retry() {
        guard case .blocked = stage else { return }
        resumeWait(with: .retry)
    }

    /// "Continue" on the post-migration summary screen.
    func acknowledgeSummary() {
        guard case .summary = stage else { return }
        resumeWait(with: .proceed)
    }

    /// "Sign out" from confirm or blocked screens.
    func requestSignOut() {
        cancel()
        onUserSignOut()
    }

    /// Stops any in-flight engine run or screen wait.
    func cancel() {
        cancelled = true
        engineTask?.cancel()
        engineTask = nil
        resumeWait(with: .cancel)
    }

    // MARK: Gate execution

    /// Runs the full ADR-0026 gate over `session` (never touching `SessionHolder`).
    func run(session: any AuthenticatedSession, entry: SocialMigrationEntry) async -> SocialMigrationGateOutcome {
        let initialRecord = records.read(pubky: pubky)
        if entry != .signUp, initialRecord.isTrusted {
            return .passed
        }

        var inline = entry == .signUp
        var checkLegacy = false

        if entry == .restore {
            do {
                let flagRev = try await session.readMigrationFlag()
                if cancelled { return .cancelled }
                if let flagRev, flagRev >= SocialMigrationConstants.transformRev {
                    records.markMigrated(pubky: pubky, rev: flagRev)
                    return .passed
                }
                checkLegacy = true
            } catch SessionCallError.authRejected {
                return .reauthRequired(.permissionsUpgradeRequired)
            } catch {
                return .temporaryError(Self.flagReadFailedMessage)
            }
        } else if entry == .signIn {
            do {
                let flagRev = try await session.readMigrationFlag()
                if cancelled { return .cancelled }
                if let flagRev, flagRev >= SocialMigrationConstants.transformRev {
                    records.markMigrated(pubky: pubky, rev: flagRev)
                    return .passed
                }
                checkLegacy = true
            } catch SessionCallError.authRejected {
                return .reauthRequired(.insufficientPermissions)
            } catch {
                // Fall through to the engine on transient sign-in flag-read errors so its retry loop handles recovery.
            }
        }

        if cancelled { return .cancelled }

        let latestRecord = records.read(pubky: pubky)
        if checkLegacy, !latestRecord.confirmedRun {
            let hasLegacy = (try? await session.hasLegacySocialData()) ?? true
            if cancelled { return .cancelled }
            inline = !hasLegacy
        }

        var confirmed = latestRecord.confirmedRun
        if confirmed, let done = latestRecord.lastDone, let total = latestRecord.lastTotal, total > 0 {
            resumedFrom = (done: done, total: total)
        }

        if !inline {
            onShowGate(self)
        }

        if !inline, !confirmed {
            stage = .confirm
            let action = await waitForUser()
            guard action == .proceed, !cancelled else { return .cancelled }
            confirmed = true
        }

        var autoRetries = 0
        while !cancelled {
            attempt += 1
            stage = .running
            let stopOnLegacy = inline && !confirmed

            let report: SocialMigrationReport
            do {
                let onProgress: @Sendable (SocialMigrationProgress) -> Void = { [weak self] update in
                    let model = self
                    Task { @MainActor in
                        model?.progress = update
                    }
                }
                let task = Task {
                    try await session.runSocialV1Migration(stopOnLegacyData: stopOnLegacy, onProgress: onProgress)
                }
                engineTask = task
                report = try await task.value
                engineTask = nil
            } catch {
                engineTask = nil
                if cancelled { return .cancelled }
                if autoRetries < retryDelays.count {
                    do { try await sleep(retryDelays[autoRetries]) } catch { return .cancelled }
                    autoRetries += 1
                    continue
                }
                onShowGate(self)
                stage = .blocked(.incomplete)
                guard await waitForUser() == .retry, !cancelled else { return .cancelled }
                autoRetries = 0
                continue
            }

            if cancelled { return .cancelled }

            if report.legacyDataFound {
                // Legacy files appeared after the empty-tree check; ask before copying anything.
                inline = false
                onShowGate(self)
                stage = .confirm
                guard await waitForUser() == .proceed, !cancelled else { return .cancelled }
                confirmed = true
                attempt = 0
                autoRetries = 0
                continue
            }

            records.saveProgress(
                pubky: pubky,
                done: report.done,
                total: report.total,
                confirmed: confirmed,
                droppedImage: report.droppedProfileImage,
                droppedLinks: report.droppedProfileLinks
            )

            if report.status == "done" || report.status == "already_migrated" {
                let saved = records.read(pubky: pubky)
                let summary = SocialMigrationSummary(
                    skippedCount: report.skippedCount,
                    droppedProfileImage: max(saved.droppedProfileImage, report.droppedProfileImage),
                    droppedProfileLinks: max(saved.droppedProfileLinks, report.droppedProfileLinks)
                )
                records.markMigrated(
                    pubky: pubky,
                    rev: report.transformRev,
                    droppedImage: summary.droppedProfileImage,
                    droppedLinks: summary.droppedProfileLinks
                )
                if !summary.isEmpty, !inline {
                    onShowGate(self)
                    stage = .summary(summary)
                    guard await waitForUser() == .proceed, !cancelled else { return .cancelled }
                }
                return .passed
            }

            if report.status == "incomplete" || report.errorCode == "IO_ERROR" {
                if autoRetries < retryDelays.count {
                    do { try await sleep(retryDelays[autoRetries]) } catch { return .cancelled }
                    autoRetries += 1
                    continue
                }
                onShowGate(self)
                stage = .blocked(.incomplete)
                guard await waitForUser() == .retry, !cancelled else { return .cancelled }
                autoRetries = 0
                continue
            }

            switch report.errorCode {
            case "ABORTED":
                return .cancelled
            case "SESSION_EXPIRED":
                return .reauthRequired(.expired)
            case "CAPS_MISSING":
                return .reauthRequired(.insufficientPermissions)
            case "QUOTA":
                onShowGate(self)
                stage = .blocked(.quota(needBytes: report.needBytes))
                guard await waitForUser() == .retry, !cancelled else { return .cancelled }
                autoRetries = 0
            case "PRIV_UNSUPPORTED":
                onShowGate(self)
                stage = .blocked(.homeserverUnsupported)
                guard await waitForUser() == .retry, !cancelled else { return .cancelled }
                autoRetries = 0
            default:
                onShowGate(self)
                stage = .blocked(.unexpected)
                guard await waitForUser() == .retry, !cancelled else { return .cancelled }
                autoRetries = 0
            }
        }

        return .cancelled
    }

    // MARK: Helpers

    private func waitForUser() async -> UserAction {
        if cancelled { return .cancel }
        return await withCheckedContinuation { continuation in
            waitContinuation = continuation
        }
    }

    private func resumeWait(with action: UserAction) {
        let continuation = waitContinuation
        waitContinuation = nil
        continuation?.resume(returning: action)
    }
}

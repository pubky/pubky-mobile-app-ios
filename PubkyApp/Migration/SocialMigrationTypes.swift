import Foundation
import PubkyAppSpecsKit

/// Current social v1 migration transform revision (mirrors `TRANSFORM_REV` / web `SOCIAL_MIGRATION_TRANSFORM_REV`).
enum SocialMigrationConstants {
    static let transformRev: UInt32 = v1TransformRev()
    /// Automatic retry delays before blocking on manual Retry (web `SOCIAL_MIGRATION_AUTO_RETRY_DELAYS_MS`).
    static let autoRetryDelays: [Duration] = [.seconds(2), .seconds(5), .seconds(15)]
}

/// Progress snapshot emitted while `AuthenticatedSession.runSocialV1Migration` runs.
struct SocialMigrationProgress: Equatable, Sendable {
    var phase: String
    var pass: String?
    var done: UInt64
    var total: UInt64

    static let initial = SocialMigrationProgress(phase: "probe", pass: nil, done: 0, total: 0)
}

/// Outcome of one engine invocation (maps from `PubkyAppSpecsKit.V1MigrationReport`).
struct SocialMigrationReport: Equatable, Sendable {
    var status: String
    var transformRev: UInt32
    var done: UInt64
    var total: UInt64
    var skippedCount: UInt64
    var droppedProfileImage: UInt64
    var droppedProfileLinks: UInt64
    var errorCode: String?
    var errorMessage: String?
    var needBytes: UInt64?
    var legacyDataFound: Bool

    static func done(
        transformRev: UInt32 = SocialMigrationConstants.transformRev,
        done: UInt64 = 0,
        total: UInt64 = 0,
        skippedCount: UInt64 = 0,
        droppedProfileImage: UInt64 = 0,
        droppedProfileLinks: UInt64 = 0
    ) -> SocialMigrationReport {
        SocialMigrationReport(
            status: "done",
            transformRev: transformRev,
            done: done,
            total: total,
            skippedCount: skippedCount,
            droppedProfileImage: droppedProfileImage,
            droppedProfileLinks: droppedProfileLinks,
            errorCode: nil,
            errorMessage: nil,
            needBytes: nil,
            legacyDataFound: false
        )
    }
}

/// How the account reached the migration gate (web `SocialMigrationEntry`).
enum SocialMigrationEntry: Equatable, Sendable {
    case restore
    case signIn
    case signUp
}

/// Why the migration gate stopped and requires user action (web `SocialMigrationBlockedReason`).
enum SocialMigrationBlockedReason: Equatable, Sendable {
    case incomplete
    case quota(needBytes: UInt64?)
    case homeserverUnsupported
    case unexpected
}

/// What a finished migration skipped or dropped, shown once on the summary screen when non-empty.
struct SocialMigrationSummary: Equatable, Sendable {
    var skippedCount: UInt64
    var droppedProfileImage: UInt64
    var droppedProfileLinks: UInt64

    var isEmpty: Bool {
        skippedCount == 0 && droppedProfileImage == 0 && droppedProfileLinks == 0
    }
}

/// Current UI stage of the blocking migration screen.
enum SocialMigrationStage: Equatable, Sendable {
    case checking
    case confirm
    case running
    case blocked(SocialMigrationBlockedReason)
    case summary(SocialMigrationSummary)
}

/// Outcome returned by `SocialMigrationModel.run` to `AppSessionModel`.
enum SocialMigrationGateOutcome: Equatable, Sendable {
    case passed
    case reauthRequired(SignInNotice)
    /// Preflight flag read failed on restore: credentials stay, caller enters `.restoreFailed`.
    case temporaryError(String)
    case cancelled
}

/// Per-account persisted migration state in `UserDefaults` (mirrors web `src/libs/social-migration/record.ts`).
struct SocialMigrationRecord: Codable, Equatable, Sendable {
    var migratedRev: UInt32?
    var confirmedRun: Bool
    var lastDone: UInt64?
    var lastTotal: UInt64?
    var droppedProfileImage: UInt64
    var droppedProfileLinks: UInt64
    var pendingProfileNotice: Bool

    static let empty = SocialMigrationRecord(
        migratedRev: nil,
        confirmedRun: false,
        lastDone: nil,
        lastTotal: nil,
        droppedProfileImage: 0,
        droppedProfileLinks: 0,
        pendingProfileNotice: false
    )

    var isTrusted: Bool {
        guard let rev = migratedRev else { return false }
        return rev >= SocialMigrationConstants.transformRev
    }
}

/// Reads and writes per-account `SocialMigrationRecord` entries in `UserDefaults`.
struct SocialMigrationRecordStore: Sendable {
    private let storage: @Sendable () -> UserDefaults?

    init(defaults: UserDefaults? = .standard) {
        // Keep the reference through an unchecked box when a custom suite is injected in tests.
        let box = DefaultsBox(defaults)
        storage = { box.defaults }
    }

    private final class DefaultsBox: @unchecked Sendable {
        let defaults: UserDefaults?
        init(_ defaults: UserDefaults?) { self.defaults = defaults }
    }

    private static func key(for pubky: String) -> String {
        AccountDefaults.socialMigrationRecordKey(pubky)
    }

    func read(pubky: String) -> SocialMigrationRecord {
        guard let data = storage()?.data(forKey: Self.key(for: pubky)),
              let decoded = try? JSONDecoder().decode(SocialMigrationRecord.self, from: data)
        else { return .empty }
        return decoded
    }

    func write(_ record: SocialMigrationRecord, for pubky: String) {
        guard let data = try? JSONEncoder().encode(record) else { return }
        storage()?.set(data, forKey: Self.key(for: pubky))
    }

    func markMigrated(pubky: String, rev: UInt32, droppedImage: UInt64 = 0, droppedLinks: UInt64 = 0) {
        var record = read(pubky: pubky)
        record.migratedRev = max(record.migratedRev ?? 0, rev)
        record.confirmedRun = false
        record.lastDone = nil
        record.lastTotal = nil
        let totalImage = max(record.droppedProfileImage, droppedImage)
        let totalLinks = max(record.droppedProfileLinks, droppedLinks)
        if totalImage > 0 || totalLinks > 0 {
            record.droppedProfileImage = totalImage
            record.droppedProfileLinks = totalLinks
            record.pendingProfileNotice = true
        }
        write(record, for: pubky)
    }

    func saveProgress(pubky: String, done: UInt64, total: UInt64, confirmed: Bool, droppedImage: UInt64, droppedLinks: UInt64) {
        var record = read(pubky: pubky)
        record.confirmedRun = record.confirmedRun || confirmed
        record.lastDone = done
        record.lastTotal = total
        record.droppedProfileImage = max(record.droppedProfileImage, droppedImage)
        record.droppedProfileLinks = max(record.droppedProfileLinks, droppedLinks)
        write(record, for: pubky)
    }

    func acknowledgeProfileNotice(pubky: String) {
        var record = read(pubky: pubky)
        guard record.pendingProfileNotice else { return }
        record.pendingProfileNotice = false
        write(record, for: pubky)
    }
}

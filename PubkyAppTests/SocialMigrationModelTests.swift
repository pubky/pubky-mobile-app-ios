import Foundation
import Testing
@testable import PubkyApp

@MainActor
struct SocialMigrationModelTests {
    private func makeRecords() -> (SocialMigrationRecordStore, UserDefaults, String) {
        let suite = "app.pubky.mobile.tests.migration.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        return (SocialMigrationRecordStore(defaults: defaults), defaults, suite)
    }

    @Test func trustedLocalRecordPassesWithNoNetworkCalls() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }
        records.markMigrated(pubky: SDKFixtures.pubky, rev: SocialMigrationConstants.transformRev)

        let sdk = FakePubkySDKClient()
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        var showedGate = false
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [], onShowGate: { _ in showedGate = true })

        let outcome = await model.run(session: session, entry: .restore)
        #expect(outcome == .passed)
        #expect(!showedGate)
        #expect(sdk.migrationFlagCalls == 0)
        #expect(sdk.migrationRunCalls == 0)
    }

    @Test func currentFlagOnRestoreMarksTrustedAndSkipsEngine() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .success(SocialMigrationConstants.transformRev))
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        var showedGate = false
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [], onShowGate: { _ in showedGate = true })

        let outcome = await model.run(session: session, entry: .restore)
        #expect(outcome == .passed)
        #expect(!showedGate)
        #expect(sdk.migrationFlagCalls == 1)
        #expect(sdk.migrationRunCalls == 0)
        #expect(records.read(pubky: SDKFixtures.pubky).isTrusted)
    }

    @Test func failedFlagReadOnRestoreReturnsTemporaryError() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .failure(.network))
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [])

        let outcome = await model.run(session: session, entry: .restore)
        #expect(outcome == .temporaryError(SocialMigrationModel.flagReadFailedMessage))
        #expect(!records.read(pubky: SDKFixtures.pubky).isTrusted)
    }

    @Test func emptyAccountRunsInlineSilentlyWithoutShowingScreen() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .success(nil), hasLegacyData: .success(false), runs: [.success(.done())])
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        var showedGate = false
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [], onShowGate: { _ in showedGate = true })

        let outcome = await model.run(session: session, entry: .signIn)
        #expect(outcome == .passed)
        #expect(!showedGate)
        #expect(sdk.migrationRunCalls == 1)
        #expect(records.read(pubky: SDKFixtures.pubky).isTrusted)
    }

    @Test func unmigratedAccountConfirmsAutoRetriesBlocksRetriesAndShowsSummary() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let incomplete = SocialMigrationReport(
            status: "incomplete", transformRev: SocialMigrationConstants.transformRev,
            done: 1, total: 3, skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
            errorCode: "IO_ERROR", errorMessage: "network", needBytes: nil, legacyDataFound: false
        )
        let finished = SocialMigrationReport.done(done: 3, total: 3, skippedCount: 2, droppedProfileImage: 1, droppedProfileLinks: 0)

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(
            flag: .success(nil),
            hasLegacyData: .success(true),
            runs: [.success(incomplete), .success(incomplete), .success(finished)]
        )
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        let model = SocialMigrationModel(
            pubky: SDKFixtures.pubky,
            records: records,
            retryDelays: [.zero],
            sleep: { _ in }
        )

        let task = Task { await model.run(session: session, entry: .signIn) }
        while model.stage != .confirm { await Task.yield() }
        model.startUpdate()

        // Fails initial attempt + 1 auto-retry -> blocks on .incomplete.
        while model.stage != .blocked(.incomplete) { await Task.yield() }
        #expect(sdk.migrationRunCalls == 2)
        model.retry()

        let expectedSummary = SocialMigrationSummary(skippedCount: 2, droppedProfileImage: 1, droppedProfileLinks: 0)
        while model.stage != .summary(expectedSummary) { await Task.yield() }
        model.acknowledgeSummary()

        let outcome = await task.value
        #expect(outcome == .passed)
        #expect(sdk.migrationRunCalls == 3)
        let stored = records.read(pubky: SDKFixtures.pubky)
        #expect(stored.isTrusted)
        #expect(stored.pendingProfileNotice)
        #expect(stored.droppedProfileImage == 1)
    }

    @Test func appSessionModelHoldsSessionOutOfSessionHolderUntilMigrationPasses() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.setPublicFile(SDKFixtures.profileJSON, at: SocialWriteService.profileURI(SDKFixtures.pubky))
        sdk.configureMigration(
            flag: .success(nil),
            hasLegacyData: .success(true),
            runs: [.success(.done(done: 2, total: 2))]
        )
        let store = InMemorySessionStore(initial: StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret))
        let holder = SessionHolder()
        let auth = PubkyAuthService(
            sdk: sdk, client: sdk, store: store, pendingFlows: InMemoryPendingFlowStore(),
            holder: holder, clock: ManualDeadlineClock(), policy: .production
        )
        let profile = ProfileService(configuration: .production, http: FakeHTTPClient(NexusFixtures.responder()))
        let model = AppSessionModel(
            auth: auth, profile: profile, urlOpener: FakeURLOpener(),
            backgroundActivity: NoopBackgroundActivity(), clock: ManualDeadlineClock(),
            accountDefaults: defaults, checksProfile: true,
            runsMigrationGate: true, migrationRecords: records, migrationRetryDelays: []
        )

        let restoreTask = Task { await model.start() }
        var migration: SocialMigrationModel?
        while migration == nil {
            if case .migrating(let m) = model.state, m.stage == .confirm { migration = m }
            await Task.yield()
        }
        // ADR-0026 invariant: nothing is installed in SessionHolder while the gate is blocking.
        #expect(await holder.login(owner: SDKFixtures.pubky) == nil)

        migration?.startUpdate()
        await restoreTask.value

        if case .authenticated(let pubky, _) = model.state {
            #expect(pubky == SDKFixtures.pubky)
        } else {
            Issue.record("Expected authenticated after migration passed, got \(model.state)")
        }
        #expect(await holder.login(owner: SDKFixtures.pubky) != nil)
    }

    @Test func sessionExpiredAndCapsMissingReturnReauthOutcomes() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        for (code, expected) in [("SESSION_EXPIRED", SignInNotice.expired), ("CAPS_MISSING", SignInNotice.insufficientPermissions)] {
            let sdk = FakePubkySDKClient()
            sdk.configureMigration(
                flag: .success(nil),
                hasLegacyData: .success(false),
                runs: [.success(SocialMigrationReport(
                    status: "aborted", transformRev: SocialMigrationConstants.transformRev,
                    done: 0, total: 0, skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
                    errorCode: code, errorMessage: code, needBytes: nil, legacyDataFound: false
                ))]
            )
            let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
            let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [])
            let outcome = await model.run(session: session, entry: .signIn)
            #expect(outcome == .reauthRequired(expected), "\(code)")
        }
    }
}

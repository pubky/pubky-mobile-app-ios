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

    @Test(arguments: [SessionCallError.network, .recordUnresolved, .homeserverUnreachable])
    func failedFlagReadOnRestoreReturnsTemporaryError(failure: SessionCallError) async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .failure(failure))
        let session = FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk)
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [])

        let outcome = await model.run(session: session, entry: .restore)
        #expect(outcome == .temporaryError(SocialMigrationModel.flagReadFailedMessage))
        #expect(!records.read(pubky: SDKFixtures.pubky).isTrusted)
    }

    /// A run that ends in a connection failure is run again, and signs nobody out.
    @Test(arguments: [SessionCallError.network, .recordUnresolved, .homeserverUnreachable])
    func aRunThatLosesTheHomeserverIsRetried(failure: SessionCallError) async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .success(nil), hasLegacyData: .success(false), runs: [.failure(failure), .success(.done())])
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [.zero], sleep: { _ in })
        let outcome = await model.run(session: FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk), entry: .signIn)
        #expect(outcome == .passed)
        #expect(sdk.migrationRunCalls == 2)
        #expect(sdk.signOutCalls.isEmpty)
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

    /// Waits a bounded time for the gate to reach `expected`; false if it never does.
    private func stage(of model: SocialMigrationModel, is expected: SocialMigrationStage, timeout: Duration = .seconds(5)) async -> Bool {
        let deadline = ContinuousClock.now.advanced(by: timeout)
        while model.stage != expected {
            guard ContinuousClock.now < deadline else { return false }
            try? await Task.sleep(for: .milliseconds(5))
        }
        return true
    }

    /// A 401 the crate's replays did not clear on the flag read is retryable (`SessionCallError.unauthorized`), never a
    /// refused grant. On a restore the gate keeps the credential and reports a temporary error. On a sign-in it goes on
    /// without the legacy probe (the flag said nothing), asks before running the engine, and the run passes.
    @Test func residualUnauthorizedFlagReadNeverAsksForReauthentication() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let restoring = FakePubkySDKClient()
        restoring.configureMigration(flag: .failure(.unauthorized))
        let restoreModel = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [])
        let restored = await restoreModel.run(
            session: FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: restoring),
            entry: .restore
        )
        #expect(restored == .temporaryError(SocialMigrationModel.flagReadFailedMessage))
        #expect(restoring.legacySocialDataCalls == 0)
        #expect(restoring.migrationRunCalls == 0)
        #expect(restoring.signOutCalls.isEmpty)

        let signingIn = FakePubkySDKClient()
        signingIn.configureMigration(flag: .failure(.unauthorized), runs: [.success(.done())])
        let signInModel = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [])
        let task = Task { await signInModel.run(
            session: FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: signingIn),
            entry: .signIn
        ) }
        let confirming = await stage(of: signInModel, is: .confirm)
        #expect(confirming)
        if confirming { signInModel.startUpdate() } else { signInModel.cancel() }
        #expect(await task.value == .passed)
        #expect(signingIn.migrationFlagCalls == 1)
        #expect(signingIn.legacySocialDataCalls == 0)
        #expect(signingIn.migrationRunCalls == 1)
        #expect(signingIn.signOutCalls.isEmpty)
    }

    /// The flag read answers "not migrated" and the legacy probe then ends in a residual 401. The probe ran, its failure
    /// counts as "may hold legacy data", so the gate asks before copying anything, the run passes and nothing signs out,
    /// on a sign-in and on a restore alike.
    @Test func residualUnauthorizedLegacyProbeAsksBeforeMigrating() async {
        for entry in [SocialMigrationEntry.signIn, .restore] {
            let (records, defaults, suite) = makeRecords()
            defer { defaults.removePersistentDomain(forName: suite) }

            let sdk = FakePubkySDKClient()
            sdk.configureMigration(flag: .success(nil), hasLegacyData: .failure(.unauthorized), runs: [.success(.done())])
            var showedGate = false
            let model = SocialMigrationModel(
                pubky: SDKFixtures.pubky, records: records, retryDelays: [], onShowGate: { _ in showedGate = true }
            )
            let task = Task { await model.run(
                session: FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk),
                entry: entry
            ) }
            let confirming = await stage(of: model, is: .confirm)
            #expect(confirming, "\(entry)")
            #expect(sdk.migrationFlagCalls == 1, "\(entry)")
            #expect(sdk.legacySocialDataCalls == 1, "\(entry)")
            #expect(sdk.migrationRunCalls == 0, "\(entry)")
            if confirming { model.startUpdate() } else { model.cancel() }
            #expect(await task.value == .passed, "\(entry)")
            #expect(showedGate, "\(entry)")
            #expect(sdk.migrationRunCalls == 1, "\(entry)")
            #expect(sdk.signOutCalls.isEmpty, "\(entry)")
        }
    }

    /// An engine run that stopped on a residual 401 reports `IO_ERROR` (Rust `social_v1_engine`), which the gate retries;
    /// only `SESSION_EXPIRED`, a refused grant, asks for a new sign-in.
    @Test func ioErrorFromAResidualUnauthorizedIsRetried() async {
        let (records, defaults, suite) = makeRecords()
        defer { defaults.removePersistentDomain(forName: suite) }

        let residual = SocialMigrationReport(
            status: "aborted", transformRev: SocialMigrationConstants.transformRev,
            done: 0, total: 1, skippedCount: 0, droppedProfileImage: 0, droppedProfileLinks: 0,
            errorCode: "IO_ERROR", errorMessage: "Listing /pub/pubky.app/: Retryable unauthorized", needBytes: nil,
            legacyDataFound: false
        )
        let sdk = FakePubkySDKClient()
        sdk.configureMigration(flag: .success(nil), hasLegacyData: .success(false), runs: [.success(residual), .success(.done())])
        let model = SocialMigrationModel(pubky: SDKFixtures.pubky, records: records, retryDelays: [.zero], sleep: { _ in })
        let outcome = await model.run(session: FakeAppSession(pubky: SDKFixtures.pubky, secret: "s", sdk: sdk), entry: .signIn)
        #expect(outcome == .passed)
        #expect(sdk.migrationRunCalls == 2)
        #expect(sdk.signOutCalls.isEmpty)
    }

    /// The whole restore: a residual 401 or a connection failure on the gate's flag read keeps the Keychain record, revokes nothing and installs
    /// nothing (Retry runs it again); a refused grant on the same read clears the record and revokes it.
    @Test func restoreGateSignsOutOnlyOnARefusedGrant() async throws {
        for failure in [SessionCallError.unauthorized, .network, .recordUnresolved, .homeserverUnreachable, .authRejected] {
            let (records, defaults, suite) = makeRecords()
            defer { defaults.removePersistentDomain(forName: suite) }

            let sdk = FakePubkySDKClient()
            sdk.setPublicFile(SDKFixtures.profileJSON, at: SocialWriteService.profileURI(SDKFixtures.pubky))
            sdk.configureMigration(flag: .failure(failure))
            let stored = StoredSession(pubky: SDKFixtures.pubky, sessionSecret: SDKFixtures.sessionSecret)
            let store = InMemorySessionStore(initial: stored)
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

            await model.start()

            #expect(await holder.login(owner: SDKFixtures.pubky) == nil, "\(failure)")
            if failure != .authRejected {
                #expect(model.state == .restoreFailed(message: SocialMigrationModel.flagReadFailedMessage))
                #expect(try store.read() == .supported(stored))
                #expect(sdk.signOutCalls.isEmpty)
            } else {
                #expect(model.state == .signedOut(notice: .permissionsUpgradeRequired))
                #expect(try store.read() == nil)
                #expect(sdk.signOutCalls == [SDKFixtures.sessionSecret])
            }
        }
    }
}

import Foundation
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
/// The 12-byte vector: blob `F9YN1FRPBR0WHXM88VKZAQ49ER`.
private let bytes = Data([0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01])
private let blobURL = "pubky://\(owner)/pub/pubky.app/blobs/F9YN1FRPBR0WHXM88VKZAQ49ER"
private let sentinel = "SENTINELCOOKIE123"

@MainActor
private final class StepLog {
    private(set) var steps: [UploadCanary.Step] = []

    func apply(_ step: UploadCanary.Step) {
        if let index = steps.firstIndex(where: { $0.id == step.id }) { steps[index] = step } else { steps.append(step) }
    }

    var statuses: [UploadCanary.Step.Status] { steps.map(\.status) }
    var text: String { steps.map { "\($0.title) \($0.detail)" }.joined(separator: "\n") }
}

/// The debug upload canary against fakes: the order of its steps, what it sends, and that no step shows the secret.
/// The real run is manual, on a device (see the PR).
@MainActor
struct UploadCanaryTests {
    private let sdk = FakePubkySDKClient()
    private let transport = FakeBlobTransport()

    private func canary(signedIn: Bool = true) -> UploadCanary {
        sdk.setHomeserverResponse(SDKFixtures.homeserverResponse(), for: owner)
        sdk.setHTTPSResponse(SDKFixtures.httpsRecordsResponse(), for: SDKFixtures.productionHomeserver)
        sdk.seedPublic(directory: "pubky://\(owner)/pub/pubky.app/blobs/", files: [blobURL: "base64:" + bytes.base64EncodedString()])
        let store = signedIn ? InMemorySessionStore(initial: StoredSession(pubky: owner, sessionSecret: "\(owner):\(sentinel)")) : InMemorySessionStore()
        return UploadCanary(sdk: sdk, store: store, pubky: owner, transport: transport, policy: .production, image: { bytes })
    }

    private func run(_ canary: UploadCanary) async -> StepLog {
        let log = StepLog()
        await canary.run { log.apply($0) }
        return log
    }

    @Test func aHealthyRunPassesEveryStepAndCleansUp() async {
        transport.scriptPresence([.absent, .matching, .absent])
        let log = await run(canary())

        #expect(log.statuses == Array(repeating: .passed, count: 11), "\(log.text)")
        #expect(transport.putCalls.count == 1)
        #expect(transport.putCalls.first?.cookieOwner == owner)
        #expect(transport.putCalls.first?.host == "homeserver.pubky.app")
        #expect(transport.putCalls.first?.route == .pathAddressed)
        #expect(transport.putCalls.first?.upload.blobID == "F9YN1FRPBR0WHXM88VKZAQ49ER")
        #expect(transport.presenceCalls.count == 3)
        #expect(sdk.writeCalls.map(\.method) == ["DELETE"])
        #expect(sdk.writeCalls.map(\.url) == [blobURL])
        #expect(!log.text.contains(sentinel), "no step shows the cookie")
    }

    @Test func signedOutItSendsNothing() async {
        let log = await run(canary(signedIn: false))
        #expect(log.statuses == [.failed] + Array(repeating: .skipped, count: 10))
        #expect(sdk.homeserverCalls.isEmpty)
        #expect(transport.featureCalls.isEmpty)
        #expect(transport.putCalls.isEmpty)
    }

    @Test func anHTTPErrorOnThePutIsReportedAndStillCleanedUp() async {
        // A proxy 5xx can follow a stored blob, so an error response still gets the checks and the DELETE.
        transport.scriptPresence([.absent, .absent, .absent])
        transport.scriptPuts([.failure(.http(status: 502, contentType: "text/html", bodyPrefix: "<html>Bad Gateway</html>", retryAfter: nil))])
        let log = await run(canary())
        #expect(log.statuses[6] == .failed)
        #expect(log.steps[6].detail.contains("HTTP 502"))
        #expect(log.statuses[7] == .failed, "the HEAD after shows nothing was stored")
        #expect(sdk.writeCalls.map(\.method) == ["DELETE"])
        #expect(!log.text.contains(sentinel))
    }

    @Test func aPutRefusedBeforeSendingSkipsTheRest() async {
        transport.scriptPuts([.failure(.invalidRequest(.hostMismatch))])
        let log = await run(canary())
        #expect(log.statuses == Array(repeating: .passed, count: 6) + [.failed] + Array(repeating: .skipped, count: 4))
        #expect(sdk.writeCalls.isEmpty)
    }

    @Test func aFailedInfoIsAFailureAndNamesTheFallbackRoute() async {
        transport.scriptInfo(ProbeResponse(errorCode: .serverCertificateUntrusted))
        transport.scriptPresence([.absent, .matching, .absent])
        let log = await run(canary())
        #expect(log.statuses[3] == .failed, "not green: uploads would fall back")
        #expect(log.steps[3].detail.contains("untrusted certificate"))
        #expect(log.steps[3].detail.contains("route used: legacy"))
        #expect(transport.putCalls.first?.route == .legacy, "the run goes on with the route it named")
    }

    @Test func aPutAnsweredWithoutCreatedIsAWarning() async {
        transport.scriptPresence([.absent, .matching, .absent])
        transport.scriptPuts([.success(.accepted(status: 200))])
        let log = await run(canary())
        #expect(log.statuses[6] == .warning, "a non-201 stands out")
        #expect(log.steps[6].detail.contains("HTTP 200"))
        #expect(log.statuses.filter { $0 == .passed }.count == 10)
    }

    @Test func theStepsShowRealStatuses() async {
        transport.scriptPresence([.absent, .matching, .absent])
        let log = await run(canary())
        #expect(log.steps[3].detail.contains("HTTP 200"))
        #expect(log.steps[5].detail.contains("HTTP 404"))
        #expect(log.steps[6].detail.contains("HTTP 201 Created"))
        #expect(log.steps[7].detail.contains("HTTP 200, ETag matches"))
    }

    @Test func aPutLostInTransitIsStillCleanedUp() async {
        transport.scriptPresence([.absent, .matching, .absent])
        transport.scriptPuts([.failure(.transport(.networkConnectionLost))])
        let log = await run(canary())
        #expect(log.statuses[6] == .failed)
        #expect(sdk.writeCalls.map(\.method) == ["DELETE"], "it may have landed")
    }

    @Test func noHomeserverStopsBeforeAnyRequest() async {
        let canary = canary()
        sdk.setHomeserverResponse(SDKFixtures.errorResponse("No homeserver found for this public key"), for: owner)
        let log = await run(canary)
        #expect(log.statuses == [.passed, .failed] + Array(repeating: .skipped, count: 9))
        #expect(log.steps[1].detail.contains("No homeserver found"))
        #expect(transport.featureCalls.isEmpty)
    }

    @Test func theGeneratedImageIsAFreshJPEG() throws {
        let first = try #require(UploadCanary.testJPEG())
        let second = try #require(UploadCanary.testJPEG())
        #expect(first.starts(with: [0xFF, 0xD8, 0xFF]), "a JPEG")
        #expect(first != second, "different bytes, so a different blob, on every run")
    }
}

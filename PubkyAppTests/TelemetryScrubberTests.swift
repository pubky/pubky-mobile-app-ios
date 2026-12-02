import Foundation
import Sentry
import Testing
@testable import PubkyApp

private let pubky = "zm5a38z6ijwqhwmhgbnt91a8bb5hg9fir39rqmxmi1jc5uitezxy"
private let redacted = TelemetryScrubber.pubkyRedacted

struct TelemetryScrubberTests {
    @Test func redactsAPubkyURIWithItsPath() {
        #expect(TelemetryScrubber.scrub("PUT pubky://\(pubky)/pub/pubky.app/posts/0034 failed") == "PUT \(redacted) failed")
    }

    @Test func redactsAHomeserverHost() {
        #expect(TelemetryScrubber.scrub("GET https://_pubky.\(pubky)/pub/x returned 404") == "GET \(redacted) returned 404")
    }

    @Test func redactsTheCompactAndBareKeyForms() {
        #expect(TelemetryScrubber.scrub("user pubky\(pubky) not found") == "user \(redacted) not found")
        #expect(TelemetryScrubber.scrub("key \(pubky).") == "key \(redacted).")
        #expect(TelemetryScrubber.scrub("key \(pubky.uppercased())") == "key \(redacted)")
    }

    @Test func redactsEmailsAndPhoneNumbers() {
        #expect(TelemetryScrubber.scrub("mail bob@example.com now") == "mail \(TelemetryScrubber.emailRedacted) now")
        #expect(TelemetryScrubber.scrub("call +44 20 7946 0958 today") == "call \(TelemetryScrubber.phoneRedacted) today")
    }

    @Test func leavesOperationalTextAlone() {
        let text = "Nexus stream /v0/stream/posts returned HTTP 503 after 3 retries"
        #expect(TelemetryScrubber.scrub(text) == text)
    }

    @Test func redactsSensitiveKeysAndScrubsNestedStrings() {
        let scrubbed = TelemetryScrubber.scrub([
            "displayName": "Alice",
            "author_id": "anything",
            "url": "pubky://\(pubky)/pub/x",
            "nested": ["note": "from bob@example.com", "count": 3] as [String: Any],
            "list": ["pubky\(pubky)", 7] as [Any],
        ])
        #expect(scrubbed["displayName"] as? String == TelemetryScrubber.sensitiveValueRedacted)
        #expect(scrubbed["author_id"] as? String == TelemetryScrubber.sensitiveValueRedacted)
        #expect(scrubbed["url"] as? String == redacted)
        let nested = scrubbed["nested"] as? [String: Any]
        #expect(nested?["note"] as? String == "from \(TelemetryScrubber.emailRedacted)")
        #expect(nested?["count"] as? Int == 3)
        let list = scrubbed["list"] as? [Any]
        #expect(list?.first as? String == redacted)
        #expect(list?.last as? Int == 7)
    }
}

struct CrashReportingTests {
    @Test func staysOffWhileHostingUnitTests() {
        #expect(CrashReporting.isRunningTests(environment: ["XCTestConfigurationFilePath": "/tmp/x.xctestconfiguration"], arguments: []))
    }

    @Test func staysOffOnADebugFixture() {
        #expect(CrashReporting.isRunningTests(environment: [:], arguments: ["Pubky", "-uiFixture", "restored"]))
    }

    @Test func runsForAnOrdinaryLaunch() {
        #expect(!CrashReporting.isRunningTests(environment: [:], arguments: ["Pubky"]))
    }

    @Test func aBuildWithoutADSNHasNone() {
        // The test bundle's Info.plist has no SentryDSN key.
        #expect(CrashReporting.dsn(in: Bundle(for: BundleToken.self)) == nil)
    }

    @Test func scrubsABreadcrumbsMessageAndData() throws {
        let breadcrumb = Breadcrumb(level: .info, category: "nexus")
        breadcrumb.message = "GET pubky://\(pubky)/pub/pubky.app/profile.json"
        breadcrumb.setData(value: "bob@example.com", key: "contact")
        breadcrumb.setData(value: "Bob", key: "name")
        breadcrumb.setData(value: 503, key: "status")

        let scrubbed = try #require(CrashReporting.scrub(breadcrumb: breadcrumb))

        #expect(scrubbed.message == "GET \(redacted)")
        #expect(scrubbed.data?["contact"] as? String == TelemetryScrubber.emailRedacted)
        #expect(scrubbed.data?["name"] as? String == TelemetryScrubber.sensitiveValueRedacted)
        #expect(scrubbed.data?["status"] as? Int == 503)
        #expect(scrubbed.data?.count == 3)
    }
}

private final class BundleToken {}

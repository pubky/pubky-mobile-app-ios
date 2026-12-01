import Foundation
import Sentry

/// Crash and error reporting through Sentry, the web app's error sink. On only when the build carries a DSN
/// (`SENTRY_DSN`, see Config/Shared.xcconfig) and the process is not running tests: neither hosting unit tests
/// nor launched on a debug fixture, as every UI test is.
///
/// What it sends is limited to diagnosing crashes: no default PII, no tracing, no network breadcrumbs or failed-request
/// events (their URLs name homeservers and pubkys), no screenshots or view hierarchy. Every event and breadcrumb passes
/// through `TelemetryScrubber` first, as on the web.
enum CrashReporting {
    @MainActor
    static func start(bundle: Bundle = .main, process: ProcessInfo = .processInfo) {
        guard let dsn = dsn(in: bundle), !isRunningTests(environment: process.environment, arguments: process.arguments)
        else { return }
        SentrySDK.start { options in
            options.dsn = dsn
            #if DEBUG
            options.environment = "debug"
            #else
            options.environment = "production"
            #endif
            options.sendDefaultPii = false
            options.tracesSampleRate = nil
            options.enableAutoPerformanceTracing = false
            options.enableNetworkBreadcrumbs = false
            options.enableCaptureFailedRequests = false
            options.attachScreenshot = false
            options.attachViewHierarchy = false
            // Static functions, not closures written here: the SDK calls these off the main thread, and a closure
            // formed in this @MainActor function would be isolated to it.
            options.beforeSend = scrub(event:)
            options.beforeBreadcrumb = scrub(breadcrumb:)
        }
    }

    /// The DSN from Info.plist, or nil when the build was made without one.
    static func dsn(in bundle: Bundle) -> String? {
        guard let value = bundle.object(forInfoDictionaryKey: "SentryDSN") as? String else { return nil }
        let trimmed = value.trimmingCharacters(in: .whitespaces)
        return trimmed.isEmpty ? nil : trimmed
    }

    /// Test runs report nothing: their crashes are the tests', and fixture data is not a user's.
    static func isRunningTests(environment: [String: String], arguments: [String]) -> Bool {
        if environment["XCTestConfigurationFilePath"] != nil { return true }
        #if DEBUG
        if arguments.contains(DebugFixture.launchArgument) { return true }
        #endif
        return false
    }

    nonisolated static func scrub(event: Event) -> Event? {
        if let message = event.message {
            event.message = SentryMessage(formatted: TelemetryScrubber.scrub(message.formatted))
        }
        for exception in event.exceptions ?? [] {
            exception.value = exception.value.map { TelemetryScrubber.scrub($0) }
        }
        for breadcrumb in event.breadcrumbs ?? [] {
            _ = scrub(breadcrumb: breadcrumb)
        }
        event.extra = event.extra.map { TelemetryScrubber.scrub($0) }
        return event
    }

    nonisolated static func scrub(breadcrumb: Breadcrumb) -> Breadcrumb? {
        breadcrumb.message = breadcrumb.message.map { TelemetryScrubber.scrub($0) }
        // Key by key: the SDK deprecates replacing `data` whole. Scrubbing keeps every key, so each is overwritten.
        for (key, value) in TelemetryScrubber.scrub(breadcrumb.data ?? [:]) {
            breadcrumb.setData(value: value, key: key)
        }
        return breadcrumb
    }
}

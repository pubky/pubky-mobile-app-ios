#if DEBUG
import Foundation
import os

/// The fake web app's support routes for UI tests and simulator runs (`-uiFailSupportRequests <n>`). A report or a
/// feedback never reaches the real `pubky.app`, even with `-uiLiveViewer`.
enum SupportFixtures {
    /// `POST /api/report` and `POST /api/feedback`: the first `count` are refused with a 500 and the route's message,
    /// then they are accepted (`{"message":"Success"}`). Anything else is a 404.
    static func responder(failingFirst count: Int) -> @Sendable (URLRequest) -> FakeHTTPClient.Response {
        let refusals = OSAllocatedUnfairLock(initialState: count)
        return { request in
            guard request.httpMethod == "POST", let path = request.url?.path else { return .http(status: 404, body: Data()) }
            let message: String
            switch path {
            case "/api/report": message = SupportRules.reportFallback
            case "/api/feedback": message = SupportRules.feedbackFallback
            default: return .http(status: 404, body: Data())
            }
            let refused = refusals.withLock { remaining -> Bool in
                guard remaining > 0 else { return false }
                remaining -= 1
                return true
            }
            if refused { return .http(status: 500, body: NexusFixtures.data(["error": message])) }
            return .http(status: 200, body: NexusFixtures.data(["message": "Success"]))
        }
    }
}
#endif

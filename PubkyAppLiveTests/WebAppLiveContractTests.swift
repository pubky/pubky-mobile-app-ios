import Foundation
import Testing
@testable import PubkyApp

/// Read-only checks against the real web app (`pubky.app`) and Homegate for what the app compiles in or calls: the
/// moderation account and labels, Homegate's URL and the sign-up homeserver the web serves in its runtime config, the two
/// support routes, and Homegate's info route. Never a POST: it would file a real ticket in Pubky's support desk. Never a
/// POST to Homegate either: `send_code` texts a real phone. Run by hand (scheme `PubkyAppLive`).
@Suite(.serialized)
struct WebAppLiveContractTests {
    let http = URLSessionHTTPClient()
    let configuration = AppConfiguration.production

    @Test func theWebAppsModerationConfigIsTheAppsOwn() async throws {
        var request = URLRequest(url: configuration.webURL)
        request.setValue("text/html", forHTTPHeaderField: "Accept")
        let (data, response) = try await http.data(for: request)
        #expect(response.statusCode == 200)

        // The page carries its runtime config as JSON in `window.__PUBKY_CONFIG__`.
        let html = String(decoding: data, as: UTF8.self)
        #expect(html.contains("\"moderationId\":\"\(configuration.moderationID)\""), "the moderation account changed: the app needs an update")
        let tags = configuration.moderatedTags.sorted().map { "\"\($0)\"" }.joined(separator: ",")
        #expect(html.contains("\"moderatedTags\":[\(tags)]"), "the moderated labels changed: the app needs an update")
    }

    @Test func theWebAppsSignupConfigIsTheAppsOwn() async throws {
        var request = URLRequest(url: configuration.webURL)
        request.setValue("text/html", forHTTPHeaderField: "Accept")
        let (data, response) = try await http.data(for: request)
        #expect(response.statusCode == 200)

        let html = String(decoding: data, as: UTF8.self)
        #expect(html.contains("\"homegateUrl\":\"\(configuration.homegateURL.absoluteString)\""), "Homegate moved: the app needs an update")
        #expect(html.contains("\"homeserver\":\"\(configuration.homeserver)\""), "the sign-up homeserver changed: the app needs an update")
    }

    /// The one Homegate route a read-only check may call: `send_code` texts a real phone, `validate_code` uses up a try.
    @Test func homegatesSmsInfoAnswers() async throws {
        let service = HomegateService(http: http, baseURL: configuration.homegateURL)
        let (_, response) = try await http.data(for: HomegateService.request("GET", to: service.infoURL, body: nil))
        #expect(response.statusCode == 200, "a 403 is nginx geoblocking this machine's country")
    }

    @Test(arguments: ["report", "feedback"])
    func theSupportRoutesAreWhereTheAppPostsThem(route: String) async throws {
        let service = SupportService(http: http, webURL: configuration.webURL)
        var request = URLRequest(url: route == "report" ? service.reportURL : service.feedbackURL)
        request.httpMethod = "GET"
        let (data, response) = try await http.data(for: request)
        #expect(response.statusCode == 405, "the route exists and takes only POST")
        let body = try #require(JSONSerialization.jsonObject(with: data) as? [String: Any])
        #expect(body["error"] as? String == "Method not allowed. Use POST instead.")
    }
}

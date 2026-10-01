import Foundation
import Testing
@testable import PubkyApp

private let owner = SDKFixtures.pubky
private let other = SDKFixtures.productionHomeserver
private let blobID = "F9YN1FRPBR0WHXM88VKZAQ49ER"
/// An observed cookie: 26 Crockford characters.
private let cookieValue = "514W7SR3XP4R5GGC5ESE10RYV4"

private func upload(owner: String = owner, blobID: String = blobID) -> BlobUpload {
    BlobUpload(owner: owner, blobID: blobID, contentHash: "en1QvxZeAcj2iEbn9VyJdl+DBW6rpwZ7xctPG3hDwqA=", fileURL: URL(filePath: "/dev/null"), byteCount: 12, contentType: "image/jpeg")
}

private let production = ResolvedStorage.testing(endpoint: .testing(host: "homeserver.pubky.app"))
private let productionLegacy = ResolvedStorage.testing(endpoint: .testing(host: "homeserver.pubky.app"), route: .legacy, features: [])
private let builder = StorageRequestBuilder(policy: .production)

/// The Keychain secret `"<owner>:<cookie>"` becomes `Cookie: <owner>=<cookie>`, or nothing at all (§3.5).
struct SessionCookieTests {
    private func cookieHeader(_ secret: String) throws -> String? {
        let cookie = try SessionCookie(sessionSecret: secret, expectedOwner: owner)
        return try builder.put(upload(), cookie: cookie, at: production, ifNoneMatch: false).value(forHTTPHeaderField: "Cookie")
    }

    @Test func splitsAtTheFirstColonAndKeepsColonsInTheCookie() throws {
        #expect(try cookieHeader("\(owner):\(cookieValue)") == "\(owner)=\(cookieValue)")
        #expect(try cookieHeader("\(owner):a:b:c") == "\(owner)=a:b:c", "the cookie may contain `:`")
    }

    @Test func refusesMalformedSecretsWithAFixedReason() {
        let malformed = BlobTransportError.invalidRequest(.cookieMalformed)
        #expect(throws: malformed) { try SessionCookie(sessionSecret: "\(owner)\(cookieValue)", expectedOwner: owner) }
        #expect(throws: malformed) { try SessionCookie(sessionSecret: "\(owner):", expectedOwner: owner) }
        #expect(throws: malformed) { try SessionCookie(sessionSecret: "not-z32:\(cookieValue)", expectedOwner: owner) }
        #expect(throws: malformed) { try SessionCookie(sessionSecret: "pubky\(owner):\(cookieValue)", expectedOwner: owner) }
        #expect(throws: malformed) { try SessionCookie(sessionSecret: "\(owner):" + String(repeating: "a", count: 4097), expectedOwner: owner) }
        #expect(throws: BlobTransportError.invalidRequest(.ownerMismatch)) { try SessionCookie(sessionSecret: "\(other):\(cookieValue)", expectedOwner: owner) }
    }

    @Test func acceptsTheLongestCookie() throws {
        let value = String(repeating: "a", count: 4096)
        #expect(try cookieHeader("\(owner):\(value)") == "\(owner)=\(value)")
    }

    @Test func refusesEveryByteOutsideCookieOctet() {
        for forbidden in [" ", "\"", ",", ";", "\\", "\r", "\n", "\u{7F}", "\u{01}", "é", "\u{2028}"] {
            #expect(throws: BlobTransportError.invalidRequest(.cookieMalformed), "\(forbidden.unicodeScalars.map(\.value))") {
                try SessionCookie(sessionSecret: "\(owner):abc\(forbidden)def", expectedOwner: owner)
            }
        }
    }

    @Test func noTextualFormShowsTheCookie() throws {
        let cookie = try SessionCookie(sessionSecret: "\(owner):SENTINELCOOKIE123", expectedOwner: owner)
        var dumped = ""
        dump(cookie, to: &dumped)
        for text in ["\(cookie)", String(describing: cookie), String(reflecting: cookie), dumped, "\(Mirror(reflecting: cookie).children.map(\.value))"] {
            #expect(!text.contains("SENTINELCOOKIE123"), "\(text)")
            #expect(text.contains("redacted"))
        }
        #expect(cookie.owner == owner)
    }
}

/// The exact requests of §3.4, and the allow-rule of §4.3.
struct StorageRequestBuilderTests {
    private func cookie(_ owner: String = owner) throws -> SessionCookie {
        try SessionCookie(sessionSecret: "\(owner):\(cookieValue)", expectedOwner: owner)
    }

    @Test func pathAddressedPUT() throws {
        let request = try builder.put(upload(), cookie: cookie(), at: production, ifNoneMatch: false)
        #expect(request.httpMethod == "PUT")
        #expect(request.url?.absoluteString == "https://homeserver.pubky.app/storage/\(owner)/pub/pubky.app/blobs/\(blobID)")
        #expect(request.value(forHTTPHeaderField: "Cookie") == "\(owner)=\(cookieValue)")
        #expect(request.value(forHTTPHeaderField: "Content-Type") == "image/jpeg")
        #expect(request.value(forHTTPHeaderField: "Accept") == "*/*")
        #expect(request.value(forHTTPHeaderField: "User-Agent")?.hasPrefix("PubkyApp-iOS/") == true)
        #expect(request.value(forHTTPHeaderField: "pubky-host") == nil)
        #expect(request.value(forHTTPHeaderField: "If-None-Match") == nil)
        #expect(request.httpShouldHandleCookies == false)
        #expect(request.httpBody == nil, "the transport attaches the bytes")

        let conditional = try builder.put(upload(), cookie: cookie(), at: production, ifNoneMatch: true)
        #expect(conditional.value(forHTTPHeaderField: "If-None-Match") == "*")
    }

    @Test func legacyPUT() throws {
        let request = try builder.put(upload(), cookie: cookie(), at: productionLegacy, ifNoneMatch: false)
        #expect(request.url?.absoluteString == "https://homeserver.pubky.app/pub/pubky.app/blobs/\(blobID)")
        #expect(request.value(forHTTPHeaderField: "pubky-host") == owner)
        #expect(request.value(forHTTPHeaderField: "Cookie") == "\(owner)=\(cookieValue)")
        #expect(request.value(forHTTPHeaderField: "If-None-Match") == nil)
        let conditional = try builder.put(upload(), cookie: cookie(), at: productionLegacy, ifNoneMatch: true)
        #expect(conditional.value(forHTTPHeaderField: "If-None-Match") == "*")
    }

    @Test func headsNeverCarryTheCookie() throws {
        let head = try builder.head(upload(), at: production)
        #expect(head.httpMethod == "HEAD")
        #expect(head.url?.absoluteString == "https://homeserver.pubky.app/storage/\(owner)/pub/pubky.app/blobs/\(blobID)")
        #expect(head.value(forHTTPHeaderField: "Cookie") == nil)
        #expect(head.value(forHTTPHeaderField: "pubky-host") == nil)
        #expect(head.timeoutInterval == 15)
        #expect(head.httpShouldHandleCookies == false)

        let legacy = try builder.head(upload(), at: productionLegacy)
        #expect(legacy.url?.absoluteString == "https://homeserver.pubky.app/pub/pubky.app/blobs/\(blobID)")
        #expect(legacy.value(forHTTPHeaderField: "pubky-host") == owner)
        #expect(legacy.value(forHTTPHeaderField: "Cookie") == nil)
    }

    @Test func infoIsBareGET() throws {
        let info = try builder.info(at: production.endpoint)
        #expect(info.httpMethod == "GET")
        #expect(info.url?.absoluteString == "https://homeserver.pubky.app/info")
        #expect(info.value(forHTTPHeaderField: "Accept") == "application/json")
        #expect(info.value(forHTTPHeaderField: "Cookie") == nil)
        #expect(info.value(forHTTPHeaderField: "pubky-host") == nil)
        #expect(info.timeoutInterval == 5)
        #expect(info.httpShouldHandleCookies == false)
    }

    @Test func aRecordPortIsKept() throws {
        let storage = ResolvedStorage.testing(endpoint: .testing(host: "hs.example.org", port: 8443))
        let request = try builder.put(upload(), cookie: cookie(), at: storage, ifNoneMatch: false)
        #expect(request.url?.absoluteString == "https://hs.example.org:8443/storage/\(owner)/pub/pubky.app/blobs/\(blobID)")
    }

    @Test func refusesBadBlobIDs() throws {
        for id in ["f9yn1frpbr0whxm88vkzaq49er", "F9YN1FRPBR0WHXM88VKZAQ49E", "F9YN1FRPBR0WHXM88VKZAQ49ERX", "U9YN1FRPBR0WHXM88VKZAQ49ER", "F9YN1FRPBR0WHXM88VKZAQ49/R", "F9YN1FRPBR0WHXM88VKZAQ%2F9", ""] {
            #expect(throws: BlobTransportError.invalidRequest(.badBlobID), "\(id)") { try builder.put(upload(blobID: id), cookie: cookie(), at: production, ifNoneMatch: false) }
            #expect(throws: BlobTransportError.invalidRequest(.badBlobID)) { try builder.head(upload(blobID: id), at: production) }
        }
    }

    @Test func refusesACookieOfAnotherOwner() throws {
        #expect(throws: BlobTransportError.invalidRequest(.ownerMismatch)) {
            try builder.put(upload(), cookie: cookie(other), at: production, ifNoneMatch: false)
        }
        #expect(throws: BlobTransportError.invalidRequest(.ownerMismatch)) {
            try builder.put(upload(owner: "pubky" + owner), cookie: cookie(), at: production, ifNoneMatch: false)
        }
    }

    @Test func productionRefusesHTTPLoopbackAndPrivateHosts() throws {
        let refused: [HomeserverEndpoint] = [
            .testing(scheme: .http, host: "homeserver.pubky.app"),
            .testing(host: "localhost", port: 6286),
            .testing(host: "10.0.0.1", hostKind: .ipv4),
            .testing(host: "127.0.0.1", hostKind: .ipv4),
            .testing(host: "hs.local"),
            .testing(host: "8.8.8.8", hostKind: .dns),
        ]
        for endpoint in refused {
            let storage = ResolvedStorage.testing(endpoint: endpoint)
            #expect(throws: BlobTransportError.invalidRequest(.schemeNotAllowed), "\(endpoint)") { try builder.put(upload(), cookie: cookie(), at: storage, ifNoneMatch: false) }
            #expect(throws: BlobTransportError.invalidRequest(.schemeNotAllowed)) { try builder.info(at: endpoint) }
        }
        let publicIPv4 = ResolvedStorage.testing(endpoint: .testing(host: "8.8.8.8", hostKind: .ipv4))
        #expect(try builder.put(upload(), cookie: cookie(), at: publicIPv4, ifNoneMatch: false).url?.host() == "8.8.8.8")
    }

    @Test func theLoopbackPolicyAllowsItsLocalhostAndNothingElse() throws {
        let loopback = StorageRequestBuilder(policy: .loopbackForTesting(scheme: .http, port: 6286))
        let local = ResolvedStorage.testing(endpoint: .testing(scheme: .http, host: "localhost", port: 6286))
        let request = try loopback.put(upload(), cookie: cookie(), at: local, ifNoneMatch: false)
        #expect(request.url?.absoluteString == "http://localhost:6286/storage/\(owner)/pub/pubky.app/blobs/\(blobID)")

        for endpoint: HomeserverEndpoint in [
            .testing(scheme: .http, host: "localhost", port: 6287),
            .testing(scheme: .https, host: "localhost", port: 6286),
            .testing(scheme: .http, host: "127.0.0.1", hostKind: .ipv4, port: 6286),
            .testing(host: "homeserver.pubky.app"),
        ] {
            #expect(throws: BlobTransportError.invalidRequest(.schemeNotAllowed), "\(endpoint)") {
                try loopback.put(upload(), cookie: cookie(), at: .testing(endpoint: endpoint), ifNoneMatch: false)
            }
        }
    }

    @Test func aURLMatchesOnlyItsOwnEndpoint() throws {
        let endpoint = HomeserverEndpoint.testing(host: "homeserver.pubky.app")
        #expect(StorageRequestBuilder.matches(try #require(URL(string: "https://homeserver.pubky.app/x")), endpoint))
        #expect(!StorageRequestBuilder.matches(try #require(URL(string: "https://evil.example.org/x")), endpoint))
        #expect(!StorageRequestBuilder.matches(try #require(URL(string: "http://homeserver.pubky.app/x")), endpoint))
        #expect(!StorageRequestBuilder.matches(try #require(URL(string: "https://homeserver.pubky.app:8443/x")), endpoint))
        #expect(!StorageRequestBuilder.matches(try #require(URL(string: "https://homeserver.pubky.app.evil.org/x")), endpoint))
    }
}

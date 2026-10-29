import Foundation
import os
import Security
import Testing
@testable import PubkyApp

/// Drives `SharedPubkyKeychain` through a fake `SecItemCopyMatching`: no real keychain, no Ring needed.
struct SharedPubkyKeychainTests {
    /// The parts of a keychain query the reader must get right.
    struct RecordedQuery: Equatable, Sendable {
        var itemClass: String?
        var service: String?
        var accessGroup: String?
        var synchronizable: Bool?
        var account: String?
        var returnsData: Bool?
        var returnsAttributes: Bool?
        var matchLimit: String?
    }

    /// What the fake keychain hands back on `errSecSuccess`.
    enum Answer: Sendable {
        case nothing
        /// One attribute dictionary per item; `nil` is an item without an account.
        case accounts([String?])
        case data(Data)
        /// Something the reader does not expect for the query.
        case string(String)
    }

    final class FakeKeychain: Sendable {
        private let log = OSAllocatedUnfairLock<[RecordedQuery]>(initialState: [])
        let status: OSStatus
        let answer: Answer

        init(status: OSStatus = errSecSuccess, answer: Answer = .nothing) {
            self.status = status
            self.answer = answer
        }

        var queries: [RecordedQuery] { log.withLock { $0 } }

        var reader: SharedPubkyKeychain {
            SharedPubkyKeychain { [self] cfQuery, result in
                let query = (cfQuery as NSDictionary) as? [String: Any] ?? [:]
                let recorded = RecordedQuery(
                    itemClass: query[kSecClass as String] as? String,
                    service: query[kSecAttrService as String] as? String,
                    accessGroup: query[kSecAttrAccessGroup as String] as? String,
                    synchronizable: query[kSecAttrSynchronizable as String] as? Bool,
                    account: query[kSecAttrAccount as String] as? String,
                    returnsData: query[kSecReturnData as String] as? Bool,
                    returnsAttributes: query[kSecReturnAttributes as String] as? Bool,
                    matchLimit: query[kSecMatchLimit as String] as? String
                )
                log.withLock { $0.append(recorded) }
                guard status == errSecSuccess else { return status }
                switch answer {
                case .nothing:
                    break
                case .accounts(let accounts):
                    let items: [[String: Any]] = accounts.map { account in
                        var item: [String: Any] = [kSecAttrService as String: SharedPubkyKeychain.service]
                        item[kSecAttrAccount as String] = account
                        return item
                    }
                    result?.pointee = items as CFArray
                case .data(let data):
                    result?.pointee = data as CFData
                case .string(let string):
                    result?.pointee = string as CFString
                }
                return status
            }
        }
    }

    static let pubkyA = SDKFixtures.pubky
    static let pubkyB = String(repeating: "y", count: 52)
    static let secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private func expectRingQuery(_ query: RecordedQuery?) {
        #expect(query?.itemClass == kSecClassGenericPassword as String)
        #expect(query?.service == "pubky.shared.v1")
        #expect(query?.accessGroup == "KYH47R284B.pubky.shared")
        #expect(query?.synchronizable == false)
    }

    // MARK: Listing

    @Test func listingReadsAccountNamesOnlyFromRingsGroup() {
        let keychain = FakeKeychain(answer: .accounts([]))
        _ = keychain.reader.listRingPubkys()

        #expect(keychain.queries.count == 1)
        let query = keychain.queries.first
        expectRingQuery(query)
        #expect(query?.account == nil, "every account in the service")
        #expect(query?.returnsAttributes == true)
        #expect(query?.returnsData == nil, "a listing never asks for a secret")
        #expect(query?.matchLimit == kSecMatchLimitAll as String)
    }

    @Test func listingKeepsOnlyValidRingAccountsDedupedAndSorted() {
        let keychain = FakeKeychain(answer: .accounts([
            "app.pubkyring:\(Self.pubkyB)",
            "app.pubkyring:\(Self.pubkyA)",
            "app.pubkyring:\(Self.pubkyA)",
            "to.bitkit:\(SDKFixtures.productionHomeserver)",
            "app.pubkyring:pubky\(SDKFixtures.productionHomeserver)",
            "app.pubkyring:\(SDKFixtures.productionHomeserver.uppercased())",
            "app.pubkyring:\(SDKFixtures.productionHomeserver.dropLast())",
            "app.pubkyring:",
            "app.pubkyring",
            SDKFixtures.productionHomeserver,
            nil,
        ]))

        #expect(keychain.reader.listRingPubkys() == .pubkys([Self.pubkyA, Self.pubkyB].sorted()))
    }

    @Test func listingOfAnUnexpectedResultIsEmpty() {
        #expect(FakeKeychain(answer: .string("nope")).reader.listRingPubkys() == .pubkys([]))
        #expect(FakeKeychain(answer: .nothing).reader.listRingPubkys() == .pubkys([]))
    }

    static let listingStatusCases: [(OSStatus, SharedPubkyListing)] = [
        (errSecItemNotFound, .pubkys([])),
        (errSecInteractionNotAllowed, .locked),
        (errSecMissingEntitlement, .unavailable(status: errSecMissingEntitlement)),
        (errSecAuthFailed, .unavailable(status: errSecAuthFailed)),
    ]

    @Test(arguments: SharedPubkyKeychainTests.listingStatusCases)
    func listingStatusMapping(status: OSStatus, expected: SharedPubkyListing) {
        #expect(FakeKeychain(status: status).reader.listRingPubkys() == expected)
    }

    // MARK: Secret read

    @Test func secretReadAsksForOneRingAccountsData() {
        let keychain = FakeKeychain(answer: .data(Data(Self.secret.utf8)))
        _ = keychain.reader.secretKey(for: Self.pubkyA)

        #expect(keychain.queries.count == 1)
        let query = keychain.queries.first
        expectRingQuery(query)
        #expect(query?.account == "app.pubkyring:8pinxxgqs41n4aididenw5apqp1urfmzdztr8jt4abrkdn435ewo")
        #expect(query?.returnsData == true)
        #expect(query?.returnsAttributes == nil)
        #expect(query?.matchLimit == kSecMatchLimitOne as String)
    }

    @Test func wellFormedSecretIsFound() {
        let read = FakeKeychain(answer: .data(Data(Self.secret.utf8))).reader.secretKey(for: Self.pubkyA)
        guard case .found(let key) = read else {
            Issue.record("expected .found, got \(read)")
            return
        }
        #expect(key.hex == Self.secret)
    }

    static let malformedRecords: [Data] = [
        Data(secret.uppercased().utf8),
        Data(("A" + secret.dropFirst()).utf8),
        Data(secret.dropLast().utf8),
        Data((secret + "0").utf8),
        Data(("g" + secret.dropFirst()).utf8),
        Data((" " + secret.dropFirst()).utf8),
        Data((secret.dropLast() + "\n").utf8),
        // Fullwidth "０": a hex digit to `Character.isHexDigit`, but not ASCII.
        Data(("\u{FF10}" + secret.dropFirst()).utf8),
        Data([0xFF] + Array(secret.utf8.dropFirst())),
        Data(),
    ]

    @Test(arguments: SharedPubkyKeychainTests.malformedRecords)
    func malformedSecretIsRejected(record: Data) {
        let read = FakeKeychain(answer: .data(record)).reader.secretKey(for: Self.pubkyA)
        guard case .malformed = read else {
            Issue.record("expected .malformed, got \(read)")
            return
        }
    }

    @Test func secretOfAnUnexpectedTypeIsMalformed() {
        let notData = FakeKeychain(answer: .string(Self.secret)).reader.secretKey(for: Self.pubkyA)
        let nothing = FakeKeychain(answer: .nothing).reader.secretKey(for: Self.pubkyA)
        guard case .malformed = notData, case .malformed = nothing else {
            Issue.record("expected .malformed, got \(notData) and \(nothing)")
            return
        }
    }

    @Test func secretStatusMapping() {
        func read(_ status: OSStatus) -> SharedSecretKeyRead {
            FakeKeychain(status: status).reader.secretKey(for: Self.pubkyA)
        }
        guard case .missing = read(errSecItemNotFound) else { Issue.record("not found is .missing"); return }
        guard case .locked = read(errSecInteractionNotAllowed) else { Issue.record("locked is .locked"); return }
        guard case .unavailable(errSecMissingEntitlement) = read(errSecMissingEntitlement) else {
            Issue.record("a missing entitlement is .unavailable")
            return
        }
        guard case .unavailable(errSecAuthFailed) = read(errSecAuthFailed) else {
            Issue.record("any other status is .unavailable")
            return
        }
    }

    @Test(arguments: ["pubky\(SDKFixtures.pubky)", SDKFixtures.pubky.uppercased(), "", "app.pubkyring:\(SDKFixtures.pubky)"])
    func secretOfAnInvalidPubkyIsMissingWithoutAQuery(pubky: String) {
        let keychain = FakeKeychain(answer: .data(Data(Self.secret.utf8)))
        guard case .missing = keychain.reader.secretKey(for: pubky) else {
            Issue.record("expected .missing")
            return
        }
        #expect(keychain.queries.isEmpty)
    }

    // MARK: Redaction

    @Test func secretKeyNeverPrints() throws {
        let key = try #require(SharedSecretKey(validating: Self.secret))
        var dumped = ""
        dump(key, to: &dumped)
        var dumpedRead = ""
        dump(SharedSecretKeyRead.found(key), to: &dumpedRead)

        let renderings = [
            String(describing: key),
            String(reflecting: key),
            "\(key)",
            dumped,
            String(describing: SharedSecretKeyRead.found(key)),
            String(reflecting: SharedSecretKeyRead.found(key)),
            dumpedRead,
        ]
        for rendering in renderings {
            #expect(!rendering.contains(Self.secret))
            #expect(!rendering.contains(Self.secret.prefix(8)))
        }
        #expect(Mirror(reflecting: key).children.isEmpty)
    }
}

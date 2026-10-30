import Foundation
import Testing

/// The app ships a privacy manifest that says what the code does: App Store Connect rejects a binary that
/// uses `UserDefaults` without a declared reason, and the labels there come from the same answers.
struct PrivacyManifestTests {
    private func manifest() throws -> [String: Any] {
        let app = try #require(Bundle(identifier: "app.pubky.mobile"), "the tests run hosted in the app")
        let url = try #require(app.url(forResource: "PrivacyInfo", withExtension: "xcprivacy"), "the manifest is a bundle resource")
        let data = try Data(contentsOf: url)
        return try #require(try PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any])
    }

    private func reasons(for category: String, in manifest: [String: Any]) -> [String] {
        let apis = manifest["NSPrivacyAccessedAPITypes"] as? [[String: Any]] ?? []
        return apis.filter { $0["NSPrivacyAccessedAPIType"] as? String == category }
            .flatMap { $0["NSPrivacyAccessedAPITypeReasons"] as? [String] ?? [] }
    }

    @Test func theAppDoesNotTrack() throws {
        let manifest = try manifest()
        #expect(manifest["NSPrivacyTracking"] as? Bool == false)
        #expect((manifest["NSPrivacyTrackingDomains"] as? [String])?.isEmpty == true)
    }

    @Test func userDefaultsHasItsRequiredReason() throws {
        // Preferences, recent searches and the notifications mark: the app's own data (CA92.1).
        #expect(try reasons(for: "NSPrivacyAccessedAPICategoryUserDefaults", in: manifest()) == ["CA92.1"])
    }

    @Test func declaredCategoriesAreOnlyTheOnesTheShippedBinaryReferences() throws {
        let declared = Set((try manifest()["NSPrivacyAccessedAPITypes"] as? [[String: Any]] ?? []).compactMap { $0["NSPrivacyAccessedAPIType"] as? String })
        #expect(declared == ["NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPICategoryFileTimestamp"])
    }

    @Test func everyCollectedTypeIsForAppFunctionalityOrOptInAnalyticsAndNeverForTracking() throws {
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        let types = Set(collected.compactMap { $0["NSPrivacyCollectedDataType"] as? String })
        // Pubky Pulse, only after the user accepts its prompt (PulseConsentModel.swift).
        let analytics: Set<String> = [
            "NSPrivacyCollectedDataTypeDeviceID",
            "NSPrivacyCollectedDataTypeProductInteraction",
            "NSPrivacyCollectedDataTypePerformanceData",
        ]
        #expect(types == Set<String>([
            "NSPrivacyCollectedDataTypeUserID",
            "NSPrivacyCollectedDataTypeName",
            "NSPrivacyCollectedDataTypeOtherUserContent",
            "NSPrivacyCollectedDataTypePhotosorVideos",
            "NSPrivacyCollectedDataTypeSearchHistory",
            "NSPrivacyCollectedDataTypeBrowsingHistory",
            "NSPrivacyCollectedDataTypeCustomerSupport",
            "NSPrivacyCollectedDataTypePhoneNumber",
            "NSPrivacyCollectedDataTypeCrashData",
            "NSPrivacyCollectedDataTypeOtherDiagnosticData",
        ]).union(analytics))
        for entry in collected {
            let type = entry["NSPrivacyCollectedDataType"] as? String ?? ""
            let purpose = analytics.contains(type) ? "NSPrivacyCollectedDataTypePurposeAnalytics" : "NSPrivacyCollectedDataTypePurposeAppFunctionality"
            #expect(entry["NSPrivacyCollectedDataTypeTracking"] as? Bool == false)
            #expect(entry["NSPrivacyCollectedDataTypePurposes"] as? [String] == [purpose])
            if analytics.contains(type) {
                // Pulse gets no user ID, only its own anonymous ID.
                #expect(entry["NSPrivacyCollectedDataTypeLinked"] as? Bool == false)
            }
        }
    }

    @Test func crashReportsAreNotLinkedToTheUser() throws {
        // Sentry gets no user ID, only its own random install ID (CrashReporting.swift).
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        for type in ["NSPrivacyCollectedDataTypeCrashData", "NSPrivacyCollectedDataTypeOtherDiagnosticData"] {
            let entry = try #require(collected.first { $0["NSPrivacyCollectedDataType"] as? String == type })
            #expect(entry["NSPrivacyCollectedDataTypeLinked"] as? Bool == false)
        }
    }

    @Test func attachedPhotosAreLinkedToTheUser() throws {
        // A post's photos go to the user's homeserver, under their key.
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        let photos = try #require(collected.first { $0["NSPrivacyCollectedDataType"] as? String == "NSPrivacyCollectedDataTypePhotosorVideos" })
        #expect(photos["NSPrivacyCollectedDataTypeLinked"] as? Bool == true)
    }

    @Test func theProfileNameIsLinkedToTheUser() throws {
        // Edit profile writes the name to the user's profile.json, under their key.
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        let name = try #require(collected.first { $0["NSPrivacyCollectedDataType"] as? String == "NSPrivacyCollectedDataTypeName" })
        #expect(name["NSPrivacyCollectedDataTypeLinked"] as? Bool == true)
    }

    @Test func thePhoneNumberIsLinkedToTheUser() throws {
        // Homegate stores a hash of the number with the verified session, and that session's invite code signs up the pubky.
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        let phone = try #require(collected.first { $0["NSPrivacyCollectedDataType"] as? String == "NSPrivacyCollectedDataTypePhoneNumber" })
        #expect(phone["NSPrivacyCollectedDataTypeLinked"] as? Bool == true)
    }

    @Test func supportRequestsAreLinkedToTheUser() throws {
        // A report or feedback carries the user's key and name, and the support desk files it under them.
        let collected = try #require(try manifest()["NSPrivacyCollectedDataTypes"] as? [[String: Any]])
        let support = try #require(collected.first { $0["NSPrivacyCollectedDataType"] as? String == "NSPrivacyCollectedDataTypeCustomerSupport" })
        #expect(support["NSPrivacyCollectedDataTypeLinked"] as? Bool == true)
    }
}

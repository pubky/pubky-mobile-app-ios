#if DEBUG
import CoreGraphics
import CryptoKit
import Foundation
import ImageIO
import PubkyAppSpecsKit
import SwiftUI
import UniformTypeIdentifiers

/// Debug builds only: proves an authenticated URLSession PUT to the signed-in user's own homeserver (upload plan §8.5,
/// assumption U1). Runs only when the owner taps "Test upload" in Settings ▸ Account, never on its own.
///
/// For the signed-in account it resolves the homeserver the way uploads will, PUTs a small freshly generated JPEG blob
/// through the real transport (anchored TLS, `/storage` route, session cookie), reads it back through the FFI, deletes
/// it and checks it is gone. No file record and no post are written, so nothing shows on Nexus; the PUT and the
/// DELETE do appear on the homeserver's public `/events` feed. Each step reports what it saw: routes, statuses, byte
/// counts and timings, never the cookie or the session secret.
///
/// This resolves without the S4 resolver (no caching, no homeserver binding): it is the minimum needed to reach the
/// endpoint once.
struct UploadCanary: Sendable {
    let sdk: any PubkySDKClient
    let store: any SessionStore
    let pubky: String
    let transport: any BlobTransport
    let policy: TransportSecurityPolicy
    /// The bytes to upload; a fresh random JPEG unless a test fixes them.
    let image: @Sendable () -> Data?

    init(sdk: any PubkySDKClient, store: any SessionStore, pubky: String, transport: any BlobTransport, policy: TransportSecurityPolicy, image: @escaping @Sendable () -> Data? = { UploadCanary.testJPEG() }) {
        self.sdk = sdk
        self.store = store
        self.pubky = pubky
        self.transport = transport
        self.policy = policy
        self.image = image
    }

    struct Step: Identifiable, Equatable, Sendable {
        enum Status: String, Equatable, Sendable {
            /// `warning`: it worked, but not as a healthy run shows (a PUT answered 200/204 instead of 201).
            case running, passed, warning, failed, skipped
        }

        let id: Int
        let title: String
        var status: Status
        var detail: String
        var duration: Duration?
    }

    typealias Reporter = @MainActor @Sendable (Step) -> Void

    private struct StepFailure: Error {
        let detail: String
    }

    /// What a step saw: whether it is what a healthy run shows, a one-line detail, and the value later steps need. A
    /// failure that blocks the rest carries no value; one the run can go on from (a HEAD, a PUT that may have landed)
    /// carries one.
    private struct Outcome<Value> {
        var value: Value?
        var passed: Bool
        var detail: String
        var warning = false

        static func pass(_ value: Value, _ detail: String) -> Outcome { Outcome(value: value, passed: true, detail: detail) }
        static func warn(_ value: Value, _ detail: String) -> Outcome { Outcome(value: value, passed: true, detail: detail, warning: true) }
        static func fail(_ detail: String, value: Value? = nil) -> Outcome { Outcome(value: value, passed: false, detail: detail) }
    }

    private static let titles = [
        "Session cookie",
        "Homeserver key",
        "HTTPS endpoint",
        "/info and route",
        "Test image blob",
        "HEAD before PUT",
        "PUT blob",
        "HEAD after PUT",
        "Read back (FFI get)",
        "DELETE blob (FFI)",
        "HEAD after DELETE",
    ]

    /// Runs every step in order. After a failure the steps that depend on it are reported as skipped; once the PUT may
    /// have stored something (it succeeded, or failed in transit), the read-back and the DELETE still run.
    func run(report: @escaping Reporter) async {
        guard let session = await step(1, report, { await readSession() }) else { return await skip(from: 2, report) }
        guard let homeserver = await step(2, report, { await resolveHomeserver() }) else { return await skip(from: 3, report) }
        guard let endpoint = await step(3, report, { await resolveEndpoint(homeserver) }) else { return await skip(from: 4, report) }
        guard let storage = await step(4, report, { await probe(endpoint) }) else { return await skip(from: 5, report) }
        guard let prepared = await step(5, report, { makeBlob() }) else { return await skip(from: 6, report) }
        defer { try? FileManager.default.removeItem(at: prepared.upload.fileURL) }
        // The sheet was closed: stop before anything is stored.
        guard !Task.isCancelled else { return await skip(from: 6, report) }

        _ = await step(6, report, { await head(prepared.upload, storage, expecting: .absent) })
        let stored = await step(7, report, { await put(prepared.upload, cookie: session.cookie, storage) }) ?? false
        // Refused before sending: nothing was stored, so there is nothing to check or delete.
        guard stored else { return await skip(from: 8, report) }
        _ = await step(8, report, { await head(prepared.upload, storage, expecting: .matching) })
        _ = await step(9, report, { await readBack(prepared) })
        guard await step(10, report, { await delete(prepared, secret: session.secret) }) != nil else { return await skip(from: 11, report) }
        _ = await step(11, report, { await head(prepared.upload, storage, expecting: .absent) })
    }

    // MARK: Steps

    private struct SessionKeys {
        let cookie: SessionCookie
        /// Kept in this run's local scope only, for the FFI DELETE.
        let secret: String
    }

    private func readSession() async -> Outcome<SessionKeys> {
        guard case .supported(let stored)? = try? store.read(), stored.pubky == pubky else {
            return .fail("No session for \(Self.short(pubky)) in the Keychain")
        }
        do {
            let cookie = try SessionCookie(sessionSecret: stored.sessionSecret, expectedOwner: pubky)
            return .pass(SessionKeys(cookie: cookie, secret: stored.sessionSecret), "Well-formed for \(Self.short(pubky)); the value is never shown")
        } catch {
            return .fail("Refused before sending: \(Self.describe(error))")
        }
    }

    private func resolveHomeserver() async -> Outcome<String> {
        switch SDKResponseDecoder.homeserver(from: await sdk.getHomeserver(pubky: pubky)) {
        case .success(let key):
            let known = key == Self.productionHomeserver ? " (homeserver.pubky.app)" : ""
            return .pass(key, "\(Self.short(key))\(known)")
        case .failure(let failure):
            return .fail("getHomeserver: \(Self.describe(failure))")
        }
    }

    private func resolveEndpoint(_ homeserver: String) async -> Outcome<HomeserverEndpoint> {
        let records: [HTTPSRecord]
        switch SDKResponseDecoder.httpsRecords(from: await sdk.resolveHttps(publicKey: homeserver)) {
        case .success(let value): records = value
        case .failure(let failure): return .fail("resolveHttps: \(Self.describe(failure))")
        }
        let listed = records.map { "\($0.priority) \($0.target.isEmpty ? "(direct)" : $0.target)\($0.port.map { ":\($0)" } ?? "")" }.joined(separator: ", ")
        // The homeserver's own records are the ones just read; only an alias needs another lookup.
        let result = await HTTPSRecordSelector.resolve(homeserver: homeserver, policy: policy) { key in
            key == homeserver ? .success(records) : SDKResponseDecoder.httpsRecords(from: await sdk.resolveHttps(publicKey: key))
        }
        switch result {
        case .success(let endpoint):
            return .pass(endpoint, "\(Self.origin(endpoint)) (\(endpoint.hostKind)); records: \(listed)")
        case .failure(let failure):
            return .fail("\(failure); records: \(listed)")
        }
    }

    /// The first TLS connection of the run, so a trust rejection (U7) shows here first. A failed `/info` is a failure:
    /// uploads would fall back to the legacy route, which this step names, and the run goes on with it.
    private func probe(_ endpoint: HomeserverEndpoint) async -> Outcome<ResolvedStorage> {
        let info = await transport.info(at: endpoint)
        let storage = ResolvedStorage(endpoint: endpoint, features: info.features ?? [])
        let route = "route used: \(storage.route); If-None-Match: \(storage.supportsConditionalWrites ? "yes" : "no")"
        guard let features = info.features else {
            return .fail("/info failed (\(Self.describe(info))), so the legacy route; \(route)", value: storage)
        }
        let listed = features.isEmpty ? "none" : features.sorted().joined(separator: ", ")
        return .pass(storage, "\(Self.describe(info)); features: \(listed); \(route)")
    }

    private struct PreparedBlob {
        let upload: BlobUpload
        let url: String
        let bytes: Data
    }

    private func makeBlob() -> Outcome<PreparedBlob> {
        guard let jpeg = image() else { return .fail("Could not render the test image") }
        let blob: SpecsBlob
        do {
            blob = try createBlob(author: pubky, data: jpeg)
        } catch {
            return .fail("createBlob: \(error)")
        }
        let file = FileManager.default.temporaryDirectory.appending(path: "upload-canary-\(UUID().uuidString).jpg")
        do {
            try jpeg.write(to: file)
        } catch {
            return .fail("Could not write the test file")
        }
        let upload = BlobUpload(owner: pubky, blobID: blob.id, contentHash: blob.contentHash, fileURL: file, byteCount: Int64(jpeg.count), contentType: "image/jpeg")
        return .pass(PreparedBlob(upload: upload, url: blob.url, bytes: jpeg), "\(jpeg.count) bytes JPEG, blob \(blob.id), SHA-256 \(Self.sha256(jpeg))")
    }

    private func head(_ upload: BlobUpload, _ storage: ResolvedStorage, expecting expected: BlobPresence) async -> Outcome<BlobPresence> {
        let response = await transport.head(upload, at: storage)
        let presence = BlobPresence(response, contentHash: upload.contentHash)
        let etag = response.etag.map { $0 == "\"\(upload.contentHash)\"" ? ", ETag matches" : ", ETag \($0)" } ?? ""
        let detail = "\(Self.describe(response))\(etag) via \(storage.route) (expected \(Self.describe(expected)))"
        return presence == expected ? .pass(presence, detail) : .fail(detail, value: presence)
    }

    /// `true` when the blob may be stored: a success, or a failure after which it might have landed anyway.
    private func put(_ upload: BlobUpload, cookie: SessionCookie, _ storage: ResolvedStorage) async -> Outcome<Bool> {
        let started = ContinuousClock.now
        do {
            let outcome = try await transport.put(upload, cookie: cookie, at: storage, ifNoneMatch: storage.supportsConditionalWrites, progress: nil)
            let seconds = Self.seconds(ContinuousClock.now - started)
            let rate = seconds > 0 ? String(format: ", %.0f KB/s", Double(upload.byteCount) / 1024 / seconds) : ""
            let route = "via \(storage.route) to \(Self.origin(storage.endpoint)), \(upload.byteCount) bytes\(rate)"
            switch outcome {
            case .created: return .pass(true, "HTTP 201 Created \(route)")
            case .accepted(let status): return .warn(true, "HTTP \(status): stored, but 201 was expected for a new blob, \(route)")
            case .alreadyPresent: return .pass(true, "HTTP 412 (already present) \(route)")
            }
        } catch {
            switch error {
            case .invalidRequest:
                return .fail(Self.describe(error), value: false)
            case .http, .redirect, .transport, .cancelled:
                // An error response can still follow a stored blob (a proxy 5xx, say): check and clean up anyway.
                return .fail("\(Self.describe(error)); it may have been stored, so the checks and the DELETE still run", value: true)
            }
        }
    }

    private func readBack(_ prepared: PreparedBlob) async -> Outcome<Bool> {
        let payload: String
        switch SDKResponseDecoder.payload(from: await sdk.getPublic(url: prepared.url)) {
        case .success(let text): payload = text
        case .failure(let failure): return .fail("get: \(Self.describe(failure))", value: false)
        }
        // The FFI returns valid UTF-8 as text and anything else as `base64:<standard base64>`.
        let decoded: Data? = payload.hasPrefix("base64:") ? Data(base64Encoded: String(payload.dropFirst(7))) : Data(payload.utf8)
        guard let bytes = decoded else { return .fail("get: undecodable base64 payload", value: false) }
        guard bytes == prepared.bytes else {
            return .fail("Bytes differ: got \(bytes.count), SHA-256 \(Self.sha256(bytes)); sent \(prepared.bytes.count)", value: false)
        }
        return .pass(true, "\(bytes.count) bytes, SHA-256 \(Self.sha256(bytes)): identical")
    }

    private func delete(_ prepared: PreparedBlob, secret: String) async -> Outcome<Bool> {
        switch SDKResponseDecoder.acknowledgement(from: await sdk.deleteWithSession(url: prepared.url, sessionSecret: secret)) {
        case .success: return .pass(true, "deleteWithSession accepted")
        case .failure(let failure): return .fail("deleteWithSession: \(Self.describe(failure))")
        }
    }

    // MARK: Running

    private func step<Value>(_ id: Int, _ report: Reporter, _ body: () async -> Outcome<Value>) async -> Value? {
        let title = Self.titles[id - 1]
        await report(Step(id: id, title: title, status: .running, detail: "", duration: nil))
        let started = ContinuousClock.now
        let outcome = await body()
        await report(Step(id: id, title: title, status: outcome.passed ? (outcome.warning ? .warning : .passed) : .failed, detail: outcome.detail, duration: ContinuousClock.now - started))
        return outcome.value
    }

    private func skip(from first: Int, _ report: Reporter) async {
        await skip(ids: Array(first...Self.titles.count), report)
    }

    private func skip(ids: [Int], _ report: Reporter) async {
        for id in ids {
            await report(Step(id: id, title: Self.titles[id - 1], status: .skipped, detail: "", duration: nil))
        }
    }

    // MARK: Formatting (never secrets)

    private static let productionHomeserver = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"

    private static func short(_ key: String) -> String { "\(key.prefix(6))…\(key.suffix(4))" }

    private static func origin(_ endpoint: HomeserverEndpoint) -> String {
        "\(endpoint.scheme.rawValue)://\(endpoint.host)\(endpoint.port.map { ":\($0)" } ?? "")"
    }

    private static func seconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    private static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).prefix(8).map { String(format: "%02x", $0) }.joined() + "…"
    }

    private static func describe(_ presence: BlobPresence) -> String {
        switch presence {
        case .matching: return "200 with this blob's ETag"
        case .absent: return "404"
        case .differs: return "200 with another ETag"
        case .unknown: return "another status or no answer"
        }
    }

    /// The real answer of a HEAD or `/info`: the status, the URL error, or the refusal.
    private static func describe(_ response: ProbeResponse) -> String {
        if let reason = response.refused { return "refused before sending (\(reason))" }
        let status = response.status.map { "HTTP \($0)" }
        let error = response.errorCode.map { describe($0) }
        return [status, error].compactMap { $0 }.joined(separator: ", ").nonEmpty ?? "no answer"
    }

    /// A URL error code with its name for the ones a run is likely to meet.
    private static func describe(_ code: URLError.Code) -> String {
        let names: [URLError.Code: String] = [
            .serverCertificateUntrusted: "untrusted certificate",
            .serverCertificateHasUnknownRoot: "unknown root",
            .secureConnectionFailed: "TLS failed",
            .timedOut: "timed out",
            .cannotFindHost: "cannot find host",
            .cannotConnectToHost: "cannot connect",
            .networkConnectionLost: "connection lost",
            .notConnectedToInternet: "offline",
            .cancelled: "cancelled",
        ]
        return "URLError \(code.rawValue)" + (names[code].map { " (\($0))" } ?? "")
    }

    private static func describe(_ failure: SDKFailure) -> String {
        switch failure {
        case .sdk(let message): return message
        case .malformedResponse: return "malformed response"
        case .malformedPayload(let what): return "malformed \(what)"
        }
    }

    /// The transport's errors carry no secret: fixed reasons, statuses, URL error codes and at most 256 bytes of the
    /// server's own error text, of which 120 are shown.
    private static func describe(_ error: BlobTransportError) -> String {
        switch error {
        case .invalidRequest(let reason): return "refused before sending (\(reason))"
        case .http(let status, let contentType, let body, let retryAfter):
            let wait = retryAfter.map { ", Retry-After \($0)" } ?? ""
            return "HTTP \(status) (\(contentType ?? "no Content-Type")\(wait)): \(body.prefix(120))"
        case .redirect(let status): return status < 200 ? "HTTP \(status) hand-off (resumable upload), refused" : "HTTP \(status) redirect, refused"
        case .transport(let code): return describe(code)
        case .cancelled: return "cancelled"
        }
    }

    /// A 96×96 JPEG of random 8-pixel squares, different on every run, drawn with CoreGraphics and encoded with ImageIO
    /// (no UIKit, so it can run off the main actor).
    static func testJPEG(side: Int = 96) -> Data? {
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: side, height: side, bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        for x in stride(from: 0, to: side, by: 8) {
            for y in stride(from: 0, to: side, by: 8) {
                context.setFillColor(red: .random(in: 0...1), green: .random(in: 0...1), blue: .random(in: 0...1), alpha: 1)
                context.fill(CGRect(x: x, y: y, width: 8, height: 8))
            }
        }
        guard let image = context.makeImage() else { return nil }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data as CFMutableData, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(destination, image, [kCGImageDestinationLossyCompressionQuality as String: 0.9] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }
}

/// What the environment carries: cheap to make, so `MainView` can build one in every `init`. Each run makes its own
/// anchored upload session and invalidates it afterwards (a URLSession keeps its delegate until invalidated).
struct UploadCanarySource: Sendable {
    let writes: SocialWriteService

    func run(report: @escaping UploadCanary.Reporter) async {
        let policy = TransportSecurityPolicy.production
        let session = URLSession.homeserverUploads(policy: policy)
        defer { session.finishTasksAndInvalidate() }
        let canary = UploadCanary(
            sdk: writes.sdk,
            store: writes.store,
            pubky: writes.pubky,
            transport: URLSessionBlobTransport(session: session, builder: StorageRequestBuilder(policy: policy)),
            policy: policy
        )
        await canary.run(report: report)
    }
}

/// The canary's steps for the sheet.
@MainActor
@Observable
final class UploadCanaryModel {
    private(set) var steps: [UploadCanary.Step] = []
    private(set) var isRunning = false
    private let source: UploadCanarySource

    init(source: UploadCanarySource) {
        self.source = source
    }

    func run() async {
        guard !isRunning else { return }
        isRunning = true
        steps = []
        defer { isRunning = false }
        await source.run { [weak self] step in self?.apply(step) }
    }

    /// The result as plain text for a bug report or the release checklist. Redacted like the rows.
    var transcript: String {
        steps.map { step in
            let time = step.duration.map { " (\($0.formatted(.units(allowed: [.seconds, .milliseconds], width: .narrow))))" } ?? ""
            return "\(step.id). \(step.title): \(step.status.rawValue)\(time) \(step.detail)"
        }
        .joined(separator: "\n")
    }

    private func apply(_ step: UploadCanary.Step) {
        if let index = steps.firstIndex(where: { $0.id == step.id }) {
            steps[index] = step
        } else {
            steps.append(step)
        }
    }
}

/// Settings ▸ Account ▸ "Test upload" sheet.
struct UploadCanaryView: View {
    @State private var model: UploadCanaryModel
    /// Bumped by "Run"; the run is tied to the sheet, so closing it cancels a run in progress.
    @State private var runs = 0
    @Environment(\.dismiss) private var dismiss

    init(source: UploadCanarySource) {
        // One-time seed: the source is fixed for the sheet's lifetime.
        _model = State(initialValue: UploadCanaryModel(source: source))
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("Uploads a small generated image to your homeserver through the new upload transport, reads it back through the SDK, deletes it and checks it is gone. No post or file record is written. The upload and the delete are public and appear on your homeserver's event feed. Nothing here shows your session.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                Section("Steps") {
                    ForEach(model.steps) { step in
                        UploadCanaryStepRow(step: step)
                    }
                }
            }
            .navigationTitle("Test upload")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(model.isRunning ? "Running…" : "Run") { runs += 1 }
                        .disabled(model.isRunning)
                        .accessibilityIdentifier("uploadCanary.run")
                }
                ToolbarItem(placement: .bottomBar) {
                    Button("Copy results") { UIPasteboard.general.string = model.transcript }
                        .disabled(model.steps.isEmpty || model.isRunning)
                }
            }
            .task(id: runs) {
                guard runs > 0 else { return }
                await model.run()
            }
        }
    }
}

private struct UploadCanaryStepRow: View {
    let step: UploadCanary.Step

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Image(systemName: symbol)
                .foregroundStyle(color)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Text("\(step.id). \(step.title)").font(.subheadline.weight(.semibold))
                    Spacer()
                    if let duration = step.duration {
                        Text(duration.formatted(.units(allowed: [.seconds, .milliseconds], width: .narrow)))
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                }
                if !step.detail.isEmpty {
                    Text(step.detail)
                        .font(.caption.monospaced())
                        .foregroundStyle(.secondary)
                        .textSelection(.enabled)
                }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityValue(step.status.rawValue)
    }

    private var symbol: String {
        switch step.status {
        case .running: return "circle.dotted"
        case .passed: return "checkmark.circle.fill"
        case .warning: return "exclamationmark.triangle.fill"
        case .failed: return "xmark.octagon.fill"
        case .skipped: return "minus.circle"
        }
    }

    private var color: Color {
        switch step.status {
        case .running: return .secondary
        case .passed: return .green
        case .warning: return .orange
        case .failed: return .red
        case .skipped: return .secondary
        }
    }
}

/// The Settings ▸ Account entry point. Hidden when no canary is in the environment (UI-test fixtures, previews), so a
/// fixture never reaches production.
struct DeveloperUploadCanaryOption: View {
    @Environment(\.uploadCanary) private var canary
    @State private var isPresented = false

    var body: some View {
        if let canary {
            SettingsDivider()
            option(canary)
        }
    }

    private func option(_ canary: UploadCanarySource) -> some View {
        SettingsOption(
            title: "Developer: test upload",
            description: "Debug builds only. Uploads a small generated image to your homeserver with the new upload transport, reads it back and deletes it.",
            buttonTitle: "Test upload",
            icon: .iconPicture,
            action: { isPresented = true },
            accessibilityID: "settings.developer.uploadCanary"
        )
        .sheet(isPresented: $isPresented) {
            UploadCanaryView(source: canary)
        }
    }
}

extension EnvironmentValues {
    /// Debug builds only: the upload canary for the signed-in account, set by `MainView`.
    @Entry var uploadCanary: UploadCanarySource? = nil
}
private extension String {
    var nonEmpty: String? { isEmpty ? nil : self }
}
#endif

#if DEBUG
import SwiftUI
import UIKit

extension AccessibilityID {
    static let settingsNetworkDiagnostics = "settings.help.networkDiagnostics"
    static let networkDiagnosticsScreen = "screen.networkDiagnostics"
    static let networkDiagnosticsRun = "networkDiagnostics.run"
    static let networkDiagnosticsCopy = "networkDiagnostics.copy"
    static let networkDiagnosticsCopied = "networkDiagnostics.copied"
    static let networkDiagnosticsClose = "networkDiagnostics.close"
    /// One row of a section: `networkDiagnostics.<section>.<label>`, e.g. `networkDiagnostics.dht.Outcome`.
    static func networkDiagnosticsLine(_ section: String, _ label: String) -> String { "networkDiagnostics.\(section).\(label)" }
}

extension NetworkDiagnosticsContext {
    /// The live screen's context: the crate's calls, the held session's homeserver, the production default.
    @MainActor
    static func live(holder: SessionHolder, defaultHomeserver: String = AppConfiguration.production.homeserver, client: any NetworkDiagnosticsClient = LiveNetworkDiagnosticsClient()) -> NetworkDiagnosticsContext {
        NetworkDiagnosticsContext(
            client: client,
            defaultHomeserver: defaultHomeserver,
            boundHomeserver: { await holder.boundHomeserver() },
            environment: currentEnvironment
        )
    }

    /// App version and build, device and OS, for the copied text.
    @MainActor
    static var currentEnvironment: String {
        let info = Bundle.main.infoDictionary
        let version = "\(info?["CFBundleShortVersionString"] as? String ?? "0") (\(info?["CFBundleVersion"] as? String ?? "0"))"
        #if targetEnvironment(simulator)
        let device = "Simulator"
        #else
        let device = UIDevice.current.model
        #endif
        return "\(version) Debug, \(device), \(UIDevice.current.systemName) \(UIDevice.current.systemVersion)"
    }
}

extension EnvironmentValues {
    /// The Debug network diagnostics screen's dependencies; nil hides its entry in Settings ▸ Help.
    @Entry var networkDiagnostics: NetworkDiagnosticsContext?
}

/// Settings ▸ Help's entry to the screen, in Debug builds only.
struct NetworkDiagnosticsEntry: View {
    @Environment(\.networkDiagnostics) private var context
    @State private var presented = false

    var body: some View {
        if let context {
            SettingsDivider()
            SettingsOption(
                title: "Network diagnostics",
                description: "Debug builds only. Shows how the app reaches a homeserver: the route report and DHT-only and relay-only lookups. Runs only when you tap Run.",
                buttonTitle: "Network diagnostics",
                icon: .iconCircleQuestionMark,
                action: { presented = true },
                accessibilityID: AccessibilityID.settingsNetworkDiagnostics
            )
            .sheet(isPresented: $presented) {
                NetworkDiagnosticsScreen(context: context)
            }
        }
    }
}

/// The route report and the two discovery probes, run on a tap, shown as the crate returns them, and copyable as text.
struct NetworkDiagnosticsScreen: View {
    @State private var model: NetworkDiagnosticsModel
    @State private var copied = false
    @Environment(\.dismiss) private var dismiss

    init(context: NetworkDiagnosticsContext) {
        _model = State(initialValue: NetworkDiagnosticsModel(context: context))
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Button(model.isRunning ? "Run again (earlier results are ignored)" : "Run") {
                        copied = false
                        Task { await model.run() }
                    }
                    .accessibilityIdentifier(AccessibilityID.networkDiagnosticsRun)
                    Button("Copy as text") {
                        UIPasteboard.general.string = model.text
                        copied = true
                    }
                    .accessibilityIdentifier(AccessibilityID.networkDiagnosticsCopy)
                    if copied {
                        Text("Copied")
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier(AccessibilityID.networkDiagnosticsCopied)
                    }
                }
                lines("header", title: "Target", NetworkDiagnosticsText.headerLines(environment: model.environment, startedAt: model.startedAt, target: model.target))
                lines("report", title: NetworkDiagnosticsText.reportTitle, NetworkDiagnosticsText.reportLines(model.report))
                lines("dht", title: NetworkDiagnosticsText.dhtTitle, NetworkDiagnosticsText.probeLines(model.dht))
                lines("relays", title: NetworkDiagnosticsText.relaysTitle, NetworkDiagnosticsText.probeLines(model.relays))
                Section("Notes") {
                    ForEach(NetworkDiagnosticsText.notes, id: \.self) { note in
                        Text(note).font(.footnote).foregroundStyle(.secondary)
                    }
                }
            }
            .accessibilityIdentifier(AccessibilityID.networkDiagnosticsScreen)
            .navigationTitle("Network diagnostics")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                        .accessibilityIdentifier(AccessibilityID.networkDiagnosticsClose)
                }
            }
        }
        .onDisappear { model.abandon() }
    }

    private func lines(_ section: String, title: String, _ lines: [DiagnosticLine]) -> some View {
        Section(title) {
            ForEach(lines) { line in
                VStack(alignment: .leading, spacing: 2) {
                    Text(line.label).font(.caption).foregroundStyle(.secondary)
                    Text(line.value).font(.footnote.monospaced()).textSelection(.enabled)
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier(AccessibilityID.networkDiagnosticsLine(section, line.label))
            }
        }
    }
}
#endif

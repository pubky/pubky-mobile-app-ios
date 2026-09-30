import AVFoundation
import Foundation
import Observation

/// What actually plays: the seam between the playback rules and AVFoundation, so the rules are tested without
/// a player.
@MainActor
protocol PlaybackEngine: AnyObject {
    /// The item played to its end.
    var onEnd: (() -> Void)? { get set }
    /// Playing started or stopped for a reason of its own: the system's controls, an interruption.
    var onPlayingChange: ((Bool) -> Void)? { get set }
    func play()
    func pause()
    func rewind()
}

/// The audio session as the playback rules use it.
@MainActor
protocol AudioSessionControlling {
    func beginPlayback()
    func endPlayback()
}

/// `.playback` makes an explicit Play audible with the ring/silent switch off; it is held only while
/// something plays, so the rest of the time the app stays an ambient citizen that does not silence other apps.
struct SystemAudioSession: AudioSessionControlling {
    func beginPlayback() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default)
        try? session.setActive(true)
    }

    func endPlayback() {
        let session = AVAudioSession.sharedInstance()
        try? session.setActive(false, options: .notifyOthersOnDeactivation)
        try? session.setCategory(.soloAmbient, mode: .default)
    }
}

/// One thing plays at a time (starting one stops the one before), and the audio session is `.playback` from
/// the first play to the last stop.
@MainActor
final class PlaybackCoordinator {
    static let shared = PlaybackCoordinator(session: SystemAudioSession())

    private let session: any AudioSessionControlling
    private var current: (owner: ObjectIdentifier, stop: () -> Void)?

    init(session: any AudioSessionControlling) {
        self.session = session
    }

    var isPlaying: Bool { current != nil }

    func begin(_ owner: AnyObject, stop: @escaping () -> Void) {
        let id = ObjectIdentifier(owner)
        guard let previous = current else {
            current = (id, stop)
            session.beginPlayback()
            return
        }
        current = (id, stop)
        // The one before is told after the switch, so its own `end` finds it is no longer the current one.
        if previous.owner != id { previous.stop() }
    }

    func end(_ owner: AnyObject) {
        guard current?.owner == ObjectIdentifier(owner) else { return }
        current = nil
        session.endPlayback()
    }
}

/// The state of one piece of media in a card: no player exists until the user plays it (an AVPlayer starts
/// loading its asset the moment it is made, which is cellular data for every video that scrolls past), it
/// stops at its end, and it lets go of its player when it leaves the screen.
@MainActor
@Observable
final class MediaPlayback<Engine: PlaybackEngine> {
    /// `nil` until the first play, and again after `release()`.
    private(set) var engine: Engine?
    private(set) var isPlaying = false

    @ObservationIgnored private let makeEngine: () -> Engine
    @ObservationIgnored private let coordinator: PlaybackCoordinator

    init(coordinator: PlaybackCoordinator = .shared, makeEngine: @escaping () -> Engine) {
        self.coordinator = coordinator
        self.makeEngine = makeEngine
    }

    func play() {
        let engine = self.engine ?? makePlayer()
        coordinator.begin(self) { [weak self] in self?.pause() }
        engine.play()
        isPlaying = true
    }

    func pause() {
        engine?.pause()
        stopped()
    }

    func toggle() {
        if isPlaying { pause() } else { play() }
    }

    /// The card left the screen: stop, and let the player go.
    func release() {
        engine?.pause()
        engine?.onEnd = nil
        engine?.onPlayingChange = nil
        engine = nil
        stopped()
    }

    private func makePlayer() -> Engine {
        let engine = makeEngine()
        engine.onEnd = { [weak self] in self?.finished() }
        engine.onPlayingChange = { [weak self] playing in self?.engineChanged(isPlaying: playing) }
        self.engine = engine
        return engine
    }

    /// At the end of the item: back to its start, so the next Play plays it again.
    private func finished() {
        engine?.rewind()
        stopped()
    }

    private func engineChanged(isPlaying playing: Bool) {
        if playing, !isPlaying {
            isPlaying = true
            coordinator.begin(self) { [weak self] in self?.pause() }
        } else if !playing, isPlaying {
            stopped()
        }
    }

    private func stopped() {
        isPlaying = false
        coordinator.end(self)
    }
}

/// The real player: an `AVPlayer` made for one URL, reporting its end and its own play and pause.
@MainActor
final class AVPlayerEngine: PlaybackEngine {
    let player: AVPlayer
    var onEnd: (() -> Void)?
    var onPlayingChange: ((Bool) -> Void)?

    private var endObserver: NotificationObservers?
    private var statusObservation: NSKeyValueObservation?

    init(url: URL, center: NotificationCenter = .default) {
        player = AVPlayer(url: url)
        endObserver = NotificationObservers(center: center, [
            .init(AVPlayerItem.didPlayToEndTimeNotification, object: player.currentItem) { [weak self] in self?.onEnd?() },
        ])
        statusObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            let playing = player.timeControlStatus != .paused
            Task { @MainActor in self?.onPlayingChange?(playing) }
        }
    }

    func play() { player.play() }
    func pause() { player.pause() }
    func rewind() { player.seek(to: .zero) }
}

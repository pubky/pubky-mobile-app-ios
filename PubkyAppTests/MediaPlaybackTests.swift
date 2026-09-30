import AVFoundation
import Foundation
import Testing
@testable import PubkyApp

@MainActor
private final class FakeEngine: PlaybackEngine {
    var onEnd: (() -> Void)?
    var onPlayingChange: ((Bool) -> Void)?
    private(set) var plays = 0
    private(set) var pauses = 0
    private(set) var rewinds = 0

    func play() { plays += 1 }
    func pause() { pauses += 1 }
    func rewind() { rewinds += 1 }
}

@MainActor
private final class FakeSession: AudioSessionControlling {
    private(set) var begins = 0
    private(set) var ends = 0
    /// What the category is right now: `.playback` from a begin to its end.
    var isActive: Bool { begins > ends }

    func beginPlayback() { begins += 1 }
    func endPlayback() { ends += 1 }
}

/// The video player used to be made when a card appeared and never let go (review M10), and the audio row
/// stayed on "pause" after the item ended and played nothing with the silent switch on (review L10).
@MainActor
struct MediaPlaybackTests {
    private let session = FakeSession()
    private let coordinator: PlaybackCoordinator

    init() {
        coordinator = PlaybackCoordinator(session: session)
    }

    private func playback(made: Counter = Counter()) -> MediaPlayback<FakeEngine> {
        MediaPlayback(coordinator: coordinator) {
            made.count += 1
            return FakeEngine()
        }
    }

    // MARK: M10: no player until play

    @Test func noPlayerIsMadeUntilTheUserPlays() throws {
        let made = Counter()
        let media = playback(made: made)
        #expect(made.count == 0, "showing the card makes no player")
        #expect(media.engine == nil)
        #expect(media.isPlaying == false)
        #expect(session.begins == 0, "and does not touch the audio session")

        media.play()
        #expect(made.count == 1)
        let engine = try #require(media.engine)
        #expect(engine.plays == 1)
        #expect(media.isPlaying)

        media.pause()
        media.play()
        #expect(made.count == 1, "the same player plays again")
        #expect(engine.plays == 2)
    }

    @Test func leavingTheScreenStopsAndReleasesThePlayer() throws {
        let made = Counter()
        let media = playback(made: made)
        media.play()
        let engine = try #require(media.engine)
        media.release()
        #expect(engine.pauses == 1)
        #expect(media.engine == nil, "the player is let go")
        #expect(media.isPlaying == false)
        #expect(session.isActive == false)
        media.play()
        #expect(made.count == 2, "playing again makes a new one")
    }

    @Test func releasingWhatNeverPlayedMakesNothing() {
        let made = Counter()
        let media = playback(made: made)
        media.release()
        #expect(made.count == 0)
        #expect(session.begins == 0 && session.ends == 0)
    }

    // MARK: L10: the end of the item

    @Test func atTheEndTheRowGoesBackToPlayAndPlaysAgainFromTheStart() throws {
        let media = playback()
        media.toggle()
        let engine = try #require(media.engine)
        #expect(media.isPlaying)

        engine.onEnd?()
        #expect(media.isPlaying == false, "the button shows Play again, not Pause")
        #expect(engine.rewinds == 1, "rewound for the next play")
        #expect(session.isActive == false)

        media.toggle()
        #expect(media.isPlaying)
        #expect(engine.plays == 2, "the next tap plays, instead of pausing something that is over")
        #expect(engine.pauses == 0)
    }

    // MARK: L10: the audio session

    @Test func theSessionIsPlaybackOnlyWhileSomethingPlays() {
        let media = playback()
        #expect(session.isActive == false)
        media.play()
        #expect(session.isActive, "Play is audible with the silent switch on")
        media.pause()
        #expect(session.isActive == false, "and the session is let go when it stops")
        #expect(session.begins == 1 && session.ends == 1)
    }

    @Test func startingOneStopsTheOtherAndKeepsTheSession() throws {
        let first = playback()
        let second = playback()
        first.play()
        let firstEngine = try #require(first.engine)
        second.play()
        #expect(first.isPlaying == false, "only one thing plays at a time")
        #expect(firstEngine.pauses == 1)
        #expect(second.isPlaying)
        #expect(session.isActive, "the second is still playing")
        #expect(session.begins == 1 && session.ends == 0, "the switch did not bounce the session")

        second.pause()
        #expect(session.isActive == false)
    }

    @Test func aStoppedOneDoesNotEndTheSessionOfTheOneThatReplacedIt() {
        let first = playback()
        let second = playback()
        first.play()
        second.play()
        first.pause()
        #expect(session.isActive, "the second is playing")
        #expect(coordinator.isPlaying)
    }

    // MARK: The system's own controls

    @Test func whenThePlayerPausesOnItsOwnTheRowFollows() throws {
        let media = playback()
        media.play()
        let engine = try #require(media.engine)
        engine.onPlayingChange?(false)
        #expect(media.isPlaying == false, "an interruption or the video controls' pause")
        #expect(session.isActive == false)
        engine.onPlayingChange?(true)
        #expect(media.isPlaying, "and resuming from the controls plays")
        #expect(session.isActive)
    }
}

/// The glue to AVFoundation: a real `AVPlayerEngine` reports the end of its item.
@MainActor
struct AVPlayerEngineTests {
    @Test func reportsThePlayedToEndNotificationOfItsOwnItem() async throws {
        let center = NotificationCenter()
        let engine = AVPlayerEngine(url: URL(fileURLWithPath: "/nonexistent/clip.m4a"), center: center)
        let ended = Counter()
        engine.onEnd = { ended.count += 1 }

        // Another player's item ending is not ours.
        center.post(name: AVPlayerItem.didPlayToEndTimeNotification, object: AVPlayerItem(url: URL(fileURLWithPath: "/nonexistent/other.m4a")))
        center.post(name: AVPlayerItem.didPlayToEndTimeNotification, object: engine.player.currentItem)
        for _ in 0..<50 where ended.count == 0 { try await Task.sleep(for: .milliseconds(20)) }
        try await Task.sleep(for: .milliseconds(60))
        #expect(ended.count == 1)
    }
}

@MainActor
private final class Counter {
    var count = 0
}

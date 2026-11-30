import Foundation
import SwiftUI
import Testing
import UIKit
@testable import PubkyApp

/// `MainView` used to hand every card a new closure each time its body ran, which invalidated all of them.
/// Navigation now lives in a `Router`, and the environment value wraps it and compares by identity.
@MainActor
struct RouterTests {
    private let viewer = SDKFixtures.pubky
    private let other = NexusFixtures.author

    @Test func pushingTheScreenOnTopDoesNotStackADuplicate() {
        let router = Router(viewer: viewer)
        router.push(.tag(label: "bitcoin"))
        router.push(.tag(label: "bitcoin"))
        router.push(.tag(label: "pubky"))
        #expect(router.path == [.tag(label: "bitcoin"), .tag(label: "pubky")])
    }

    @Test func linksOpenTheirScreens() {
        let router = Router(viewer: viewer)
        router.open(.profile(pubky: other))
        router.open(.profile(pubky: viewer))
        router.open(.tag(label: "pubky"))
        router.open(.post(author: other, id: "0035Q4D3H1SF0"))
        router.open(.external(URL(string: "https://example.com")!))
        #expect(router.path == [.user(pubky: other), .profile, .tag(label: "pubky"), .post(author: other, id: "0035Q4D3H1SF0")], "the viewer's own pubky is the own-profile screen; a web link goes nowhere here")
    }

    @Test func theActiveTabFollowsTheScreenOnTop() {
        let router = Router(viewer: viewer)
        #expect(router.activeTab == .home)
        let expected: [(AppRoute, BottomBar.Tab?)] = [
            (.profile, .profile), (.settings(nil), .settings), (.editProfile, .settings), (.hot, .hot), (.search, .search),
            (.collections, .collections), (.bookmarks, .collections),
            (.comingSoon(title: "x"), nil), (.post(author: other, id: "1"), nil), (.user(pubky: other), nil), (.tag(label: "t"), nil),
        ]
        for (route, tab) in expected {
            router.path = [route]
            #expect(router.activeTab == tab, "\(route)")
        }
    }

    @Test func aBottomBarTapReplacesTheStackAndHomePopsToTheRoot() {
        let router = Router(viewer: viewer)
        router.push(.tag(label: "bitcoin"))
        router.select(.search)
        #expect(router.path == [.search])
        router.select(.search)
        #expect(router.path == [.search], "the tab already showing does nothing")
        router.push(.user(pubky: other))
        router.select(.settings)
        #expect(router.path == [.settings(nil)])
        router.select(.home)
        #expect(router.path.isEmpty)
    }

    /// A saved profile opens the Profile tab (web: `router.push('/profile')`), wherever Edit profile was opened from.
    @Test func aSavedProfileOpensTheProfileTab() {
        let router = Router(viewer: viewer)
        router.push(.settings(nil))
        router.push(.editProfile)
        router.select(.profile)
        #expect(router.path == [.profile])
        router.push(.editProfile)
        router.select(.profile)
        #expect(router.path == [.profile], "from the own profile's Edit profile: back to that profile, not stacked on it")
    }

    @Test func aDeletedPostsDetailIsLeftOnlyWhileItIsOnTop() {
        let router = Router(viewer: viewer)
        router.push(.post(author: other, id: "A"))
        router.push(.post(author: other, id: "B"))
        router.postWasDeleted(author: other, id: "A")
        #expect(router.path == [.post(author: other, id: "A"), .post(author: other, id: "B")], "not on top: left where it is")
        router.postWasDeleted(author: other, id: "B")
        #expect(router.path == [.post(author: other, id: "A")])
    }

    // MARK: The environment value

    @Test func theLinkHandlerOpensThroughItsRouter() {
        let router = Router(viewer: viewer)
        PostLinkHandler(router: router).open(.tag(label: "pubky"))
        #expect(router.path == [.tag(label: "pubky")])
        PostLinkHandler.none.open(.tag(label: "ignored"))
        #expect(router.path.count == 1, "the default handler does nothing")
    }

    /// What keeps the cards from re-evaluating: building the value again, as `MainView` does whenever it runs, gives an
    /// equal value (a closure could never be compared).
    @Test func theLinkHandlerComparesByRouter() {
        let router = Router(viewer: viewer)
        #expect(PostLinkHandler(router: router) == PostLinkHandler(router: router))
        #expect(PostLinkHandler(router: router) != PostLinkHandler(router: Router(viewer: viewer)))
        #expect(PostLinkHandler.none == PostLinkHandler())
        #expect(PostLinkHandler.none != PostLinkHandler(router: router))
    }

    /// The effect, seen from a card: the shell re-applies the environment value with a newly built handler, and the
    /// text view does not run its body again (it would look its text up in the render cache again if it did); a handler
    /// for another router is a real change and does.
    @Test func aRebuiltEqualHandlerDoesNotReEvaluateTheCardsThatReadIt() async {
        let router = Router(viewer: viewer)
        let unique = "Stable environment \(UUID().uuidString) #tag"
        // A cache of its own: the shared one counts every post text the process renders, other tests' included.
        let cache = PostRenderCache()
        func textView(_ handler: PostLinkHandler) -> AnyView {
            AnyView(PostTextView(content: unique).environment(\.postLinkHandler, handler).environment(\.postRenderCache, cache))
        }
        let host = UIHostingController(rootView: textView(PostLinkHandler(router: router)))
        let window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 800))
        window.rootViewController = host
        window.makeKeyAndVisible()
        func settle() async {
            host.view.layoutIfNeeded()
            try? await Task.sleep(for: .milliseconds(150))
            host.view.layoutIfNeeded()
        }
        await settle()
        let lookups = { cache.stats.text.hits }
        let before = lookups()

        for _ in 0..<3 {
            host.rootView = textView(PostLinkHandler(router: router))
            await settle()
        }
        #expect(lookups() == before, "three new, equal handlers: the body did not run again")

        host.rootView = textView(PostLinkHandler(router: Router(viewer: viewer)))
        await settle()
        #expect(lookups() > before, "a different handler is a change: the body ran")
        window.isHidden = true
    }
}

/// A pushed screen's model was made in `init`, which the stack's destination closure runs again on every pass.
@MainActor
struct LazyModelTests {
    private final class Model {}

    @Test func buildsOnFirstUseAndKeepsIt() {
        let lazy = LazyModel<Model>()
        var made = 0
        #expect(lazy.isBuilt == false, "creating the holder builds nothing")
        let first = lazy { made += 1; return Model() }
        let second = lazy { made += 1; return Model() }
        let third = lazy { made += 1; return Model() }
        #expect(made == 1)
        #expect(first === second && second === third)
        #expect(lazy.isBuilt)
    }
}

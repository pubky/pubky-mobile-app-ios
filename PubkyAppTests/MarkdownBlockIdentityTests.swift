import Foundation
import Testing
@testable import PubkyApp

/// `MarkdownBlock` ids used to collide (every `---` was `"hr"`), which `ForEach` answers with undefined
/// behaviour (review L2).
struct MarkdownBlockIdentityTests {
    private func ids(_ markdown: String) -> [String] {
        MarkdownBlockParser.items(from: markdown).map(\.id)
    }

    @Test func idsAreUniqueWhenBlocksLookAlike() {
        let markdown = """
        Same words.

        ---

        Same words.

        ---

        - item
        - item

        ![pic](https://example.com/a.png)

        ![pic](https://example.com/a.png)
        """
        let all = ids(markdown)
        #expect(all.count == 8, "\(all)")
        #expect(Set(all).count == all.count, "every id is unique: \(all)")
    }

    @Test func idsAreStableWhenTheTextIsTheSame() {
        let markdown = "One.\n\n---\n\nOne.\n\n---\n\nTail."
        #expect(ids(markdown) == ids(markdown))
    }

    @Test func appendingABlockDoesNotChangeTheIdsBeforeIt() {
        let base = "One.\n\n---\n\nOne.\n\n---"
        let longer = base + "\n\nAnd more."
        #expect(Array(ids(longer).prefix(4)) == ids(base))
    }

    @Test func identifyKeepsTheBlocksInOrder() {
        let blocks: [MarkdownBlock] = [.rule, .paragraph(AttributedString("a")), .rule]
        let items = MarkdownBlockParser.identify(blocks)
        #expect(items.map(\.block) == blocks)
        #expect(Set(items.map(\.id)).count == 3)
    }
}

# Nexus fixtures

Synthetic Nexus answers for the JVM tests of `app.pubky.nexus`. Every pubky, post id, file id and hash was generated
for these tests (the identifiers are in `NexusTestSupport.kt`, `Fixtures`); none is a real account, key, post or file,
and nothing was copied from a Nexus response. They stay here, not in `../../../../../../shared/`, until an iOS test
reads them too (`shared/README.md`).

`FixtureNexus` (`NexusTestSupport.kt`) serves them as a fake Nexus: the stream answers `mixed-feed.json`, and each
`by_ids` endpoint answers the elements of its fixture that the request asked for, plus every malformed element.

| Fixture | Holds | Expected result | Read by |
|---------|-------|-----------------|---------|
| `mixed-feed.json` | A `v1/stream/posts` answer: a 0.x post with a 0.x image (P1), a v1 post with a v1 image, a v1 video, the image again and a refused `/priv/` file, tagged `nudity` by the synthetic moderator (P2), a reply to P1 (P3), a plain repost of P5 (P4), a quote naming a v1 version of P2 (P6), a `deleted: true` tombstone (P7), a `[DELETED]` tombstone (P8), a post whose 0.x file Nexus has no metadata for (P9), two malformed elements and a later copy of P1 | Eight posts in order, P1's first copy; only P1's and P9's 0.x URIs go to the legacy lookup; P4 and P6 carry P5 and P2 | `NexusRepositoryTest`, `NexusModelsTest` |
| `posts-by-ids.json` | The reposted originals: P5 (a 0.x audio file and a v1 image, tagged `nudity` by the moderator) and P2, plus a malformed element | P5's 0.x file in a second legacy lookup, its v1 image built from the URI | `NexusRepositoryTest` |
| `users-by-ids.json` | Authors A (with avatar and links), B (tagged `nudity` by the moderator) and C (a Nexus stub: name is the id, null bio), a malformed element and a later copy of A | Three users; the first A wins; C's bio reads as empty | `NexusRepositoryTest`, `NexusClientTest` |
| `files-by-ids.json` | P1's 0.x image with `urls` as a JSON string, P5's 0.x audio with `urls` as an object and null variants, a malformed element | Two files; both `urls` encodings read the same | `NexusRepositoryTest`, `NexusModelsTest` |
| `user-view.json` | A `v1/user/{id}` answer for A, with `social_graph_status` and no `bookmarks` count | Decodes with `bookmarks` 0 | `NexusRepositoryTest`, `NexusModelsTest` |
| `user-details-stub.json` | A `v1/user/{id}/details` answer for the stub C | `bio` reads as empty | `NexusRepositoryTest`, `NexusModelsTest` |
| `post-view.json` | A `v1/post/{author}/{id}` answer: P3 | Hydrated with its author | `NexusRepositoryTest` |

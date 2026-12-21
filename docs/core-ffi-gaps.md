# What Pubky's mobile apps need from core-ffi

Discussion draft for the SDK and mobile maintainers · 17 December 2026 · status updated 21 December 2026

**Status.** Four requests are filed as pubky-core-ffi issues: [#54](https://github.com/pubky/pubky-core-ffi/issues/54) file uploads, [#55](https://github.com/pubky/pubky-core-ffi/issues/55) bounded reads, [#56](https://github.com/pubky/pubky-core-ffi/issues/56) sharing the held session with Rust consumers and [#57](https://github.com/pubky/pubky-core-ffi/issues/57) PKARR configuration. The comparison suite merged as [#58](https://github.com/pubky/pubky-core-ffi/pull/58). [#60](https://github.com/pubky/pubky-core-ffi/pull/60), [#61](https://github.com/pubky/pubky-core-ffi/pull/61), [#62](https://github.com/pubky/pubky-core-ffi/pull/62) and [#63](https://github.com/pubky/pubky-core-ffi/pull/63) are open proposals, not merged. The SDK follow-ups are pubky-homeserver [#948](https://github.com/pubky/pubky-homeserver/issues/948), [#949](https://github.com/pubky/pubky-homeserver/issues/949) and [#950](https://github.com/pubky/pubky-homeserver/issues/950). The iOS app is now on pubky 0.20.0 and uploads through its held session without the Swift ICANN resolver (see What we compared).

**Can one native session serve every read, upload, publish and migration for a signed-in account on both platforms?** This is the main condition for replacing the app's grant and storage code. Today's FFI already covers many of the individual operations. The difference is what happens when those operations overlap, fail or outlive an account change.

## Proposed work split

**First decision for maintainers** — Can core-ffi expose a session object backed by one live Rust `PubkySession`, and can a separate Rust social module use that same session? This would let the mobile apps adopt one maintained integration for sign-in, storage and migration.

### Mobile bindings · pubky-core-ffi

1. **Keep one session per signed-in grant.** Return an opaque handle on approval or restore. Reuse it for reads, writes, stats, listing, deletion, authenticated event streams and sign-out. Expose account and capabilities. Export a restart credential explicitly for platform secure storage. Concurrent requests should share refresh work. Mobile does not require a multi-account cache. See [#30](https://github.com/pubky/pubky-core-ffi/issues/30) and [#41](https://github.com/pubky/pubky-core-ffi/issues/41).
2. **Scope sign-in to an attempt.** Preserve existing save, restore and polling. Give Swift and Kotlin an awaitable, cancellable way to finish one specific attempt. Cancelling an old attempt must never consume the next one's approval. See [#40](https://github.com/pubky/pubky-core-ffi/issues/40) and [#32](https://github.com/pubky/pubky-core-ffi/issues/32).
3. **Expose cancellable file transfers with memory limits.** Add a file-backed upload and a bounded read or download to disk. Enforce the caller's byte limit while reading, including responses with no declared length. Keep small byte-array helpers. See [#54](https://github.com/pubky/pubky-core-ffi/issues/54) and [#55](https://github.com/pubky/pubky-core-ffi/issues/55). Existing [event stream cancellation](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/events.rs#L30-L40) covers a different operation.
4. **Finish typed errors on the mobile path.** Use the existing `PubkyCoreError` categories consistently for approval, restore, file transfer and [sign-out](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/lib.rs#L675-L695). Include cancellation, byte-limit failures and retry information. A lost response leaves the write outcome uncertain. See [#31](https://github.com/pubky/pubky-core-ffi/issues/31).
5. **Ship a tested mobile release.** Include matching generated wrappers and binaries, Android initialization before the first TLS call, verifier and JNA dependencies, shrinker rules, and a minimal Swift and Kotlin consumer test. The [Rust JNI entry point](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/rustls_init.rs) already exists. Verify the documented installation works on a clean machine. See [#28](https://github.com/pubky/pubky-core-ffi/issues/28) and [#45](https://github.com/pubky/pubky-core-ffi/issues/45).

### Rust SDK · pubky-homeserver/pubky-sdk

- **Define recovery for streamed writes.** The [0.20.0 SDK](https://docs.rs/crate/pubky/0.20.0/source/src/actors/auth/grant/credential.rs#821-844) already refreshes and retries once on a 401 when it can clone the request. A file stream cannot generally be cloned. Can the SDK accept a body factory or provide a supported way to recover after a rejected bearer and reopen the same immutable file? Avoid depending on the hidden `force_refresh` test helper. Verify bounded retries under concurrent refresh. Treat connection loss separately from a confirmed authentication rejection. See [#948](https://github.com/pubky/pubky-homeserver/issues/948).
- **Clarify revocation guarantees.** Bind the existing live-session sign-out first. Separately, can a client revoke its own grant from saved credentials when restore fails? Document supported homeserver versions and distinguish confirmed revocation from local sign-out. See [#42](https://github.com/pubky/pubky-core-ffi/issues/42) and [pubky-homeserver #950](https://github.com/pubky/pubky-homeserver/issues/950). This is a follow-up unless required for the chosen sign-out contract.
- **Agree on how to share the Rust session.** The SDK already provides `PubkySession`. Prefer composing existing Rust APIs under one binding boundary. Add SDK primitives only where a consumer cannot implement the required behaviour through a supported API. See [#56](https://github.com/pubky/pubky-core-ffi/issues/56).

These are proposed responsibilities. The immediate requests concern the client SDK and mobile bindings. No homeserver protocol change has been established. The linked issues provide context and some refer to earlier versions.

## Adoption notes for Pubky App

Keep one production provider for grants and authenticated storage. Use the existing app Rust crate for iOS and generate Kotlin bindings from that same source for Android. The Android production integration is still to be built. Keep the One experiment (a spike of the One React framework for sharing web code with the native apps) in a separate app using the published bindings. Give the upstream team **scenarios and test cases first**, then agree on ownership before building a replacement.

Contribute fixes incrementally upstream. Switch the whole session-dependent group together once a maintained release passes the checks below. Delete the superseded code in that change. Use the previous release for rollback. Avoid two runtime providers, a permanent fork, or two teams implementing the same fixes. If upstream cannot own this functionality, keep the current shared mobile implementation.

### What we compared

| Component | Source examined | Why it matters |
|---|---|---|
| iOS application | [95dd278](https://github.com/pubky/pubky-mobile-app-ios/blob/95dd27899c97e60b93b068727561008a5bf3c421/rust/pubky-app-specs-ffi/Cargo.toml) · pubky 0.17.1, UniFFI 0.25.3 | The app wraps the SDK and depends on a hidden refresh API. |
| Mobile SDK | [395e894](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/Cargo.toml) · pubky 0.20.0, UniFFI 0.29.5 | Test the newer SDK's actual behaviour before carrying old workarounds forward. |

Since this review the app moved to pubky 0.20.0 ([iOS #76](https://github.com/pubky/pubky-mobile-app-ios/pull/76)) and sends uploads through the held session without the Swift ICANN resolver ([iOS #78](https://github.com/pubky/pubky-mobile-app-ios/pull/78)), at [2a65d72](https://github.com/pubky/pubky-mobile-app-ios/blob/2a65d729a5c9bd0969496a3c980a29aef9f0ff85/rust/pubky-app-specs-ffi/Cargo.toml). UniFFI stays 0.25.3, and only the streamed upload still calls `force_refresh`.

This is a source review. The published pubky 0.20.0 source archive matched the [FFI lockfile checksum](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/Cargo.lock#L1956-L1959). No new device or testnet run is claimed. The successful One phone experiment used a custom native bridge. It did not exercise these upstream bindings.

### Acceptance checks

| Area | Evidence and remaining gap | Acceptance condition for migration |
|---|---|---|
| One held grant | [Storage](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/storage.rs#L108-L186) restores from a secret for each operation. [Issue 41](https://github.com/pubky/pubky-core-ffi/issues/41) describes concurrent exchanges. The app [holds one live session](https://github.com/pubky/pubky-mobile-app-ios/blob/95dd27899c97e60b93b068727561008a5bf3c421/docs/architecture.md#L206-L238). | Restore once. Overlap reads, writes and an upload while credentials rotate. A single refresh serves the waiting requests. A stale response cannot sign out a healthy account. A refused grant ends that login only. An opaque session handle would suffice for mobile. |
| Approval lifecycle | [Grant flows](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/auth_flow.rs#L103-L180) support save, restore, poll and cancel. A blocking wait takes the flow out of the global slot. Clearing the slot cannot interrupt that wait. See [issue 40](https://github.com/pubky/pubky-core-ffi/issues/40). | Cancel A while approval is pending, start B immediately, then deliver A late. Only B may sign in. Repeat after restoring a pending flow. A safe polling solution is acceptable. Mobile needs isolation of attempts, without requiring simultaneous sign-ins. |
| Bounded and cancellable I/O | [Byte reads and writes](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/storage.rs#L69-L186) collect the response or accept a complete byte vector. Listing, stats, existence and deletion already exist. | Stream a 100 MiB test file from disk with bounded memory. Reopen it for a permitted retry. Cancel in flight. Enforce a caller's read cap even when the response omits its length. |
| Errors and recovery | [Typed errors](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/binding_error.rs#L1-L60) already distinguish transport, server, authentication and refresh failures. Some older calls still return strings. | Swift and Kotlin can distinguish revoked grants, temporary failures, cancellation, quota and uncertain write outcomes without parsing messages. Bound retries and verify a lost response does not duplicate a post. |
| Social migration | The [migration storage adapter](https://github.com/pubky/pubky-mobile-app-ios/blob/95dd27899c97e60b93b068727561008a5bf3c421/rust/pubky-app-specs-ffi/src/social_v1_engine.rs#L132-L318) borrows the app session and its retry logic. Moving ordinary writes alone would leave migration dependent on the old integration. | Agree on a Rust API for the same held session, usable by a separate social module. Interrupt after two writes, restart, preserve prior edits, resume, verify the completion marker is written last and the next run writes nothing. |
| Release compatibility | [Apple header and Kotlin packaging requirements](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/README.md#L145-L170) matter. The old and new UniFFI headers cannot be included together in one translation unit because their RustBuffer layouts differ. | Build signed iOS and minified Android apps from a pinned, matching set of bindings and binaries. Validate Android TLS initialization. Upgrade or isolate the remaining social bindings. Check upgrades from a prior install with a saved grant and a pending flow. |

### How to avoid a second Rust implementation

The app already has [local testnet scenarios](https://github.com/pubky/pubky-mobile-app-ios/blob/95dd27899c97e60b93b068727561008a5bf3c421/rust/pubky-app-specs-ffi/src/auth/testnet.rs) for rotation, revocation, cancellation, large uploads and migration. Extract their expected outcomes and fixtures. Run them against the incumbent and candidate in separate test programs, each using its own disposable grants. A shared test suite can outlive the old provider. A comparison of the mobile bindings with pubky 0.20 merged as [#58](https://github.com/pubky/pubky-core-ffi/pull/58).

Ask whether the maintainers prefer a reusable Rust session API beneath UniFFI or an extension point in the binding library. The former would let a social module and core-ffi share a session in one Rust build. Passing a grant secret back through Swift or Kotlin to recreate a second session defeats that goal.

### What stays where

- **Rust SDK and core-ffi** own generic protocol behaviour and the native interface. Agree on who maintains refresh recovery, release artifacts and compatibility tests.
- **Social libraries and the mobile app** keep social schemas, migration policy, composer rules, feed behaviour and account-change decisions. Some app Rust can remain after the switch without duplicating core functionality.
- **Swift and Kotlin** own secure storage integration, signer handoff, OS lifecycle, media and UI.

### Separate networking roadmap

The [native SDK](https://pubky.org/sdk/) supports PubkyTLS and can fall back to conventional HTTPS. [FFI client configuration](https://github.com/pubky/pubky-core-ffi/blob/395e894d80a04ae9d66a0fcc49d2d29897a076b9/src/lib.rs#L86-L123) does not expose a relay-free or strict direct-only policy. Expose existing PKARR relay configuration in the FFI ([#57](https://github.com/pubky/pubky-core-ffi/issues/57)). Ask the Rust SDK for a strict PubkyTLS policy and route diagnostics if needed. Prove a phone can resolve a fresh key without PKARR relays and reach a domainless homeserver. Verify a wrong key is rejected. Keep this experiment distinct from basic binding compatibility.

[Embedded Tor requires separate routing work](https://github.com/pubky/pubky-app-wrapped/blob/main/docs/sdk-proxy-pr.md). Direct UDP discovery and Tor-only mode have different requirements. Neither Tor nor completion of the One evaluation needs to hold up Android feature parity.

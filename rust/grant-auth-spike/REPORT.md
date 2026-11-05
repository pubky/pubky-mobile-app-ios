# Grant auth Phase 0 — Linux spike

Throwaway standalone crate on `spike/grant-auth-phase0`, based on `9fade54`. No app/package/specs-FFI edits and no PR. Run on ubuntu-8gb-hel1-1 (x86_64 Ubuntu 26.04). iOS packaging script is **untested on Linux** and writes only to this crate's target directory.

## Reproduce

```sh
source /home/orlando/.cargo/env
sudo systemctl start postgresql
cd rust/grant-auth-spike
export CARGO_BUILD_JOBS=2
export TEST_PUBKY_CONNECTION_STRING=postgres://orlando@localhost/postgres
cargo test -- --test-threads=1 --nocapture
# A fresh process, only the sink test, for memory measurement:
cargo test --lib tests::memory_sink_100mib -- --exact --test-threads=1 --nocapture
cargo build --release
cargo run --release --bin uniffi-bindgen -- generate --library target/release/libgrant_auth_spike.so --language swift --out-dir generated
bash -n build_ios.sh
```

Postgres role `orlando` has CREATEDB; local VM TCP connections use trust authentication (no stored database password). Every testnet test uses Tokio multi_thread above the upstream cleanup macro. No harness replacement was necessary. Tests run serially; each creates exactly one `pubky_test_*` database, asserts uniqueness, installs an AFTER INSERT trigger on `grant_sessions` after migrations, and counts committed mints in a side table. The test cleanup macro drops databases even on panic. Connection-driver tasks end with their test runtimes/process. Do not run two test processes that use this Postgres at once.

## Versions

- rustc 1.91.1 (ed61e7d7e 2025-11-07); cargo 1.91.1 (ea2d97820 2025-10-10).
- pubky / pubky-homeserver / pubky-testnet = 0.17.1.
- pubky-app-specs 0.8.1 coexists with pubky 0.10.0.
- UniFFI 0.25.3, cli + tokio. reqwest 0.13.5.
- PostgreSQL 18.6 (Ubuntu 18.6-0ubuntu0.26.04.1).
- Cargo.lock SHA-256: `85d011052a828a9c5be8bc6475744e8a422ae83a5e1802bc823ca8794831a741`.

## Implementation

The exported free async constructors and object methods dispatch into one two-worker, crate-owned Tokio runtime. Start/restore flow constructors perform their synchronous SDK work there too; tests drive them with futures-executor from plain std threads. Cancellation selects inside spawned work and drops the active request/future. Grant flow cancellation drops the SDK flow; its relay listener owns an abort handle. No credential-bearing objects implement Debug here; mapped errors discard upstream messages, URLs and bodies. Test diagnostics expose request categories and aggregate counters only.

Recovery uses one retained PubkySession and one recovery mutex shared with the rotator. Each call snapshots the bearer before each of at most four sends, retries the first storage 401 directly, and can force once after a further 401. Under the mutex a changed snapshot skips forcing without spending the budget. Any storage 401 remains retryable. Only rejected exchange/invalid restore outcomes become AuthRejected. A transient refresh failure remains Network/Server.

Uploads reopen a ReaderStream (8 KiB capacity) for each send. Polling body bytes updates a watchdog; EOF switches to a response-header deadline. The default is 10 seconds for either phase, with short test overrides. The local transport destination is private and used only by tests. Production uploads use SessionStorage; response URLs are compared with the SDK-prepared request URL. A synthetic, non-secret Authorization marker is used by local transport tests.

## Gates and test inventory

All test commands below use `CARGO_BUILD_JOBS=2`. Full-suite commands also use the TEST_PUBKY_CONNECTION_STRING shown above. Tests are in src/testnet.rs and src/tests.rs; keeping network tests inside the crate makes the captured-bearer exception and transport seam private.

### Gate 3 — recovery

- `tests::scripted_recovery`: 401→ok, 401/401→force→ok, 401 after successful force→retry→ok, cap→Unauthorized, refused force→AuthRejected.
- `tests::changed_snapshot_keeps_force_budget`: skipped force on changed snapshot, followed by one actual force within four sends.
- `tests::forces_are_serialized`: eight concurrent callers, maximum one force in flight.
- `testnet::rotation_burst_soak_upload_revocation`: burst waits for all eight first attempts to return 401 before allowing any recovery. All eight succeed; exactly two trigger-counted mints (second import + single recovery).
- Same test: 60-second eight-writer soak, same-session force every ~200ms under the recovery mutex, second import every ~2s. Asserts no failed writes and exact server mint accounting after joining all tasks.
- Same test: captured N, rotate to N+1, send N deliberately through private attempt seam, assert actual 401 then success on send two.
- `testnet::streamed_upload_recovery_and_100mib`: stale held credential then 8 MiB file recovery, readback length and BLAKE3 match. Normal 100 MiB upload/readback has the same checks. This test owns a fresh testnet.
- `tests::partial_401_reopens_file`: local server reads at least 1 MiB before responding 401; next request receives the entire 8 MiB body. Two sends.
- Same network test: another import signs out/revokes; write and subsequent restore both return AuthRejected.
- Optional 180-second lifetime / five-minute proactive refresh soak: **SKIPPED**. No SDK patch/worktree was introduced; native proactive refresh remains unproven.

### Gate 4 — transport

- `testnet::streamed_upload_recovery_and_100mib`: 100 MiB success, length and BLAKE3 match.
- `tests::memory_sink_100mib`: sparse 100 MiB input, local chunked sink discards through an 8 KiB buffer and returns 201. RSS measured from /proc/self/status in the dedicated fresh-process command above. No testnet created in that process.
- `testnet::content_types`: valid generated 16×16 JPEG/PNG, H.264 MP4, and blank PDF. Both streamed and buffered served values match: image/jpeg, image/png, video/mp4, application/pdf. Fixtures are committed; ffmpeg was used only to generate the tiny media files.
- `tests::stalls_and_cancellation`: stopped reader times out; completed body with no headers times out; cancellation returns promptly and the server drains only already queued bytes before observing EOF. Queued bytes after cancellation are not evidence of continuing file reads.
- `testnet::cancelled_testnet_upload`: cancels an active 100 MiB upload, checks Cancelled within one second, then reports whether a path remains.
- `tests::redirects_are_errors`: 303 and 307 both error. Cross-host target asserts Authorization absent on any connection it receives. Streamed bodies cannot be replayed automatically for 307; the target may receive no request at all.

### Gate 5 — flows and error classification

- `testnet::real_flows`: signin and signup, save/cancel/drop original, restore, all four x-callback fields and full authorization URL preserved, signer approval within 15s, session writes. Start and restore each invoked from a plain std thread without Tokio.
- `testnet::restore_errors_and_cancel_flow`: malformed token, well-framed malformed grant JWS (the other validation variant), public-API signed expired grant, waiting approval cancellation, unreachable homeserver → Network. Revocation mapping is tested in the rotation test.
- `tests::flow_listener_connection_closes_on_cancel`: local relay waits for headers then confirms its pending connection closes when a flow is cancelled, both idle and while approve waits. No arbitrary sleep is used as the shutdown assertion; server EOF is bounded.
- `tests::error_mapping_is_operation_specific_and_redacted`, `tests::refresh_mapping`: restore and refresh 401/404 → AuthRejected; refresh transport → Network; 503 → Server; storage validation stays Validation; upstream private diagnostic text is discarded.

## Results and limitations

Final commands and measured results follow below. Earlier exploratory failures: relay root URL was corrected to /inbox; public URL construction used a prefixed key and was corrected to z32; the partial-401 fixture initially reset TCP by dropping unread data and now drains it. Uploads appended to the end of the soak intermittently returned Network (including a run with an additionally invalidated 100 MiB bearer, and an 8 MiB failure). Another combined run passed both sizes. The final upload test uses a fresh testnet and passes both the required stale 8 MiB and normal 100 MiB cases. The post-soak failure was not resolved: safe diagnostics classified the SDK failure as transport Other, with no HTTP 401 available. Long-lived transport reliability after a soak remains unproven; fresh-test isolation is a measurement boundary, not a fix. No transport failure is reclassified as a 401 or terminal rejection.

Scope differences: futures-executor and base64 are extra dev dependencies for plain-thread calls and public-API expired credentials. The optional proactive-refresh patch soak is omitted. The Linux tests do not prove Swift cancellation forwarding, iOS linking/size, Ring on a device, or Apple framework packaging. The upstream listener exposes no JoinHandle; shutdown evidence is connection closure and the SDK's Abortable ownership, rather than joining an upstream task directly.


## Final validation (2026-11-05 UTC)

Actual full-suite command from the repository root:

```sh
CARGO_BUILD_JOBS=2 TEST_PUBKY_CONNECTION_STRING=postgres://orlando@localhost/postgres cargo test --manifest-path rust/grant-auth-spike/Cargo.toml -- --test-threads=1 --nocapture
```

**PASS: all 16 tests, 0 failures, 89.62 seconds** (plus zero binary/doc tests). This command executes every named test in the inventory above. Gate 3 passes the bounded recovery, burst, soak, captured-bearer, isolated streamed recovery, and revocation assertions. Gate 4 passes the isolated upload and transport checks, with the long-lived transport caveat above. Gate 5 passes all specified flow/error checks. Optional proactive-refresh coverage is skipped. PostgreSQL check after completion: zero remaining pubky_test_* databases.

Final counters (soak-only deltas; burst and captured-stale test excluded):

```text
BURST writes=8 mints=2 recovery_forces=1
SOAK writes=18140 401s=78 retries=78 forces=26 skipped=5 rotations=285 imports=30 mints=341 failed=0
UPLOAD bytes=8388608 hash_match=true
UPLOAD bytes=104857600 hash_match=true
TESTNET_CANCEL elapsed_ms=2 path_exists=false
FLOW_CANCEL elapsed_ms=0
TRANSPORT stopped_reader elapsed_ms=357 queued_body_bytes=4395208
TRANSPORT no_headers elapsed_ms=300 queued_body_bytes=0
TRANSPORT cancelled elapsed_ms=0 queued_body_bytes=32808
```

The server-side mint equality is **341 = 285 + 30 + 26**. No proactive SDK mint occurred. The 78 unauthorized attempts each led to a same-session retry; the 26 successful forces and five skipped forces are subsets of that recovery path. No AuthRejected or failed writes occurred in the soak. The stopped-reader and header timers use 300 ms; cancellation uses the same upload implementation and returns in under one second. Testnet cancellation timing is the time to return Cancelled, excluding the later path inspection.

Dedicated **PASS** memory command (fresh process, no testnet test selected):

```sh
CARGO_BUILD_JOBS=2 cargo test --manifest-path rust/grant-auth-spike/Cargo.toml --lib tests::memory_sink_100mib -- --exact --test-threads=1 --nocapture
```

```text
MEMORY baseline_kib=21476 peak_kib=30416 growth_kib=8940
1 passed; 0 failed; 15 filtered out; 0.71s
```

This peak growth is about 8.73 MiB while sending 100 MiB. The memory output in the full suite is deliberately excluded: that process previously retained testnet/readback buffers and its VmHWM was inflated, as anticipated by the brief.

Build commands:

```sh
CARGO_BUILD_JOBS=2 cargo build --release --manifest-path rust/grant-auth-spike/Cargo.toml
# Run inside rust/grant-auth-spike (UniFFI needs cargo metadata from that directory):
target/release/uniffi-bindgen generate --library target/release/libgrant_auth_spike.so --language swift --out-dir generated
bash -n build_ios.sh
```

Release cdylib and Swift generation **PASS**. Swift, C header and modulemap are committed under generated/. swiftformat is unavailable on Linux; generation emits a formatting warning, not an error. Rust 1.91.1 emits a UniFFI 0.25.3 macro warning about function pointer comparisons. An initial bindgen invocation from the repository root failed to find Cargo.toml; running inside the crate fixes it. `build_ios.sh` passes bash syntax validation; it has not been run against Xcode.

Time spent: approximately 22 minutes on this Linux run, including toolchain/Postgres setup, first dependency compilation, repeated 60-second soaks, transport fixture repairs, release compilation and reporting. No gate reached the two-hour blocking limit. No agents were delegated. Background test/build processes are finished; PostgreSQL is stopped at handoff (restart it with the command above).

Estimate for the **Rust portion of PR 1**: 2–3 engineer-days for a maintained API, secret handling/documentation, CI/test harness, Apple packaging validation, and investigation of the post-soak upload transport failure. This excludes Swift application migration, simulator/device cancellation forwarding, Ring-on-iPhone validation, and final iOS size measurements. Budget another half-day if the optional patched lifetime soak is required. The happy-path and recovery behavior are demonstrated; do not treat the unexplained long-lived upload transport failure as resolved.

After the full run, restore coverage was strengthened to assert the upstream error variants explicitly: a malformed homeserver field hits RequestError::Validation; a malformed grant JWS and expired signed grant hit AuthError::Validation. An initial provenance assertion incorrectly expected the bare string `malformed` to hit RequestError; upstream routes that shape through AuthError. The corrected targeted test passed:

```sh
CARGO_BUILD_JOBS=2 TEST_PUBKY_CONNECTION_STRING=postgres://orlando@localhost/postgres cargo test --manifest-path rust/grant-auth-spike/Cargo.toml --lib testnet::restore_errors_and_cancel_flow -- --exact --test-threads=1 --nocapture
```

Output: 1 passed, 0 failed, 15 filtered out, 3.64 seconds. Raw successful test/build/generation output is committed in results/.

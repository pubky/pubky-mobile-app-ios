# Networking: discovery and transport

How the app finds a homeserver (PKARR over the Mainline DHT or a PKARR relay) and how it reaches it (PubkyTLS to the
key, or the fallback to a domain), measured with the SDK as the app ships it: `pubky` 0.20.0 and `pkarr` 9.0.0. These
are the crate tests of stage N0 of the native networking plan. No behaviour of the app changed to get them.

**Scope of these results.** Every crate test result below comes from a local test network on one Linux machine:
pubky-testnet 0.20.0's DHT, PKARR relay, HTTP relay and homeserver, all on loopback. The "domain" is `localhost`, served
over HTTPS under a test CA. None of the crate tests ran on a phone, on Wi-Fi or mobile data, or against the public DHT,
public relays or a real homeserver, and timings from loopback say nothing about real networks and are not recorded as
results. The only results from the real network are the runs of the debug screen, on a simulator and on an iPhone, and a
CPU measurement on that iPhone, all recorded under "Network diagnostics screen" below.

The tests are in `rust/pubky-app-specs-ffi/src/auth/testnet/networking.rs` and, for the route report and the discovery
probes, `networking/route_report.rs`, in the `auth::testnet::` set that the `rust-linux` CI job runs on one thread with
PostgreSQL. To run them alone, in `rust/pubky-app-specs-ffi`, with a
disposable PostgreSQL as in that job, and with no proxy variable in the environment:

```sh
env -u ALL_PROXY -u all_proxy -u HTTP_PROXY -u http_proxy -u HTTPS_PROXY -u https_proxy \
  TEST_PUBKY_CONNECTION_STRING=postgres://pubky_test@127.0.0.1:5432/postgres \
  cargo test --locked --lib auth::testnet::networking -- --test-threads=1 --nocapture
```

The SDK, pkarr's relay client and the homeserver send HTTP through reqwest, which takes a proxy from `ALL_PROXY`,
`HTTP_PROXY` or `HTTPS_PROXY` (upper or lower case) and would send even requests to 127.0.0.1 through it. Before each
test starts its testnet it fails if any of them is set, in any case and with any value, even an empty one; it names the
variables and never prints their values. `NO_PROXY=*` is not enough: reqwest applies `*` to domain names only, not to
IP addresses. reqwest is built here without its `system-proxy` feature, so no operating-system proxy setting applies.
`proxy_check_refuses_a_proxy_in_the_environment` shows the check failing.

`networking/device.rs` serves such a testnet to an Android emulator, whose client has the "Relays only" policy with one loopback
relay; [android/README.md](../android/README.md#the-account-against-a-testnet) says what that run shows.

The `env -u` line above removes the six spellings reqwest reads. The check is stricter than reqwest: it compares names
without regard to case, so it also fails on a mixed-case name such as `Https_Proxy`, which reqwest ignores. If your
environment sets one, unset it as well (`env | grep -i _proxy` lists them).

Each test checks that the clients it uses reach only loopback: the DHT disabled or bootstrapped from 127.0.0.1 only, and
relays disabled or on 127.0.0.1 or `localhost` only, never pkarr's default relays and never an unset bootstrap list, which
mainline replaces with the public bootstrap nodes. The check reads the builder's `Debug` output and fails closed: if it
cannot find the DHT and relay settings in a form it understands, it panics; a relay entry that still holds a quote or
a backslash once its own quotes are stripped is one it does not understand. Four tests show it failing:
`loopback_check_refuses_the_default_network` (the SDK's default client), `loopback_check_refuses_a_public_relay`
(loopback bootstrap nodes with a non-loopback relay), `loopback_check_refuses_what_it_cannot_read` and
`loopback_check_refuses_relays_it_cannot_split` (two relays printed without a space between them, which would otherwise
read as one `localhost` URL with the public relay in its path).

The domain tests' HTTPS server listens on 127.0.0.1 only while the record names `localhost`, so they assume `localhost`
resolves to 127.0.0.1. On the machine these results come from it resolves to `::1` first; the HTTP client is refused there
and connects to 127.0.0.1.

## Results

| # | What was tested | Result | Test |
|---|---|---|---|
| 1 | A client with the testnet's DHT bootstrap nodes and relays disabled, while a PKARR relay runs, resolves a user record published over the DHT only, then the homeserver's record, and a public read through the crate's `public_get` path succeeds. | Holds. | `dht_only_client_resolves_a_fresh_record` |
| 2 | A client with the DHT disabled and only the relay from `Testnet::create_pkarr_relay()` (pkarr's default 5 s relay timeout) resolves the same kind of record. The record was published over the DHT only, so the relay found it on the DHT. The same public read succeeds. | Holds. | `relay_only_client_resolves_a_fresh_record` |
| 3 | A homeserver started with `config.pkdns.icann_domain = None`. Its record has exactly one HTTPS endpoint, direct (target `.`), and no domain endpoint. Through the crate's own entry points: the grant exchange for a sign-in and a sign-up link, restore, a forced refresh, the SDK's refresh after a stale bearer, put, get, the HEAD before an upload, streamed upload, list, public get and list, delete, the migration engine and sign-out. A storage request the crate builds with `request_async` has the homeserver's key as its host, before it is sent. | Holds: every call succeeds. | `every_storage_call_works_on_a_homeserver_without_a_domain` |
| 4 | A homeserver record with a direct endpoint and a domain endpoint (`localhost`, HTTPS under a test CA added with `add_root_certificates_pem`). Control: with the direct endpoint on the homeserver's real PubkyTLS port, a fresh client's public read goes to `_pubky.<owner>` over PubkyTLS and nothing reaches the domain. Then the same record shape with the direct endpoint on 127.0.0.1:1, which refuses connections: a fresh client's public read is answered through the domain, and its response URL is `https://localhost:<port>/…`. Each time, a fresh client is checked to resolve the record just published (the direct endpoint's only address is the port chosen). | Holds. The domain received `GET /info`, then the read (once through the crate's `public_get` path, once through the SDK to see the response URL), and nothing else. The direct port refused at once, so the SDK's 1.5 s TCP probe ended early. A direct endpoint that drops packets instead was not tested. | `unreachable_direct_endpoint_falls_back_to_the_domain` |
| 5 | A record for key A that points at a server holding key B (the testnet's real homeserver). | Holds: the handshake is refused and the SDK reports `RequestErrorKind::TlsVerification`, which is what shows the refusal. The crate reports the public read and the restore as `AppError::HomeserverUnreachable`, the same as a server that does not answer. Server B's grant-session count also did not change, but that proves little on its own: B would reject this grant even if it arrived. | `homeserver_presenting_another_key_is_refused` |
| 6 | Both endpoints, the direct one refusing connections: every request that reached the domain during sign-in, a forced refresh, a write and sign-out (table below). | Every homeserver request went to the domain, including those the SDK builds and sends itself. | `domain_fallback_carries_exchange_refresh_write_and_sign_out` |
| 7 | Missing records: a user key with no record at sign-in, a homeserver key with no record at restore, and a public read of a user with no record. | All three are `AppError::RecordUnresolved`, which is never terminal; a missing record is never `NotFound`. Until the typed errors, sign-in was reported as `AuthRejected`, the terminal "grant rejected", although nothing was wrong with the grant, and the other two as `Network`. | `a_missing_record_is_unresolved_at_sign_in_restore_and_read` |

No claim turned out false. The one result that was wrong for users, claim 7 at sign-in, is fixed: see "Typed errors"
below.

### What reached the domain (claim 6)

The user signed up over the direct endpoint first, then the homeserver's record was replaced with one whose direct
endpoint refuses connections. A fresh client then ran each step. The domain recorded each request's method, path,
`pubky-host` header and whether it carried a bearer; it kept no credential or body.

| Step | Requests at the domain |
|---|---|
| Ring's approval (`approve_auth`) | None: the approval goes to the sign-in relay only. The signer's client trusts the test CA, and the domain counted no failed TLS handshake during the whole test, so a request to the domain could not have gone unseen. |
| Sign-in exchange | `POST /auth/grant/session`, `pubky-host: <user>`, the signed grant and a proof of possession in the body, no bearer. |
| Forced refresh | `POST /auth/grant/session`, the same shape. |
| Write | `GET /info` (the SDK's feature probe, no bearer), then `PUT /storage/<user>/pub/grant/written` with the bearer. |
| Sign-out | `DELETE /auth/grant/session`, `pubky-host: <user>`, the grant and a proof of possession in the body, no bearer. |

The exchange, the refresh, the revocation and the `/info` probe are built and sent inside the SDK, so the crate has no
point at which to keep them off the domain. The only request in the list whose URL passes through the crate before it is
sent is the write (`send_write` resolves it first).

### How the domain side is set up

Homeserver 0.20.0 publishes its domain endpoint without a port (for `localhost` it adds only a browser HTTP-port
parameter, which the native SDK does not read), so the native SDK would send domain requests to port 443. The tests
therefore publish the homeserver's record themselves, signed with its key, after it has started: a direct endpoint
(127.0.0.1:1, which refuses connections, or in claim 4's control the homeserver's real PubkyTLS port) and a `localhost`
endpoint on the port of a small HTTPS server in the test. That server terminates TLS with the test CA's `localhost`
certificate (pubky 0.20.0's own test certificates, byte-identical, in `rust/pubky-app-specs-ffi/fixtures/tls/`; see the
README there), records each request, counts failed TLS handshakes and forwards each request to the homeserver's
plain-HTTP listener, as a reverse proxy in front of a real homeserver would.

## Route report and discovery probes

Read-only diagnostics in `rust/pubky-app-specs-ffi/src/route_report.rs`, for a debug screen and later the network
settings. They measure only: nothing the app does to discover, connect, sign in, store or report errors uses them, and
only the Debug network diagnostics screen calls them (below). They are always compiled, because the library is built in
release mode only.

| Export (Swift name) | What it does |
|---|---|
| `routeReport(homeserver:)` | On the app's current client (built with the discovery policy in force): the homeserver key's HTTPS endpoints, one request started, the transport the SDK chose for it, whether its answer came from another URL, timings. |
| `AppSession.homeserver()` | The key of the homeserver that issued the session, the one every owned request goes to: what to pass to the report. The default homeserver's key stays the caller's to pass. |
| `createDiscoveryProbe(source:)` | A PKARR client that asks the DHT only (`.dht`, from the default bootstrap nodes) or pkarr's default relays only (`.relays`). |
| `DiscoveryProbe.resolve(publicKey:)` | One lookup of a key on that source, past every cache (`ResolvePolicy::NetworkOnly`): how it ended, the record's endpoints, the time it took. |

Every key is bare z-base32; anything else is `Validation`. Each call goes through the same TLS gate as `http_client()`
(`src/platform.rs`), so on Android nothing is built or sent before the app has initialised the verifier, and the answer
is `Network`. Every network outcome is in the result, not an error. Nothing is logged.

None of the calls can be cancelled by the caller; they take no cancel token. Once started, a call runs to its end
(bounded by pkarr's timeouts and the report's own limit) even after the Swift task awaiting it is cancelled. The screen
ignores a result it no longer wants.

**The report** resolves the key's HTTPS endpoints the way the SDK does (the client's PKARR cache first), then starts
one `GET /` to `https://<key>/` through the SDK's `request_async`, which picks the transport as for any request:
PubkyTLS when the record has no domain, the domain when it has only that, otherwise a TCP probe of the direct endpoint,
cached for 60 s. The probe tries each of the direct endpoint's addresses in turn, each for up to 1.5 s, and stops at the
first that connects (pubky 0.20.0, `probe_reachable`). The client follows redirects for this request as for any other:
neither pubky 0.20 nor reqwest has a setting for one request, and a separate client would not share the caches the
report exists to read. A redirect therefore sends more requests, to wherever it points; reqwest drops `Authorization`
and `Cookie` headers on a hop to another host. It returns:

- `endpoints`: each `Direct` (the record's addresses and the port) or `Domain` (the name and port). Empty when no
  record, or no endpoint in it, was found.
- `route`, read from the URL the SDK built, which is its transport choice, whatever a redirect did afterwards. `Direct`
  when that URL has the key as its host (or `_pubky.<key>`), and `Domain` with the host's name when it names a domain,
  even if the report's own lookup found nothing (the SDK looked up for itself, or used a choice it had cached).
  `Unresolved` when the SDK built a URL to the key itself but no endpoint was found and no answer came, or built none.
- `url`, the URL the SDK built. `finalUrl`, the URL of the last response when one came. `redirected` is true when that
  last response came from a URL other than `url`; `status` and `finalUrl` are then another URL's answer, not the
  homeserver's own at `url`. `false` does not prove that no redirect happened: redirects that lead back to `url` report
  `false`, and so does a chain that fails part-way, which leaves no response and no `finalUrl` (`failure` is set).
- `status` (any HTTP status is an answer), and `failure` when no answer came (`Timeout`, `Connection`,
  `TlsVerification`, `Other`: a category, never error text).
- `lookupMs` and `requestMs`. The request time runs to the last response's headers and includes the SDK's own lookup
  and its transport choice: up to 1.5 s per direct address when it probes.

Its limits:

- It shows the route of its own request, at the moment it runs. The SDK chooses again per host once its 60 s cache
  expires, and requests the SDK builds itself (the grant exchange, refresh, sign-out, `/info`) are never seen by the
  crate (claim 6). The report shares the app's caches: a report that ran the TCP probe leaves that choice cached for the
  app's next request, as any request would.
- It never says whether the DHT or a relay answered: with the automatic policy the client asks both and pkarr does not say
  which. The iPhone app's client asks relays only for now ("Discovery policy").
- It sends no `Authorization` or `Cookie` header (the SDK's client keeps no cookies) and no body; to a domain the SDK adds
  `pubky-host: <key>`, as for any request it sends there. `/` is not a `/storage/…` path, so no `/info` probe is sent.
- The request's `send()` (the connection, any redirects and the last response's headers) may take at most 30 s; the
  app's client has no request timeout of its own. The limit does not cover the endpoint lookup or the SDK's transport
  choice before it, so a report can take longer in all.
- `Unresolved` cannot tell "no record" from "nobody answered": the lookup it uses yields endpoints or nothing.

**The probes** each ask one source, which is how their answer says where it came from. The caller creates one per
source and keeps it for the life of the process; a probe is built only when asked for, never by the crate on its own.
A DHT probe that still finds a record after the app has been in the background shows its DHT socket recovered, which a
lookup on the app's own client cannot show: a relay answer would hide it, and the iPhone app's client asks no DHT for
now. The outcome is pkarr's: `found`,
`notFound`, `noDhtNodesQueried`, `noResponses`, `noUsableResponses`, or `invalidResponses`. The endpoints are those at
the record's apex, as a homeserver publishes them; a user's record has none (its `_pubky` record names its homeserver),
and a target that is another key is left out. `NetworkOnly` waits for the whole query, so on the local testnet a found
record took about as long as a missing one.

What the tests show (local testnet, as above; `auth::testnet::networking::route_report`):

| What was tested | Result | Test |
|---|---|---|
| A homeserver started with no domain. | One `Direct` endpoint; route `Direct`; the request answered 200 at `https://<key>/`. | `route_report_on_a_homeserver_without_a_domain_is_direct` |
| The key a signed-in session reports as its homeserver, whose record has both endpoints and a direct one that answers. | `homeserver()` is the testnet homeserver's key; both endpoints listed; route `Direct`. | `route_report_for_the_session_homeserver_stays_direct_when_it_answers` |
| Both endpoints, the direct one refusing connections (as claim 4), on a client that trusts the test CA. | Route `Domain` `localhost`, URL `https://localhost:<port>/`, 200. The domain received exactly one request, `GET /` with `pubky-host`, no `Authorization` or `Cookie` header and no body: no `/info`. | `route_report_names_the_domain_after_a_fallback_and_sends_no_credential` |
| A key with no record. | No endpoint, route `Unresolved`, no status, a failure (`Connection`). | `route_report_for_a_key_without_a_record_is_unresolved` |
| Both endpoints, the direct one refusing connections, and a domain that answers `GET /` with a redirect to a plain-HTTP server on 127.0.0.1. | Route `Domain` `localhost` and `url` `https://localhost:<port>/`, as the SDK chose; `redirected`, `finalUrl` the redirect's target, its 200. The domain received `GET /` and the target `GET /landed`, neither with a credential header, and nothing else. | `route_report_keeps_the_sdks_route_and_shows_a_followed_redirect` |
| A DHT-only and a relay-only probe, with the app's source selection (`probe_builder`) on the testnet's builder (relay from `Testnet::create_pkarr_relay()`, 5 s relay timeout), each used for four lookups, and a record published over the DHT only after both existed. | Each finds the record with both endpoints, each time, and reports a key with no record as `notFound`. | `discovery_probes_each_find_a_fresh_record_and_not_a_missing_one` |

Each negative check was seen to fail: with a bearer added to the report's request, with the report sent to a
`/storage/…` path (the domain then received `GET /info` first), with `Unresolved` replaced by the built URL's route, with
every probe outcome reported as found, with the route read from the final URL, with the redirect hidden, with the two
sources swapped in `probe_builder`, and with a missing endpoint making a built domain URL `Unresolved`. Not tested: a direct endpoint that drops packets, and anything on a phone
or a real network in these tests. The screen below shows them; its simulator runs are recorded there.

### Network diagnostics screen (iOS, Debug builds only)

Settings ▸ Help ▸ Network diagnostics, in `PubkyApp/Debug/NetworkDiagnostics*.swift` and
`LiveNetworkDiagnosticsClient.swift`. Those files, the entry in Help, its accessibility identifiers and
`SessionHolder.boundHomeserver()` are inside `#if DEBUG`, so a Release build has none of them. The one piece in every
build is `AuthenticatedSession.homeserver`, which the live session reads from the crate only when asked and nothing
but the screen asks: production behaviour is unchanged. Nothing runs until the tester taps Run: no background work, nothing stored, nothing reported.

One run, one call after another so the timings do not overlap:

1. (a) `routeReport(homeserver:)` on the app's own client, for the signed-in session's homeserver
   (`AppSession.homeserver()`), or the app's default homeserver (`AppConfiguration.homeserver`) when there is no session.
2. (b) `resolve(publicKey:)` of the same key on a DHT-only probe: the background-recovery check, since the app's own
   client asks relays only. This probe starts a DHT node of its own, so after a background period a Debug build in which it
   ran can still use a full core until it is force-quit; the screen's notes say so.
3. (c) The same on a relay-only probe, for timing.

`NetworkOnly` skips every cache, so the probes' lookup is never served from one even though (a) just resolved the key.
Each probe is created on its first use and kept in `AppDependencies` for the life of the process (`DiscoveryProbeStore`):
reopening the screen or running again reuses it, so the process never binds a second DHT socket. A creation that fails
built nothing and is tried again on the next run. The screen shows when each probe was created and whether this run
created it.

The calls cannot be cancelled. A result that arrives after the screen has closed, or after a newer run started, is
dropped (`NetworkDiagnosticsModel`'s run counter). The screen shows the fields as the API returns them, with the
API's own limits: `unresolved` says no record or nobody answered, `redirected == false` is shown as "none seen (the
final URL is the built URL)", and a probe's time is labelled as the whole query, not the first answer. A run of (a) can
leave the direct-or-domain choice cached in the app's client for up to 60 s, which the screen says. "Copy as text" puts
the same lines on the pasteboard, with the build, device and OS: the homeserver's public key, nothing of the session
(no user key, token or secret). A final URL other than the built one (a redirect's target) is shown and copied as its
scheme, host and port only, because its user info, path, query or fragment could carry a token; one that cannot be
parsed is shown as a fixed text, never as the raw string. The built URL is shown as it is.

Settings is shown only to a signed-in user, so on a phone the screen reports on the session's homeserver. The default
homeserver's case runs in the simulator with `-uiFixture restored -uiLiveNetworkDiagnostics` (`docs/fixtures.md`),
where the fixture's fake session is ignored and the calls are the real ones.

**Simulator results, 2026-12-22 (UTC).** SIMULATOR only, not a phone. iPhone 18 Pro simulator, iOS 27.2, Xcode 27.3,
Debug build 0.1.8 (11), signed out (default homeserver `8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty`), the
Mac on Wi-Fi. The simulator shares the Mac's network stack: a background run in the simulator does not suspend sockets
as iOS on a phone does.

| Run | (a) route, status, failure | (a) lookup / request | (b) DHT outcome, query time | (c) relays outcome, query time |
|---|---|---|---|---|
| Cold start, probes created by this run (01:03:14) | `direct`, URL `https://<key>/`, final URL the same, no redirect seen, 200, no failure | 256 ms / 882 ms | found, 3259 ms | found, 3038 ms |
| Same process, about 20 s later (01:03:36) | `direct`, 200, no failure | 0 ms / 221 ms | found, 2459 ms (probe reused) | found, 2637 ms (probe reused) |
| After 60 s with the app in the background (01:04:57) | `direct`, 200, no failure | 0 ms / 454 ms | found, 2489 ms (probe reused) | found, 3005 ms (probe reused) |

Every run found both endpoints, from each source: `direct 34.65.156.171 port 6287` and `domain homeserver.pubky.app`
(default port). No failure was seen, so no failure path was exercised on the real network. A lookup time of 0 ms is
the client's PKARR cache. An earlier cold run in another process (00:57) also found the record from both sources (relays
3074 ms); its other values were not captured.

**On an iPhone, 22 and 23 December 2026 (UTC).** iPhone 15 Pro, Debug builds from before the app turned the DHT off
("Discovery policy" below), so the app's own client asked the DHT and the relays. iOS 27.2.1 on 22 December, 27.3.1 on
23 December.

The screen's runs. "Route" is (a), on the app's own client; the other two are the separate probes:

| Network, state | Route, status, request | DHT only | Relays only |
|---|---|---|---|
| Public Wi-Fi, 22 Dec 16:24 | domain, 200, 223 ms | no responses, 2131 ms | found, 2445 ms |
| Mobile data, fresh start, 22 Dec 16:26 | direct, 200, 315 ms | found, 4007 ms | found, 3092 ms |
| Mobile data, same process after about 12 min in the background, 22 Dec 16:39 | direct, 200, 290 ms | no responses, 2001 ms | found, 3204 ms |
| The same process again, 22 Dec 16:42 | direct, 200, 309 ms | no responses, 2001 ms | found, 2628 ms |
| Mobile data, after a force-quit, 22 Dec 16:42 | direct, 200, 327 ms | found, 3853 ms | not recorded |
| Home Wi-Fi, fresh start, 23 Dec 15:48 | direct, 200, 255 ms | found, 3757 ms | found, 2937 ms |
| Home Wi-Fi, same process after about 15 min in the background, 23 Dec 16:11 | direct, 200, 1236 ms | no responses, 2001 ms | found, 3214 ms |

CPU of the 23 December process, app untouched (Debug build of `main`, Time Profiler over USB):

| State | Process CPU, % of one core | Its two "Mainline Dht actor thread" threads |
|---|---|---|
| Fresh start | 0.21 | 0.11 and 0.09 |
| Just back from about 15 min in the background, phone locked | 197.3 | 98.7 and 98.6 |
| About 2.5 min later | 197.9 | 99.0 and 98.9 |
| After the diagnostics ran again, about 5 min after coming back | 197.8 | 98.9 and 98.9 |

After a background period the DHT probe got no answer while the relay probe still found the record, and the DHT threads
used a full core each. In that process this had not ended about 5 minutes after coming back; force-quitting the app ends
it. About 30 % of each thread's time was in `recvfrom`, which fits a UDP socket that iOS closed and the DHT library
(mainline 8.0.1) never replaces.

What this does not show:

- The socket's error was not seen, so that cause is likely, not proven.
- Which thread belongs to which client. One is probably the app's own client and the other the DHT probe, so normal use,
  without the screen, probably cost one core. That was not measured.
- Release builds, background periods shorter than about 12 minutes, and whether the DHT node recovers later than about
  5 minutes.
- Why the DHT did not answer on the public Wi-Fi: it is one run, and its state (fresh or not) was not recorded.
- The app with relays only on a phone after a background period.

## What would need code in this repository

The errors for a missing record and an unreachable homeserver (claims 5 and 7) are in the crate: see "Typed errors" below.

1. Discovery modes (DHT only, relays only, custom relays) need only crate code: the SDK's builder options
   (`no_relays`, `no_dht`, `relays`) already give working clients (claims 1 and 2). This is N1's `NetworkPolicy`, now
   in the crate (see "Discovery policy" below); the iPhone app sets it to relays only for now.
2. A route report can tell direct from domain from a request's URL, but only for requests whose URL the crate sees.
   The crate now has one for its own request (see "Route report and discovery probes" below). A
   public read's response URL has the domain as its host after a fallback and `_pubky.<owner>` over PubkyTLS (claim 4
   asserts both). A storage request the crate builds with `request_async` has the homeserver's key as its host over
   PubkyTLS, before it is sent (claim 3). Which PubkyTLS host appears depends on the request, so a report has to accept
   either form. The exchange, refresh, sign-out and `/info` probe are built and sent inside the SDK, and the crate never
   sees their URLs or responses (claim 6), so a report cannot show their route from URLs.

## What would need a change in the SDK or pkarr

1. A client option that refuses the domain fallback ("direct only"). Today the SDK falls back whenever the TCP probe of
   the direct endpoint fails (claim 4), and the grant exchange, refresh, sign-out and `/info` probe then go to the
   domain without passing through the crate (claim 6). A crate-side check could hold back writes only.
2. Lookup errors that survive the request path: inside a request every failed lookup arrives as the same
   `CouldNotResolveHost`, so `RecordUnresolved` covers both "no record" and "nobody answered" (claim 7, restore and
   public read), and a phone that is offline usually gets it too. pkarr also reports DHT and relay failures alike; which
   source answered can be known only when the client has one source (claims 1 and 2).
3. A distinct error for a user with no record at the grant exchange, rather than a validation error (claim 7, sign-in).
   The crate works around it ("Typed errors" below), but that rests on reading the SDK's source, not on its API.
4. The status or cause of a failed bearer refresh. The SDK redacts it (`CredentialRefresh`), so a refresh that could not
   reach the homeserver stays `Network`.

## Typed errors

Stage N1, second part. `AppError` splits two cases out of `Network` (`src/auth.rs`, `transport_error` and
`approval_error`), by the types in the error and never by its text:

| Error | When |
|---|---|
| `RecordUnresolved` | pkarr's `CouldNotResolveHost` in a transport error's source chain, any `Error::Pkarr`, and a sign-in whose user has no homeserver record. |
| `HomeserverUnreachable` | The lookup succeeded, then connecting failed or timed out, or the TLS handshake was refused (`RequestErrorKind::Connection`, `Timeout`, `TlsVerification`). |
| `Network` | Everything the crate cannot tell apart: a failed bearer refresh (the SDK redacts it), a body cut short, an upload whose connection was lost or that the crate's own watchdog stopped, the crate's own time limits on the migration's first reads, a client that could not be built, Android's closed TLS gate, and transport failures of the sign-in relay. |

None of the three is terminal. The apps keep the credential and the saved session on each of them alike, and show the
same text for each. Only `AuthRejected` ends a session.

**Sign-in.** `await_approval` polls the relay, looks up the user's homeserver and sends it the grant, and one SDK error
type covers all three. `approve` reads it with `approval_error`:

- A transport failure is the homeserver's only when the failed request is the exchange: its path is
  `/auth/grant/session` and its origin is not the relay's. Any other is `Network`, and so is one with no URL. A relay on
  the homeserver's own origin therefore stays `Network` too.
- `RequestError::Validation` is the user's missing record. In the SDK source (pubky 0.20.0) the approval path can return
  it from two places. One is the exchange's lookup, `Pkdns::require_homeserver_of` (`actors/auth/grant/flow.rs`,
  `exchange_for_credential`), when it finds no packet or a packet with no `_pubky` record. The other is the relay
  listener, for a relay URL addressed by a key (`classify_transport_host` and `prepare_storage_addressing` in
  `client/http_targets/`), and only when that relay cannot work: a `pubky`-prefixed host, or a key host with a
  `/storage/` path. Such a relay also reads as `RecordUnresolved`, which is accepted: it is retryable, and neither app
  can configure one. An ordinary path on a key's host is not affected.
- At a restore the same variant is a malformed stored secret, and stays `AuthRejected`.

A bump of the SDK has to check those two places again.

## Discovery policy

Stage N1, first part: how the app's client looks records up, chosen by the app. The code is
`rust/pubky-app-specs-ffi/src/network.rs`, which holds everything about the policy so that it can move if the app adopts
pubky-core-ffi. The settings that will use it are later stages (N2 on iOS, N4 on Android). It
chooses discovery only, never the transport: there is no
"direct only" (see "What would need a change in the SDK or pkarr", item 1).

**What the apps use.** The iPhone app sets relays only, with an empty list (pkarr's default relays), in every build
configuration, as a temporary measure decided on 23 December 2026: after a background period the DHT node used a full core
until the app was force-quit ("On an iPhone" above). The policy and what brings the DHT back (a DHT library that recovers
its socket, retested on a phone after a background period) are in `PubkyApp/SDK/DiscoveryPolicy.swift`;
`AppDependencies.start()` sets it before the session model starts, so before any client is built. If setting it failed, the
app would log that and start on the crate's default. The Android app sets nothing and keeps the default, automatic.

| Export (Swift name; Kotlin) | What it is |
|---|---|
| `DiscoveryMode` (`.automatic`, `.dhtOnly`, `.relaysOnly`; `AUTOMATIC`, `DHT_ONLY`, `RELAYS_ONLY`) | Where PKARR records are looked up. |
| `NetworkPolicy(discovery:relays:)` | A mode and a list of relay URLs. An empty list means pkarr's default relays. |
| `setNetworkPolicy(policy:)` (`setNetworkPolicy`) | Makes the policy the app's. Throws `AppError`; returns nothing. |

| Mode | DHT | Relays |
|---|---|---|
| Automatic | pkarr's default bootstrap nodes | the list, or pkarr's defaults (`https://pkarr.pubky.app`, `https://pkarr.pubky.org`) when it is empty |
| DHT only | pkarr's default bootstrap nodes | none. The list is not used, but it is still checked, so a settings screen can keep it |
| Relays only | none: no DHT node, no UDP socket for it | the list, or pkarr's defaults when it is empty |

Only the sources change. Bootstrap nodes, timeouts, caches and everything else stay pkarr's and the SDK's defaults.

**Defaults.** With no policy ever set, the client is exactly the SDK's default, `PubkyHttpClient::new()`: automatic,
pkarr's default bootstrap nodes and default relays, built on first use, one per process. That is what the Android app
gets today, except that on Android relay requests, in every mode and in the relay probe, check the relay's certificate
against roots bundled in the library ([architecture.md](architecture.md), `src/relay_tls.rs`). `NetworkPolicy(discovery: .automatic, relays: [])` is the same policy, and setting it changes nothing.

**Checks.** Every relay in the list must be an `https://` URL with a host and no user name, password, query or
fragment, and must be written as one: the text starts with `https://` (the scheme in any case), the host follows at once
(not `/` or `\`, and no `@` before the path), and it holds no backslash, whitespace or control character anywhere. The
URL parser would otherwise repair `https:relay.example`, `https:///relay.example` or backslashes, and drop tabs,
newlines, surrounding spaces and an empty user name or password (`https://@relay.example`). An `@` in the path is fine.
Anything else is `AppError.validation`, whatever the mode, and nothing changes. The message is fixed text and never
repeats what was typed. Relays are compared after parsing: two spellings of the same URL, or a repeated one, are one
relay, and the same relays in another order make another policy. Equal policies build the same client, but not the
reverse: an empty list and pkarr's two default relays listed explicitly build the same client and are still different
policies, so setting one after the other builds a new client. There is no limit on the list's length yet; it is decided
with the settings screen.

**When it takes effect.** The policy is app-wide, not per account, and the crate does not store it: the app keeps it and
passes it on every launch. The crate holds the client in one slot and never rebuilds it by itself. Each call that needs
a client takes the one in the slot.

| Case | What `setNetworkPolicy` does |
|---|---|
| No client built yet (at start) | Stores the policy and builds nothing. The first call that needs a client builds it with this policy. This is how the app applies its saved policy: before its first network call and before it restores a session. |
| A client exists, the policy is different | Builds a new client at once and puts it in the slot. Every call that starts afterwards gets the new client. |
| The same policy as the current one | Nothing: the client and its caches (PKARR records, connections, the SDK's transport choices) stay. |
| An invalid policy | `AppError.validation`. The previous policy and client stay. |
| The new client cannot be built | `AppError.network`. The previous policy and client stay; setting it again tries again. |
| On Android before `RustPlatform.nativeInit` | With no client yet: the policy is stored, nothing is built. With a client (not possible in the app, which initialises first): `AppError.network`, nothing changes. |
| Several callers at once | The slot has one lock, and every build happens under it before anything in the slot changes. Each call gets either the old client or the new one, whole, and the slot always holds the client of its policy. |
| A slow build | Building a client can block its thread for a while: the DHT node resolves its bootstrap host names with a blocking lookup, which the system bounds, not the crate. The slot is taken and replaced off the runtime (`tokio::task::block_in_place`), the wait for its lock included, so a caller that builds or waits does not hold up the crate's other calls (live sessions, timers, cancellation). Calls that need a client wait for the build. |

A call or a session that already holds the old client keeps it until it is done with it: a session restored before the
change, a grant flow started before it (its approval included), a public read or route report in flight. So a sign-out
still revoking in the background is unaffected, and nothing is swapped under a session in use. That is also why a
change made while signed in waits for the next launch: until the session is dropped, its requests use the old client
while new calls (public reads, the route report) use the new one. The app decides when: at once from the sign-in and
restore-failed screens, so that Retry and Sign in use the new policy in the same process, and at the next launch for a
change made while signed in. The discovery probes ("Route report and discovery probes") are separate clients, each with
one source and pkarr's defaults, and the policy does not change them.

`restoreSession` now also takes the app's client under the caller's cancel token, as the restore after it already did:
a restore cancelled before that point answers `Cancelled` and builds nothing. Taking the client cannot stop half-way (it
is synchronous, with no await inside), so a cancelled caller never leaves the slot empty, or holding a client of another
policy, for the callers after it. A caller cancelled while its build runs gets the client or `Cancelled`, and the slot
keeps the client the build made.

**What it cannot promise.**

- It chooses where records are looked up, not how the homeserver is reached. With a record that has a domain endpoint,
  the SDK still falls back to the domain when the direct endpoint does not answer (claims 4 and 6), whatever the mode.
- DHT only needs UDP to reach the DHT. On a network that blocks it, every lookup that needs the DHT fails (a fresh
  record already in the client's cache can still answer), and nothing falls back to a relay.
- On an iPhone, a DHT node (DHT only, or automatic) stopped answering after the app was in the background. It had not
  recovered about 5 minutes after coming back; only a new process did ("On an iPhone" above). In automatic mode the
  relays still answer, but the node's CPU use stays.
- Relays only depends on the relays answering. A relay sees which keys the app looks up and from which address. It cannot
  forge a record (records are signed and pkarr checks them), but it can withhold one or serve an older one.
- Automatic does not say which source answered (claim 2's limit, and the route report's).
- A failed lookup is `RecordUnresolved` in every mode, whether there is no record or the chosen source did not answer. It
  does not say which source failed.
- A replacement takes effect for calls that start afterwards, not for anything that holds the old client (above). The
  old client, with its DHT socket, lives until the last holder lets go of it.
- The results below come from the local testnet only: none of these tests ran on a phone or against the public DHT, the
  default relays or a real homeserver. The runs on a phone are under "On an iPhone" above, and none of them had this policy
  set to relays only.

What the tests show. Unit tests in `network.rs` (the ordinary set), with no client built and no network: the checks, how
each mode changes the SDK's builder, and the slot's rules, on a slot of stand-in clients. Two more, for Android's relay
client, build real clients that ask relays on 127.0.0.1 only: `every_client_asks_relays_through_the_relay_client` in
`network.rs` and `a_probe_asks_relays_through_the_relay_client` in `route_report.rs`. Testnet tests in
`auth::testnet::networking::policy`, on a slot of their own whose base is the testnet's builder (the app's slot would
reach the public network), under the same proxy and loopback guards as the rest of this document. The testnet's relay is
plain `http://` on loopback, which the exported checks refuse, so the tests that name it use a constructor compiled only
into the tests.

| What was tested | Result | Test |
|---|---|---|
| No policy set. | The app's slot holds the default policy, which leaves the SDK's builder exactly as `PubkyHttpClient::builder()` makes it (default bootstrap, default relays). A slot builds nothing until its first call, then gives every call that one client. | `with_no_policy_set_the_client_is_the_sdks_default_built_once_and_lazily` |
| Each mode on the SDK's builder. | DHT only: no relays. Relays only: no DHT, and pkarr's default relays or the list. Automatic with a list: the DHT and the list. | `each_mode_changes_only_its_sources` |
| Relay URLs. | `https://` with a host is accepted, the scheme in any case. `http://`, other schemes, no host, credentials, a query, a fragment, text that is not a URL, and text the URL parser would repair or trim (`https:relay…`, `https:/relay…`, `https:///relay…`, `https://@relay…`, backslashes, spaces, tabs, newlines, a no-break space, control characters) are `Validation`, in every mode. | `only_https_relays_with_a_host_are_accepted`, `a_policy_is_compared_by_the_client_it_builds` |
| Set before the first client; the same policy again; an invalid policy; a failed build; a failed first build; the TLS gate closed. | As in the table above. | `a_policy_set_before_the_first_client_is_built_with_it`, `setting_the_same_policy_again_keeps_the_client`, `an_invalid_policy_leaves_the_previous_policy_and_client`, `the_exported_entry_point_refuses_an_invalid_policy`, `a_failed_build_leaves_the_previous_policy_and_client`, `a_failed_first_build_is_tried_again`, `nothing_is_built_while_the_tls_gate_is_closed` |
| A holder of the old client; two writers and six readers at once; 64 callers, a third of them cancelled; a caller cancelled while its build is held, then released. | The holder keeps the old client. Every reader gets a whole client built for a policy that was set, and the slot ends with its policy's client. A cancelled caller builds nothing or finishes its build, and the slot still serves a client; a build cancelled half-way finishes, and its client is the one the next caller gets. | `a_caller_holding_the_old_client_keeps_it`, `concurrent_callers_see_either_the_old_client_or_the_new_one`, `a_cancelled_caller_leaves_the_slot_whole`, `a_caller_cancelled_during_its_build_leaves_the_built_client` |
| On a two-worker runtime like the crate's, one caller held in a build and another waiting for the lock. | A timer and a task unrelated to the slot finish while the build is held; both callers then get the one client built. | `a_slow_build_does_not_stall_the_runtime` |
| DHT only, with the testnet's relay running, and a record published over the DHT only. | The client has no relay. It finds the user's homeserver, and a public read succeeds. | `dht_only_policy_resolves_a_fresh_record_with_no_relay` |
| Relays only, with the testnet's relay as the list. | The client has no DHT and that one relay. It finds the same kind of record through the relay, and a public read succeeds. | `relays_only_policy_resolves_through_the_testnet_relay_without_the_dht` |
| A session restored on the slot's client, then the policy replaced with relays only through one relay that refuses connections, then with DHT only. | The replacement is built at once. A fresh record is not found on the new client (`RecordUnresolved`) and is found on the old one. The session writes, reads and signs out on the old client, and its grant is then refused (`AuthRejected`). After the second replacement the next client finds the record. | `after_a_replacement_new_calls_use_the_new_client_and_a_held_session_signs_out` |

Each check was seen to fail when the behaviour under it was broken: with the default policy turning off the relays, and
with a slot that builds on every call instead of once (the default-policy test); with `http://` relays accepted, with
`setNetworkPolicy` skipping the checks, and with the policy stored before its client is built (the invalid-policy,
failed-build and TLS-gate tests); with a replacement built but not put in the slot, and with one left to the next call
instead of built at once (the replacement test); and with DHT only keeping the relays, and relays only keeping the DHT
(the two testnet discovery tests). The same holds with the client built on the runtime's own worker (the slow-build
test: the timer never ran while the build was held), with the check on a relay's text removed (the relay test), and with
a built client not kept in the slot (the test that cancels a caller during its build).

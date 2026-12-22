# Networking: discovery and transport

How the app finds a homeserver (PKARR over the Mainline DHT or a PKARR relay) and how it reaches it (PubkyTLS to the
key, or the fallback to a domain), measured with the SDK as the app ships it: `pubky` 0.20.0 and `pkarr` 9.0.0. These
are the crate tests of stage N0 of the native networking plan. No behaviour of the app changed to get them.

**Scope of these results.** Every crate test result below comes from a local test network on one Linux machine:
pubky-testnet 0.20.0's DHT, PKARR relay, HTTP relay and homeserver, all on loopback. The "domain" is `localhost`, served
over HTTPS under a test CA. None of the crate tests ran on a phone, on Wi-Fi or mobile data, or against the public DHT,
public relays or a real homeserver, and timings from loopback say nothing about real networks and are not recorded as
results. The only results from the real network are the simulator runs of the debug screen, recorded under "Network
diagnostics screen" below.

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
| 5 | A record for key A that points at a server holding key B (the testnet's real homeserver). | Holds: the handshake is refused and the SDK reports `RequestErrorKind::TlsVerification`, which is what shows the refusal. The crate reports the public read and the restore as `AppError::Network`, the same as a server that does not answer. Server B's grant-session count also did not change, but that proves little on its own: B would reject this grant even if it arrived. | `homeserver_presenting_another_key_is_refused` |
| 6 | Both endpoints, the direct one refusing connections: every request that reached the domain during sign-in, a forced refresh, a write and sign-out (table below). | Every homeserver request went to the domain, including those the SDK builds and sends itself. | `domain_fallback_carries_exchange_refresh_write_and_sign_out` |
| 7 | Missing records: a user key with no record at sign-in, a homeserver key with no record at restore, and a public read of a user with no record. | **Sign-in is reported as `AuthRejected`**, the terminal "grant rejected", although nothing was wrong with the grant. The plan expected this and treats it as a defect to fix in N1. Restore and the public read are `Network`, the same as a homeserver that does not answer; a missing record is never `NotFound`. | `missing_user_record_is_auth_rejected_at_sign_in_and_network_elsewhere` |

No claim turned out false. The one result that is wrong for users is claim 7 at sign-in: it is asserted as it behaves
today, and the test says so.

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
| `routeReport(homeserver:)` | On the app's own client: the homeserver key's HTTPS endpoints, one request started, the transport the SDK chose for it, whether its answer came from another URL, timings. |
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
- It never says whether the DHT or a relay answered: the app's client asks both and pkarr does not say which.
- It sends no `Authorization` or `Cookie` header (the SDK's client keeps no cookies) and no body; to a domain the SDK adds
  `pubky-host: <key>`, as for any request it sends there. `/` is not a `/storage/…` path, so no `/info` probe is sent.
- The request's `send()` (the connection, any redirects and the last response's headers) may take at most 30 s; the
  app's client has no request timeout of its own. The limit does not cover the endpoint lookup or the SDK's transport
  choice before it, so a report can take longer in all.
- `Unresolved` cannot tell "no record" from "nobody answered": the lookup it uses yields endpoints or nothing.

**The probes** each ask one source, which is how their answer says where it came from. The caller creates one per
source and keeps it for the life of the process; a probe is built only when asked for, never by the crate on its own.
A DHT probe that still finds a record after the app has been in the background shows its DHT socket recovered, which a
lookup on the app's own client cannot show, because a relay answer would hide it. The outcome is pkarr's: `found`,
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
   client also asks relays and a relay answer would hide a dead DHT socket.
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

## What would need code in this repository

1. A sign-in whose user has no record must not end as `AuthRejected` (claim 7). In the approval path the SDK reports it
   as `RequestError::Validation`, which `restore_error` maps to `AuthRejected` because a malformed stored secret uses the
   same variant. Reading the SDK source (pubky 0.20.0), the approval path can return `RequestError::Validation` from two
   places:
   - The exchange's homeserver lookup, `Pkdns::require_homeserver_of` (`actors/auth/grant/flow.rs`,
     `exchange_for_credential`), when the user's lookup finds no packet (pkarr's `ResolveError::NotFound`) or finds a
     packet with no `_pubky` record. A `_pubky` record whose target is not a key is a `Pkarr` error instead, and so is a
     lookup that fails for any other reason.
   - The relay listener, whose polls go through `cross_request`: `classify_transport_host`
     (`client/http_targets/mod.rs`) rejects a relay URL whose host is a `pubky`-prefixed key, and
     `prepare_storage_addressing` (`client/http_targets/storage.rs`) rejects one whose host is a key and whose path is a
     malformed `/storage/…` path. The crate passes the relay URL to the SDK after parsing it only as a URL.

   So `approve` can map `RequestError::Validation` to a lookup error of its own without reading message text only if it
   first rules out the relay case, for example by refusing such a relay URL when the flow starts. This is the
   `RecordUnresolved` error planned in N1.
2. A missing homeserver record at restore and a missing user record on a public read are `Network` (claim 7). N1's split
   of `Network` into `RecordUnresolved` and `HomeserverUnreachable` can find the failed lookup in the transport error's
   source chain (`CouldNotResolveHost`), as planned.
3. A homeserver presenting another key is `Network` (claim 5). The SDK already classifies it as
   `RequestErrorKind::TlsVerification`; the crate can map that to its own error instead of `Network`.
4. Discovery modes (DHT only, relays only, custom relays) need only crate code: the SDK's builder options
   (`no_relays`, `no_dht`, `relays`) already give working clients (claims 1 and 2). This is N1's `NetworkPolicy`.
5. A route report can tell direct from domain from a request's URL, but only for requests whose URL the crate sees.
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
2. Lookup errors that survive the request path: inside a request a missing record arrives as a transport error, so the
   crate cannot tell "no record" from "nobody answered" (claim 7, restore and public read). pkarr also reports DHT and
   relay failures alike; which source answered can be known only when the client has one source (claims 1 and 2).
3. A distinct error for a user with no record at the grant exchange, rather than a validation error (claim 7, sign-in).
   The crate can work around it (item 1 above), but that rests on reading the SDK's source, not on its API.

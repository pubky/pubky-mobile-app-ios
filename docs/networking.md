# Networking: discovery and transport

How the app finds a homeserver (PKARR over the Mainline DHT or a PKARR relay) and how it reaches it (PubkyTLS to the
key, or the fallback to a domain), measured with the SDK as the app ships it: `pubky` 0.20.0 and `pkarr` 9.0.0. These
are the crate tests of stage N0 of the native networking plan. No behaviour of the app changed to get them.

**Scope of these results.** Every result below comes from a local test network on one Linux machine: pubky-testnet
0.20.0's DHT, PKARR relay, HTTP relay and homeserver, all on loopback. The "domain" is `localhost`, served over HTTPS
under a test CA. Nothing here was run on a phone, on Wi-Fi or mobile data, or against the public DHT, public relays or a
real homeserver. Timings from loopback say nothing about real networks and are not recorded as results.

The tests are in `rust/pubky-app-specs-ffi/src/auth/testnet/networking.rs`, in the `auth::testnet::` set that the
`rust-linux` CI job runs on one thread with PostgreSQL. To run them alone, in `rust/pubky-app-specs-ffi`, with a
disposable PostgreSQL as in that job:

```sh
TEST_PUBKY_CONNECTION_STRING=postgres://pubky_test@127.0.0.1:5432/postgres \
  cargo test --locked --lib auth::testnet::networking -- --test-threads=1 --nocapture
```

Each test checks that the clients it uses reach only loopback: DHT bootstrap nodes on 127.0.0.1 and relays, if any, on
127.0.0.1 or `localhost`, never pkarr's default relays and never an unset bootstrap list, which mainline replaces with the
public bootstrap nodes. `loopback_check_refuses_the_default_network` shows that check fails on the SDK's default client.

## Results

| # | What was tested | Result | Test |
|---|---|---|---|
| 1 | A client with the testnet's DHT bootstrap nodes and relays disabled, while a PKARR relay runs, resolves a user record published over the DHT only, then the homeserver's record, and a public read through the crate's `public_get` path succeeds. | Holds. | `dht_only_client_resolves_a_fresh_record` |
| 2 | A client with the DHT disabled and only the relay from `Testnet::create_pkarr_relay()` (pkarr's default 5 s relay timeout) resolves the same kind of record. The record was published over the DHT only, so the relay found it on the DHT. The same public read succeeds. | Holds. | `relay_only_client_resolves_a_fresh_record` |
| 3 | A homeserver started with `config.pkdns.icann_domain = None`. Its record has one HTTPS endpoint, direct (target `.`), and no domain endpoint. Through the crate's own entry points: the grant exchange for a sign-in and a sign-up link, restore, a forced refresh, the SDK's refresh after a stale bearer, put, get, the HEAD before an upload, streamed upload, list, public get and list, delete, the migration engine and sign-out. Requests go to the key itself over PubkyTLS. | Holds: every call succeeds. | `every_storage_call_works_on_a_homeserver_without_a_domain` |
| 4 | A homeserver record with a direct endpoint that refuses connections and a domain endpoint (`localhost`, HTTPS under a test CA added with `add_root_certificates_pem`). A public read through the crate is answered through the domain: `GET /info`, then `GET /storage/<owner>/pub/…`, and nothing else. | Holds. The direct port refused at once, so the SDK's 1.5 s TCP probe ended early. A direct endpoint that drops packets instead was not tested. | `unreachable_direct_endpoint_falls_back_to_the_domain` |
| 5 | A record for key A that points at a server holding key B (the testnet's real homeserver). | Holds: the handshake is refused and the SDK reports `RequestErrorKind::TlsVerification`. No exchange reached server B (its grant-session count did not change). The crate reports the public read and the restore as `AppError::Network`, the same as a server that does not answer. | `homeserver_presenting_another_key_is_refused` |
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
| Ring's approval (`approve_auth`) | None: the approval goes to the sign-in relay only. |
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
therefore publish the homeserver's record themselves, signed with its key, after it has started: a direct endpoint on a
closed loopback port and a `localhost` endpoint on the port of a small HTTPS server in the test. That server terminates
TLS with the test CA's `localhost` certificate (copied from pubky 0.20.0's own test certificates into
`rust/pubky-app-specs-ffi/fixtures/tls/`), records each request and forwards it to the homeserver's plain-HTTP listener,
as a reverse proxy in front of a real homeserver would.

## What would need code in this repository

1. A sign-in whose user has no record must not end as `AuthRejected` (claim 7). In the approval path the SDK reports it
   as `RequestError::Validation`, which `restore_error` maps to `AuthRejected` because a malformed stored secret uses the
   same variant. Reading the SDK source, the approval path returns that variant only for the missing record
   (`Pkdns::require_homeserver_of`), so `approve` can map it to a lookup error of its own without reading message text.
   This is the `RecordUnresolved` error planned in N1.
2. A missing homeserver record at restore and a missing user record on a public read are `Network` (claim 7). N1's split
   of `Network` into `RecordUnresolved` and `HomeserverUnreachable` can find the failed lookup in the transport error's
   source chain (`CouldNotResolveHost`), as planned.
3. A homeserver presenting another key is `Network` (claim 5). The SDK already classifies it as
   `RequestErrorKind::TlsVerification`; the crate can map that to its own error instead of `Network`.
4. Discovery modes (DHT only, relays only, custom relays) need only crate code: the SDK's builder options
   (`no_relays`, `no_dht`, `relays`) already give working clients (claims 1 and 2). This is N1's `NetworkPolicy`.
5. A route report can tell direct from domain from the final URL of a request: its host is the key for PubkyTLS and the
   domain after a fallback (claims 3 and 4).

## What would need a change in the SDK or pkarr

1. A client option that refuses the domain fallback ("direct only"). Today the SDK falls back whenever the TCP probe of
   the direct endpoint fails (claim 4), and the grant exchange, refresh, sign-out and `/info` probe then go to the
   domain without passing through the crate (claim 6). A crate-side check could hold back writes only.
2. Lookup errors that survive the request path: inside a request a missing record arrives as a transport error, so the
   crate cannot tell "no record" from "nobody answered" (claim 7, restore and public read). pkarr also reports DHT and
   relay failures alike; which source answered can be known only when the client has one source (claims 1 and 2).
3. A distinct error for a user with no record at the grant exchange, rather than a validation error (claim 7, sign-in).
   The crate can work around it (item 1 above), but that rests on reading the SDK's source, not on its API.

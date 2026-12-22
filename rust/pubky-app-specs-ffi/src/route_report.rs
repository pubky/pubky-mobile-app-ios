//! Read-only network diagnostics, through UniFFI: the route report and the two single-source discovery probes. They
//! measure; nothing the app does to discover, connect, sign in, store or report errors goes through them.
//! docs/networking.md, "Route report and discovery probes", has what they return and their limits.
//!
//! The report runs on the app's current client (`crate::network::http_client`, built with the app's discovery policy),
//! so it sees what the app's own requests see: the same PKARR cache and the SDK's per-host transport choice, cached for
//! 60 s. It also leaves them as any request of the app's would: a report that ran the SDK's TCP probe leaves that choice cached for the app's next request. It starts one
//! `GET /` to the homeserver with no `Authorization` header and no body. The SDK's client keeps no cookies, so none is
//! sent either. `/` is not a `/storage/…` path, so the SDK sends no `/info` feature probe for it. The SDK may add a
//! `pubky-host` header naming the homeserver's key, as it does for any request it sends to a domain.
//!
//! The client follows redirects, as it does for every request: neither pubky 0.20 nor reqwest has a setting for one
//! request, and a separate client would not share the caches the report is there to read. A redirect therefore means
//! more requests, to wherever it points (reqwest drops `Authorization` and `Cookie` on a hop to another host). So the
//! route is read from the URL the SDK built, which is its transport choice, and the URL the last response came from is
//! reported beside it. `redirected` says only that those two differ: it cannot tell that no redirect happened.
//!
//! None of these calls takes a cancel token. Once started, a call runs to its end, bounded by pkarr's timeouts and the
//! report's own limit, even after the Swift task awaiting it is cancelled: a caller that no longer wants the result
//! ignores it.
//!
//! On the app's client the DHT and the relays are asked together, and pkarr does not say which one answered, so the
//! report never claims a source. Each probe is a PKARR client with one source only, which is how its answer says which
//! one answered. A probe is created only when the caller asks for one, and is meant to be kept for the life of the
//! process: a DHT probe that still resolves after the app was in the background shows its DHT socket recovered.
//!
//! As everywhere in the crate, nothing here logs, and every error is built from fixed text.

use crate::auth::{invalid, work, AppError, CancelToken, Result};
use crate::network::http_client;
use crate::platform::{TlsGate, TLS};
use futures_util::StreamExt;
use pubky::pkarr::{
    self,
    dns::rdata::{RData, SVCParam},
    errors::ResolveError,
    extra::endpoints::Endpoint,
    ResolvePolicy, SignedPacket,
};
use pubky::PubkyHttpClient;
use std::{
    net::{IpAddr, Ipv4Addr, Ipv6Addr},
    sync::Arc,
    time::{Duration, Instant},
};

/// The path the report requests: the homeserver's root, which answers without a session. Not `/info`, which the SDK
/// sends itself before a storage request, and not a `/storage/…` path, which would make it send one.
const REPORT_PATH: &str = "/";

/// How long the report's `send()` may take: the connection, any redirects and the last response's headers. It does not
/// cover the endpoint lookup or the SDK's transport choice, which come before it. The app's client has no request
/// timeout, so without this a direct endpoint that drops packets would hold the report until the operating system gives
/// up on the connection.
const REPORT_REQUEST_LIMIT: Duration = Duration::from_secs(30);

/// One HTTPS endpoint of a homeserver's record.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum RouteEndpoint {
    /// PubkyTLS to the key itself, at the addresses in the record (its A and AAAA records) and the endpoint's port.
    Direct {
        addresses: Vec<String>,
        port: Option<u16>,
    },
    /// Ordinary HTTPS to a domain name, resolved by the system's DNS.
    Domain { name: String, port: Option<u16> },
}

/// The transport the SDK chose for the report's request, read from the URL it built (not from where a redirect led).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum RouteKind {
    /// To the homeserver's key, over PubkyTLS.
    Direct,
    /// To this domain, over ordinary HTTPS.
    Domain { name: String },
    /// The SDK built a request to the key itself, but no endpoint was found for it and no answer came: no record, or
    /// nobody answered. Also when the SDK built no request at all.
    Unresolved,
}

/// Why the report's request got no answer. A category only: no URL, address or error text.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RouteFailure {
    /// No response headers within the report's limit (30 s), or a transport deadline.
    Timeout,
    /// The connection failed: refused, unreachable, a name that did not resolve (a key with no record included), or a
    /// TLS handshake that failed for a reason other than the certificate.
    Connection,
    /// The server's certificate was refused: for a key, it presented another key.
    TlsVerification,
    Other,
}

/// What one route report found for a homeserver key.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct RouteReport {
    /// The key asked about, bare z-base32.
    pub homeserver: String,
    /// The HTTPS endpoints in the key's record, as the app's client resolved them (its cache first, as the SDK does).
    /// Empty when no record, or no endpoint in it, was found. Endpoints of the same priority come in random order.
    pub endpoints: Vec<RouteEndpoint>,
    pub lookup_ms: u64,
    pub route: RouteKind,
    /// The URL the SDK built for the request, which `route` is read from. `None` only when it built none.
    pub url: Option<String>,
    /// The URL of the last response, when one came. After redirects it is where they ended, which can be `url` again.
    pub final_url: Option<String>,
    /// Whether the last response came from a URL other than `url`: `status` and `final_url` are then another URL's
    /// answer, not the homeserver's own at `url`. `false` does not mean no redirect was followed: a chain that ends
    /// back at `url` reports `false`, and so does one that fails part-way, which leaves no response and no `final_url`.
    pub redirected: bool,
    /// The HTTP status of the last response, when one came. Any status counts as an answer.
    pub status: Option<u16>,
    /// Why no response came, when none did.
    pub failure: Option<RouteFailure>,
    /// From the start of the request to the last response's headers. It includes the SDK's own endpoint lookup and its
    /// transport choice: when the record has both kinds of endpoint and no choice is cached, a TCP probe of each direct
    /// address in turn, each for up to 1.5 s. Then the connection, any redirects and the answer. Only that last part,
    /// `send()`, is held to the report's 30 s limit.
    pub request_ms: u64,
}

/// The one source a discovery probe asks.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DiscoverySource {
    /// The Mainline DHT, from its default bootstrap nodes. No relay.
    Dht,
    /// pkarr's default relays. No DHT.
    Relays,
}

/// How a probe's lookup ended: pkarr's `ResolveError`, one case for each of its variants but the last two, which share
/// `InvalidResponses`. The meanings are pkarr's.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ProbeOutcome {
    Found,
    /// No record was found for the key.
    NotFound,
    /// The DHT lookup queried no node.
    NoDhtNodesQueried,
    /// No DHT node or relay answered.
    NoResponses,
    /// Answers came, none of them usable.
    NoUsableResponses,
    /// Every answer was unexpected, or the newest item found is not a valid record.
    InvalidResponses,
}

/// One probe lookup.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ProbeResolution {
    pub outcome: ProbeOutcome,
    /// The HTTPS endpoints at the record's apex, as a homeserver publishes them. Empty unless found, and for a record
    /// that has none: a user's record names its homeserver in a `_pubky` record, not here.
    pub endpoints: Vec<RouteEndpoint>,
    pub elapsed_ms: u64,
}

/// A PKARR client that asks one source only, kept by its caller. Its lookups ignore every cache
/// (`ResolvePolicy::NetworkOnly`), so each one goes to the network.
#[derive(uniffi::Object)]
pub struct DiscoveryProbe {
    source: DiscoverySource,
    client: pkarr::Client,
}

/// A homeserver or user key, as bare z-base32 and nothing else: pkarr's own parser also takes URLs and `pk:` forms.
pub(crate) fn parse_key(input: &str) -> Result<pkarr::PublicKey> {
    let key = pkarr::PublicKey::try_from(input).map_err(|_| invalid())?;
    if key.to_z32() == input {
        Ok(key)
    } else {
        Err(invalid())
    }
}

fn millis(elapsed: Duration) -> u64 {
    u64::try_from(elapsed.as_millis()).unwrap_or(u64::MAX)
}

fn sorted(mut addresses: Vec<IpAddr>) -> Vec<String> {
    addresses.sort();
    addresses.dedup();
    addresses.iter().map(ToString::to_string).collect()
}

/// An endpoint from pkarr's resolver, which follows a target that is another key and yields only `.` and domains. A
/// direct endpoint's addresses come from the record itself; a domain is never looked up here.
fn from_resolved(endpoint: &Endpoint) -> Option<RouteEndpoint> {
    if endpoint.target() == "." {
        return Some(RouteEndpoint::Direct {
            addresses: sorted(
                endpoint
                    .to_socket_addrs()
                    .iter()
                    .map(|address| address.ip())
                    .collect(),
            ),
            port: endpoint.port(),
        });
    }
    endpoint.domain().map(|name| RouteEndpoint::Domain {
        name: name.to_string(),
        port: endpoint.port(),
    })
}

/// The HTTPS endpoints at a record's apex, read the way pkarr's resolver reads them, without following a target that is
/// another key (it is left out).
pub(crate) fn endpoints_in(packet: &SignedPacket) -> Vec<RouteEndpoint> {
    let addresses = sorted(
        packet
            .resource_records("@")
            .filter_map(|record| match &record.rdata {
                RData::A(a) => Some(IpAddr::V4(Ipv4Addr::from(a.address))),
                RData::AAAA(aaaa) => Some(IpAddr::V6(Ipv6Addr::from(aaaa.address))),
                _ => None,
            })
            .collect(),
    );
    packet
        .resource_records("@")
        .filter_map(|record| match &record.rdata {
            RData::HTTPS(https) => Some(&https.0),
            _ => None,
        })
        .filter_map(|svcb| {
            let target = svcb.target.to_string();
            let port = svcb.iter_params().find_map(|param| match param {
                SVCParam::Port(port) if *port > 0 => Some(*port),
                _ => None,
            });
            if target == "." || target.is_empty() {
                Some(RouteEndpoint::Direct {
                    addresses: addresses.clone(),
                    port,
                })
            } else if pkarr::PublicKey::try_from(target.as_str()).is_ok() {
                None
            } else {
                Some(RouteEndpoint::Domain { name: target, port })
            }
        })
        .collect()
}

/// The route from the URL the SDK built (`built`): its transport choice, whatever a redirect did afterwards. A domain
/// URL is the domain, whatever the report's own lookup found: the SDK looked up for itself, or used a choice it cached.
/// A URL to the key itself is also what the SDK builds when it finds no record, so without an endpoint and without an
/// answer it is unresolved.
pub(crate) fn classify(
    key: &str,
    endpoints_found: bool,
    answered: bool,
    built: Option<&reqwest::Url>,
) -> RouteKind {
    let Some(host) = built.and_then(|url| url.host_str()) else {
        return RouteKind::Unresolved;
    };
    if host == key || host.strip_prefix("_pubky.") == Some(key) {
        if endpoints_found || answered {
            RouteKind::Direct
        } else {
            RouteKind::Unresolved
        }
    } else {
        RouteKind::Domain {
            name: host.to_string(),
        }
    }
}

fn route_failure(error: &reqwest::Error) -> RouteFailure {
    use pubky::errors::RequestErrorKind as Kind;
    match Kind::from_transport(error) {
        Kind::Timeout => RouteFailure::Timeout,
        Kind::Connection => RouteFailure::Connection,
        Kind::TlsVerification => RouteFailure::TlsVerification,
        _ => RouteFailure::Other,
    }
}

pub(crate) async fn route_report_with_client(
    homeserver: pkarr::PublicKey,
    client: PubkyHttpClient,
) -> Result<RouteReport> {
    work(CancelToken::new(), async move {
        let key = homeserver.to_z32();
        let start = Instant::now();
        let endpoints: Vec<RouteEndpoint> = client
            .pkarr()
            .resolve_https_endpoints(&key)
            .filter_map(|endpoint| std::future::ready(from_resolved(&endpoint)))
            .collect()
            .await;
        let lookup_ms = millis(start.elapsed());

        let target: reqwest::Url = format!("https://{key}{REPORT_PATH}")
            .parse()
            .map_err(|_| invalid())?;
        let start = Instant::now();
        let (built, answer) = match client.request_async(pubky::Method::GET, target).await {
            Err(_) => (None, Err(RouteFailure::Other)),
            Ok(request) => {
                let built = request
                    .try_clone()
                    .and_then(|request| request.build().ok())
                    .map(|request| request.url().clone());
                let answer = match tokio::time::timeout(REPORT_REQUEST_LIMIT, request.send()).await
                {
                    Err(_) => Err(RouteFailure::Timeout),
                    Ok(Err(error)) => Err(route_failure(&error)),
                    Ok(Ok(response)) => Ok((response.url().clone(), response.status().as_u16())),
                };
                (built, answer)
            }
        };
        let request_ms = millis(start.elapsed());

        let final_url = answer.as_ref().ok().map(|(url, _)| url);
        let route = classify(
            &key,
            !endpoints.is_empty(),
            final_url.is_some(),
            built.as_ref(),
        );
        let redirected =
            matches!((final_url, built.as_ref()), (Some(last), Some(first)) if last != first);
        Ok(RouteReport {
            homeserver: key,
            endpoints,
            lookup_ms,
            route,
            url: built.as_ref().map(ToString::to_string),
            final_url: final_url.map(ToString::to_string),
            redirected,
            status: answer.as_ref().ok().map(|(_, status)| *status),
            failure: answer.err(),
            request_ms,
        })
    })
    .await
}

/// Which way a request to `homeserver` (bare z-base32) goes on the app's current client (the one built with the
/// discovery policy in force), and how long the lookup and the request took. Read-only: it starts one unauthenticated
/// `GET /` (the client follows redirects, as for any request), writes nothing and sends no credential. `AppError::Validation` for a key that is not bare z-base32, `AppError::Network` when
/// the client cannot be built; every network outcome is in the report. Not cancellable: it runs to its end after the
/// caller's task is cancelled, and the caller ignores a result it no longer wants.
#[uniffi::export(async_runtime = "tokio")]
pub async fn route_report(homeserver: String) -> Result<RouteReport> {
    let homeserver = parse_key(&homeserver)?;
    let client = work(CancelToken::new(), async { http_client() }).await?;
    route_report_with_client(homeserver, client).await
}

/// `builder` with every source but `source` turned off: pkarr's defaults in the app, the testnet's in the tests.
pub(crate) fn probe_builder(
    mut builder: pkarr::ClientBuilder,
    source: DiscoverySource,
) -> pkarr::ClientBuilder {
    match source {
        DiscoverySource::Dht => builder.no_relays(),
        DiscoverySource::Relays => builder.no_dht(),
    };
    builder
}

/// Builds nothing until `gate` is open, as the app's client does (`crate::network`), and building the DHT binds its
/// socket. On Android its relay requests go through `crate::relay_tls::relay_client`, as the app's client's do.
pub(crate) fn build_probe(
    gate: &TlsGate,
    source: DiscoverySource,
    builder: &pkarr::ClientBuilder,
) -> Result<Arc<DiscoveryProbe>> {
    gate.check()?;
    #[cfg(any(test, target_os = "android"))]
    let builder = {
        let mut builder = builder.clone();
        builder.reqwest_client(crate::relay_tls::relay_client()?);
        builder
    };
    let client = builder.build().map_err(|_| AppError::Network)?;
    Ok(Arc::new(DiscoveryProbe { source, client }))
}

/// A new probe that asks `source` only. Each call builds a new client (and for the DHT binds a new socket): create one
/// per source and keep it. `AppError::Network` until the platform's TLS verifier can run, or when it cannot be built.
/// Not cancellable, like `resolve`.
#[uniffi::export(async_runtime = "tokio")]
pub async fn create_discovery_probe(source: DiscoverySource) -> Result<Arc<DiscoveryProbe>> {
    work(CancelToken::new(), async move {
        build_probe(
            &TLS,
            source,
            &probe_builder(pkarr::Client::builder(), source),
        )
    })
    .await
}

fn probe_outcome(error: ResolveError) -> ProbeOutcome {
    match error {
        ResolveError::NotFound => ProbeOutcome::NotFound,
        ResolveError::NoDhtNodesQueried => ProbeOutcome::NoDhtNodesQueried,
        ResolveError::NoResponses => ProbeOutcome::NoResponses,
        ResolveError::NoUsableResponses => ProbeOutcome::NoUsableResponses,
        ResolveError::UnexpectedResponses | ResolveError::InvalidSignedPacket { .. } => {
            ProbeOutcome::InvalidResponses
        }
    }
}

#[uniffi::export]
impl DiscoveryProbe {
    pub fn source(&self) -> DiscoverySource {
        self.source
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl DiscoveryProbe {
    /// Looks `public_key` (bare z-base32) up on this probe's source, past every cache. `AppError::Validation` for a key
    /// that is not bare z-base32; every lookup outcome, a failed one included, is in the result. Not cancellable: the
    /// lookup runs to its end (pkarr's timeouts bound it) after the caller's task is cancelled.
    pub async fn resolve(self: Arc<Self>, public_key: String) -> Result<ProbeResolution> {
        let key = parse_key(&public_key)?;
        work(CancelToken::new(), async move {
            TLS.check()?;
            let start = Instant::now();
            let result = self.client.resolve(&key, ResolvePolicy::NetworkOnly).await;
            let elapsed_ms = millis(start.elapsed());
            Ok(match result {
                Ok(packet) => ProbeResolution {
                    outcome: ProbeOutcome::Found,
                    endpoints: endpoints_in(&packet),
                    elapsed_ms,
                },
                Err(error) => ProbeResolution {
                    outcome: probe_outcome(error),
                    endpoints: Vec::new(),
                    elapsed_ms,
                },
            })
        })
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pubky::pkarr::{
        dns::{rdata::SVCB, Name},
        Keypair,
    };

    fn is_validation<T: std::fmt::Debug>(result: Result<T>) {
        assert!(
            matches!(result, Err(AppError::Validation { .. })),
            "{result:?}"
        );
    }

    #[test]
    fn only_a_bare_z32_key_is_a_key() {
        let key = Keypair::random().public_key().to_z32();
        assert_eq!(parse_key(&key).map(|key| key.to_z32()), Ok(key.clone()));
        for input in [
            String::new(),
            "garbage".into(),
            format!("pk:{key}"),
            format!("pubky{key}"),
            format!("https://{key}"),
            format!("https://{key}/info"),
            format!(" {key}"),
            key.to_uppercase(),
        ] {
            is_validation(parse_key(&input));
        }
    }

    /// Refused before a client exists, so this test reaches no network: the exported entry points parse first.
    #[tokio::test]
    async fn a_bad_key_is_refused_before_the_network() {
        is_validation(route_report("garbage".into()).await);
        is_validation(route_report(String::new()).await);
    }

    /// A closed gate builds nothing. The builder would build (loopback bootstrap, no relays) if the gate let it.
    #[test]
    fn a_probe_waits_for_the_tls_gate() {
        let mut builder = pkarr::Client::builder();
        builder.no_relays().bootstrap(&["127.0.0.1:1"]);
        assert!(matches!(
            build_probe(&TlsGate::new(false), DiscoverySource::Dht, &builder),
            Err(AppError::Network)
        ));
    }

    /// The relay probe reads a record from a loopback relay whose certificate only the Android relay client accepts, and
    /// is not built without that client.
    #[tokio::test]
    async fn a_probe_asks_relays_through_the_relay_client() {
        use crate::relay_tls::fixture::{
            client_trusting, roots, serve_record, with_relay_client, ROOT,
        };
        let (relay, key) = serve_record().await;
        let mut base = pkarr::Client::builder();
        base.relays(&[relay.url()]).unwrap();
        let builder = probe_builder(base, DiscoverySource::Relays);
        let build = || build_probe(&TLS, DiscoverySource::Relays, &builder);

        assert!(matches!(
            with_relay_client(Err(AppError::Network), build),
            Err(AppError::Network)
        ));
        let relay_client = client_trusting(roots(ROOT)).build().unwrap();
        let probe = with_relay_client(Ok(relay_client), build).unwrap();
        let found = probe.resolve(key.to_z32()).await.unwrap();
        assert_eq!(found.outcome, ProbeOutcome::Found);
        assert!(relay.answered.await.unwrap());
    }

    fn url(text: &str) -> reqwest::Url {
        text.parse().unwrap()
    }

    #[test]
    fn the_route_is_the_url_the_sdk_built() {
        let key = Keypair::random().public_key().to_z32();
        let direct = url(&format!("https://{key}/"));
        let qname = url(&format!("https://_pubky.{key}/"));
        let domain = url("https://homeserver.example:8443/");
        let at_domain = || RouteKind::Domain {
            name: "homeserver.example".into(),
        };

        for answered in [true, false] {
            assert_eq!(
                classify(&key, true, answered, Some(&direct)),
                RouteKind::Direct
            );
            assert_eq!(
                classify(&key, true, answered, Some(&qname)),
                RouteKind::Direct
            );
            assert_eq!(classify(&key, true, answered, Some(&domain)), at_domain());
            // A built domain URL wins although the report's own lookup found nothing: the SDK chose it.
            assert_eq!(classify(&key, false, answered, Some(&domain)), at_domain());
            assert_eq!(classify(&key, true, answered, None), RouteKind::Unresolved);
        }
        // The key itself with no endpoint: unresolved without an answer, direct with one.
        assert_eq!(
            classify(&key, false, false, Some(&direct)),
            RouteKind::Unresolved
        );
        assert_eq!(
            classify(&key, false, true, Some(&direct)),
            RouteKind::Direct
        );
        // Another key's host is not this key.
        let other = Keypair::random().public_key().to_z32();
        assert_eq!(
            classify(&key, true, true, Some(&url(&format!("https://{other}/")))),
            RouteKind::Domain { name: other }
        );
    }

    #[test]
    fn a_records_endpoints_are_read_at_its_apex() {
        let key = Keypair::random();
        let other = Keypair::random().public_key().to_z32();
        let root: Name = ".".try_into().unwrap();
        let mut direct = SVCB::new(1, root.clone());
        direct.set_port(6286);
        let mut domain = SVCB::new(10, "homeserver.example".try_into().unwrap());
        domain.set_port(443);
        let delegated = SVCB::new(20, other.as_str().try_into().unwrap());
        let packet = SignedPacket::builder()
            .https(root.clone(), direct, 60)
            .https(root.clone(), domain, 60)
            .https(root.clone(), delegated, 60)
            .address(root.clone(), Ipv4Addr::new(192, 0, 2, 1).into(), 60)
            .address(root.clone(), Ipv4Addr::new(192, 0, 2, 1).into(), 60)
            .address(root, Ipv6Addr::LOCALHOST.into(), 60)
            .sign(&key)
            .unwrap();
        let mut endpoints = endpoints_in(&packet);
        endpoints.sort_by_key(|endpoint| matches!(endpoint, RouteEndpoint::Domain { .. }));
        assert_eq!(
            endpoints,
            [
                RouteEndpoint::Direct {
                    addresses: vec!["192.0.2.1".into(), "::1".into()],
                    port: Some(6286),
                },
                RouteEndpoint::Domain {
                    name: "homeserver.example".into(),
                    port: Some(443),
                },
            ]
        );

        let empty = SignedPacket::builder().sign(&key).unwrap();
        assert_eq!(endpoints_in(&empty), []);
    }

    #[test]
    fn every_failed_lookup_has_an_outcome() {
        assert_eq!(
            [
                ResolveError::NotFound,
                ResolveError::NoDhtNodesQueried,
                ResolveError::NoResponses,
                ResolveError::NoUsableResponses,
                ResolveError::UnexpectedResponses,
                ResolveError::InvalidSignedPacket { seq: 1 },
            ]
            .map(probe_outcome),
            [
                ProbeOutcome::NotFound,
                ProbeOutcome::NoDhtNodesQueried,
                ProbeOutcome::NoResponses,
                ProbeOutcome::NoUsableResponses,
                ProbeOutcome::InvalidResponses,
                ProbeOutcome::InvalidResponses,
            ]
        );
    }
}

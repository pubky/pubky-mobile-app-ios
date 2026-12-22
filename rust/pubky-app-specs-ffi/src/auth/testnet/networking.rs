//! Discovery and transport with the SDK as shipped (pubky 0.20.0, pkarr 9.0.0): what each claim in
//! docs/networking.md rests on. Everything runs on the local testnet and loopback. Every client is built from the
//! testnet's own builders, which replace pkarr's default DHT bootstrap nodes and relays; each test checks those builders
//! (`testnet_is_local`) and every client it changes (`loopback_only`), and refuses to start its testnet in a process that
//! inherits an HTTP proxy (`proxies_off`). The "domain" is `localhost`, resolved by the system's hosts file, served under
//! a test CA.
//!
//! The test's domain server listens on IPv4 loopback (127.0.0.1) only, so these tests assume `localhost` resolves to
//! 127.0.0.1. It may resolve to `::1` as well (on the Linux machine these tests were written on it resolves to `::1`
//! first): the HTTP client is then refused on `::1` and connects to 127.0.0.1.
//!
//! These tests describe behaviour; they do not change it. Where a result differs from what the plan expected, the test
//! asserts what happens and says what was expected.

use super::*;
use crate::social_v1_engine::{V1MigrationProgress, V1MigrationProgressCallback};
use futures_util::StreamExt;
use pubky::{
    pkarr::{
        dns::{rdata::SVCB, Name},
        SignedPacket,
    },
    Pubky,
};
use std::{
    net::{Ipv4Addr, SocketAddr},
    sync::Mutex as StdMutex,
    time::Instant,
};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

/// The test CA and its `localhost` certificate and key from pubky 0.20.0 (`src/client/test_certs`, MIT), which uses them
/// for the same purpose: byte-identical, with `server.pem` and `server.key` renamed to `localhost.pem` and `localhost.key`
/// (see `fixtures/tls/README.md`). Valid until 2126. No client outside these tests trusts the CA.
const TEST_CA: &[u8] = include_bytes!("../../../fixtures/tls/ca.pem");
const LOCALHOST_CERT: &[u8] = include_bytes!("../../../fixtures/tls/localhost.pem");
const LOCALHOST_KEY: &[u8] = include_bytes!("../../../fixtures/tls/localhost.key");

const CAPS: &str = "/pub/grant/:rw";

/// Panics unless a client or PKARR builder reaches only loopback: the DHT disabled or bootstrapped from 127.0.0.1 only
/// (never an unset bootstrap list, which mainline replaces with the public bootstrap nodes), and relays disabled or on
/// 127.0.0.1 or `localhost` only. Reads the builder's `Debug`, which prints pkarr's whole configuration, and fails closed:
/// unless it finds exactly one DHT setting and one relay setting, each in a form it can read, it panics.
fn loopback_only(builder: &impl fmt::Debug) {
    let debug = format!("{builder:?}");
    assert!(
        !debug.contains("bootstrap: None"),
        "default bootstrap nodes: {debug}"
    );
    for relay in pubky::pkarr::DEFAULT_RELAYS {
        assert!(!debug.contains(relay), "default relay {relay}: {debug}");
    }
    match (
        debug.matches(", dht: None,").count(),
        debug.matches(", dht: Some(DhtConfig {").count(),
    ) {
        (1, 0) => {}
        (0, 1) => {
            for entry in listed(&debug, "bootstrap: Some([") {
                let node: std::net::SocketAddrV4 = entry
                    .parse()
                    .unwrap_or_else(|_| panic!("unreadable bootstrap node {entry}: {debug}"));
                assert!(
                    *node.ip() == Ipv4Addr::LOCALHOST,
                    "non-loopback bootstrap node {entry}: {debug}"
                );
            }
        }
        _ => panic!("cannot read the DHT configuration: {debug}"),
    }
    match (
        debug.matches(", relays: None,").count(),
        debug.matches(", relays: Some([").count(),
    ) {
        (1, 0) => {}
        (0, 1) => {
            for entry in listed(&debug, "relays: Some([") {
                // A quote or backslash left inside means the list was not split as expected (or holds a URL `Debug`
                // escaped): never parse what remains, which can read as a loopback URL with another relay in its path.
                let url = entry
                    .strip_prefix('"')
                    .and_then(|entry| entry.strip_suffix('"'))
                    .filter(|entry| !entry.contains(['"', '\\']))
                    .and_then(|entry| reqwest::Url::parse(entry).ok())
                    .unwrap_or_else(|| panic!("unreadable relay {entry}: {debug}"));
                assert!(
                    matches!(url.host_str(), Some("127.0.0.1" | "localhost")),
                    "non-loopback relay {entry}: {debug}"
                );
            }
        }
        _ => panic!("cannot read the relay configuration: {debug}"),
    }
}

/// The entries of the one non-empty list that follows `field` in `debug`.
fn listed<'a>(debug: &'a str, field: &str) -> Vec<&'a str> {
    let (_, rest) = debug
        .split_once(field)
        .unwrap_or_else(|| panic!("no {field}: {debug}"));
    let (list, _) = rest
        .split_once("])")
        .unwrap_or_else(|| panic!("unclosed {field}: {debug}"));
    assert!(!list.is_empty(), "empty {field}: {debug}");
    list.split(", ").collect()
}

/// The variables reqwest reads a proxy from: the SDK, pkarr's relay client and the homeserver all send HTTP through it.
/// reqwest reads each in upper and lower case. It is built here without its `system-proxy` feature, so it reads no
/// operating-system proxy setting, only these. `NO_PROXY=*` does not make them safe: reqwest (hyper-util 0.1.20) applies
/// `*` to domain names only, so requests to 127.0.0.1 would still go to the proxy.
const PROXY_VARIABLES: [&str; 3] = ["ALL_PROXY", "HTTP_PROXY", "HTTPS_PROXY"];

/// Panics if `env` sets a proxy variable, in any case and with any value, even an empty one. Names only: a proxy URL can
/// carry credentials, so values are never printed.
fn no_proxy_variables(env: impl IntoIterator<Item = (std::ffi::OsString, std::ffi::OsString)>) {
    let set: Vec<String> = env
        .into_iter()
        .map(|(name, _)| name.to_string_lossy().into_owned())
        .filter(|name| {
            PROXY_VARIABLES
                .iter()
                .any(|proxy| name.eq_ignore_ascii_case(proxy))
        })
        .collect();
    assert!(
        set.is_empty(),
        "proxy variables set: {set:?}. Unset them to run these tests (docs/networking.md)"
    );
}

/// Called before each test starts its testnet: the process must not inherit a proxy, which would carry requests to
/// loopback addresses past loopback however the clients are configured.
fn proxies_off() {
    no_proxy_variables(std::env::vars_os());
}

/// Every client in these tests comes from the testnet's client builder (`net.client()`, `net.sdk()`), its PKARR builder
/// (records published by hand) or the homeserver's own PKARR builder: none of the three reaches past loopback. Checks the
/// environment again, in case a test did not call `proxies_off` before starting its testnet.
fn testnet_is_local(net: &EphemeralTestnet) {
    proxies_off();
    loopback_only(&net.client_builder());
    loopback_only(&net.pkarr_client_builder());
    loopback_only(net.homeserver_app().pkarr_builder());
}

/// The guard above fails on the SDK's default client, which would reach the public DHT and relays.
#[test]
#[should_panic(expected = "default bootstrap nodes")]
fn loopback_check_refuses_the_default_network() {
    loopback_only(&PubkyHttpClient::builder());
}

/// With loopback bootstrap nodes, a relay that is neither one of pkarr's defaults nor on loopback still fails the guard:
/// the relay check works on its own.
#[test]
#[should_panic(expected = "non-loopback relay")]
fn loopback_check_refuses_a_public_relay() {
    let mut builder = PubkyHttpClient::builder();
    builder.pkarr(|pkarr| {
        pkarr
            .bootstrap(&["127.0.0.1:6881"])
            .relays(&["https://relay.example.com"])
            .unwrap()
    });
    loopback_only(&builder);
}

/// A configuration the guard cannot read fails it rather than passing.
#[test]
#[should_panic(expected = "cannot read the DHT configuration")]
fn loopback_check_refuses_what_it_cannot_read() {
    loopback_only(&"Config { relays: None }");
}

/// Relays printed without the space `Debug` puts between entries read as one entry, which, with its outer quotes
/// stripped, parses as a `localhost` URL with the public relay in its path. The guard refuses it rather than passing.
#[test]
#[should_panic(expected = "unreadable relay")]
fn loopback_check_refuses_relays_it_cannot_split() {
    loopback_only(&Printed(
        r#"Config { cache_size: 1, dht: None, relays: Some(["http://localhost:8080/","https://relay.example.com/"]), x: 1 }"#,
    ));
}

/// Text whose `Debug` is the text itself, unquoted and unescaped, as a builder's `Debug` prints.
struct Printed(&'static str);

impl fmt::Debug for Printed {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.0)
    }
}

/// A proxy variable in the environment fails the proxy check, whatever the case of its name.
#[test]
#[should_panic(expected = "proxy variables set")]
fn proxy_check_refuses_a_proxy_in_the_environment() {
    no_proxy_variables([
        ("PATH".into(), "/usr/bin".into()),
        ("Https_Proxy".into(), "http://proxy.example.com:3128".into()),
    ]);
}

/// The testnet's client with only the change `f` makes to its PKARR configuration, checked before it is built.
fn client_with(
    net: &EphemeralTestnet,
    f: impl FnOnce(&mut pubky::pkarr::ClientBuilder) -> &mut pubky::pkarr::ClientBuilder,
) -> (PubkyHttpClient, String) {
    let mut builder = net.client_builder();
    builder.pkarr(f);
    loopback_only(&builder);
    let debug = format!("{builder:?}");
    (builder.build().unwrap(), debug)
}

/// A fresh testnet client that also trusts the test CA for domain endpoints.
fn client_trusting_test_ca(net: &EphemeralTestnet) -> PubkyHttpClient {
    let mut builder = net.client_builder();
    builder.add_root_certificates_pem(TEST_CA).unwrap();
    loopback_only(&builder);
    builder.build().unwrap()
}

/// Every HTTPS endpoint in `key`'s record, read with a fresh client.
async fn endpoints(
    net: &EphemeralTestnet,
    key: &pubky::PublicKey,
) -> Vec<pubky::pkarr::extra::endpoints::Endpoint> {
    net.client()
        .unwrap()
        .pkarr()
        .resolve_https_endpoints(&key.z32())
        .collect()
        .await
}

/// Port 1 on 127.0.0.1, a direct endpoint that refuses connections. Nothing listens there on the Linux machine these
/// tests were written on or, as far as is known, on GitHub's Ubuntu runner, where CI runs them; `fixture.rs` uses the same
/// address for a relay that cannot be reached. Unlike an ephemeral port that is bound and released, no other socket of
/// the test can take it. Checked before each use: the test fails if a connection is not refused.
async fn refused_port() -> u16 {
    const PORT: u16 = 1;
    let error = tokio::net::TcpStream::connect((Ipv4Addr::LOCALHOST, PORT))
        .await
        .expect_err("something listens on 127.0.0.1:1");
    assert_eq!(
        error.kind(),
        std::io::ErrorKind::ConnectionRefused,
        "{error}"
    );
    PORT
}

/// A record with a direct endpoint (127.0.0.1:`direct`) and a domain endpoint (`localhost`:`domain`).
fn record_with_both(key: &Keypair, direct: u16, domain: u16) -> SignedPacket {
    let root: Name = ".".try_into().unwrap();
    let mut pubky_tls = SVCB::new(1, root.clone());
    pubky_tls.set_port(direct);
    let mut icann = SVCB::new(10, "localhost".try_into().unwrap());
    icann.set_port(domain);
    SignedPacket::builder()
        .https(root.clone(), pubky_tls, 60)
        .https(root.clone(), icann, 60)
        .address(root, Ipv4Addr::LOCALHOST.into(), 60)
        .sign(key)
        .unwrap()
}

/// A record with only a direct endpoint, 127.0.0.1:`port`.
fn record_direct(key: &Keypair, port: u16) -> SignedPacket {
    let root: Name = ".".try_into().unwrap();
    let mut pubky_tls = SVCB::new(1, root.clone());
    pubky_tls.set_port(port);
    SignedPacket::builder()
        .https(root.clone(), pubky_tls, 60)
        .address(root, Ipv4Addr::LOCALHOST.into(), 60)
        .sign(key)
        .unwrap()
}

/// One request as it reached the domain endpoint. Holds no credential and no body: only whether a bearer came with it,
/// whether any `Authorization` or `Cookie` header did, and how long the body was.
#[derive(Debug, Clone, PartialEq)]
struct Arrived {
    method: String,
    target: String,
    pubky_host: Option<String>,
    bearer: bool,
    credentials: bool,
    body: usize,
}

impl fmt::Display for Arrived {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{} {} pubky-host={} bearer={} credentials={} body={}",
            self.method,
            self.target,
            self.pubky_host.as_deref().unwrap_or("-"),
            self.bearer,
            self.credentials,
            self.body
        )
    }
}

/// The domain side of a homeserver: HTTPS on `localhost` under the test CA, in front of the homeserver's plain-HTTP
/// ICANN listener, as a reverse proxy would be. Records each request, then forwards it with `Connection: close`.
/// TLS handshakes that failed are counted, not recorded as requests.
struct DomainEndpoint {
    port: u16,
    arrived: Arc<StdMutex<Vec<Arrived>>>,
    failed_handshakes: Arc<AtomicU64>,
    server: tokio::task::JoinHandle<()>,
}

impl Drop for DomainEndpoint {
    fn drop(&mut self) {
        self.server.abort();
    }
}

impl DomainEndpoint {
    async fn start(upstream: SocketAddr) -> Self {
        use tokio_rustls::rustls::{
            self,
            pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer},
        };
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(
            rustls::crypto::aws_lc_rs::default_provider(),
        ))
        .with_safe_default_protocol_versions()
        .unwrap()
        .with_no_client_auth()
        .with_single_cert(
            vec![CertificateDer::from_pem_slice(LOCALHOST_CERT).unwrap()],
            PrivateKeyDer::from_pem_slice(LOCALHOST_KEY).unwrap(),
        )
        .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(config));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let arrived = Arc::new(StdMutex::new(Vec::new()));
        let failed_handshakes = Arc::new(AtomicU64::new(0));
        let server = {
            let arrived = arrived.clone();
            let failed_handshakes = failed_handshakes.clone();
            tokio::spawn(async move {
                while let Ok((socket, _)) = listener.accept().await {
                    let acceptor = acceptor.clone();
                    let arrived = arrived.clone();
                    let failed_handshakes = failed_handshakes.clone();
                    tokio::spawn(async move {
                        match acceptor.accept(socket).await {
                            Ok(stream) => forward(stream, upstream, &arrived).await,
                            Err(_) => {
                                failed_handshakes.fetch_add(1, SeqCst);
                            }
                        }
                    });
                }
            })
        };
        Self {
            port,
            arrived,
            failed_handshakes,
            server,
        }
    }

    /// TLS handshakes that failed so far, such as a client that does not trust the test CA.
    fn failed_handshakes(&self) -> u64 {
        self.failed_handshakes.load(SeqCst)
    }

    fn arrived(&self) -> Vec<Arrived> {
        self.arrived.lock().unwrap().clone()
    }

    /// The requests that arrived since the last call.
    fn take(&self) -> Vec<Arrived> {
        std::mem::take(&mut *self.arrived.lock().unwrap())
    }
}

async fn forward<S>(stream: S, upstream: SocketAddr, arrived: &StdMutex<Vec<Arrived>>)
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    let mut stream = BufReader::new(stream);
    let mut head = vec![];
    loop {
        let mut line = String::new();
        if stream.read_line(&mut line).await.unwrap_or(0) == 0 {
            return;
        }
        if line == "\r\n" {
            break;
        }
        head.push(line.trim_end().to_string());
    }
    let header = |name: &str| {
        head[1..].iter().find_map(|line| {
            let (key, value) = line.split_once(':')?;
            key.eq_ignore_ascii_case(name)
                .then(|| value.trim().to_string())
        })
    };
    let body = if header("transfer-encoding")
        .is_some_and(|value| value.eq_ignore_ascii_case("chunked"))
    {
        match super::super::fixture::read_chunked(&mut stream).await {
            Some(body) => body,
            None => return,
        }
    } else {
        let mut body = vec![0; header("content-length").map_or(0, |value| value.parse().unwrap())];
        if stream.read_exact(&mut body).await.is_err() {
            return;
        }
        body
    };
    let mut request = head[0].split(' ');
    arrived.lock().unwrap().push(Arrived {
        method: request.next().unwrap_or_default().to_string(),
        target: request.next().unwrap_or_default().to_string(),
        pubky_host: header("pubky-host"),
        bearer: header("authorization").is_some_and(|value| value.starts_with("Bearer ")),
        credentials: header("authorization").is_some() || header("cookie").is_some(),
        body: body.len(),
    });

    let mut out = format!("{}\r\n", head[0]);
    for line in &head[1..] {
        let name = line
            .split_once(':')
            .map_or("", |(name, _)| name)
            .to_ascii_lowercase();
        if !matches!(
            name.as_str(),
            "connection" | "content-length" | "transfer-encoding" | "keep-alive"
        ) {
            out.push_str(line);
            out.push_str("\r\n");
        }
    }
    out.push_str(&format!(
        "content-length: {}\r\nconnection: close\r\n\r\n",
        body.len()
    ));
    let Ok(mut upstream) = tokio::net::TcpStream::connect(upstream).await else {
        return;
    };
    let mut response = vec![];
    if upstream.write_all(out.as_bytes()).await.is_err()
        || upstream.write_all(&body).await.is_err()
        || upstream.read_to_end(&mut response).await.is_err()
    {
        return;
    }
    let mut stream = stream.into_inner();
    let _ = stream.write_all(&response).await;
    let _ = stream.shutdown().await;
}

/// A testnet with a `DomainEndpoint` in front of its homeserver. The user signed up and wrote `/pub/grant/seed` over the
/// homeserver's own record, whose domain endpoint has no port and so never reaches the `DomainEndpoint`: nothing reached
/// the domain before the scenario. `publish_both` then replaces that record.
struct DomainFallback {
    net: EphemeralTestnet,
    domain: DomainEndpoint,
    identity: Keypair,
    homeserver: Keypair,
    /// The homeserver's real PubkyTLS port, from its own record.
    pubky_tls_port: u16,
}

impl DomainFallback {
    async fn new() -> Self {
        proxies_off();
        let homeserver = Keypair::random();
        let net = EphemeralTestnet::builder()
            .keypair(homeserver.clone())
            .with_http_relay()
            .build()
            .await
            .unwrap();
        testnet_is_local(&net);
        let identity = Keypair::random();
        signed_in_as(&net, identity.clone())
            .await
            .put_text(
                "/pub/grant/seed".into(),
                "seeded".into(),
                CancelToken::new(),
            )
            .await
            .unwrap();
        let pubky_tls_port = endpoints(&net, &homeserver.public_key())
            .await
            .iter()
            .find(|endpoint| endpoint.domain().is_none())
            .and_then(|endpoint| endpoint.port())
            .expect("the homeserver's direct endpoint");
        let icann = net.homeserver_app().icann_http_url();
        let upstream = SocketAddr::from((Ipv4Addr::LOCALHOST, icann.port().unwrap()));
        let domain = DomainEndpoint::start(upstream).await;
        assert!(domain.arrived().is_empty());
        Self {
            net,
            domain,
            identity,
            homeserver,
            pubky_tls_port,
        }
    }

    /// Replaces the homeserver's record with one whose direct endpoint is 127.0.0.1:`direct` and whose domain endpoint is
    /// this `DomainEndpoint`, then checks that a fresh client resolves exactly that record: the direct endpoint's only
    /// socket address is 127.0.0.1:`direct`, so an earlier record cannot be the one resolved.
    async fn publish_both(&self, direct: u16) {
        self.net
            .pkarr_client_builder()
            .build()
            .unwrap()
            .publish(&record_with_both(
                &self.homeserver,
                direct,
                self.domain.port,
            ))
            .await
            .unwrap();
        let published = endpoints(&self.net, &self.homeserver.public_key()).await;
        let (domains, directs): (Vec<_>, Vec<_>) = published
            .iter()
            .partition(|endpoint| endpoint.domain().is_some());
        assert_eq!(
            domains
                .iter()
                .map(|endpoint| (endpoint.domain(), endpoint.port()))
                .collect::<Vec<_>>(),
            [(Some("localhost"), Some(self.domain.port))],
            "{published:?}"
        );
        assert_eq!(directs.len(), 1, "{published:?}");
        assert_eq!(
            directs[0].to_socket_addrs(),
            [SocketAddr::from((Ipv4Addr::LOCALHOST, direct))],
            "{published:?}"
        );
    }
}

/// `DomainFallback` with the direct endpoint refusing connections.
async fn domain_fallback() -> DomainFallback {
    let setup = DomainFallback::new().await;
    setup.publish_both(refused_port().await).await;
    setup
}

/// A user record published over the DHT only, never sent to a relay, and a public file behind it.
async fn published_over_dht(net: &EphemeralTestnet) -> (Keypair, String) {
    let (dht_only, _) = client_with(net, |pkarr| pkarr.no_relays());
    let identity = Keypair::random();
    let signer = Pubky::with_client(dht_only).signer(identity.clone());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    )
    .await
    .unwrap()
    .put_text(
        "/pub/grant/found".into(),
        "found".into(),
        CancelToken::new(),
    )
    .await
    .unwrap();
    let url = format!("pubky://{}/pub/grant/found", identity.public_key().z32());
    (identity, url)
}

/// Claim 1. DHT bootstrap nodes and no relay, while a relay is running: the user's record and the homeserver's are found
/// on the testnet DHT, and a public read through the crate's own entry point succeeds.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn dht_only_client_resolves_a_fresh_record() {
    proxies_off();
    let mut net = testnet().await;
    net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);
    let (identity, url) = published_over_dht(&net).await;

    let (client, config) = client_with(&net, |pkarr| pkarr.no_relays());
    assert!(config.contains("relays: None"), "{config}");
    assert!(config.contains("bootstrap: Some(["), "{config}");
    let start = Instant::now();
    assert_eq!(
        Pubky::with_client(client.clone())
            .get_homeserver_of(&identity.public_key())
            .await
            .unwrap(),
        Some(net.homeserver_app().public_key())
    );
    let resolved = start.elapsed();
    assert_eq!(
        public_get_with_client(url, client).await,
        Ok("found".to_string())
    );
    println!("DHT_ONLY resolved_ms={} read=ok", resolved.as_millis());
}

/// Claim 2. The relay from `Testnet::create_pkarr_relay` and no DHT: the record published over the DHT alone is found
/// through the relay, which looked it up on the DHT, and the same public read succeeds. The relay request timeout is
/// pkarr's default (5 s), as in the app, not the testnet's 100 ms.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn relay_only_client_resolves_a_fresh_record() {
    proxies_off();
    let mut net = testnet().await;
    let relay = net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);
    let (identity, url) = published_over_dht(&net).await;

    let (client, config) = client_with(&net, |pkarr| {
        pkarr.no_dht().relay_request_timeout(Duration::from_secs(5))
    });
    assert!(config.contains("dht: None"), "{config}");
    assert!(
        config.contains(&format!("relays: Some([\"{}\"])", relay.as_str())),
        "{config}"
    );
    let start = Instant::now();
    assert_eq!(
        Pubky::with_client(client.clone())
            .get_homeserver_of(&identity.public_key())
            .await
            .unwrap(),
        Some(net.homeserver_app().public_key())
    );
    let resolved = start.elapsed();
    assert_eq!(
        public_get_with_client(url, client).await,
        Ok("found".to_string())
    );
    println!("RELAY_ONLY resolved_ms={} read=ok", resolved.as_millis());
}

struct NoProgress;

impl V1MigrationProgressCallback for NoProgress {
    fn on_progress(&self, _progress: V1MigrationProgress) {}
}

/// Claim 3. A homeserver started with `config.pkdns.icann_domain = None` publishes a record with direct endpoints only,
/// and every homeserver call the app makes succeeds against it through the crate's entry points: the grant exchange
/// (sign-in and sign-up links), restore, a forced refresh and the SDK's own refresh after a stale bearer, put, get, the
/// HEAD before an upload, streamed upload, list, public get and list, delete, the migration engine and sign-out.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn every_storage_call_works_on_a_homeserver_without_a_domain() {
    proxies_off();
    let mut config = pubky_homeserver::ConfigToml::minimal_test_config();
    config.pkdns.icann_domain = None;
    let net = EphemeralTestnet::builder()
        .config(config)
        .keypair(Keypair::random())
        .with_http_relay()
        .build()
        .await
        .unwrap();
    testnet_is_local(&net);
    let homeserver = net.homeserver_app().public_key();
    let published = endpoints(&net, &homeserver).await;
    assert_eq!(published.len(), 1, "{published:?}");
    assert!(
        published
            .iter()
            .all(|endpoint| endpoint.domain().is_none() && endpoint.target() == "."),
        "{published:?}"
    );

    let caps = format!(
        "{},{CAPS},/priv/grant/:rw",
        crate::social_v1_engine::ENGINE_CAPS
    );
    let relay = format!(
        "{}/inbox",
        net.http_relay().local_url().as_str().trim_end_matches('/')
    );
    let identity = Keypair::random();
    let signer = net.sdk().unwrap().signer(identity.clone());
    signer.signup(&homeserver, None).await.unwrap();
    let mut sessions = vec![];
    for kind in [
        FlowKind::Signup {
            homeserver: homeserver.z32(),
            invite: None,
        },
        FlowKind::Signin,
    ] {
        let flow = start_with_client(
            caps.clone(),
            kind,
            "pubky.app".into(),
            relay.clone(),
            no_callbacks(),
            net.client().unwrap(),
        )
        .await
        .unwrap();
        signer
            .approve_auth(flow.clone().authorization_url().await.unwrap())
            .await
            .unwrap();
        sessions.push(
            tokio::time::timeout(Duration::from_secs(15), flow.approve(CancelToken::new()))
                .await
                .unwrap()
                .unwrap(),
        );
    }
    for session in &sessions {
        assert_eq!(session.pubky(), identity.public_key().z32());
    }
    let secret = sessions.pop().unwrap().export_secret().await.unwrap();

    let client = net.client().unwrap();
    let held = restore_with_client(secret.clone(), client.clone(), CancelToken::new())
        .await
        .unwrap();
    let transport = held.transport_url("/pub/grant/text").unwrap();
    let request = client
        .request_async(pubky::Method::GET, transport)
        .await
        .unwrap()
        .build()
        .unwrap();
    assert_eq!(
        request.url().host_str(),
        Some(homeserver.z32().as_str()),
        "PubkyTLS to the key itself"
    );

    held.clone()
        .put_text("/pub/grant/text".into(), "one".into(), CancelToken::new())
        .await
        .unwrap();
    held.clone()
        .put_text(
            "/priv/grant/note".into(),
            "private".into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    held.rotate().await.unwrap();
    // An independent restore replaces the held bearer; the next call refreshes inside the SDK and resends. A private
    // path, because a `/pub` read ignores a bearer the homeserver does not know.
    let _other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    assert!(!held.bearer_accepted("/priv/grant/note").await);
    assert_eq!(
        held.clone()
            .get_text("/priv/grant/note".into(), CancelToken::new())
            .await,
        Ok(Some("private".to_string()))
    );
    assert_eq!(
        held.clone()
            .stats("/pub/grant/file.bin".into(), CancelToken::new())
            .await
            .map(|stats| stats.is_some()),
        Ok(false)
    );
    let file = std::env::temp_dir().join(format!("networking-domainless-{}", std::process::id()));
    tokio::fs::write(&file, b"streamed").await.unwrap();
    held.clone()
        .put_file(
            "/pub/grant/file.bin".into(),
            file.to_str().unwrap().into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    tokio::fs::remove_file(&file).await.unwrap();
    assert_eq!(
        held.clone()
            .stats("/pub/grant/file.bin".into(), CancelToken::new())
            .await
            .unwrap()
            .and_then(|stats| stats.content_length),
        Some(8)
    );
    let listed = held
        .clone()
        .list(
            "/pub/grant/".into(),
            StorageListOptions {
                reverse: false,
                shallow: true,
                limit: None,
                cursor: None,
            },
            CancelToken::new(),
        )
        .await
        .unwrap();
    assert_eq!(listed.len(), 2, "{listed:?}");

    let owner = identity.public_key().z32();
    let reader = net.client().unwrap();
    assert_eq!(
        public_get_with_client(format!("pubky://{owner}/pub/grant/text"), reader.clone()).await,
        Ok("one".to_string())
    );
    assert_eq!(
        public_list_with_client(format!("pubky://{owner}/pub/grant/"), reader.clone()).await,
        Ok(vec![
            format!("pubky://{owner}/pub/grant/file.bin"),
            format!("pubky://{owner}/pub/grant/text"),
        ])
    );
    held.clone()
        .delete("/pub/grant/text".into(), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(
        public_get_with_client(format!("pubky://{owner}/pub/grant/text"), reader).await,
        Err(AppError::NotFound)
    );

    held.clone()
        .put_text(
            "/pub/pubky.app/profile.json".into(),
            r#"{"name":"Domainless"}"#.into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    assert!(held
        .clone()
        .has_legacy_social_data(CancelToken::new())
        .await
        .unwrap());
    let report = held
        .clone()
        .run_social_v1_migration(false, Box::new(NoProgress), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(report.status, "done");
    assert_eq!(
        held.clone().read_migration_flag(CancelToken::new()).await,
        Ok(Some(report.transform_rev))
    );

    held.clone().sign_out(CancelToken::new()).await.unwrap();
    assert!(matches!(
        restore_with_client(secret, net.client().unwrap(), CancelToken::new()).await,
        Err(AppError::AuthRejected)
    ));
    println!("DOMAINLESS endpoints={} calls=ok", published.len());
}

/// Reads `url` with a fresh client that trusts the test CA: once through the crate's entry point, then once more through
/// the SDK on the same client (same transport and feature caches), whose response gives the URL the read went to.
async fn read_seed(net: &EphemeralTestnet, url: &str) -> reqwest::Url {
    let client = client_trusting_test_ca(net);
    assert_eq!(
        public_get_with_client(url.to_string(), client.clone()).await,
        Ok("seeded".to_string())
    );
    let response = Pubky::with_client(client)
        .public_storage()
        .get(url)
        .await
        .unwrap();
    let sent_to = response.url().clone();
    assert_eq!(response.text().await.unwrap(), "seeded");
    sent_to
}

/// Claim 4. The homeserver's record has both endpoints. First, as a control, the direct endpoint is the homeserver's real
/// PubkyTLS port: a fresh client's public read goes to the key over PubkyTLS and nothing reaches the domain. Then the same
/// record shape is published with a direct endpoint that refuses connections: a fresh client's read is answered through
/// the domain, the SDK's `/info` probe first. Fresh clients, because the SDK caches a transport choice for 60 s and pkarr
/// caches records; `publish_both` checks the record a fresh client resolves each time.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn unreachable_direct_endpoint_falls_back_to_the_domain() {
    let setup = DomainFallback::new().await;
    let owner = setup.identity.public_key().z32();
    let url = format!("pubky://{owner}/pub/grant/seed");

    setup.publish_both(setup.pubky_tls_port).await;
    let direct = read_seed(&setup.net, &url).await;
    println!("FALLBACK control read went to {direct}");
    assert_eq!(
        direct.host_str(),
        Some(format!("_pubky.{owner}").as_str()),
        "PubkyTLS to the owner's key"
    );
    let arrived = setup.domain.take();
    assert!(
        arrived.is_empty(),
        "nothing reaches the domain: {arrived:?}"
    );

    setup.publish_both(refused_port().await).await;
    let start = Instant::now();
    let fallback = read_seed(&setup.net, &url).await;
    let elapsed = start.elapsed();
    println!("FALLBACK read went to {fallback}");
    assert_eq!(
        (fallback.host_str(), fallback.port()),
        (Some("localhost"), Some(setup.domain.port))
    );
    let arrived = setup.domain.arrived();
    for request in &arrived {
        println!("FALLBACK {request}");
    }
    let read = ("GET", format!("/storage/{owner}/pub/grant/seed"));
    assert_eq!(
        arrived
            .iter()
            .map(|request| (request.method.as_str(), request.target.clone()))
            .collect::<Vec<_>>(),
        [("GET", "/info".to_string()), read.clone(), read]
    );
    assert_eq!(setup.domain.failed_handshakes(), 0);
    println!("FALLBACK elapsed_ms={}", elapsed.as_millis());
}

/// Claim 5. A homeserver key whose record points at a server holding a different key (here the testnet's real
/// homeserver): the PubkyTLS handshake is refused and the SDK reports `TlsVerification`. The crate reports both the public
/// read and the restore as `HomeserverUnreachable`: the lookup succeeded and nothing trusted answered. `TlsVerification` is
/// what shows the refusal.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn homeserver_presenting_another_key_is_refused() {
    proxies_off();
    let net = testnet().await;
    testnet_is_local(&net);
    let counter = mint_counter().await;
    let real = net.homeserver_app().public_key();
    let port = endpoints(&net, &real)
        .await
        .iter()
        .find(|endpoint| endpoint.domain().is_none())
        .and_then(|endpoint| endpoint.port())
        .expect("the homeserver's direct endpoint");
    let impostor = Keypair::random();
    net.pkarr_client_builder()
        .build()
        .unwrap()
        .publish(&record_direct(&impostor, port))
        .await
        .unwrap();
    let identity = Keypair::random();
    net.sdk()
        .unwrap()
        .signer(identity.clone())
        .pkdns()
        .publish_homeserver_force(Some(&impostor.public_key()))
        .await
        .unwrap();

    let client = net.client().unwrap();
    let error = client
        .request_async(
            pubky::Method::GET,
            format!("https://{}/info", impostor.public_key().z32())
                .parse()
                .unwrap(),
        )
        .await
        .unwrap()
        .send()
        .await
        .unwrap_err();
    assert_eq!(
        pubky::errors::RequestErrorKind::from_transport(&error),
        pubky::errors::RequestErrorKind::TlsVerification
    );
    let owner = identity.public_key().z32();
    assert_eq!(
        public_get_with_client(
            format!("pubky://{owner}/pub/grant/x"),
            net.client().unwrap()
        )
        .await,
        Err(AppError::HomeserverUnreachable)
    );
    let before = mints(&counter).await;
    assert_eq!(
        restore_with_client(
            v1_record(impostor.public_key(), &identity, CAPS),
            net.client().unwrap(),
            CancelToken::new()
        )
        .await
        .map(|_| ()),
        Err(AppError::HomeserverUnreachable)
    );
    // Kept, but proves little: the real homeserver would reject this grant (it names another homeserver, for a user who
    // never signed up there) even if the restore had reached it, so the count would not move either way.
    assert_eq!(mints(&counter).await, before);
}

/// Claim 6. With both endpoints and the direct one refusing connections, every request that reaches the domain during
/// the app's sign-in (start, approval, exchange), a forced bearer refresh, a write and sign-out, as the domain received
/// it. The exchange, the refresh, the revocation and the `/info` probe are requests the SDK builds and sends itself, so
/// the crate has no point at which to keep them off the domain in SDK 0.20. Only the write's URL passes through the crate
/// before it is sent (`send_write`).
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn domain_fallback_carries_exchange_refresh_write_and_sign_out() {
    let setup = domain_fallback().await;
    let net = &setup.net;
    let owner = setup.identity.public_key().z32();
    let client = client_trusting_test_ca(net);
    let relay = format!(
        "{}/inbox",
        net.http_relay().local_url().as_str().trim_end_matches('/')
    );

    let flow = start_with_client(
        CAPS.into(),
        FlowKind::Signin,
        "pubky.app".into(),
        relay,
        no_callbacks(),
        client,
    )
    .await
    .unwrap();
    // The signer trusts the test CA too, so a request it sent to the domain would complete and be recorded rather than
    // fail its handshake unseen.
    Pubky::with_client(client_trusting_test_ca(net))
        .signer(setup.identity.clone())
        .approve_auth(flow.clone().authorization_url().await.unwrap())
        .await
        .unwrap();
    let approval = setup.domain.take();
    let session = tokio::time::timeout(Duration::from_secs(15), flow.approve(CancelToken::new()))
        .await
        .unwrap()
        .unwrap();
    let sign_in = setup.domain.take();
    session.rotate().await.unwrap();
    let refresh = setup.domain.take();
    session
        .clone()
        .put_text(
            "/pub/grant/written".into(),
            "domain".into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    let write = setup.domain.take();
    session.clone().sign_out(CancelToken::new()).await.unwrap();
    let sign_out = setup.domain.take();

    let phases = [
        ("approval", approval),
        ("sign-in", sign_in),
        ("refresh", refresh),
        ("write", write),
        ("sign-out", sign_out),
    ];
    for (phase, requests) in &phases {
        for request in requests {
            println!("DOMAIN {phase}: {request}");
        }
    }
    // Only what identifies a request is pinned; the exchange's body length depends on the grant.
    let shape = |requests: &[Arrived]| {
        requests
            .iter()
            .map(|request| {
                (
                    request.method.clone(),
                    request.target.clone(),
                    request.pubky_host.clone(),
                    request.bearer,
                    request.body > 0,
                )
            })
            .collect::<Vec<_>>()
    };
    let exchange = || {
        (
            "POST".to_string(),
            "/auth/grant/session".to_string(),
            Some(owner.clone()),
            false,
            true,
        )
    };
    let expected = [
        // The signer posts its approval to the relay and makes no request to the homeserver.
        vec![],
        // The grant exchange: the signed grant and its proof of possession, sent to the domain.
        vec![exchange()],
        // A new bearer, minted the same way.
        vec![exchange()],
        // The SDK's feature probe, then the write with its bearer.
        vec![
            ("GET".to_string(), "/info".to_string(), None, false, false),
            (
                "PUT".to_string(),
                format!("/storage/{owner}/pub/grant/written"),
                None,
                true,
                true,
            ),
        ],
        // The revocation: the grant and its proof again, not the bearer.
        vec![(
            "DELETE".to_string(),
            "/auth/grant/session".to_string(),
            Some(owner.clone()),
            false,
            true,
        )],
    ];
    for ((phase, requests), expected) in phases.iter().zip(expected) {
        assert_eq!(shape(requests), expected, "{phase}");
    }
    assert_eq!(setup.domain.failed_handshakes(), 0);
}

/// Claim 7. A missing record is `RecordUnresolved` everywhere, never terminal and never `NotFound`. A user key with no
/// record at sign-in: the SDK's exchange looks up the user's homeserver, finds none and returns a validation error, which
/// `approval_error` maps. It used to end as `AuthRejected`, the terminal "grant rejected", though nothing was wrong with
/// the grant. A homeserver key with no record at restore (restore goes to the homeserver named in the grant and never
/// reads the user's record), and a public read of a user with no record: pkarr's resolver finds no host for the key.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn a_missing_record_is_unresolved_at_sign_in_restore_and_read() {
    proxies_off();
    let net = testnet().await;
    testnet_is_local(&net);
    let relay = format!(
        "{}/inbox",
        net.http_relay().local_url().as_str().trim_end_matches('/')
    );

    // A user who never signed up: no record anywhere.
    let identity = Keypair::random();
    let flow = start_with_client(
        CAPS.into(),
        FlowKind::Signin,
        "pubky.app".into(),
        relay,
        no_callbacks(),
        net.client().unwrap(),
    )
    .await
    .unwrap();
    net.sdk()
        .unwrap()
        .signer(identity.clone())
        .approve_auth(flow.clone().authorization_url().await.unwrap())
        .await
        .unwrap();
    let start = Instant::now();
    let sign_in = tokio::time::timeout(Duration::from_secs(30), flow.approve(CancelToken::new()))
        .await
        .unwrap()
        .map(|_| ());
    println!(
        "MISSING user_record sign_in={sign_in:?} elapsed_ms={}",
        start.elapsed().as_millis()
    );

    // A stored grant whose homeserver key has no record.
    let start = Instant::now();
    let restore = tokio::time::timeout(
        Duration::from_secs(30),
        restore_with_client(
            v1_record(Keypair::random().public_key(), &identity, CAPS),
            net.client().unwrap(),
            CancelToken::new(),
        ),
    )
    .await
    .unwrap()
    .map(|_| ());
    println!(
        "MISSING homeserver_record restore={restore:?} elapsed_ms={}",
        start.elapsed().as_millis()
    );

    // A public read of the same user, who has no record.
    let start = Instant::now();
    let read = public_get_with_client(
        format!("pubky://{}/pub/grant/x", identity.public_key().z32()),
        net.client().unwrap(),
    )
    .await;
    println!(
        "MISSING user_record public_get={read:?} elapsed_ms={}",
        start.elapsed().as_millis()
    );

    assert_eq!(sign_in, Err(AppError::RecordUnresolved));
    assert_eq!(restore, Err(AppError::RecordUnresolved));
    assert_eq!(read, Err(AppError::RecordUnresolved));
}

mod device;

mod route_report;

mod policy;

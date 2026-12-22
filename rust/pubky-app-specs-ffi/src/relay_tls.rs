//! Android's TLS for PKARR relay requests. Compiled only for Android and into this crate's own unit tests.
//!
//! Left to itself, pkarr's relay client uses reqwest's default certificate verifier, rustls-platform-verifier. On Android
//! that runs the system's revocation check, which fails for the default relays: their Let's Encrypt certificates name a
//! CRL over `http://`, which the app's cleartext policy blocks, and no OCSP responder. The verifier then answers
//! "Revoked" and no relay can be asked. So on Android every pkarr client the crate builds (`crate::network::build`,
//! `crate::route_report::build_probe`) gets `relay_client()` instead:
//!
//! - trust anchors: the Mozilla roots bundled in `webpki-roots`, not the device's store;
//! - rustls checks the chain, its signatures, the validity period and the host name as usual;
//! - revocation is not checked.
//!
//! pkarr still verifies the signature of every packet a relay returns, so a relay cannot forge a record whatever its
//! certificate. The SDK's own client for ordinary HTTPS hosts has the same policy. What it costs: a revoked relay
//! certificate is accepted until it expires, and roots added to or removed from the device's store do not count for
//! relays.
//!
//! Only the certificate check differs from the client pkarr 9.0.0 builds (`reqwest::Client::builder().build()`): the
//! crypto provider, TLS versions and ALPN below are what reqwest would choose, and the proxy variables, redirects, DNS
//! and the absence of a user agent are the same builder's defaults. pkarr puts its relay timeout on each request, not on
//! the client, so that stays too.

use crate::auth::{AppError, Result};
use rustls::{crypto::CryptoProvider, ClientConfig, RootCertStore};
use std::sync::Arc;

/// The client for relay requests. `AppError::Network` when it cannot be built: never a panic, which would be a crash.
pub(crate) fn relay_client() -> Result<reqwest::Client> {
    #[cfg(test)]
    if let Some(client) = fixture::replacement() {
        return client;
    }
    relay_client_builder(bundled_roots())?
        .build()
        .map_err(|_| AppError::Network)
}

/// Mozilla's roots, as compiled into the library.
pub(crate) fn bundled_roots() -> RootCertStore {
    webpki_roots::TLS_SERVER_ROOTS.iter().cloned().collect()
}

/// The relay client's configuration with `roots` as its only trust anchors: `bundled_roots()` in the app.
pub(crate) fn relay_client_builder(roots: RootCertStore) -> Result<reqwest::ClientBuilder> {
    // As reqwest picks it: the process's default provider if one is installed, otherwise aws-lc-rs.
    let provider = CryptoProvider::get_default()
        .cloned()
        .unwrap_or_else(|| Arc::new(rustls::crypto::aws_lc_rs::default_provider()));
    let mut tls = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|_| AppError::Network)?
        .with_root_certificates(roots)
        .with_no_client_auth();
    // reqwest sets no ALPN on a configuration it is given. It is built without HTTP/2 here, so this is its own choice.
    tls.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(reqwest::Client::builder().tls_backend_preconfigured(tls))
}

/// A loopback relay with a certificate shaped as the real relays' are, and a way for a test to have `relay_client()`
/// trust it.
#[cfg(test)]
pub(crate) mod fixture {
    use super::*;
    use pubky::pkarr::{Keypair, SignedPacket};
    use rustls::pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer};
    use std::{cell::RefCell, net::Ipv4Addr, time::Duration};
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
        task::JoinHandle,
    };

    /// The longest either side of a test connection may take.
    pub(crate) const DEADLINE: Duration = Duration::from_secs(10);

    // Test-only certificates (`relay_tls/`), from a root and an intermediate made for them, whose keys were not kept.
    // The leaf names `relay.test` and 127.0.0.1, a CRL and a CA issuers URL nobody serves, and no OCSP responder.
    pub(crate) const ROOT: &[u8] = include_bytes!("relay_tls/root.pem");
    pub(super) const UNRELATED_ROOT: &[u8] = include_bytes!("relay_tls/unrelated-root.pem");
    /// Valid until 2125, then the intermediate.
    pub(crate) const VALID: &[u8] = include_bytes!("relay_tls/valid-chain.pem");
    /// The same leaf, valid in 2020 only, then the intermediate.
    pub(super) const EXPIRED: &[u8] = include_bytes!("relay_tls/expired-chain.pem");
    const LEAF_KEY: &[u8] = include_bytes!("relay_tls/leaf-key.pem");

    thread_local! {
        static REPLACEMENT: RefCell<Option<Result<reqwest::Client>>> = const { RefCell::new(None) };
    }

    pub(super) fn replacement() -> Option<Result<reqwest::Client>> {
        REPLACEMENT.with_borrow(Clone::clone)
    }

    /// Runs `f` with `relay_client()` answering `client` on this thread.
    pub(crate) fn with_relay_client<T>(
        client: Result<reqwest::Client>,
        f: impl FnOnce() -> T,
    ) -> T {
        struct Reset;
        impl Drop for Reset {
            fn drop(&mut self) {
                REPLACEMENT.set(None);
            }
        }
        REPLACEMENT.set(Some(client));
        let _reset = Reset;
        f()
    }

    pub(crate) fn roots(pem: &[u8]) -> RootCertStore {
        let mut roots = RootCertStore::empty();
        roots
            .add(CertificateDer::from_pem_slice(pem).unwrap())
            .unwrap();
        roots
    }

    /// The app's relay client but for its roots, never through a proxy, and with a deadline.
    pub(crate) fn client_trusting(roots: RootCertStore) -> reqwest::ClientBuilder {
        relay_client_builder(roots)
            .unwrap()
            .no_proxy()
            .timeout(DEADLINE)
    }

    pub(crate) struct Relay {
        pub(crate) port: u16,
        /// Whether its one connection completed a handshake and was answered.
        pub(crate) answered: JoinHandle<bool>,
    }

    impl Relay {
        pub(crate) fn url(&self) -> String {
            format!("https://127.0.0.1:{}/", self.port)
        }
    }

    /// Takes one connection on 127.0.0.1, presents `chain` and answers one request with `body`, all within `DEADLINE`.
    pub(crate) async fn serve(chain: &[u8], body: Vec<u8>) -> Relay {
        let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
        let config = rustls::ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(
                CertificateDer::pem_slice_iter(chain)
                    .collect::<std::result::Result<_, _>>()
                    .unwrap(),
                PrivateKeyDer::from_pem_slice(LEAF_KEY).unwrap(),
            )
            .unwrap();
        let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(config));
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let answered = tokio::spawn(async move {
            let exchange = async {
                let (tcp, _) = listener.accept().await?;
                let mut stream = acceptor.accept(tcp).await?;
                let mut request = Vec::new();
                while !request.ends_with(b"\r\n\r\n") {
                    request.push(stream.read_u8().await?);
                }
                let head = format!(
                    "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    body.len()
                );
                stream.write_all(head.as_bytes()).await?;
                stream.write_all(&body).await?;
                stream.shutdown().await
            };
            matches!(tokio::time::timeout(DEADLINE, exchange).await, Ok(Ok(())))
        });
        Relay { port, answered }
    }

    /// A relay that holds one record, and the record's key.
    pub(crate) async fn serve_record() -> (Relay, pubky::pkarr::PublicKey) {
        let key = Keypair::random();
        let packet = SignedPacket::builder()
            .txt("_test".try_into().unwrap(), "v".try_into().unwrap(), 30)
            .sign(&key)
            .unwrap();
        let relay = serve(VALID, packet.to_relay_payload().to_vec()).await;
        (relay, key.public_key())
    }
}

#[cfg(test)]
mod tests {
    use super::{fixture::*, *};

    /// One GET of `host` from a loopback server presenting `chain`: the status, or the error with its causes; and
    /// whether the server got as far as answering.
    async fn get(
        roots: RootCertStore,
        chain: &[u8],
        host: &str,
    ) -> (std::result::Result<u16, String>, bool) {
        let relay = serve(chain, b"ok".to_vec()).await;
        let result = client_trusting(roots)
            .resolve(host, ([127, 0, 0, 1], relay.port).into())
            .build()
            .unwrap()
            .get(format!("https://{host}:{}/", relay.port))
            .send()
            .await
            .map(|response| response.status().as_u16())
            .map_err(|error| format!("{error:?}"));
        (result, relay.answered.await.unwrap())
    }

    async fn is_refused(roots: RootCertStore, chain: &[u8], host: &str, reason: &str) {
        let (result, answered) = get(roots, chain, host).await;
        let error = result.expect_err("the certificate must be refused");
        assert!(error.contains(reason), "expected {reason}: {error}");
        assert!(!answered, "the server answered a refused client");
    }

    /// Its CRL is unreachable and it names no OCSP responder, as on the real relays under the app's cleartext policy.
    #[tokio::test]
    async fn a_valid_chain_with_only_an_unreachable_crl_is_accepted() {
        assert_eq!(get(roots(ROOT), VALID, "relay.test").await, (Ok(200), true));
    }

    #[tokio::test]
    async fn an_untrusted_issuer_is_refused() {
        is_refused(roots(UNRELATED_ROOT), VALID, "relay.test", "UnknownIssuer").await;
    }

    #[tokio::test]
    async fn the_bundled_roots_refuse_a_chain_to_a_private_ca() {
        assert!(!bundled_roots().is_empty());
        is_refused(bundled_roots(), VALID, "relay.test", "UnknownIssuer").await;
    }

    #[tokio::test]
    async fn an_expired_certificate_is_refused() {
        is_refused(roots(ROOT), EXPIRED, "relay.test", "Expired").await;
    }

    #[tokio::test]
    async fn a_certificate_for_another_host_is_refused() {
        is_refused(roots(ROOT), VALID, "other.test", "NotValidForName").await;
    }

    /// The client the app gets, with nothing replaced: reqwest accepts the configuration.
    #[test]
    fn the_apps_relay_client_builds() {
        assert!(relay_client().is_ok());
    }
}

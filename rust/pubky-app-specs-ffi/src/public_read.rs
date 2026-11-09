//! The four public reads, through UniFFI: a file, a directory listing, a user's homeserver and a key's HTTPS records.
//!
//! Thin glue over the `pubky` SDK, on the crate's one client and with no session. None of them takes a `CancelToken`: a
//! read runs to its end, and callers check `Task.isCancelled` after it returns. docs/architecture.md, "Execution", has
//! the rules.
//!
//! As in `auth.rs`, every error is built from fixed text. `AppError::NotFound` means a real HTTP 404 and nothing else,
//! because Swift overwrites and empties things on it: a user with no homeserver is `None`, a packet without HTTPS records
//! is an empty list, and every other failed PKARR lookup is `Network`.

use crate::auth::{http_client, invalid, storage_error, work, AppError, CancelToken, Result};
use base64::Engine as _;
use pubky::{
    pkarr::{
        dns::rdata::{RData, SVCParam},
        ResolvePolicy, SignedPacket,
    },
    PubkyHttpClient, PublicKey,
};

/// The SvcParam key of `port` (RFC 9460).
const PORT_PARAM: u16 = 3;

/// One HTTPS record of a signed packet. An empty `target` is the key's own direct endpoint.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct HttpsRecord {
    pub name: String,
    pub priority: u16,
    pub target: String,
    pub port: Option<u16>,
}

/// Valid UTF-8 unchanged, anything else as `base64:` and standard base64: a read never fails on what its bytes are.
fn body_text(bytes: &[u8]) -> String {
    match std::str::from_utf8(bytes) {
        Ok(text) => text.to_string(),
        Err(_) => format!(
            "base64:{}",
            base64::engine::general_purpose::STANDARD.encode(bytes)
        ),
    }
}

/// Bare z-base32, and the `pubky` prefixed form.
fn public_key(input: &str) -> Result<PublicKey> {
    PublicKey::try_from(input).map_err(|_| invalid())
}

/// Every HTTPS record in packet order: no SVCB, no name filter, and of the SvcParams only the port.
fn https_records(packet: &SignedPacket) -> Vec<HttpsRecord> {
    packet
        .all_resource_records()
        .filter_map(|record| {
            let RData::HTTPS(https) = &record.rdata else {
                return None;
            };
            let port = match https.0.get_param(PORT_PARAM) {
                Some(SVCParam::Port(port)) => Some(*port),
                _ => None,
            };
            Some(HttpsRecord {
                name: record.name.to_string(),
                priority: https.0.priority,
                target: https.0.target.to_string(),
                port,
            })
        })
        .collect()
}

pub(crate) async fn public_get_with_client(url: String, client: PubkyHttpClient) -> Result<String> {
    work(CancelToken::new(), async move {
        let response = pubky::Pubky::with_client(client)
            .public_storage()
            .get(url.as_str())
            .await
            .map_err(storage_error)?;
        let bytes = response.bytes().await.map_err(|_| AppError::Network)?;
        Ok(body_text(&bytes))
    })
    .await
}

pub(crate) async fn public_list_with_client(
    url: String,
    client: PubkyHttpClient,
) -> Result<Vec<String>> {
    work(CancelToken::new(), async move {
        let storage = pubky::Pubky::with_client(client).public_storage();
        let resources = storage
            .list(url.as_str())
            .map_err(storage_error)?
            .send()
            .await
            .map_err(storage_error)?;
        Ok(resources
            .iter()
            .map(|resource| resource.to_pubky_url())
            .collect())
    })
    .await
}

pub(crate) async fn resolve_homeserver_with_client(
    pubky: String,
    client: PubkyHttpClient,
) -> Result<Option<String>> {
    work(CancelToken::new(), async move {
        let homeserver = pubky::Pubky::with_client(client)
            .get_homeserver_of(&public_key(&pubky)?)
            .await
            .map_err(storage_error)?;
        Ok(homeserver.map(|key| key.z32()))
    })
    .await
}

pub(crate) async fn resolve_https_records_with_client(
    key: String,
    client: PubkyHttpClient,
) -> Result<Vec<HttpsRecord>> {
    work(CancelToken::new(), async move {
        let key = public_key(&key)?;
        let packet = client
            .pkarr()
            .resolve(&key, ResolvePolicy::CacheFirst)
            .await
            .map_err(|error| storage_error(error.into()))?;
        Ok(https_records(&packet))
    })
    .await
}

/// A public file at a `pubky://` address, as text (see `body_text`).
#[uniffi::export(async_runtime = "tokio")]
pub async fn public_get(url: String) -> Result<String> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    public_get_with_client(url, client).await
}

/// The homeserver's default page of a public directory (`url` ends in `/`), as `pubky://` URLs in its order.
#[uniffi::export(async_runtime = "tokio")]
pub async fn public_list(url: String) -> Result<Vec<String>> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    public_list_with_client(url, client).await
}

/// The key of a user's homeserver (bare z-base32), `None` when PKARR has none for them.
#[uniffi::export(async_runtime = "tokio")]
pub async fn resolve_homeserver(pubky: String) -> Result<Option<String>> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    resolve_homeserver_with_client(pubky, client).await
}

/// The HTTPS records of a key's signed packet, in packet order.
#[uniffi::export(async_runtime = "tokio")]
pub async fn resolve_https_records(public_key: String) -> Result<Vec<HttpsRecord>> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    resolve_https_records_with_client(public_key, client).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use pubky::pkarr::{
        dns::{
            rdata::{A, SVCB},
            Name,
        },
        errors::ResolveError,
        Keypair,
    };
    use std::borrow::Cow;

    fn apex() -> Name<'static> {
        Name::new(".").unwrap()
    }

    fn direct(priority: u16, port: u16) -> SVCB<'static> {
        let mut record = SVCB::new(priority, apex());
        record.set_port(port);
        record
    }

    fn icann(priority: u16) -> SVCB<'static> {
        SVCB::new(priority, Name::new("homeserver.pubky.app").unwrap())
    }

    /// homeserver.pubky.app's signed packet: the PubkyTLS endpoint and the ICANN one.
    #[test]
    fn production_records_keep_packet_order_target_and_port() {
        let keypair = Keypair::random();
        let key = keypair.public_key().to_z32();
        let packet = SignedPacket::builder()
            .https(apex(), direct(1, 6287), 3600)
            .https(apex(), icann(10), 3600)
            .sign(&keypair)
            .unwrap();
        assert_eq!(
            https_records(&packet),
            vec![
                HttpsRecord {
                    name: key.clone(),
                    priority: 1,
                    target: String::new(),
                    port: Some(6287),
                },
                HttpsRecord {
                    name: key,
                    priority: 10,
                    target: "homeserver.pubky.app".into(),
                    port: None,
                },
            ]
        );
    }

    /// The selector sorts by priority, and leaves ties in the order this returns.
    #[test]
    fn records_are_not_sorted_here() {
        let keypair = Keypair::random();
        let packet = SignedPacket::builder()
            .https(apex(), icann(10), 3600)
            .https(apex(), direct(1, 6287), 3600)
            .sign(&keypair)
            .unwrap();
        let priorities: Vec<u16> = https_records(&packet)
            .iter()
            .map(|record| record.priority)
            .collect();
        assert_eq!(priorities, vec![10, 1]);
    }

    #[test]
    fn only_https_records_are_returned() {
        let keypair = Keypair::random();
        let packet = SignedPacket::builder()
            .svcb(Name::new("_pubky").unwrap(), icann(0), 3600)
            .https(apex(), icann(10), 3600)
            .sign(&keypair)
            .unwrap();
        let records = https_records(&packet);
        assert_eq!(records.len(), 1);
        assert_eq!(records[0].priority, 10);
    }

    /// The testnet's localhost record carries its HTTP port this way.
    #[test]
    fn unknown_svc_params_are_dropped() {
        let keypair = Keypair::random();
        let mut record = icann(10);
        record.set_param(SVCParam::Unknown(65280, Cow::Borrowed(&[0x1f, 0x90])));
        let packet = SignedPacket::builder()
            .https(apex(), record, 3600)
            .sign(&keypair)
            .unwrap();
        assert_eq!(https_records(&packet)[0].port, None);
    }

    #[test]
    fn a_packet_without_https_records_is_an_empty_list() {
        let keypair = Keypair::random();
        let packet = SignedPacket::builder()
            .rdata(apex(), RData::A(A { address: 1 }), 3600)
            .sign(&keypair)
            .unwrap();
        assert_eq!(https_records(&packet), vec![]);
    }

    #[test]
    fn valid_utf8_is_unchanged_and_the_rest_is_base64() {
        assert_eq!(body_text(b""), "");
        assert_eq!(body_text("héllo".as_bytes()), "héllo");
        assert_eq!(body_text(&[0xff, 0xfe, 0x00]), "base64://4A");
    }

    #[test]
    fn every_failed_resolve_is_a_network_failure() {
        for error in [
            ResolveError::NotFound,
            ResolveError::NoDhtNodesQueried,
            ResolveError::NoResponses,
            ResolveError::NoUsableResponses,
            ResolveError::UnexpectedResponses,
            ResolveError::InvalidSignedPacket { seq: 1 },
        ] {
            assert_eq!(storage_error(error.into()), AppError::Network);
        }
    }

    fn is_validation<T: std::fmt::Debug>(result: Result<T>) {
        assert!(
            matches!(result, Err(AppError::Validation { .. })),
            "{result:?}"
        );
    }

    #[tokio::test]
    async fn a_bad_address_or_key_is_refused_before_the_network() {
        let key = Keypair::random().public_key().to_z32();
        for url in [
            "garbage".to_string(),
            "https://example.com/pub/a".to_string(),
            format!("pubky://{key}/pub/a/../b"),
        ] {
            is_validation(public_get(url).await);
        }
        for url in [
            "garbage".to_string(),
            "garbage/".to_string(),
            format!("pubky://{key}/pub/no-trailing-slash"),
        ] {
            is_validation(public_list(url).await);
        }
        is_validation(resolve_homeserver("garbage".into()).await);
        is_validation(resolve_https_records("garbage".into()).await);
    }
}

//! The two public reads, through UniFFI: a file and a directory listing.
//!
//! Thin glue over the `pubky` SDK, on the app's current client (`crate::network`) and with no session. Neither takes a `CancelToken`: a read
//! runs to its end, and callers check `Task.isCancelled` after it returns. docs/architecture.md, "Execution", has the
//! rules. The app resolves no homeserver itself: the SDK does it for these reads, and owned requests go to the issuer
//! of the held session (`auth.rs`).
//!
//! As in `auth.rs`, every error is built from fixed text. `AppError::NotFound` means a real HTTP 404 and nothing else,
//! because Swift overwrites and empties things on it; a failed PKARR lookup is `RecordUnresolved`.

use crate::auth::{storage_error, work, AppError, CancelToken, Result};
use crate::network::http_client;
use base64::Engine as _;
use pubky::PubkyHttpClient;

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

/// A public file at a `pubky://` address, as text (see `body_text`).
///
/// The client comes before the address is parsed, here and in `public_list`: the Android smoke test
/// (`RustCrateSmokeTest`) relies on that order to show that its bad address got past the TLS gate.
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

#[cfg(test)]
mod tests {
    use super::*;
    use pubky::pkarr::{errors::ResolveError, Keypair};

    #[test]
    fn valid_utf8_is_unchanged_and_the_rest_is_base64() {
        assert_eq!(body_text(b""), "");
        assert_eq!(body_text("héllo".as_bytes()), "héllo");
        assert_eq!(body_text(&[0xff, 0xfe, 0x00]), "base64://4A");
    }

    #[test]
    fn every_failed_resolve_is_an_unresolved_record() {
        for error in [
            ResolveError::NotFound,
            ResolveError::NoDhtNodesQueried,
            ResolveError::NoResponses,
            ResolveError::NoUsableResponses,
            ResolveError::UnexpectedResponses,
            ResolveError::InvalidSignedPacket { seq: 1 },
        ] {
            assert_eq!(storage_error(error.into()), AppError::RecordUnresolved);
        }
    }

    fn is_validation<T: std::fmt::Debug>(result: Result<T>) {
        assert!(
            matches!(result, Err(AppError::Validation { .. })),
            "{result:?}"
        );
    }

    #[tokio::test]
    async fn a_bad_address_is_refused_before_the_network() {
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
    }
}

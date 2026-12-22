//! Grant sessions and every owned homeserver request, through UniFFI.
//!
//! Thin glue over the `pubky` SDK: the SDK does the grant flow, the proof of possession, the bearer refresh for a
//! session we hold, and one refresh-and-resend of a replayable request refused with a 401. What lives here is what the SDK
//! leaves to its caller on native: one more invocation of a replayable call a 401 outlived, the whole recovery of a
//! streamed upload (whose body the SDK cannot resend), a watchdog for that upload, the check that a write was answered
//! where it was sent, cancellation Swift can reach, and errors typed per operation. docs/architecture.md, "Grant
//! sessions", has the rules.
//!
//! Nothing here may put a grant secret, a bearer, saved flow state or an invite code in an error, in `Debug` or in a log:
//! every error is built from fixed text, and upstream errors are dropped after their category is read.

use crate::network::http_client;
use futures_util::StreamExt;
use pubky::{PubkyHttpClient, PubkySession};
use std::{
    fmt,
    future::Future,
    sync::{Arc, OnceLock},
    time::Duration,
};
use tokio::{sync::Mutex, time::Instant};
use tokio_util::sync::CancellationToken;

/// At most this many sends of a streamed upload, whatever the mix of stale bearers and lost connections.
const MAX_SENDS: usize = 4;

/// At most this many SDK invocations of a replayable call. The SDK refreshes and resends a 401 once inside each, so a call
/// makes at most four storage sends before any policy above this crate.
const MAX_REPLAYS: usize = 2;

/// How long a legacy cookie's revocation may hold up the launch that migrates it.
const LEGACY_REVOKE_TIMEOUT: Duration = Duration::from_secs(5);

#[derive(Debug, Clone, PartialEq, thiserror::Error, uniffi::Error)]
pub enum AppError {
    /// A failure with nothing more to say about it: the SDK hides its cause (a bearer refresh, a body), or it is not the
    /// homeserver's (the sign-in relay, a client that could not be built).
    #[error("Network failure")]
    Network,
    /// A 401 on a storage request, after the retries. Retryable, never a sign-out: another refresh may have replaced the
    /// bearer while the request was in flight.
    #[error("Retryable unauthorized")]
    Unauthorized,
    /// The grant itself is expired, revoked or unusable. The only terminal outcome.
    #[error("Grant rejected")]
    AuthRejected,
    #[error("Forbidden")]
    Forbidden,
    #[error("Not found")]
    NotFound,
    #[error("Rate limited")]
    RateLimited,
    #[error("Server status {status}")]
    Server { status: u16 },
    /// Fixed text only.
    #[error("Invalid input: {message}")]
    Validation { message: String },
    #[error("Cancelled")]
    Cancelled,
    // New variants go last: the bindings read them by position.
    /// No usable PKARR record was found for the user or the homeserver: there is none, or nobody answered the lookup, as
    /// on a phone that is offline. Retryable like `Network`, never terminal.
    #[error("Record not resolved")]
    RecordUnresolved,
    /// The lookup succeeded and the homeserver did not answer: connecting, TLS or a timeout. Retryable like `Network`,
    /// never terminal.
    #[error("Homeserver unreachable")]
    HomeserverUnreachable,
}

pub(crate) type Result<T> = std::result::Result<T, AppError>;

/// One send's failure, before the retry rules. `ConnectionLost` never reaches Swift.
#[derive(Debug, PartialEq)]
pub(crate) enum SendError {
    App(AppError),
    /// `put_file` only: the connection died mid-body, which may be a 401 the client never got to read. A server that
    /// answers before reading the whole body closes with unread data, so the client can see the reset first.
    ConnectionLost,
}

impl From<AppError> for SendError {
    fn from(error: AppError) -> Self {
        Self::App(error)
    }
}

pub(crate) fn invalid() -> AppError {
    AppError::Validation {
        message: "Invalid input".into(),
    }
}

fn status_error(status: u16, exchange: bool) -> AppError {
    match status {
        401 | 404 if exchange => AppError::AuthRejected,
        401 => AppError::Unauthorized,
        403 => AppError::Forbidden,
        404 => AppError::NotFound,
        429 => AppError::RateLimited,
        _ => AppError::Server { status },
    }
}

/// A request to a homeserver that got no answer, by the types in its source chain and the SDK's category, never by text.
fn transport_error(transport: &reqwest::Error) -> AppError {
    use pubky::{errors::RequestErrorKind, pkarr::extra::reqwest::CouldNotResolveHost};
    let mut source = std::error::Error::source(transport);
    while let Some(error) = source {
        if error.is::<CouldNotResolveHost>() {
            return AppError::RecordUnresolved;
        }
        source = error.source();
    }
    match RequestErrorKind::from_transport(transport) {
        RequestErrorKind::Timeout
        | RequestErrorKind::Connection
        | RequestErrorKind::TlsVerification => AppError::HomeserverUnreachable,
        // `#[non_exhaustive]`. A body, a decode and a connection lost after it was made say nothing about reaching it.
        _ => AppError::Network,
    }
}

/// `force_refresh` and the SDK's own refresh inside a request. Only an exchange the homeserver refused (401, 404) ends the
/// grant. No status, a success status or an oversized answer is a refresh that did not get through, never a refusal: a
/// malformed or truncated response can carry a 200, and the session has to survive it.
fn refresh_error(error: pubky::CredentialRefreshError) -> AppError {
    use pubky::CredentialRefreshError::*;
    match error {
        Request {
            status: Some(status),
        } if !status.is_success() => status_error(status.as_u16(), true),
        Request { .. } | Oversized { .. } => AppError::Network,
        // `#[non_exhaustive]`: a kind this crate does not know yet keeps the credential.
        _ => AppError::Network,
    }
}

/// Restoring a stored credential, and an approved flow's exchange (`approval_error`). A stored token that is malformed,
/// invalid or expired and a refused exchange end the grant; everything else keeps the credential for a retry. Every
/// variant is named, so an SDK bump that adds one does not compile until it is mapped here.
fn restore_error(error: pubky::Error) -> AppError {
    use pubky::{
        errors::{AuthError, RequestError},
        Error::*,
    };
    match error {
        CredentialRefresh(error) => refresh_error(error),
        Request(RequestError::Server { status, .. }) => status_error(status.as_u16(), true),
        Request(RequestError::Validation { .. }) | Authentication(AuthError::Validation(_)) => {
            AppError::AuthRejected
        }
        // No status of the request's own: the server may not have answered, or answered with something unreadable or too
        // large (connect, timeout, TLS, body, decode). The credential stays.
        Request(RequestError::Transport(transport)) => transport_error(&transport),
        Request(RequestError::DecodeJson { .. } | RequestError::Oversized { .. }) => {
            AppError::Network
        }
        Authentication(
            AuthError::CookieSessionRecord(_)
            | AuthError::VerificationFailed(_)
            | AuthError::DecryptError(_)
            | AuthError::RequestExpired
            | AuthError::RedirectDeclined(_),
        )
        | Parse(_) => invalid(),
        Pkarr(_) => AppError::RecordUnresolved,
        Build(_) => AppError::Network,
    }
}

/// `await_approval`, which polls the sign-in relay and then sends the approved grant to the user's homeserver.
///
/// - `RequestError::Validation` is the user's missing homeserver record. At a restore it is a malformed stored secret
///   instead. A relay that cannot work (a `pubky`-prefixed host, or a key host with a `/storage/` path) gives it too and
///   also reads as `RecordUnresolved`, which is accepted: it is retryable, and neither app can configure such a relay.
/// - A transport failure is the homeserver's only when the failed request is the exchange. Any other is the relay's, or
///   has no URL to tell, and stays `Network`.
fn approval_error(error: pubky::Error, relay: &reqwest::Url) -> AppError {
    use pubky::{errors::RequestError, Error::Request};
    match error {
        Request(RequestError::Validation { .. }) => AppError::RecordUnresolved,
        Request(RequestError::Transport(transport))
            if !transport.url().is_some_and(|url| {
                url.origin() != relay.origin() && url.path() == "/auth/grant/session"
            }) =>
        {
            AppError::Network
        }
        error => restore_error(error),
    }
}

/// An owned storage request. A 401 is retryable: the bearer the request carried may simply have been replaced. Every
/// variant is named, as in `restore_error`.
pub(crate) fn storage_error(error: pubky::Error) -> AppError {
    use pubky::{errors::RequestError, Error::*};
    match error {
        CredentialRefresh(error) => refresh_error(error),
        Request(RequestError::Server { status, .. }) => status_error(status.as_u16(), false),
        Request(RequestError::Validation { .. }) | Authentication(_) | Parse(_) => invalid(),
        Request(RequestError::Transport(transport)) => transport_error(&transport),
        Request(RequestError::DecodeJson { .. } | RequestError::Oversized { .. }) => {
            AppError::Network
        }
        Pkarr(_) => AppError::RecordUnresolved,
        Build(_) => AppError::Network,
    }
}

/// A lost connection on an upload may hide a 401 (`SendError::ConnectionLost`). A connect error may not: nothing was
/// sent, so a phone without a network makes no extra round of attempts. Matches types and kinds, never text: an
/// `io::Error`, or hyper's `IncompleteMessage`, a connection closed cleanly before any answer, which carries none.
fn connection_lost(transport: &reqwest::Error) -> bool {
    if transport.is_connect() {
        return false;
    }
    let mut source = std::error::Error::source(transport);
    while let Some(error) = source {
        if error
            .downcast_ref::<hyper::Error>()
            .is_some_and(hyper::Error::is_incomplete_message)
        {
            return true;
        }
        if let Some(io) = error.downcast_ref::<std::io::Error>() {
            use std::io::ErrorKind::*;
            if matches!(
                io.kind(),
                BrokenPipe | ConnectionReset | ConnectionAborted | UnexpectedEof
            ) {
                return true;
            }
        }
        source = error.source();
    }
    false
}

fn upload_error(error: pubky::Error) -> SendError {
    if let pubky::Error::Request(pubky::errors::RequestError::Transport(transport)) = &error {
        if connection_lost(transport) {
            return SendError::ConnectionLost;
        }
    }
    storage_error(error).into()
}

pub(crate) fn runtime() -> &'static tokio::runtime::Runtime {
    static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("the session runtime starts")
    })
}

/// Runs SDK work on the crate's runtime, not on async-compat's single-threaded fallback, and stops at `cancel`. UniFFI
/// 0.25.3 never drops a Rust future when the Swift `Task` is cancelled, so cancellation is an explicit call.
pub(crate) async fn work<T: Send + 'static>(
    cancel: Arc<CancelToken>,
    future: impl Future<Output = Result<T>> + Send + 'static,
) -> Result<T> {
    runtime()
        .spawn(async move {
            tokio::select! {
                biased;
                _ = cancel.0.cancelled() => Err(AppError::Cancelled),
                result = future => result,
            }
        })
        .await
        .map_err(|_| AppError::Network)?
}

#[derive(uniffi::Object, Default)]
pub struct CancelToken(CancellationToken);

impl CancelToken {
    pub(crate) fn is_cancelled(&self) -> bool {
        self.0.is_cancelled()
    }

    pub(crate) fn cancelled_future(&self) -> tokio_util::sync::WaitForCancellationFuture<'_> {
        self.0.cancelled()
    }
}

#[uniffi::export]
impl CancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::new(Self::default())
    }

    pub fn cancel(&self) {
        self.0.cancel();
    }
}

/// What the recovery rules did, for the tests. `sends` counts SDK invocations: a replayable one can hold two HTTP sends.
#[derive(Default)]
struct Metrics {
    sends: std::sync::atomic::AtomicU64,
    unauthorized: std::sync::atomic::AtomicU64,
    retries: std::sync::atomic::AtomicU64,
    forces: std::sync::atomic::AtomicU64,
    skipped: std::sync::atomic::AtomicU64,
}

fn inc(counter: &std::sync::atomic::AtomicU64) {
    counter.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
}

/// A replayable call: everything but the streamed upload (docs/architecture.md, "Grant sessions").
///
/// The SDK already refreshes the bearer a 401 refused and resends the request once, under its own credential lock, inside
/// each invocation. A 401 that outlived that gets one more invocation: the bearer the resend carried may itself have been
/// replaced by a refresh that finished in between. Never a forced refresh. At most `MAX_REPLAYS` invocations, so four
/// storage sends, ending in a retryable `Unauthorized`. A refused refresh comes back from the SDK as a refresh error,
/// `AuthRejected`, and stops at once.
async fn replay<T, A, AF>(metrics: &Metrics, mut attempt: A) -> Result<T>
where
    A: FnMut() -> AF,
    AF: Future<Output = std::result::Result<T, SendError>>,
{
    for invocation in 0..MAX_REPLAYS {
        inc(&metrics.sends);
        match attempt().await {
            Ok(value) => return Ok(value),
            Err(SendError::App(AppError::Unauthorized)) => inc(&metrics.unauthorized),
            // Replayable calls never classify a lost connection; if one did, it is not a 401 to replay.
            Err(SendError::ConnectionLost) => return Err(AppError::Network),
            Err(SendError::App(error)) => return Err(error),
        }
        if invocation + 1 < MAX_REPLAYS {
            inc(&metrics.retries);
        }
    }
    Err(AppError::Unauthorized)
}

/// The stale-bearer rules for a streamed upload, whose body the SDK cannot resend (docs/architecture.md, "Grant
/// sessions").
///
/// A 401 is retried once as it is: the usual cause is a refresh running at the same moment, whose credential lock the
/// retry waits for. A second one forces a refresh of the same credential, under `mutex`, and only if the bearer is still
/// the one that failed; if it changed the force is skipped without spending the call's one force. `snapshot` is a hint:
/// the SDK may refresh after it and send a newer bearer. Sends stop at `MAX_SENDS`, ending in a retryable error.
///
/// A force that got no usable answer (`Network`) says nothing about the grant: the homeserver closes the connection it
/// answered a 401 on when it left the body unread, and the refresh may have been sent on it. The next send goes on inside
/// the same budget. The force is not spent, and until a refresh gets through, ours or another call's, a 401 ends as
/// `Network`. Any other failed force ends the call; only a refused one ends the grant.
async fn recover<T, S, SF, R, RF, A, AF>(
    mutex: &Mutex<()>,
    metrics: &Metrics,
    snapshot: S,
    refresh: R,
    mut attempt: A,
) -> Result<T>
where
    S: Fn() -> SF,
    SF: Future<Output = String>,
    R: Fn() -> RF,
    RF: Future<Output = Result<()>>,
    A: FnMut() -> AF,
    AF: Future<Output = std::result::Result<T, SendError>>,
{
    let mut forced = false;
    let mut refresh_lost = false;
    let mut last = AppError::Unauthorized;
    for send in 0..MAX_SENDS {
        let before = snapshot().await;
        inc(&metrics.sends);
        match attempt().await {
            Ok(value) => return Ok(value),
            Err(SendError::App(AppError::Unauthorized)) => {
                // Asked again here: after the last send nothing below tells that another call replaced the bearer.
                last = if refresh_lost && snapshot().await == before {
                    AppError::Network
                } else {
                    AppError::Unauthorized
                };
                inc(&metrics.unauthorized);
            }
            Err(SendError::ConnectionLost) => last = AppError::Network,
            Err(SendError::App(error)) => return Err(error),
        }
        if send == MAX_SENDS - 1 {
            break;
        }
        inc(&metrics.retries);
        if send >= 1 && !forced {
            let _guard = mutex.lock().await;
            if snapshot().await != before {
                refresh_lost = false;
                inc(&metrics.skipped);
            } else {
                match refresh().await {
                    Ok(()) => {
                        refresh_lost = false;
                        forced = true;
                        inc(&metrics.forces);
                    }
                    Err(AppError::Network) => refresh_lost = true,
                    Err(error) => return Err(error),
                }
            }
        }
    }
    Err(last)
}

/// How long each part of one upload attempt may take.
#[derive(Clone, Copy)]
struct UploadLimits {
    /// From the send to the first body poll: PKARR, connect, TLS.
    before_body: Duration,
    /// Between body polls: no bytes consumed for this long is a stall.
    idle_body: Duration,
    /// After the last byte, for the response headers. The homeserver answers a PUT only once it has stored the body.
    response: Duration,
}

/// `before_body` and `response` are 60 s until a real homeserver says otherwise; `idle_body` is the idle timeout the
/// URLSession transport has always used.
const UPLOAD_LIMITS: UploadLimits = UploadLimits {
    before_body: Duration::from_secs(60),
    idle_body: Duration::from_secs(60),
    response: Duration::from_secs(60),
};

#[derive(Clone, Copy)]
enum BodyProgress {
    NotStarted,
    LastPoll(Instant),
}

/// The file as a body, reporting every poll to the watchdog. EOF closes the channel, which switches the watchdog to
/// the response timer.
struct WatchedFile {
    stream: tokio_util::io::ReaderStream<tokio::fs::File>,
    progress: Option<tokio::sync::watch::Sender<BodyProgress>>,
    started: bool,
}

impl futures_util::Stream for WatchedFile {
    type Item = std::io::Result<tokio_util::bytes::Bytes>;

    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Self::Item>> {
        if !self.started {
            self.started = true;
            if let Some(progress) = &self.progress {
                let _ = progress.send(BodyProgress::LastPoll(Instant::now()));
            }
        }
        let result = self.stream.poll_next_unpin(cx);
        if let std::task::Poll::Ready(item) = &result {
            if item.is_none() {
                self.progress.take();
            } else if let Some(progress) = &self.progress {
                let _ = progress.send(BodyProgress::LastPoll(Instant::now()));
            }
        }
        result
    }
}

/// One upload attempt: the file is opened again for every attempt, and `send` gets it as a streamed body. Not reqwest's
/// `read_timeout`, which is one deadline from the start of the request and would count a slow upload as a stall.
async fn send_file<F, Fut>(
    file: &str,
    limits: UploadLimits,
    send: F,
) -> std::result::Result<(), SendError>
where
    F: FnOnce(reqwest::Body) -> Fut,
    Fut: Future<Output = std::result::Result<(), SendError>>,
{
    let file = tokio::fs::File::open(file).await.map_err(|_| invalid())?;
    let (progress, mut watchdog) = tokio::sync::watch::channel(BodyProgress::NotStarted);
    let body = reqwest::Body::wrap_stream(WatchedFile {
        stream: tokio_util::io::ReaderStream::with_capacity(file, 8192),
        progress: Some(progress),
        started: false,
    });
    let started = Instant::now();
    let send = send(body);
    tokio::pin!(send);
    loop {
        let deadline = match *watchdog.borrow() {
            BodyProgress::NotStarted => started + limits.before_body,
            BodyProgress::LastPoll(at) => at + limits.idle_body,
        };
        tokio::select! {
            result = &mut send => return result,
            _ = tokio::time::sleep_until(deadline) => return Err(AppError::Network.into()),
            changed = watchdog.changed() => {
                if changed.is_err() {
                    return tokio::time::timeout(limits.response, &mut send)
                        .await
                        .map_err(|_| SendError::App(AppError::Network))?;
                }
            }
        }
    }
}

/// A followed redirect is an error: the body went somewhere the request did not name.
fn check_final_url(
    requested: &reqwest::Url,
    answered: &reqwest::Url,
) -> std::result::Result<(), SendError> {
    if answered == requested {
        Ok(())
    } else {
        Err(AppError::Server { status: 300 }.into())
    }
}

/// Where `client` sends `method` on `transport`, resolved the same way the SDK resolves its own request, to compare with
/// where the response came from.
async fn resolved_url(
    client: &PubkyHttpClient,
    method: pubky::Method,
    transport: reqwest::Url,
) -> Result<reqwest::Url> {
    Ok(client
        .request_async(method, transport)
        .await
        .map_err(storage_error)?
        .build()
        .map_err(|_| AppError::Network)?
        .url()
        .clone())
}

/// One PUT or DELETE with nothing to stream, `send` being the SDK's call. A 303 is why it needs the check: the client
/// follows it with a GET, and that GET's 200 would report a write that never happened. SDK 0.20 has no way to refuse a
/// redirect, so this finds one after the fact; the write may already have gone to the redirect's target.
pub(crate) async fn send_write<Fut>(
    client: &PubkyHttpClient,
    method: pubky::Method,
    transport: reqwest::Url,
    send: Fut,
) -> std::result::Result<(), SendError>
where
    Fut: Future<Output = pubky::Result<reqwest::Response>>,
{
    let requested = resolved_url(client, method.clone(), transport.clone()).await?;
    let response = send.await.map_err(storage_error)?;
    confirm_write_url(&requested, response.url(), async {
        resolved_url(client, method, transport).await
    })
    .await
}

/// The final URL has to be the one the write was sent to. The SDK resolves the URL again for its own send, and its
/// transport choice can change between the two (a PKARR answer that only just arrived, the direct endpoint coming back
/// after an ICANN fallback, a cache entry expiring), so a mismatch is resolved once more (`again`) before it counts as a
/// redirect. A real redirect matches neither.
///
/// One recheck covers one change of route. A route that changes just before the SDK's send and again before the recheck,
/// which a long upload makes possible (the SDK caches a transport choice and `/info` for 60 s each), matches neither, and
/// a write that may have been stored is reported as a redirect. That fails closed: an error the caller retries with the
/// same idempotent write, never a success for a write that went elsewhere (docs/architecture.md, "Writes reach the issuer").
async fn confirm_write_url<Again>(
    requested: &reqwest::Url,
    answered: &reqwest::Url,
    again: Again,
) -> std::result::Result<(), SendError>
where
    Again: Future<Output = Result<reqwest::Url>>,
{
    if answered == requested {
        return Ok(());
    }
    check_final_url(&again.await?, answered)
}

/// Where the SDK sends a request for `owner`'s `path` from a session `issuer` issued: its own transport URL for the
/// resource, with only the host changed to the issuer's key, as `SessionStorage` does. The owner's PKARR record plays no
/// part, so a missing or stale one cannot send a write elsewhere.
pub(crate) fn issuer_transport_url(
    owner: &pubky::PublicKey,
    issuer: &pubky::PublicKey,
    path: &str,
) -> Result<reqwest::Url> {
    let mut url = pubky::PubkyResource::new(owner.clone(), path)
        .map_err(|_| invalid())?
        .to_transport_url()
        .map_err(|_| invalid())?;
    url.set_host(Some(&issuer.z32())).map_err(|_| invalid())?;
    Ok(url)
}

/// A path of the session's own user: `/pub/…` or `/priv/…`, or an address whose owner is that user (pubky-core-ffi `session_path`).
fn owned_path(owner: &pubky::PublicKey, input: &str) -> Result<String> {
    if input.starts_with('/') {
        return pubky::ResourcePath::parse(input)
            .map(|path| path.as_str().to_string())
            .map_err(|_| invalid());
    }
    let resource = input
        .parse::<pubky::PubkyResource>()
        .map_err(|_| invalid())?;
    if resource.owner != *owner {
        return Err(AppError::Validation {
            message: "The address belongs to a different pubky".into(),
        });
    }
    Ok(resource.path.as_str().to_string())
}

/// A grant session held in memory. It is never replaced while its user stays signed in: recovery refreshes it in place.
#[derive(uniffi::Object)]
pub struct AppSession {
    session: PubkySession,
    /// The homeserver that issued the session. Every owned request goes there, as the SDK's own do.
    issuer: pubky::PublicKey,
    recovery: Mutex<()>,
    metrics: Metrics,
}

impl fmt::Debug for AppSession {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("AppSession")
            .field("pubky", &self.session.public_key().z32())
            .field("credential", &"<redacted>")
            .finish()
    }
}

impl AppSession {
    /// Only a grant session is held: a cookie session is a validation error, never a panic (release builds abort on one).
    async fn from_sdk(session: PubkySession) -> Result<Arc<Self>> {
        let issuer = session
            .as_grant()
            .ok_or_else(invalid)?
            .session_info()
            .await
            .homeserver;
        Ok(Arc::new(Self {
            session,
            issuer,
            recovery: Mutex::new(()),
            metrics: Metrics::default(),
        }))
    }

    async fn bearer(&self) -> String {
        match self.session.as_grant() {
            Some(grant) => grant.current_bearer().await,
            None => String::new(),
        }
    }

    async fn force_refresh(&self) -> Result<()> {
        self.session
            .as_grant()
            .ok_or_else(invalid)?
            .force_refresh()
            .await
            .map(|_| ())
            .map_err(storage_error)
    }

    /// The streamed upload's recovery: mutex, bearer comparison and at most one completed forced refresh.
    async fn recover<T, F, Fut>(&self, attempt: F) -> Result<T>
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = std::result::Result<T, SendError>>,
    {
        recover(
            &self.recovery,
            &self.metrics,
            || self.bearer(),
            || self.force_refresh(),
            attempt,
        )
        .await
    }

    /// Every other owned call: the SDK's refresh and resend, and one more invocation on a 401 it did not clear.
    async fn replay<T, F, Fut>(&self, attempt: F) -> Result<T>
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = std::result::Result<T, SendError>>,
    {
        replay(&self.metrics, attempt).await
    }

    pub(crate) fn sdk_session(&self) -> &PubkySession {
        &self.session
    }

    pub(crate) fn owned_path_for(&self, input: &str) -> Result<String> {
        self.path(input)
    }

    pub(crate) fn transport_url_for(&self, path: &str) -> Result<reqwest::Url> {
        self.transport_url(path)
    }

    pub(crate) async fn replay_op<T, F, Fut>(&self, attempt: F) -> Result<T>
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = std::result::Result<T, SendError>>,
    {
        self.replay(attempt).await
    }

    fn path(&self, input: &str) -> Result<String> {
        owned_path(&self.session.public_key(), input)
    }

    fn transport_url(&self, path: &str) -> Result<reqwest::Url> {
        issuer_transport_url(&self.session.public_key(), &self.issuer, path)
    }

    async fn put_file_with(&self, path: String, file: String, limits: UploadLimits) -> Result<()> {
        let path = self.path(&path)?;
        self.recover(|| send_file(&file, limits, |body| self.put_body(&path, body)))
            .await
    }

    async fn put_body(
        &self,
        path: &str,
        body: reqwest::Body,
    ) -> std::result::Result<(), SendError> {
        let transport = self.transport_url(path)?;
        let requested =
            resolved_url(self.session.client(), pubky::Method::PUT, transport.clone()).await?;
        let response = self
            .session
            .storage()
            .put(path, body)
            .await
            .map_err(upload_error)?;
        confirm_write_url(&requested, response.url(), async {
            resolved_url(self.session.client(), pubky::Method::PUT, transport).await
        })
        .await
    }
}

/// `Content-Length`, `Content-Type`, `ETag` (without its quotes) and `Last-Modified` of a stored file.
#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageStats {
    pub content_length: Option<u64>,
    pub content_type: Option<String>,
    pub etag: Option<String>,
    pub last_modified_ms: Option<u64>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct StorageListOptions {
    pub reverse: bool,
    pub shallow: bool,
    pub limit: Option<u16>,
    pub cursor: Option<String>,
}

#[uniffi::export]
impl AppSession {
    /// The signed-in user (bare z-base32).
    pub fn pubky(&self) -> String {
        self.session.public_key().z32()
    }

    /// The homeserver that issued the session (bare z-base32), where every owned request goes. Read-only: for the route
    /// report (`route_report.rs`), which takes it as its key.
    pub fn homeserver(&self) -> String {
        self.issuer.z32()
    }

    pub fn capabilities(&self) -> Vec<String> {
        self.session
            .info()
            .capabilities()
            .iter()
            .map(ToString::to_string)
            .collect()
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl AppSession {
    /// What `restore_session` takes back. A bearer-equivalent secret: Keychain only.
    pub async fn export_secret(self: Arc<Self>) -> Result<String> {
        work(CancelToken::new(), async move {
            self.session
                .as_grant()
                .ok_or_else(invalid)?
                .export_local_secret()
                .await
                .ok_or_else(invalid)
        })
        .await
    }

    /// Authenticated `GET` of a UTF-8 text file under the user's storage (`/pub/...` or `/priv/...`). `None` on a
    /// 404 only: a 410 is `Server { status: 410 }`, unlike `stats`.
    pub async fn get_text(
        self: Arc<Self>,
        path: String,
        cancel: Arc<CancelToken>,
    ) -> Result<Option<String>> {
        work(cancel, async move {
            let path = self.path(&path)?;
            self.replay(|| async {
                match self.session.storage().get(path.as_str()).await {
                    Ok(response) => response
                        .text()
                        .await
                        .map(Some)
                        .map_err(|_| SendError::App(AppError::Network)),
                    Err(error) => {
                        let mapped = storage_error(error);
                        if mapped == AppError::NotFound {
                            Ok(None)
                        } else {
                            Err(SendError::App(mapped))
                        }
                    }
                }
            })
            .await
        })
        .await
    }

    pub async fn put_text(
        self: Arc<Self>,
        path: String,
        text: String,
        cancel: Arc<CancelToken>,
    ) -> Result<()> {
        work(cancel, async move {
            let path = self.path(&path)?;
            self.replay(|| async {
                send_write(
                    self.session.client(),
                    pubky::Method::PUT,
                    self.transport_url(&path)?,
                    self.session.storage().put(path.as_str(), text.clone()),
                )
                .await
            })
            .await
        })
        .await
    }

    /// Streams `file_path`; the homeserver infers the content type from the bytes and the path.
    pub async fn put_file(
        self: Arc<Self>,
        path: String,
        file_path: String,
        cancel: Arc<CancelToken>,
    ) -> Result<()> {
        work(cancel, async move {
            self.put_file_with(path, file_path, UPLOAD_LIMITS).await
        })
        .await
    }

    pub async fn delete(self: Arc<Self>, path: String, cancel: Arc<CancelToken>) -> Result<()> {
        work(cancel, async move {
            let path = self.path(&path)?;
            self.replay(|| async {
                send_write(
                    self.session.client(),
                    pubky::Method::DELETE,
                    self.transport_url(&path)?,
                    self.session.storage().delete(path.as_str()),
                )
                .await
            })
            .await
        })
        .await
    }

    /// `HEAD` of one of the user's files; `None` on a 404 or 410.
    pub async fn stats(
        self: Arc<Self>,
        path: String,
        cancel: Arc<CancelToken>,
    ) -> Result<Option<StorageStats>> {
        work(cancel, async move {
            let path = self.path(&path)?;
            let stats = self
                .replay(|| async {
                    self.session
                        .storage()
                        .stats(path.as_str())
                        .await
                        .map_err(|error| SendError::App(storage_error(error)))
                })
                .await?;
            Ok(stats.map(|stats| StorageStats {
                content_length: stats.content_length,
                content_type: stats.content_type,
                etag: stats.etag,
                last_modified_ms: stats.last_modified.and_then(|time| {
                    time.duration_since(std::time::UNIX_EPOCH)
                        .ok()
                        .and_then(|elapsed| u64::try_from(elapsed.as_millis()).ok())
                }),
            }))
        })
        .await
    }

    /// One page of a directory of the user's (`path` ends in `/`), as `pubky://` URLs.
    pub async fn list(
        self: Arc<Self>,
        path: String,
        options: StorageListOptions,
        cancel: Arc<CancelToken>,
    ) -> Result<Vec<String>> {
        work(cancel, async move {
            let path = self.path(&path)?;
            let resources = self
                .replay(|| async {
                    let storage = self.session.storage();
                    let mut builder = storage
                        .list(path.as_str())
                        .map_err(|error| SendError::App(storage_error(error)))?
                        .reverse(options.reverse)
                        .shallow(options.shallow);
                    if let Some(limit) = options.limit {
                        builder = builder.limit(limit);
                    }
                    if let Some(cursor) = &options.cursor {
                        builder = builder.cursor(cursor);
                    }
                    builder
                        .send()
                        .await
                        .map_err(|error| SendError::App(storage_error(error)))
                })
                .await?;
            Ok(resources
                .iter()
                .map(|resource| resource.to_pubky_url())
                .collect())
        })
        .await
    }

    /// Revokes the grant on the homeserver.
    pub async fn sign_out(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<()> {
        work(cancel, async move {
            self.session
                .clone()
                .signout()
                .await
                .map_err(|(error, _)| storage_error(error))
        })
        .await
    }

    /// Reads `/priv/social/v1/_migrated.json` with the 30 s preflight bound. `None` when absent (404), `Some(0)` if
    /// unreadable, `Some(rev)` otherwise; transport/auth/403 failures return `Err`.
    pub async fn read_migration_flag(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<Option<u32>> {
        work(cancel, async move {
            crate::social_v1_engine::read_flag_with_timeout(&self).await
        })
        .await
    }

    /// Whether `/pub/pubky.app/` contains at least one entry (1-entry LIST bounded at 30 s).
    pub async fn has_legacy_social_data(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<bool> {
        work(cancel, async move {
            crate::social_v1_engine::has_legacy_data_with_timeout(&self).await
        })
        .await
    }

    /// Runs the full 0.x → social v1 migration over this held session.
    pub async fn run_social_v1_migration(
        self: Arc<Self>,
        stop_on_legacy_data: bool,
        callback: Box<dyn crate::social_v1_engine::V1MigrationProgressCallback>,
        cancel: Arc<CancelToken>,
    ) -> Result<crate::social_v1_engine::V1MigrationReport> {
        let cancel_inner = cancel.clone();
        work(cancel, async move {
            let port = crate::social_v1_engine::SessionPort::new(&self);
            Ok(crate::social_v1_engine::run_migration(
                &port,
                stop_on_legacy_data,
                cancel_inner,
                crate::social_v1_engine::FIRST_BACKOFF_MS,
                |progress| callback.on_progress(progress),
            )
            .await)
        })
        .await
    }
}

async fn restore_with_client(
    secret: String,
    client: PubkyHttpClient,
    cancel: Arc<CancelToken>,
) -> Result<Arc<AppSession>> {
    work(cancel, async move {
        let session = PubkySession::import_grant_secret(&secret, Some(client))
            .await
            .map_err(restore_error)?;
        AppSession::from_sdk(session).await
    })
    .await
}

/// Restores a grant session from its secret. One mint, which is also the validation: there is no `revalidate`, it would
/// send a possibly expired bearer without refreshing it and report a healthy grant as gone.
///
/// The app's client is fetched under `cancel` too: a caller cancelled before that point gets `Cancelled` and builds
/// nothing. Fetching it cannot stop half-way (`crate::network::ClientSlot`), so a cancellation never leaves the app's
/// client slot broken for other callers.
#[uniffi::export(async_runtime = "tokio")]
pub async fn restore_session(secret: String, cancel: Arc<CancelToken>) -> Result<Arc<AppSession>> {
    let client = work(cancel.clone(), async { http_client() }).await?;
    restore_with_client(secret, client, cancel).await
}

async fn revoke_legacy_with_client(
    secret: String,
    client: PubkyHttpClient,
    limit: Duration,
) -> Result<()> {
    work(CancelToken::new(), async move {
        if secret.starts_with("pubky-grant-credential") {
            return Err(invalid());
        }
        tokio::time::timeout(limit, async {
            let session = pubky::Pubky::with_client(client)
                .restore_session(&secret)
                .await
                .map_err(storage_error)?;
            session
                .signout()
                .await
                .map_err(|(error, _)| storage_error(error))
        })
        .await
        .map_err(|_| AppError::Network)?
    })
    .await
}

/// Migration only: revokes a stored cookie session, best effort, and refuses a grant secret. Cookies are never adopted.
#[uniffi::export(async_runtime = "tokio")]
pub async fn revoke_legacy_cookie(secret: String) -> Result<()> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    revoke_legacy_with_client(secret, client, LEGACY_REVOKE_TIMEOUT).await
}

/// The x-callback parameters of the authorization link.
#[derive(Debug, Clone, uniffi::Record)]
pub struct XCallback {
    pub source: Option<String>,
    pub success: Option<String>,
    pub error: Option<String>,
    pub cancel: Option<String>,
}

#[derive(uniffi::Enum)]
pub enum FlowKind {
    Signin,
    Signup {
        homeserver: String,
        invite: Option<String>,
    },
}

impl fmt::Debug for FlowKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Signin => f.write_str("Signin"),
            Self::Signup { homeserver, invite } => f
                .debug_struct("Signup")
                .field("homeserver", homeserver)
                .field("invite", &invite.as_ref().map(|_| "<redacted>"))
                .finish(),
        }
    }
}

/// One sign-in or sign-up attempt, one object per attempt: there is no global slot.
#[derive(uniffi::Object)]
pub struct GrantAuthFlow {
    inner: Mutex<Option<pubky::PubkyGrantAuthFlow>>,
    /// To tell the relay's failures from the homeserver's (`approval_error`).
    relay: reqwest::Url,
    cancelled: CancellationToken,
}

impl fmt::Debug for GrantAuthFlow {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("GrantAuthFlow(<redacted>)")
    }
}

impl GrantAuthFlow {
    fn wrapping(flow: pubky::PubkyGrantAuthFlow) -> Result<Arc<Self>> {
        let relay = flow
            .authorization_url()
            .query_pairs()
            .find(|(name, _)| name == "relay")
            .and_then(|(_, relay)| reqwest::Url::parse(&relay).ok())
            .ok_or_else(invalid)?;
        Ok(Arc::new(Self {
            inner: Mutex::new(Some(flow)),
            relay,
            cancelled: CancellationToken::new(),
        }))
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl GrantAuthFlow {
    /// The `pubkyauth://` link for Ring, with its x-callback. Holds the relay secret: never log it.
    pub async fn authorization_url(self: Arc<Self>) -> Result<String> {
        work(CancelToken::new(), async move {
            Ok(self
                .inner
                .lock()
                .await
                .as_ref()
                .ok_or(AppError::Cancelled)?
                .authorization_url()
                .to_string())
        })
        .await
    }

    /// Local state for `restore_grant_flow`, as JSON. Holds the client and relay keys: Keychain only.
    pub async fn save(self: Arc<Self>) -> Result<String> {
        work(CancelToken::new(), async move {
            serde_json::to_string(
                &self
                    .inner
                    .lock()
                    .await
                    .as_ref()
                    .ok_or(AppError::Cancelled)?
                    .save_local()
                    .ok_or_else(invalid)?,
            )
            .map_err(|_| invalid())
        })
        .await
    }

    /// Stops the flow and any `approve` waiting on it. Dropping the SDK flow aborts its relay listener.
    pub async fn cancel(self: Arc<Self>) -> Result<()> {
        self.cancelled.cancel();
        work(CancelToken::new(), async move {
            self.inner.lock().await.take();
            Ok(())
        })
        .await
    }

    /// Waits for approval and exchanges the grant. Once this returns the relay's message has been consumed: only the
    /// session it yields carries the approval.
    pub async fn approve(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<Arc<AppSession>> {
        work(cancel, async move {
            let flow = self.inner.lock().await.take().ok_or(AppError::Cancelled)?;
            tokio::select! {
                biased;
                _ = self.cancelled.cancelled() => Err(AppError::Cancelled),
                session = flow.await_approval() => AppSession::from_sdk(session.map_err(|error| approval_error(error, &self.relay))?).await,
            }
        })
        .await
    }
}

async fn start_with_client(
    capabilities: String,
    kind: FlowKind,
    client_id: String,
    relay: String,
    x_callback: XCallback,
    client: PubkyHttpClient,
) -> Result<Arc<GrantAuthFlow>> {
    work(CancelToken::new(), async move {
        let kind = match kind {
            FlowKind::Signin => pubky::AuthFlowKind::signin(),
            FlowKind::Signup { homeserver, invite } => {
                pubky::AuthFlowKind::signup(homeserver.parse().map_err(|_| invalid())?, invite)
            }
        };
        let flow = pubky::PubkyGrantAuthFlow::builder(
            &capabilities
                .parse::<pubky::Capabilities>()
                .map_err(|_| invalid())?,
            kind,
            pubky::ClientId::new(&client_id).map_err(|_| invalid())?,
        )
        .client(client)
        .relay(relay.parse().map_err(|_| invalid())?)
        .x_callback(pubky::deep_links::XCallbackParams {
            x_source: x_callback.source,
            x_success: x_callback.success,
            x_error: x_callback.error,
            x_cancel: x_callback.cancel,
        })
        .start()
        .map_err(storage_error)?;
        GrantAuthFlow::wrapping(flow)
    })
    .await
}

async fn restore_flow_with_client(
    state: String,
    client: PubkyHttpClient,
) -> Result<Arc<GrantAuthFlow>> {
    work(CancelToken::new(), async move {
        let flow = pubky::PubkyGrantAuthFlow::restore(
            serde_json::from_str(&state).map_err(|_| invalid())?,
            client,
        )
        .map_err(storage_error)?;
        GrantAuthFlow::wrapping(flow)
    })
    .await
}

/// Starts a sign-in or sign-up. `capabilities` is a comma-separated capability list (e.g.
/// `/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw`).
#[uniffi::export(async_runtime = "tokio")]
pub async fn start_grant_flow(
    capabilities: String,
    kind: FlowKind,
    client_id: String,
    relay: String,
    x_callback: XCallback,
) -> Result<Arc<GrantAuthFlow>> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    start_with_client(capabilities, kind, client_id, relay, x_callback, client).await
}

/// Whether `granted` capabilities cover every scope and action in `required` (comma-separated,
/// parsed with `pubky::Capability` and matched via `scope_covers_path`, matching web
/// `hasCapabilities` and `pubky-common`). Malformed input in either list returns `false`.
#[uniffi::export]
pub fn has_capabilities(granted: Vec<String>, required: String) -> bool {
    let Ok(available) = granted
        .iter()
        .map(|entry| entry.trim().parse::<pubky::Capability>())
        .collect::<std::result::Result<Vec<_>, _>>()
    else {
        return false;
    };
    let needed = if required.trim().is_empty() {
        Vec::new()
    } else {
        let Ok(parsed) = required
            .split(',')
            .map(|entry| entry.trim().parse::<pubky::Capability>())
            .collect::<std::result::Result<Vec<_>, _>>()
        else {
            return false;
        };
        parsed
    };
    needed.iter().all(|req| {
        req.actions().iter().all(|action| {
            available.iter().any(|cap| {
                cap.actions().contains(action) && cap.scope_covers_path(req.scope())
            })
        })
    })
}

/// Continues a flow from `GrantAuthFlow::save`, after the app was killed while Ring had it. Polls the relay from the
/// start again.
#[uniffi::export(async_runtime = "tokio")]
pub async fn restore_grant_flow(state: String) -> Result<Arc<GrantAuthFlow>> {
    let client = work(CancelToken::new(), async { http_client() }).await?;
    restore_flow_with_client(state, client).await
}

#[cfg(test)]
mod fixture;
#[cfg(test)]
mod testnet;
#[cfg(test)]
mod tests;

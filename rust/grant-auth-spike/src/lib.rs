use futures_util::StreamExt;
use pubky::{PubkyHttpClient, PubkySession};
use std::{
    future::Future,
    sync::{Arc, OnceLock},
    time::Duration,
};
use tokio::sync::Mutex;
use tokio_util::sync::CancellationToken;
uniffi::setup_scaffolding!();

#[derive(Debug, Clone, PartialEq, thiserror::Error, uniffi::Error)]
pub enum AppError {
    #[error("Network failure")]
    Network,
    #[error("Retryable unauthorized")]
    Unauthorized,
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
    #[error("Invalid input: {message}")]
    Validation { message: String },
    #[error("Cancelled")]
    Cancelled,
}
type Result<T> = std::result::Result<T, AppError>;
fn invalid() -> AppError {
    AppError::Validation {
        message: "Invalid input".into(),
    }
}
fn status(s: u16, exchange: bool) -> AppError {
    match s {
        401 | 404 if exchange => AppError::AuthRejected,
        401 => AppError::Unauthorized,
        403 => AppError::Forbidden,
        404 => AppError::NotFound,
        429 => AppError::RateLimited,
        _ => AppError::Server { status: s },
    }
}
fn map(e: pubky::Error, restore: bool) -> AppError {
    #[cfg(test)]
    if let pubky::Error::Request(pubky::errors::RequestError::Transport(ref transport)) = e {
        eprintln!(
            "SDK transport category: {:?}",
            pubky::errors::RequestErrorKind::from_transport(transport)
        );
        let mut source = std::error::Error::source(transport);
        while let Some(error) = source {
            let text = error.to_string().to_lowercase();
            for known in [
                "reset",
                "closed",
                "incomplete",
                "no_error",
                "refused_stream",
                "goaway",
                "deadline",
                "body",
                "cancel",
                "channel",
            ] {
                if text.contains(known) {
                    eprintln!("transport source contains known category: {known}");
                }
            }
            source = error.source();
        }
    }
    use pubky::{
        errors::{AuthError, RequestError},
        CredentialRefreshError,
        Error::*,
    };
    match e {
        CredentialRefresh(CredentialRefreshError::Request { status: s }) => s
            .map(|s| status(s.as_u16(), true))
            .unwrap_or(AppError::Network),
        Request(RequestError::Server { status: s, .. }) => status(s.as_u16(), restore),
        Request(RequestError::Validation { .. }) | Authentication(AuthError::Validation(_))
            if restore =>
        {
            AppError::AuthRejected
        }
        Request(RequestError::Validation { .. }) | Authentication(_) | Parse(_) => invalid(),
        _ => AppError::Network,
    }
}
fn runtime() -> &'static tokio::runtime::Runtime {
    static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap()
    })
}
async fn work<T: Send + 'static>(
    cancel: Arc<CancelToken>,
    f: impl Future<Output = Result<T>> + Send + 'static,
) -> Result<T> {
    runtime()
        .spawn(async move {
            tokio::select! { biased; _=cancel.0.cancelled()=>Err(AppError::Cancelled), r=f=>r }
        })
        .await
        .map_err(|_| AppError::Network)?
}
#[derive(uniffi::Object, Default)]
pub struct CancelToken(CancellationToken);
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

// No Debug implementation: never expose SDK credentials or flow state.
#[derive(uniffi::Object)]
pub struct AppSession {
    session: PubkySession,
    recovery: Mutex<()>,
    pub metrics: Metrics,
}
#[derive(Default)]
pub struct Metrics {
    pub sends: std::sync::atomic::AtomicU64,
    pub unauthorized: std::sync::atomic::AtomicU64,
    pub retries: std::sync::atomic::AtomicU64,
    pub forces: std::sync::atomic::AtomicU64,
    pub skipped: std::sync::atomic::AtomicU64,
}
fn inc(v: &std::sync::atomic::AtomicU64) {
    v.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
}
impl AppSession {
    pub fn from_sdk(session: PubkySession) -> Arc<Self> {
        Arc::new(Self {
            session,
            recovery: Mutex::new(()),
            metrics: Metrics::default(),
        })
    }
    pub async fn rotate(&self) -> Result<()> {
        let _g = self.recovery.lock().await;
        self.session
            .as_grant()
            .ok_or_else(invalid)?
            .force_refresh()
            .await
            .map_err(|e| map(e, true))?;
        Ok(())
    }
    async fn recover<F, Fut>(&self, mut attempt: F) -> Result<()>
    where
        F: FnMut() -> Fut,
        Fut: Future<Output = Result<()>>,
    {
        recover(
            &self.recovery,
            &self.metrics,
            || async { self.session.as_grant().unwrap().current_bearer().await },
            || async {
                self.session
                    .as_grant()
                    .unwrap()
                    .force_refresh()
                    .await
                    .map(|_| ())
                    .map_err(|e| map(e, true))
            },
            &mut attempt,
        )
        .await
    }

    async fn upload(
        &self,
        path: String,
        file: String,
        destination: Option<String>,
        stall: Duration,
    ) -> Result<()> {
        self.recover(|| {
            upload_attempt(
                &path,
                &file,
                destination.as_deref(),
                stall,
                Some(&self.session),
            )
        })
        .await
    }
}
async fn upload_attempt(
    path: &str,
    file: &str,
    destination: Option<&str>,
    stall: Duration,
    session: Option<&PubkySession>,
) -> Result<()> {
    let file = tokio::fs::File::open(&file).await.map_err(|_| invalid())?;
    let (progress, mut rx) = tokio::sync::watch::channel(tokio::time::Instant::now());
    let stream = ReaderStreamWithEnd::new(file, progress);
    let body = reqwest::Body::wrap_stream(stream);
    let send = async {
        let response = if let Some(url) = destination {
            let client = reqwest::Client::new();
            let mut request = client.put(url);
            #[cfg(test)]
            if session.is_none() {
                request = request.bearer_auth("spike-test-marker");
            }
            if let Some(session) = session {
                request = request.bearer_auth(session.as_grant().unwrap().current_bearer().await);
            }
            let response = request
                .body(body)
                .send()
                .await
                .map_err(|_| AppError::Network)?;
            if response.url().as_str() != url {
                return Err(invalid());
            }
            response
        } else {
            let session = session.unwrap();
            let resource =
                pubky::PubkyResource::new(session.public_key(), path).map_err(|e| map(e, false))?;
            let expected = session
                .client()
                .request_async(
                    pubky::Method::PUT,
                    resource.to_transport_url().map_err(|e| map(e, false))?,
                )
                .await
                .map_err(|e| map(e, false))?
                .build()
                .map_err(|_| AppError::Network)?
                .url()
                .clone();
            let response = session
                .storage()
                .put(path, body)
                .await
                .map_err(|e| map(e, false))?;
            if response.url() != &expected {
                return Err(invalid());
            }
            response
        };
        if !response.status().is_success() {
            return Err(status(response.status().as_u16(), false));
        }
        Ok(())
    };
    tokio::pin!(send);
    loop {
        let deadline = *rx.borrow() + stall;
        tokio::select! { r=&mut send=>return r, _=tokio::time::sleep_until(deadline)=>return Err(AppError::Network), changed=rx.changed()=>{if changed.is_err(){return tokio::time::timeout(stall,&mut send).await.map_err(|_|AppError::Network)?;}} }
    }
}

// EOF closes the progress channel, switching the watchdog to a header deadline.
struct ReaderStreamWithEnd {
    stream: tokio_util::io::ReaderStream<tokio::fs::File>,
    progress: Option<tokio::sync::watch::Sender<tokio::time::Instant>>,
}
impl ReaderStreamWithEnd {
    fn new(
        file: tokio::fs::File,
        progress: tokio::sync::watch::Sender<tokio::time::Instant>,
    ) -> Self {
        Self {
            stream: tokio_util::io::ReaderStream::with_capacity(file, 8192),
            progress: Some(progress),
        }
    }
}
impl futures_util::Stream for ReaderStreamWithEnd {
    type Item = std::io::Result<tokio_util::bytes::Bytes>;
    fn poll_next(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<Option<Self::Item>> {
        let result = self.stream.poll_next_unpin(cx);
        if let std::task::Poll::Ready(ref item) = result {
            if item.is_none() {
                self.progress.take();
            } else if let Some(tx) = &self.progress {
                let _ = tx.send(tokio::time::Instant::now());
            }
        }
        result
    }
}
async fn recover<S, SF, R, RF, A, AF>(
    mutex: &Mutex<()>,
    metrics: &Metrics,
    snapshot: S,
    refresh: R,
    mut attempt: A,
) -> Result<()>
where
    S: Fn() -> SF,
    SF: Future<Output = String>,
    R: Fn() -> RF,
    RF: Future<Output = Result<()>>,
    A: FnMut() -> AF,
    AF: Future<Output = Result<()>>,
{
    let mut forced = false;
    for send in 0..4 {
        let before = snapshot().await;
        inc(&metrics.sends);
        match attempt().await {
            Ok(()) => return Ok(()),
            Err(AppError::Unauthorized) => inc(&metrics.unauthorized),
            Err(e) => return Err(e),
        }
        if send == 3 {
            break;
        }
        inc(&metrics.retries);
        if send >= 1 && !forced {
            let _guard = mutex.lock().await;
            if snapshot().await != before {
                inc(&metrics.skipped);
            } else {
                refresh().await?;
                forced = true;
                inc(&metrics.forces);
            }
        }
    }
    Err(AppError::Unauthorized)
}
#[uniffi::export(async_runtime = "tokio")]
impl AppSession {
    pub async fn pubky(self: Arc<Self>) -> Result<String> {
        work(CancelToken::new(), async move {
            Ok(self.session.public_key().z32())
        })
        .await
    }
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
    pub async fn put_text(
        self: Arc<Self>,
        path: String,
        text: String,
        cancel: Arc<CancelToken>,
    ) -> Result<()> {
        work(cancel, async move {
            self.recover(|| async {
                self.session
                    .storage()
                    .put(path.as_str(), text.clone())
                    .await
                    .map(|_| ())
                    .map_err(|e| map(e, false))
            })
            .await
        })
        .await
    }
    pub async fn put_file(
        self: Arc<Self>,
        path: String,
        file_path: String,
        cancel: Arc<CancelToken>,
    ) -> Result<()> {
        work(cancel, async move {
            self.upload(path, file_path, None, Duration::from_secs(10))
                .await
        })
        .await
    }
    pub async fn delete(self: Arc<Self>, path: String, cancel: Arc<CancelToken>) -> Result<()> {
        work(cancel, async move {
            self.recover(|| async {
                self.session
                    .storage()
                    .delete(path.as_str())
                    .await
                    .map(|_| ())
                    .map_err(|e| map(e, false))
            })
            .await
        })
        .await
    }
    pub async fn sign_out(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<()> {
        work(cancel, async move {
            self.session
                .clone()
                .signout()
                .await
                .map_err(|(e, _)| map(e, true))
        })
        .await
    }
}
pub async fn restore_with_client(
    secret: String,
    client: PubkyHttpClient,
    cancel: Arc<CancelToken>,
) -> Result<Arc<AppSession>> {
    work(cancel, async move {
        PubkySession::import_grant_secret(&secret, Some(client))
            .await
            .map(AppSession::from_sdk)
            .map_err(|e| map(e, true))
    })
    .await
}
#[uniffi::export(async_runtime = "tokio")]
pub async fn restore_session(secret: String, cancel: Arc<CancelToken>) -> Result<Arc<AppSession>> {
    work(cancel.clone(), async move {
        restore_with_client(
            secret,
            PubkyHttpClient::new().map_err(|_| AppError::Network)?,
            cancel,
        )
        .await
    })
    .await
}
#[derive(Clone, uniffi::Record)]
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
#[derive(uniffi::Object)]
pub struct GrantAuthFlow {
    inner: Mutex<Option<pubky::PubkyGrantAuthFlow>>,
    cancelled: CancellationToken,
}
#[uniffi::export(async_runtime = "tokio")]
impl GrantAuthFlow {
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
    pub async fn cancel(self: Arc<Self>) -> Result<()> {
        self.cancelled.cancel();
        work(CancelToken::new(), async move {
            self.inner.lock().await.take();
            Ok(())
        })
        .await
    }
    pub async fn approve(self: Arc<Self>, cancel: Arc<CancelToken>) -> Result<Arc<AppSession>> {
        work(cancel,async move{
 let flow=self.inner.lock().await.take().ok_or(AppError::Cancelled)?;
 tokio::select!{biased;_=self.cancelled.cancelled()=>Err(AppError::Cancelled),s=flow.await_approval()=>s.map(AppSession::from_sdk).map_err(|e|map(e,true))}
 }).await
    }
}
pub async fn start_with_client(
    capabilities: String,
    kind: FlowKind,
    client_id: String,
    relay: String,
    x: XCallback,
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
            x_source: x.source,
            x_success: x.success,
            x_error: x.error,
            x_cancel: x.cancel,
        })
        .start()
        .map_err(|e| map(e, false))?;
        Ok(Arc::new(GrantAuthFlow {
            inner: Mutex::new(Some(flow)),
            cancelled: CancellationToken::new(),
        }))
    })
    .await
}
pub async fn restore_flow_with_client(
    state: String,
    client: PubkyHttpClient,
) -> Result<Arc<GrantAuthFlow>> {
    work(CancelToken::new(), async move {
        let flow = pubky::PubkyGrantAuthFlow::restore(
            serde_json::from_str(&state).map_err(|_| invalid())?,
            client,
        )
        .map_err(|e| map(e, false))?;
        Ok(Arc::new(GrantAuthFlow {
            inner: Mutex::new(Some(flow)),
            cancelled: CancellationToken::new(),
        }))
    })
    .await
}
#[uniffi::export(async_runtime = "tokio")]
pub async fn start_grant_flow(
    capabilities: String,
    kind: FlowKind,
    client_id: String,
    relay: String,
    x_callback: XCallback,
) -> Result<Arc<GrantAuthFlow>> {
    work(CancelToken::new(), async move {
        start_with_client(
            capabilities,
            kind,
            client_id,
            relay,
            x_callback,
            PubkyHttpClient::new().map_err(|_| AppError::Network)?,
        )
        .await
    })
    .await
}
#[uniffi::export(async_runtime = "tokio")]
pub async fn restore_grant_flow(state: String) -> Result<Arc<GrantAuthFlow>> {
    work(CancelToken::new(), async move {
        restore_flow_with_client(
            state,
            PubkyHttpClient::new().map_err(|_| AppError::Network)?,
        )
        .await
    })
    .await
}
#[cfg(test)]
mod testnet;
#[cfg(test)]
mod tests;

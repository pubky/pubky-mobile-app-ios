//! Social v1 migration I/O engine over a held `AppSession` (ADR-0026 / `pubky-social-migrator` parity).
//!
//! Walks the owner's 0.x tree (`/pub/pubky.app/`), feeds `files/` objects into `MigrationCtx` first so every media
//! reference and blob extension resolves, copies each transformed object under `/pub/social/v1/` or `/priv/social/v1/`
//! (never writing to `/pub/pubky.app/`), writes `/pub/social/v1/profile.json` last among user objects, and records
//! `/priv/social/v1/_migrated.json` only once every object reaches a non-`io_error` outcome.

use crate::auth::{has_capabilities, send_write, storage_error, AppError, AppSession, CancelToken, Result, SendError};
use futures_util::StreamExt;
use pubky_social_specs::{
    limits::VALIDATION_LIMITS,
    migrate::{Dropped, MigrationCtx, TRANSFORM_REV},
    resolve_deref, stable_id,
    traits::HashId,
    PubkyId as SocialPubkyId, PubkySocialFile, StableId,
};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    future::Future,
    pin::Pin,
    sync::Arc,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

/// Owner-relative path of the migration done flag (matches web `SOCIAL_MIGRATION_FLAG_PATH`).
pub const MIGRATION_FLAG_PATH: &str = "/priv/social/v1/_migrated.json";

/// Capabilities required by the migration engine (`MIGRATION_CAPS`).
pub const ENGINE_CAPS: &str =
    "/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw";

const LEGACY_PREFIX: &str = "/pub/pubky.app/";
const PUBLIC_V1_PREFIX: &str = "/pub/social/v1/";
const PRIVATE_V1_PREFIX: &str = "/priv/social/v1/";

/// Bound on the gate's preflight flag read and legacy-data check (matches web `HOMESERVER_SYNC_READ_TIMEOUT_MS`).
pub const PREFLIGHT_READ_TIMEOUT: Duration = Duration::from_secs(30);

const NETWORK_RETRIES: usize = 3;
pub(crate) const FIRST_BACKOFF_MS: u64 = 1_000;
const MAX_BACKOFF_MS: u64 = 60_000;
const MAX_EMPTY_PAGES: usize = 100;
const MAX_OBJECTS: usize = 1 << 20;
const FLAG_MAX_BYTES: usize = 64 * 1024 * 1024;
const LEGACY_OBJECT_MAX: usize = 6 * VALIDATION_LIMITS.post_max_bytes;
const LIST_PAGE_LIMIT: u16 = 500;

/// Pass order: `files` first (populates `MigrationCtx` for blob extensions & post media rewrites),
/// then blobs/public social/private social, and `profile` last so Nexus's epoch flips only once all
/// other objects are in place.
const BUCKETS: [&str; 9] = [
    "files",
    "blobs",
    "posts",
    "tags",
    "follows",
    "feeds",
    "bookmarks",
    "mutes",
    "profile",
];

/// Progress event delivered during a migration run.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct V1MigrationProgress {
    /// `"probe"`, `"listing"`, `"migrating"`, or `"flag"`.
    pub phase: String,
    /// Current pass name while `phase == "migrating"`, e.g. `"files"`, `"blobs"`, `"posts"`, `"profile"`.
    pub pass: Option<String>,
    pub done: u64,
    pub total: u64,
}

/// Final report returned by `AppSession::run_social_v1_migration`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct V1MigrationReport {
    /// `"done"`, `"already_migrated"`, `"incomplete"`, `"paused"`, or `"aborted"`.
    pub status: String,
    pub transform_rev: u32,
    pub done: u64,
    pub total: u64,
    pub skipped_count: u64,
    pub dropped_profile_image: u64,
    pub dropped_profile_links: u64,
    /// `"CAPS_MISSING"`, `"PRIV_UNSUPPORTED"`, `"QUOTA"`, `"SESSION_EXPIRED"`, `"IO_ERROR"`, `"ABORTED"`, or `None`.
    pub error_code: Option<String>,
    pub error_message: Option<String>,
    /// Estimated additional bytes needed when `error_code == Some("QUOTA")`.
    pub need_bytes: Option<u64>,
    /// True when `stop_on_legacy_data` was requested for an empty-account inline run and legacy files were found.
    pub legacy_data_found: bool,
}

/// Callback invoked from Rust as a migration progresses.
#[uniffi::export(callback_interface)]
pub trait V1MigrationProgressCallback: Send + Sync {
    fn on_progress(&self, progress: V1MigrationProgress);
}

/// The report's text for every connection failure, whichever error it was.
const NETWORK_FAILURE: &str = "Network failure";

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum PortError {
    NotFound,
    TooLarge,
    Unsupported,
    Quota,
    /// The grant itself was refused (a refresh the homeserver answered 401/404): the only outcome that ends the session.
    AuthRejected,
    /// A storage 401 that outlived the crate's replays. Retryable, never a sign-out: the bearer may have been replaced.
    Unauthorized,
    RateLimited,
    Network(String),
    /// Retried as `Network` is, with the same message.
    RecordUnresolved,
    /// Likewise.
    HomeserverUnreachable,
    /// Homeserver refused a write with a definitive client error (4xx other than 401/403/404/405/413/429).
    Rejected(u16),
    Other(String),
}

impl PortError {
    fn message(&self) -> String {
        match self {
            PortError::NotFound => "Not found".into(),
            PortError::TooLarge => "Object exceeds size limit".into(),
            PortError::Unsupported => "Private storage unsupported".into(),
            PortError::Quota => "Homeserver storage quota exceeded".into(),
            PortError::AuthRejected => "Session expired".into(),
            PortError::Unauthorized => "Retryable unauthorized".into(),
            PortError::RateLimited => "Rate limited".into(),
            PortError::Rejected(status) => format!("Homeserver rejected request (status {status})"),
            PortError::RecordUnresolved | PortError::HomeserverUnreachable => NETWORK_FAILURE.into(),
            PortError::Network(m) | PortError::Other(m) => m.clone(),
        }
    }
}

type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

/// Storage port used by the migration engine: `SessionPort` in production, `MemoryPort` in unit tests.
pub(crate) trait MigrationPort: Send + Sync {
    fn owner(&self) -> String;
    fn capabilities(&self) -> Vec<String>;
    fn exists<'a>(&'a self, path: &'a str) -> BoxFuture<'a, std::result::Result<bool, PortError>>;
    fn get<'a>(
        &'a self,
        path: &'a str,
        max_bytes: usize,
    ) -> BoxFuture<'a, std::result::Result<Option<Vec<u8>>, PortError>>;
    fn put<'a>(
        &'a self,
        path: &'a str,
        bytes: Vec<u8>,
    ) -> BoxFuture<'a, std::result::Result<(), PortError>>;
    fn list_page<'a>(
        &'a self,
        prefix: &'a str,
        cursor: Option<String>,
        limit: u16,
    ) -> BoxFuture<'a, std::result::Result<Vec<String>, PortError>>;
}

fn app_error_to_port(err: AppError) -> PortError {
    match err {
        AppError::NotFound => PortError::NotFound,
        AppError::AuthRejected => PortError::AuthRejected,
        AppError::Unauthorized => PortError::Unauthorized,
        AppError::RateLimited => PortError::RateLimited,
        AppError::Forbidden => PortError::Unsupported,
        AppError::Server { status: 405 | 501 } => PortError::Unsupported,
        AppError::Server { status: 413 | 507 } => PortError::Quota,
        AppError::Server { status } if (400..500).contains(&status) => PortError::Rejected(status),
        AppError::Server { status } => PortError::Other(format!("Server status {status}")),
        AppError::Network => PortError::Network(NETWORK_FAILURE.into()),
        AppError::RecordUnresolved => PortError::RecordUnresolved,
        AppError::HomeserverUnreachable => PortError::HomeserverUnreachable,
        AppError::Cancelled => PortError::Other("Cancelled".into()),
        AppError::Validation { message } => PortError::Other(message),
    }
}

/// Production `MigrationPort` backed by a held `AppSession`. Every call is replayable: the SDK refreshes and resends a 401,
/// and the crate invokes it once more (`AppSession::replay_op`).
pub(crate) struct SessionPort<'a> {
    session: &'a AppSession,
}

impl<'a> SessionPort<'a> {
    pub(crate) fn new(session: &'a AppSession) -> Self {
        Self { session }
    }
}

impl MigrationPort for SessionPort<'_> {
    fn owner(&self) -> String {
        self.session.pubky()
    }

    fn capabilities(&self) -> Vec<String> {
        self.session.capabilities()
    }

    fn exists<'a>(&'a self, path: &'a str) -> BoxFuture<'a, std::result::Result<bool, PortError>> {
        Box::pin(async move {
            let owned = self.session.owned_path_for(path).map_err(app_error_to_port)?;
            self.session
                .replay_op(|| async {
                    self.session
                        .sdk_session()
                        .storage()
                        .exists(owned.as_str())
                        .await
                        .map_err(|error| SendError::App(storage_error(error)))
                })
                .await
                .map_err(app_error_to_port)
        })
    }

    fn get<'a>(
        &'a self,
        path: &'a str,
        max_bytes: usize,
    ) -> BoxFuture<'a, std::result::Result<Option<Vec<u8>>, PortError>> {
        Box::pin(async move {
            let owned = self.session.owned_path_for(path).map_err(app_error_to_port)?;
            let outcome = self
                .session
                .replay_op(|| async {
                    let response = match self
                        .session
                        .sdk_session()
                        .storage()
                        .get(owned.as_str())
                        .await
                    {
                        Ok(resp) => resp,
                        Err(error) => {
                            let mapped = storage_error(error);
                            if mapped == AppError::NotFound {
                                return Ok(None);
                            }
                            return Err(SendError::App(mapped));
                        }
                    };
                    if let Some(len) = response.content_length() {
                        if len as usize > max_bytes {
                            return Ok(Some(Err(PortError::TooLarge)));
                        }
                    }
                    let mut buf = Vec::new();
                    let mut stream = response.bytes_stream();
                    while let Some(chunk) = stream.next().await {
                        let bytes = chunk.map_err(|_| SendError::App(AppError::Network))?;
                        if buf.len().saturating_add(bytes.len()) > max_bytes {
                            return Ok(Some(Err(PortError::TooLarge)));
                        }
                        buf.extend_from_slice(&bytes);
                    }
                    Ok(Some(Ok(buf)))
                })
                .await
                .map_err(app_error_to_port)?;
            match outcome {
                None => Ok(None),
                Some(Ok(bytes)) => Ok(Some(bytes)),
                Some(Err(err)) => Err(err),
            }
        })
    }

    fn put<'a>(
        &'a self,
        path: &'a str,
        bytes: Vec<u8>,
    ) -> BoxFuture<'a, std::result::Result<(), PortError>> {
        Box::pin(async move {
            let owned = self.session.owned_path_for(path).map_err(app_error_to_port)?;
            self.session
                .replay_op(|| async {
                    let transport = self
                        .session
                        .transport_url_for(&owned)
                        .map_err(SendError::App)?;
                    send_write(
                        self.session.sdk_session().client(),
                        pubky::Method::PUT,
                        transport,
                        self.session
                            .sdk_session()
                            .storage()
                            .put(owned.as_str(), bytes.clone()),
                    )
                    .await
                })
                .await
                .map_err(app_error_to_port)
        })
    }

    fn list_page<'a>(
        &'a self,
        prefix: &'a str,
        cursor: Option<String>,
        limit: u16,
    ) -> BoxFuture<'a, std::result::Result<Vec<String>, PortError>> {
        Box::pin(async move {
            let owned = self.session.owned_path_for(prefix).map_err(app_error_to_port)?;
            let cursor_ref = cursor.clone();
            match self
                .session
                .replay_op(|| async {
                    let storage = self.session.sdk_session().storage();
                    let mut builder = storage
                        .list(owned.as_str())
                        .map_err(|error| SendError::App(storage_error(error)))?
                        .limit(limit);
                    if let Some(ref c) = cursor_ref {
                        builder = builder.cursor(c);
                    }
                    builder
                        .send()
                        .await
                        .map_err(|error| SendError::App(storage_error(error)))
                })
                .await
            {
                Ok(resources) => Ok(resources
                    .into_iter()
                    .map(|resource| resource.to_pubky_url())
                    .collect()),
                Err(AppError::NotFound) => Ok(Vec::new()),
                Err(err) => Err(app_error_to_port(err)),
            }
        })
    }
}

/// Reads `/priv/social/v1/_migrated.json` with `PREFLIGHT_READ_TIMEOUT`.
/// Returns `Ok(None)` on 404, `Ok(Some(rev))` when readable (`0` if malformed), or `Err` on transport/403/timeout. Only a
/// refused grant is `AuthRejected`; a 401 the replays did not clear is the retryable `Unauthorized`.
pub(crate) async fn read_flag_with_timeout(session: &AppSession) -> Result<Option<u32>> {
    read_flag_on(&SessionPort::new(session)).await
}

async fn read_flag_on<P: MigrationPort>(port: &P) -> Result<Option<u32>> {
    let fut = async {
        match port.get(MIGRATION_FLAG_PATH, FLAG_MAX_BYTES).await {
            Ok(None) => Ok(None),
            Ok(Some(bytes)) => Ok(Some(parse_flag_rev(&bytes))),
            Err(PortError::NotFound) => Ok(None),
            Err(PortError::TooLarge) => Ok(Some(0)),
            Err(PortError::AuthRejected) => Err(AppError::AuthRejected),
            Err(PortError::Unauthorized) => Err(AppError::Unauthorized),
            Err(PortError::Unsupported) => Err(AppError::Forbidden),
            Err(PortError::RateLimited) => Err(AppError::RateLimited),
            Err(PortError::Network(_)) => Err(AppError::Network),
            Err(PortError::RecordUnresolved) => Err(AppError::RecordUnresolved),
            Err(PortError::HomeserverUnreachable) => Err(AppError::HomeserverUnreachable),
            Err(PortError::Quota) => Err(AppError::Server { status: 507 }),
            Err(PortError::Rejected(status)) => Err(AppError::Server { status }),
            Err(PortError::Other(_)) => Err(AppError::Network),
        }
    };
    tokio::time::timeout(PREFLIGHT_READ_TIMEOUT, fut)
        .await
        .map_err(|_| AppError::Network)?
}

/// Lists at most 1 entry under `/pub/pubky.app/` with `PREFLIGHT_READ_TIMEOUT`.
/// 404 or empty listing → `Ok(false)`; non-empty → `Ok(true)`; errors propagate so an error never looks empty.
pub(crate) async fn has_legacy_data_with_timeout(session: &AppSession) -> Result<bool> {
    has_legacy_data_on(&SessionPort::new(session)).await
}

async fn has_legacy_data_on<P: MigrationPort>(port: &P) -> Result<bool> {
    let fut = async {
        match port.list_page(LEGACY_PREFIX, None, 1).await {
            Ok(entries) => Ok(!entries.is_empty()),
            Err(PortError::NotFound) => Ok(false),
            Err(PortError::AuthRejected) => Err(AppError::AuthRejected),
            Err(PortError::Unauthorized) => Err(AppError::Unauthorized),
            Err(PortError::Unsupported) => Err(AppError::Forbidden),
            Err(PortError::RateLimited) => Err(AppError::RateLimited),
            Err(PortError::Rejected(status)) => Err(AppError::Server { status }),
            Err(PortError::RecordUnresolved) => Err(AppError::RecordUnresolved),
            Err(PortError::HomeserverUnreachable) => Err(AppError::HomeserverUnreachable),
            Err(PortError::Network(_)) | Err(PortError::Other(_)) | Err(PortError::TooLarge) => {
                Err(AppError::Network)
            }
            Err(PortError::Quota) => Err(AppError::Server { status: 507 }),
        }
    };
    tokio::time::timeout(PREFLIGHT_READ_TIMEOUT, fut)
        .await
        .map_err(|_| AppError::Network)?
}

#[derive(Debug, Default)]
struct ParsedFlag {
    transform_rev: u32,
    skipped: BTreeMap<String, Vec<String>>,
    migrated: HashSet<String>,
}

fn parse_flag_rev(bytes: &[u8]) -> u32 {
    serde_json::from_slice::<Value>(bytes)
        .ok()
        .and_then(|v| v.get("transform_rev")?.as_u64())
        .and_then(|n| u32::try_from(n).ok())
        .unwrap_or(0)
}

fn parse_flag_full(bytes: &[u8]) -> ParsedFlag {
    let Ok(Value::Object(obj)) = serde_json::from_slice::<Value>(bytes) else {
        return ParsedFlag::default();
    };
    let transform_rev = obj
        .get("transform_rev")
        .and_then(Value::as_u64)
        .and_then(|n| u32::try_from(n).ok())
        .unwrap_or(0);
    let mut migrated = HashSet::new();
    if let Some(Value::Array(items)) = obj.get("migrated") {
        for item in items {
            if let Some(path) = item.as_str() {
                migrated.insert(path.trim_start_matches('/').to_string());
            }
        }
    }
    let mut skipped = BTreeMap::new();
    if let Some(Value::Object(map)) = obj.get("skipped") {
        for (k, v) in map {
            if let Value::Array(items) = v {
                let paths: Vec<String> = items
                    .iter()
                    .filter_map(Value::as_str)
                    .map(|s| s.trim_start_matches('/').to_string())
                    .collect();
                if !paths.is_empty() {
                    skipped.insert(k.clone(), paths);
                }
            }
        }
    }
    ParsedFlag {
        transform_rev,
        skipped,
        migrated,
    }
}

fn bucket_of(legacy_relative: &str) -> Option<&'static str> {
    if legacy_relative == "profile.json" {
        return Some("profile");
    }
    let (segment, rest) = legacy_relative.split_once('/')?;
    if segment.is_empty() || rest.is_empty() || segment == "profile" {
        return None;
    }
    BUCKETS.iter().copied().find(|&b| b == segment)
}

fn strip_owner_prefix(owner: &str, url_or_path: &str) -> String {
    let pubky_prefix = format!("pubky://{owner}/");
    if let Some(rest) = url_or_path.strip_prefix(&pubky_prefix) {
        return rest.to_string();
    }
    url_or_path.trim_start_matches('/').to_string()
}

fn leading_slash(rel: &str) -> String {
    if rel.starts_with('/') {
        rel.to_string()
    } else {
        format!("/{rel}")
    }
}

fn dedup_key(owner_relative_no_slash: &str) -> String {
    let with_slash = leading_slash(owner_relative_no_slash);
    match stable_id(&with_slash) {
        Some(StableId::Key(k)) => k,
        _ => owner_relative_no_slash.to_string(),
    }
}

struct Stop {
    code: &'static str,
    message: String,
    need_bytes: Option<u64>,
}

/// Runs the complete social v1 migration over `port`.
pub(crate) async fn run_migration<P, F>(
    port: &P,
    stop_on_legacy_data: bool,
    cancel: Arc<CancelToken>,
    backoff_base_ms: u64,
    mut emit: F,
) -> V1MigrationReport
where
    P: MigrationPort,
    F: FnMut(V1MigrationProgress),
{
    let owner = port.owner();
    let mut state = EngineState::new(owner.clone(), backoff_base_ms);

    let outcome = execute_engine(port, &mut state, stop_on_legacy_data, &cancel, &mut emit).await;
    match outcome {
        Ok(status) => state.finish(status, None, None, None, false),
        Err(EngineExit::LegacyDataFound) => state.finish("aborted", None, None, None, true),
        Err(EngineExit::Stop(stop)) => {
            let status = if stop.code == "QUOTA" {
                "paused"
            } else {
                "aborted"
            };
            state.finish(
                status,
                Some(stop.code.to_string()),
                Some(stop.message),
                stop.need_bytes,
                false,
            )
        }
    }
}

enum EngineExit {
    Stop(Stop),
    LegacyDataFound,
}

impl From<Stop> for EngineExit {
    fn from(s: Stop) -> Self {
        EngineExit::Stop(s)
    }
}

struct EngineState {
    owner: String,
    backoff_base_ms: u64,
    done: u64,
    total: u64,
    io_errors: u64,
    skipped_count: u64,
    dropped_profile_image: u64,
    dropped_profile_links: u64,
    skipped: BTreeMap<String, Vec<String>>,
    before: HashSet<String>,
    migrated: Vec<String>,
    claims: HashSet<String>,
    blob_sizes: HashMap<String, u64>,
    pending_blobs: HashSet<String>,
}

impl EngineState {
    fn new(owner: String, backoff_base_ms: u64) -> Self {
        Self {
            owner,
            backoff_base_ms,
            done: 0,
            total: 0,
            io_errors: 0,
            skipped_count: 0,
            dropped_profile_image: 0,
            dropped_profile_links: 0,
            skipped: BTreeMap::new(),
            before: HashSet::new(),
            migrated: Vec::new(),
            claims: HashSet::new(),
            blob_sizes: HashMap::new(),
            pending_blobs: HashSet::new(),
        }
    }

    fn record_skip(&mut self, category: &str, rel_path: &str) {
        if category == "io_error" {
            self.io_errors += 1;
        } else if category != "already_present"
            && category != "not_migrated"
            && category != "deleted_mid_run"
        {
            self.skipped_count += 1;
        }
        self.skipped
            .entry(category.to_string())
            .or_default()
            .push(rel_path.to_string());
    }

    fn record_dropped(&mut self, dropped: &[Dropped]) {
        for item in dropped {
            match item {
                Dropped::ProfileImage => self.dropped_profile_image += 1,
                Dropped::ProfileLink { .. } => self.dropped_profile_links += 1,
                _ => {}
            }
        }
    }

    fn learn_file_size(&mut self, bytes: &[u8]) {
        if let Ok(Value::Object(obj)) = serde_json::from_slice::<Value>(bytes) {
            if let (Some(src), Some(size)) = (
                obj.get("src").and_then(Value::as_str),
                obj.get("size").and_then(Value::as_u64),
            ) {
                if let Some(key) = resolve_deref("", src) {
                    self.blob_sizes.insert(key, size);
                }
            }
        }
    }

    fn estimated_need_bytes(&self) -> u64 {
        self.pending_blobs
            .iter()
            .filter_map(|key| self.blob_sizes.get(key))
            .copied()
            .sum()
    }

    fn finish(
        &self,
        status: &str,
        error_code: Option<String>,
        error_message: Option<String>,
        need_bytes: Option<u64>,
        legacy_data_found: bool,
    ) -> V1MigrationReport {
        V1MigrationReport {
            status: status.to_string(),
            transform_rev: TRANSFORM_REV,
            done: self.done,
            total: self.total,
            skipped_count: self.skipped_count,
            dropped_profile_image: self.dropped_profile_image,
            dropped_profile_links: self.dropped_profile_links,
            error_code,
            error_message,
            need_bytes,
            legacy_data_found,
        }
    }
}

fn check_cancel(cancel: &CancelToken) -> std::result::Result<(), EngineExit> {
    if cancel.is_cancelled() {
        return Err(Stop {
            code: "ABORTED",
            message: "Migration cancelled.".into(),
            need_bytes: None,
        }
        .into());
    }
    Ok(())
}

async fn attempt<T, F, Fut>(
    state: &EngineState,
    cancel: &CancelToken,
    mut call: F,
) -> std::result::Result<std::result::Result<T, PortError>, EngineExit>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = std::result::Result<T, PortError>>,
{
    let mut backoff = state.backoff_base_ms;
    let mut retries = 0usize;
    loop {
        check_cancel(cancel)?;
        match call().await {
            Ok(val) => return Ok(Ok(val)),
            Err(PortError::Quota) => {
                return Err(Stop {
                    code: "QUOTA",
                    message: "Homeserver storage quota exceeded.".into(),
                    need_bytes: Some(state.estimated_need_bytes()),
                }
                .into());
            }
            Err(PortError::AuthRejected) => {
                return Err(Stop {
                    code: "SESSION_EXPIRED",
                    message: "Session expired during migration.".into(),
                    need_bytes: None,
                }
                .into());
            }
            // A residual 401 is the caller's `io_error` or `IO_ERROR`, which the app retries; never `SESSION_EXPIRED`.
            Err(PortError::RateLimited) => {
                sleep_or_cancel(backoff, cancel).await?;
                backoff = (backoff.saturating_mul(2)).min(MAX_BACKOFF_MS);
            }
            Err(PortError::Network(_) | PortError::RecordUnresolved | PortError::HomeserverUnreachable)
                if retries < NETWORK_RETRIES =>
            {
                retries += 1;
                sleep_or_cancel(backoff, cancel).await?;
                backoff = (backoff.saturating_mul(2)).min(MAX_BACKOFF_MS);
            }
            Err(other) => return Ok(Err(other)),
        }
    }
}

async fn sleep_or_cancel(ms: u64, cancel: &CancelToken) -> std::result::Result<(), EngineExit> {
    if ms == 0 {
        return check_cancel(cancel);
    }
    tokio::select! {
        biased;
        _ = cancel.cancelled_future() => Err(Stop {
            code: "ABORTED",
            message: "Migration cancelled.".into(),
            need_bytes: None,
        }.into()),
        _ = tokio::time::sleep(Duration::from_millis(ms)) => Ok(()),
    }
}

async fn list_all<P: MigrationPort>(
    port: &P,
    state: &EngineState,
    prefix: &str,
    cancel: &CancelToken,
) -> std::result::Result<Vec<String>, EngineExit> {
    let mut urls = Vec::new();
    let mut cursor: Option<String> = None;
    let mut seen_cursors = HashSet::new();
    let mut empty_pages = 0usize;
    loop {
        check_cancel(cancel)?;
        let c = cursor.clone();
        let page = match attempt(state, cancel, || port.list_page(prefix, c.clone(), LIST_PAGE_LIMIT)).await? {
            Ok(items) => items,
            Err(PortError::NotFound) => break,
            Err(PortError::Unsupported) if prefix.starts_with("/priv/") => {
                return Err(Stop {
                    code: "PRIV_UNSUPPORTED",
                    message: "This homeserver does not support private storage yet.".into(),
                    need_bytes: None,
                }
                .into());
            }
            Err(err) => {
                return Err(Stop {
                    code: "IO_ERROR",
                    message: format!("Listing {prefix}: {}", err.message()),
                    need_bytes: None,
                }
                .into());
            }
        };
        if page.is_empty() {
            if cursor.is_none() || page.len() < LIST_PAGE_LIMIT as usize {
                break;
            }
            empty_pages += 1;
            if empty_pages >= MAX_EMPTY_PAGES {
                break;
            }
            continue;
        }
        empty_pages = 0;
        let last = page.last().cloned();
        let count = page.len();
        urls.extend(page);
        if urls.len() > MAX_OBJECTS {
            return Err(Stop {
                code: "IO_ERROR",
                message: "Listing exceeded maximum object count.".into(),
                need_bytes: None,
            }
            .into());
        }
        if count < LIST_PAGE_LIMIT as usize {
            break;
        }
        let Some(next_cursor) = last else {
            break;
        };
        if !seen_cursors.insert(next_cursor.clone()) {
            break;
        }
        cursor = Some(next_cursor);
    }
    Ok(urls)
}

async fn execute_engine<P, F>(
    port: &P,
    state: &mut EngineState,
    stop_on_legacy_data: bool,
    cancel: &CancelToken,
    emit: &mut F,
) -> std::result::Result<&'static str, EngineExit>
where
    P: MigrationPort,
    F: FnMut(V1MigrationProgress),
{
    check_cancel(cancel)?;
    // 1. Local capability preflight before any network call.
    if !has_capabilities(port.capabilities(), ENGINE_CAPS.to_string()) {
        return Err(Stop {
            code: "CAPS_MISSING",
            message: "Session does not include the required social v1 permissions.".into(),
            need_bytes: None,
        }
        .into());
    }

    // 2. Probe done flag under /priv/social/v1/_migrated.json.
    emit(V1MigrationProgress {
        phase: "probe".into(),
        pass: None,
        done: 0,
        total: 0,
    });
    let flag_exists = match attempt(state, cancel, || port.exists(MIGRATION_FLAG_PATH)).await? {
        Ok(exists) => exists,
        Err(PortError::NotFound) => false,
        Err(PortError::Unsupported) => {
            return Err(Stop {
                code: "PRIV_UNSUPPORTED",
                message: "This homeserver does not support private storage yet.".into(),
                need_bytes: None,
            }
            .into());
        }
        Err(err) => {
            return Err(Stop {
                code: "IO_ERROR",
                message: format!("Probing migration flag: {}", err.message()),
                need_bytes: None,
            }
            .into());
        }
    };
    if flag_exists {
        let bytes = match attempt(state, cancel, || port.get(MIGRATION_FLAG_PATH, FLAG_MAX_BYTES)).await? {
            Ok(Some(b)) => Some(b),
            Ok(None) | Err(PortError::NotFound) => None,
            Err(PortError::TooLarge) => Some(Vec::new()),
            Err(err) => {
                return Err(Stop {
                    code: "IO_ERROR",
                    message: format!("Reading migration flag: {}", err.message()),
                    need_bytes: None,
                }
                .into());
            }
        };
        if let Some(bytes) = bytes {
            let parsed = parse_flag_full(&bytes);
            if parsed.transform_rev >= TRANSFORM_REV {
                state.skipped = parsed.skipped;
                return Ok("already_migrated");
            }
            state.before = parsed.migrated;
        }
    }

    // 3. Listing: claim already-present v1 keys, then list legacy 0.x tree.
    emit(V1MigrationProgress {
        phase: "listing".into(),
        pass: None,
        done: 0,
        total: 0,
    });
    for root in [PUBLIC_V1_PREFIX, PRIVATE_V1_PREFIX] {
        for url in list_all(port, state, root, cancel).await? {
            let rel = strip_owner_prefix(&state.owner, &url);
            let slash = leading_slash(&rel);
            if let Some(StableId::Key(key)) = stable_id(&slash) {
                if key.starts_with("files/") {
                    state.claims.insert(slash);
                } else {
                    state.claims.insert(key);
                }
            }
        }
    }

    let legacy_urls = list_all(port, state, LEGACY_PREFIX, cancel).await?;
    if stop_on_legacy_data && !legacy_urls.is_empty() {
        return Err(EngineExit::LegacyDataFound);
    }

    let mut passes: BTreeMap<&'static str, Vec<String>> =
        BUCKETS.iter().map(|&b| (b, Vec::new())).collect();
    let mut rest: Vec<String> = Vec::new();
    for url in &legacy_urls {
        let rel = strip_owner_prefix(&state.owner, url);
        let legacy_rel = rel.strip_prefix("pub/pubky.app/").unwrap_or(&rel);
        if let Some(bucket) = bucket_of(legacy_rel) {
            if let Some(list) = passes.get_mut(bucket) {
                list.push(rel);
            }
        } else {
            rest.push(rel);
        }
    }
    state.total = legacy_urls.len() as u64;
    for blob_rel in passes.get("blobs").into_iter().flatten() {
        state.pending_blobs.insert(dedup_key(blob_rel));
    }

    // 4. Walk passes in strict order using MigrationCtx.
    let owner_id = SocialPubkyId::try_from(state.owner.as_str()).map_err(|_| Stop {
        code: "IO_ERROR",
        message: "Invalid owner pubky.".into(),
        need_bytes: None,
    })?;
    let mut ctx = MigrationCtx::new(owner_id);

    for bucket in BUCKETS {
        let items = passes.remove(bucket).unwrap_or_default();
        if items.is_empty() {
            continue;
        }
        emit(V1MigrationProgress {
            phase: "migrating".into(),
            pass: Some(bucket.to_string()),
            done: state.done,
            total: state.total,
        });
        for rel_path in items {
            check_cancel(cancel)?;
            migrate_one(port, state, &mut ctx, bucket, &rel_path, cancel).await?;
            state.done += 1;
            emit(V1MigrationProgress {
                phase: "migrating".into(),
                pass: Some(bucket.to_string()),
                done: state.done,
                total: state.total,
            });
        }
    }
    for rel_path in rest {
        check_cancel(cancel)?;
        state.record_skip("not_migrated", &rel_path);
        state.done += 1;
        emit(V1MigrationProgress {
            phase: "migrating".into(),
            pass: None,
            done: state.done,
            total: state.total,
        });
    }

    // 5. Write done flag only if zero IO errors occurred.
    if state.io_errors > 0 {
        return Ok("incomplete");
    }
    emit(V1MigrationProgress {
        phase: "flag".into(),
        pass: None,
        done: state.done,
        total: state.total,
    });
    let migrated_at = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0);
    let mut migrated_sorted = state.migrated.clone();
    migrated_sorted.sort();
    migrated_sorted.dedup();
    let mut skipped_sorted = BTreeMap::new();
    for (k, mut v) in state.skipped.clone() {
        v.sort();
        v.dedup();
        skipped_sorted.insert(k, v);
    }
    let flag_json = serde_json::to_vec(&json!({
        "migrated_at": migrated_at,
        "transform_rev": TRANSFORM_REV,
        "skipped": skipped_sorted,
        "migrated": migrated_sorted,
    }))
    .map_err(|_| Stop {
        code: "IO_ERROR",
        message: "Failed to encode migration flag.".into(),
        need_bytes: None,
    })?;
    if let Err(err) = attempt(state, cancel, || port.put(MIGRATION_FLAG_PATH, flag_json.clone())).await? {
        if err == PortError::Unsupported {
            return Err(Stop {
                code: "PRIV_UNSUPPORTED",
                message: "This homeserver does not support private storage yet.".into(),
                need_bytes: None,
            }
            .into());
        }
        return Err(Stop {
            code: "IO_ERROR",
            message: format!("Writing migration flag: {}", err.message()),
            need_bytes: None,
        }
        .into());
    }
    Ok("done")
}

async fn migrate_one<P: MigrationPort>(
    port: &P,
    state: &mut EngineState,
    ctx: &mut MigrationCtx,
    bucket: &str,
    rel_path: &str,
    cancel: &CancelToken,
) -> std::result::Result<(), EngineExit> {
    let slash_path = leading_slash(rel_path);
    if bucket != "files" && state.before.contains(rel_path) {
        state.record_skip("already_present", rel_path);
        if bucket == "blobs" {
            state.pending_blobs.remove(&dedup_key(rel_path));
        }
        return Ok(());
    }
    if bucket != "files" && bucket != "blobs" && state.claims.contains(&dedup_key(rel_path)) {
        state.record_skip("already_present", rel_path);
        state.migrated.push(rel_path.to_string());
        return Ok(());
    }

    let max_bytes = if bucket == "blobs" {
        VALIDATION_LIMITS.max_file_size_bytes
    } else {
        LEGACY_OBJECT_MAX
    };
    let bytes = match attempt(state, cancel, || port.get(&slash_path, max_bytes)).await? {
        Ok(Some(b)) => b,
        Ok(None) | Err(PortError::NotFound) => {
            state.record_skip("deleted_mid_run", rel_path);
            if bucket == "blobs" {
                state.pending_blobs.remove(&dedup_key(rel_path));
            }
            return Ok(());
        }
        Err(PortError::TooLarge) => {
            state.record_skip("oversize", rel_path);
            if bucket == "blobs" {
                state.pending_blobs.remove(&dedup_key(rel_path));
            }
            return Ok(());
        }
        Err(err) => {
            if bucket == "files" {
                return Err(Stop {
                    code: "IO_ERROR",
                    message: format!("Reading {rel_path}: {}", err.message()),
                    need_bytes: None,
                }
                .into());
            }
            state.record_skip("io_error", rel_path);
            return Ok(());
        }
    };

    if bytes.len() > max_bytes {
        state.record_skip("oversize", rel_path);
        if bucket == "blobs" {
            state.pending_blobs.remove(&dedup_key(rel_path));
        }
        return Ok(());
    }

    if bucket == "blobs" {
        let hash = PubkySocialFile(bytes.clone()).create_id();
        match ctx.blob_destination(&slash_path, bytes.len() as u64, &hash) {
            Ok(dest_rel) => {
                let dest_path = leading_slash(&dest_rel);
                fence_write(&dest_path)?;
                if state.claims.contains(&dest_path) {
                    state.record_skip("already_present", rel_path);
                    state.migrated.push(rel_path.to_string());
                    state.pending_blobs.remove(&dedup_key(rel_path));
                    return Ok(());
                }
                match put_or_verify(port, state, &dest_path, bytes, cancel).await? {
                    PutOutcome::Wrote => {
                        state.claims.insert(dest_path);
                        state.migrated.push(rel_path.to_string());
                        state.pending_blobs.remove(&dedup_key(rel_path));
                    }
                    PutOutcome::Rejected => {
                        state.record_skip("put_rejected", rel_path);
                        state.pending_blobs.remove(&dedup_key(rel_path));
                    }
                    PutOutcome::IoError => {
                        state.record_skip("io_error", rel_path);
                    }
                }
            }
            Err(skipped) => {
                state.record_skip(skipped.skip.as_str(), rel_path);
                state.pending_blobs.remove(&dedup_key(rel_path));
            }
        }
        return Ok(());
    }

    match ctx.migrate(&slash_path, &bytes) {
        Ok(migrated) => {
            if bucket == "files" {
                state.learn_file_size(&bytes);
                return Ok(());
            }
            state.record_dropped(&migrated.dropped);
            let mut wrote_any = false;
            let mut had_pending = false;
            for (dest_rel, dest_bytes) in migrated.writes {
                let dest_path = leading_slash(&dest_rel);
                fence_write(&dest_path)?;
                let key = claim_key(&dest_path);
                if state.claims.contains(&key) {
                    continue;
                }
                had_pending = true;
                match put_or_verify(port, state, &dest_path, dest_bytes, cancel).await? {
                    PutOutcome::Wrote => {
                        state.claims.insert(key);
                        wrote_any = true;
                    }
                    PutOutcome::Rejected => {
                        state.record_skip("put_rejected", rel_path);
                        return Ok(());
                    }
                    PutOutcome::IoError => {
                        state.record_skip("io_error", rel_path);
                        return Ok(());
                    }
                }
            }
            if !had_pending {
                state.record_skip("already_present", rel_path);
                state.migrated.push(rel_path.to_string());
            } else if wrote_any {
                state.migrated.push(rel_path.to_string());
            }
        }
        Err(skipped) => {
            state.record_skip(skipped.skip.as_str(), rel_path);
        }
    }
    Ok(())
}

enum PutOutcome {
    Wrote,
    Rejected,
    IoError,
}

fn is_definitive_put_refusal(err: &PortError, dest_path: &str) -> bool {
    match err {
        PortError::Rejected(_) => true,
        // On `/pub/social/v1/`, 403/405 (e.g. homeserver `allowed_write_paths` rejection) is a
        // definitive refusal for that object rather than missing private-storage support.
        PortError::Unsupported => !dest_path.starts_with(PRIVATE_V1_PREFIX),
        _ => false,
    }
}

async fn put_or_verify<P: MigrationPort>(
    port: &P,
    state: &EngineState,
    dest_path: &str,
    bytes: Vec<u8>,
    cancel: &CancelToken,
) -> std::result::Result<PutOutcome, EngineExit> {
    match attempt(state, cancel, || port.put(dest_path, bytes.clone())).await? {
        Ok(()) => Ok(PutOutcome::Wrote),
        Err(PortError::Unsupported) if dest_path.starts_with(PRIVATE_V1_PREFIX) => Err(Stop {
            code: "PRIV_UNSUPPORTED",
            message: "This homeserver does not support private storage yet.".into(),
            need_bytes: None,
        }
        .into()),
        Err(err) if is_definitive_put_refusal(&err, dest_path) => {
            // Mirror `pubky-social-migrator` `#copy`: check whether the write actually landed before
            // skipping as `put_rejected` so a definitively refused PUT never blocks the account forever.
            match attempt(state, cancel, || port.exists(dest_path)).await? {
                Ok(true) => Ok(PutOutcome::Wrote),
                Ok(false) | Err(PortError::NotFound) => Ok(PutOutcome::Rejected),
                Err(_) => Ok(PutOutcome::IoError),
            }
        }
        Err(_) => Ok(PutOutcome::IoError),
    }
}

/// Write fence: only `/pub/social/v1/` and `/priv/social/v1/` may ever be written by the migration engine.
fn fence_write(path: &str) -> std::result::Result<(), EngineExit> {
    if (path.starts_with(PUBLIC_V1_PREFIX) || path.starts_with(PRIVATE_V1_PREFIX))
        && !path.contains("..")
    {
        return Ok(());
    }
    Err(Stop {
        code: "IO_ERROR",
        message: "Refused write outside social v1 roots.".into(),
        need_bytes: None,
    }
    .into())
}

fn claim_key(dest_path: &str) -> String {
    match stable_id(dest_path) {
        Some(StableId::Key(k)) if !k.starts_with("files/") => k,
        _ => dest_path.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    const OWNER: &str = "h3trkwbj8p4df99xid7tq955eu6s54zhgh5yrigmttz3soz5g7cy";
    const OTHER: &str = "ihgjy51fdnaingcp8rum1omfzd6p8bhm7usune41grd97dho5cwy";

    struct MemoryPort {
        owner: String,
        caps: Vec<String>,
        files: Mutex<BTreeMap<String, Vec<u8>>>,
        write_order: Mutex<Vec<String>>,
        priv_unsupported: bool,
        fail_put_path: Option<(String, PortError)>,
        fail_get_path: Option<(String, PortError)>,
        fail_list_prefix: Option<(String, PortError)>,
        fail_exists_path: Option<(String, PortError)>,
    }

    impl MemoryPort {
        fn new() -> Self {
            Self {
                owner: OWNER.into(),
                caps: ENGINE_CAPS.split(',').map(String::from).collect(),
                files: Mutex::new(BTreeMap::new()),
                write_order: Mutex::new(Vec::new()),
                priv_unsupported: false,
                fail_put_path: None,
                fail_get_path: None,
                fail_list_prefix: None,
                fail_exists_path: None,
            }
        }

        fn seed(&self, path: &str, bytes: impl Into<Vec<u8>>) {
            self.files
                .lock()
                .unwrap()
                .insert(leading_slash(path), bytes.into());
        }

        fn get_stored(&self, path: &str) -> Option<Vec<u8>> {
            self.files.lock().unwrap().get(&leading_slash(path)).cloned()
        }

        fn writes(&self) -> Vec<String> {
            self.write_order.lock().unwrap().clone()
        }
    }

    impl MigrationPort for MemoryPort {
        fn owner(&self) -> String {
            self.owner.clone()
        }

        fn capabilities(&self) -> Vec<String> {
            self.caps.clone()
        }

        fn exists<'a>(&'a self, path: &'a str) -> BoxFuture<'a, std::result::Result<bool, PortError>> {
            Box::pin(async move {
                if self.priv_unsupported && path.starts_with("/priv/") {
                    return Err(PortError::Unsupported);
                }
                if let Some((ref target, ref err)) = self.fail_exists_path {
                    if path == target {
                        return Err(err.clone());
                    }
                }
                Ok(self.files.lock().unwrap().contains_key(&leading_slash(path)))
            })
        }

        fn get<'a>(
            &'a self,
            path: &'a str,
            max_bytes: usize,
        ) -> BoxFuture<'a, std::result::Result<Option<Vec<u8>>, PortError>> {
            Box::pin(async move {
                if self.priv_unsupported && path.starts_with("/priv/") {
                    return Err(PortError::Unsupported);
                }
                if let Some((ref target, ref err)) = self.fail_get_path {
                    if path == target {
                        return Err(err.clone());
                    }
                }
                let stored = self.files.lock().unwrap().get(&leading_slash(path)).cloned();
                match stored {
                    Some(b) if b.len() > max_bytes => Err(PortError::TooLarge),
                    other => Ok(other),
                }
            })
        }

        fn put<'a>(
            &'a self,
            path: &'a str,
            bytes: Vec<u8>,
        ) -> BoxFuture<'a, std::result::Result<(), PortError>> {
            Box::pin(async move {
                if self.priv_unsupported && path.starts_with("/priv/") {
                    return Err(PortError::Unsupported);
                }
                if let Some((ref target, ref err)) = self.fail_put_path {
                    if path == target {
                        return Err(err.clone());
                    }
                }
                let p = leading_slash(path);
                self.files.lock().unwrap().insert(p.clone(), bytes);
                self.write_order.lock().unwrap().push(p);
                Ok(())
            })
        }

        fn list_page<'a>(
            &'a self,
            prefix: &'a str,
            cursor: Option<String>,
            limit: u16,
        ) -> BoxFuture<'a, std::result::Result<Vec<String>, PortError>> {
            Box::pin(async move {
                if self.priv_unsupported && prefix.starts_with("/priv/") {
                    return Err(PortError::Unsupported);
                }
                if let Some((ref target, ref err)) = self.fail_list_prefix {
                    if prefix == target {
                        return Err(err.clone());
                    }
                }
                let p = leading_slash(prefix);
                let files = self.files.lock().unwrap();
                let urls: Vec<String> = files
                    .keys()
                    .filter(|k| k.starts_with(&p))
                    .map(|k| format!("pubky://{}{k}", self.owner))
                    .filter(|u| cursor.as_ref().map(|c| u > c).unwrap_or(true))
                    .take(limit as usize)
                    .collect();
                Ok(urls)
            })
        }
    }

    #[tokio::test]
    async fn full_migration_copies_all_buckets_profile_then_flag_and_is_idempotent() {
        let port = MemoryPort::new();
        let blob_bytes = vec![1u8, 2u8];
        let hash = PubkySocialFile(blob_bytes.clone()).create_id();
        let v0_blob = format!("pubky://{OWNER}/pub/pubky.app/blobs/{hash}");
        let v0_file = format!("/pub/pubky.app/files/0035Q4D3H1SF0");

        port.seed(
            &v0_file,
            format!(
                r#"{{"name":"pic.png","src":"{v0_blob}","content_type":"image/png","size":2,"created_at":1700000000000}}"#
            )
            .into_bytes(),
        );
        port.seed(&format!("/pub/pubky.app/blobs/{hash}"), blob_bytes.clone());
        port.seed(
            "/pub/pubky.app/posts/0035Q4D3H1SF0",
            format!(r#"{{"content":"hello","kind":"image","attachments":["pubky://{OWNER}{v0_file}"]}}"#)
                .into_bytes(),
        );
        port.seed(
            &format!("/pub/pubky.app/follows/{OTHER}"),
            br#"{"created_at":1700000000000}"#.to_vec(),
        );
        port.seed(
            &format!("/pub/pubky.app/mutes/{OTHER}"),
            br#"{"created_at":1700000000000}"#.to_vec(),
        );
        port.seed(
            "/pub/pubky.app/profile.json",
            format!(
                r#"{{"name":"Alice","image":"pubky://{OWNER}{v0_file}","links":[{{"title":"bad","url":"javascript:alert(1)"}}]}}"#
            )
            .into_bytes(),
        );
        port.seed("/pub/pubky.app/settings.json", br#"{"theme":"dark"}"#.to_vec());

        let mut events = Vec::new();
        let report = run_migration(&port, false, CancelToken::new(), 0, |e| events.push(e)).await;

        assert_eq!(report.status, "done");
        assert_eq!(report.transform_rev, TRANSFORM_REV);
        assert_eq!(report.done, 7);
        assert_eq!(report.total, 7);
        assert_eq!(report.dropped_profile_links, 1);
        assert_eq!(report.dropped_profile_image, 0);
        assert!(!report.legacy_data_found);

        // Verify write order: profile.json before _migrated.json, and both after blobs/posts/follows/mutes.
        let writes = port.writes();
        assert_eq!(writes.last().map(String::as_str), Some(MIGRATION_FLAG_PATH));
        assert_eq!(
            writes.get(writes.len() - 2).map(String::as_str),
            Some("/pub/social/v1/profile.json")
        );
        assert!(port
            .get_stored(&format!("/pub/social/v1/files/{hash}.png"))
            .is_some());
        assert!(port
            .get_stored("/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SF0.json")
            .is_some());
        assert!(port
            .get_stored(&format!("/pub/social/v1/follows/{OTHER}.json"))
            .is_some());
        assert!(port
            .get_stored(&format!("/priv/social/v1/mutes/{OTHER}.json"))
            .is_some());
        assert!(events.iter().any(|e| e.phase == "probe"));
        assert!(events.iter().any(|e| e.phase == "listing"));
        assert!(events.iter().any(|e| e.phase == "migrating"));
        assert!(events.iter().any(|e| e.phase == "flag"));

        // Second run hits already_migrated with zero new writes.
        let before_count = port.writes().len();
        let second = run_migration(&port, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(second.status, "already_migrated");
        assert_eq!(port.writes().len(), before_count);
    }

    #[tokio::test]
    async fn empty_account_writes_flag_and_stop_on_legacy_data_aborts_without_writes() {
        let empty = MemoryPort::new();
        let report = run_migration(&empty, true, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(report.status, "done");
        assert!(!report.legacy_data_found);
        assert_eq!(empty.writes(), vec![MIGRATION_FLAG_PATH.to_string()]);

        let non_empty = MemoryPort::new();
        non_empty.seed("/pub/pubky.app/profile.json", br#"{"name":"Alice"}"#.to_vec());
        let stopped = run_migration(&non_empty, true, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(stopped.status, "aborted");
        assert!(stopped.legacy_data_found);
        assert!(non_empty.writes().is_empty());
    }

    #[tokio::test]
    async fn error_classifications_caps_priv_quota_expired_and_incomplete() {
        // CAPS_MISSING
        let mut missing_caps = MemoryPort::new();
        missing_caps.caps = vec!["/pub/pubky.app/:rw".into()];
        let r = run_migration(&missing_caps, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "aborted");
        assert_eq!(r.error_code.as_deref(), Some("CAPS_MISSING"));

        // PRIV_UNSUPPORTED
        let mut no_priv = MemoryPort::new();
        no_priv.priv_unsupported = true;
        let r = run_migration(&no_priv, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "aborted");
        assert_eq!(r.error_code.as_deref(), Some("PRIV_UNSUPPORTED"));

        // QUOTA with need_bytes from learned File size
        let mut quota_port = MemoryPort::new();
        let blob_bytes = vec![1u8, 2u8];
        let hash = PubkySocialFile(blob_bytes.clone()).create_id();
        let v0_blob = format!("pubky://{OWNER}/pub/pubky.app/blobs/{hash}");
        quota_port.seed(
            "/pub/pubky.app/files/0035Q4D3H1SF0",
            format!(
                r#"{{"name":"pic.png","src":"{v0_blob}","content_type":"image/png","size":4096,"created_at":1700000000000}}"#
            )
            .into_bytes(),
        );
        quota_port.seed(&format!("/pub/pubky.app/blobs/{hash}"), blob_bytes);
        quota_port.fail_put_path = Some((format!("/pub/social/v1/files/{hash}.png"), PortError::Quota));
        let r = run_migration(&quota_port, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "paused");
        assert_eq!(r.error_code.as_deref(), Some("QUOTA"));
        assert_eq!(r.need_bytes, Some(4096));

        // SESSION_EXPIRED: only a refused grant.
        let mut expired = MemoryPort::new();
        expired.seed("/pub/pubky.app/profile.json", br#"{"name":"Alice"}"#.to_vec());
        expired.fail_put_path = Some(("/pub/social/v1/profile.json".into(), PortError::AuthRejected));
        let r = run_migration(&expired, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "aborted");
        assert_eq!(r.error_code.as_deref(), Some("SESSION_EXPIRED"));

        // Incomplete (non-files IO error skips flag write)
        let mut incomplete = MemoryPort::new();
        incomplete.seed(
            &format!("/pub/pubky.app/follows/{OTHER}"),
            br#"{"created_at":1700000000000}"#.to_vec(),
        );
        incomplete.fail_get_path = Some((
            format!("/pub/pubky.app/follows/{OTHER}"),
            PortError::Other("Server status 500".into()),
        ));
        let r = run_migration(&incomplete, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "incomplete");
        assert!(incomplete.get_stored(MIGRATION_FLAG_PATH).is_none());
    }

    #[tokio::test]
    async fn put_refusal_records_put_rejected_or_recovers_if_landed() {
        // Definitive 403/400 refusal on a /pub/social/v1/ object skips as `put_rejected` and still finishes.
        let mut refused = MemoryPort::new();
        refused.seed(
            &format!("/pub/pubky.app/follows/{OTHER}"),
            br#"{"created_at":1700000000000}"#.to_vec(),
        );
        refused.seed("/pub/pubky.app/profile.json", br#"{"name":"Alice"}"#.to_vec());
        refused.fail_put_path = Some((
            format!("/pub/social/v1/follows/{OTHER}.json"),
            PortError::Unsupported,
        ));
        let r = run_migration(&refused, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "done");
        assert_eq!(r.skipped_count, 1);
        let flag = refused
            .get_stored(MIGRATION_FLAG_PATH)
            .expect("flag written despite put_rejected");
        let parsed = parse_flag_full(&flag);
        assert_eq!(
            parsed.skipped.get("put_rejected").map(Vec::as_slice),
            Some([format!("pub/pubky.app/follows/{OTHER}")].as_slice())
        );

        // Definitive 400 refusal on a blob skips as `put_rejected` too, not `incomplete`.
        let mut refused_blob = MemoryPort::new();
        let blob_bytes = vec![7u8, 8, 9];
        let hash = PubkySocialFile(blob_bytes.clone()).create_id();
        let v0_blob = format!("pubky://{OWNER}/pub/pubky.app/blobs/{hash}");
        refused_blob.seed(
            "/pub/pubky.app/files/0035Q4D3H1SF0",
            format!(
                r#"{{"name":"pic.png","src":"{v0_blob}","content_type":"image/png","size":3,"created_at":1700000000000}}"#
            )
            .into_bytes(),
        );
        refused_blob.seed(&format!("/pub/pubky.app/blobs/{hash}"), blob_bytes);
        refused_blob.fail_put_path = Some((
            format!("/pub/social/v1/files/{hash}.png"),
            PortError::Rejected(400),
        ));
        let r = run_migration(&refused_blob, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "done");
        assert_eq!(r.skipped_count, 1);
        assert!(refused_blob.get_stored(MIGRATION_FLAG_PATH).is_some());
    }

    /// A storage 401 the replays did not clear is retryable wherever the engine meets it: never `SESSION_EXPIRED`, never a
    /// written flag, and the next run picks the account up again.
    #[tokio::test]
    async fn residual_401_is_retryable_io_error_not_session_expired() {
        // On an object write: the object is an `io_error`, the run is `incomplete`, no flag.
        let mut on_put = MemoryPort::new();
        on_put.seed("/pub/pubky.app/profile.json", br#"{"name":"Alice"}"#.to_vec());
        on_put.fail_put_path = Some(("/pub/social/v1/profile.json".into(), PortError::Unauthorized));
        let r = run_migration(&on_put, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "incomplete");
        assert_eq!(r.error_code, None);
        assert!(on_put.get_stored(MIGRATION_FLAG_PATH).is_none());

        // On the flag probe, a listing or the flag write: `IO_ERROR`, which the app retries.
        let mut on_probe = MemoryPort::new();
        on_probe.fail_exists_path = Some((MIGRATION_FLAG_PATH.into(), PortError::Unauthorized));
        let mut on_list = MemoryPort::new();
        on_list.fail_list_prefix = Some((LEGACY_PREFIX.into(), PortError::Unauthorized));
        let mut on_flag = MemoryPort::new();
        on_flag.fail_put_path = Some((MIGRATION_FLAG_PATH.into(), PortError::Unauthorized));
        for port in [&on_probe, &on_list, &on_flag] {
            let r = run_migration(port, false, CancelToken::new(), 0, |_| {}).await;
            assert_eq!(r.status, "aborted");
            assert_eq!(r.error_code.as_deref(), Some("IO_ERROR"));
            assert!(port.get_stored(MIGRATION_FLAG_PATH).is_none());
        }

        // A refused grant on the same calls is the session's end.
        let mut refused = MemoryPort::new();
        refused.fail_list_prefix = Some((LEGACY_PREFIX.into(), PortError::AuthRejected));
        let r = run_migration(&refused, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.error_code.as_deref(), Some("SESSION_EXPIRED"));
    }

    /// The gate's two preflight reads tell a refused grant from a residual 401, which Swift must not sign out on.
    #[tokio::test]
    async fn preflight_probes_keep_a_residual_401_retryable() {
        let mut flag = MemoryPort::new();
        flag.fail_get_path = Some((MIGRATION_FLAG_PATH.into(), PortError::Unauthorized));
        assert_eq!(read_flag_on(&flag).await, Err(AppError::Unauthorized));
        flag.fail_get_path = Some((MIGRATION_FLAG_PATH.into(), PortError::AuthRejected));
        assert_eq!(read_flag_on(&flag).await, Err(AppError::AuthRejected));

        let mut legacy = MemoryPort::new();
        legacy.fail_list_prefix = Some((LEGACY_PREFIX.into(), PortError::Unauthorized));
        assert_eq!(has_legacy_data_on(&legacy).await, Err(AppError::Unauthorized));
        legacy.fail_list_prefix = Some((LEGACY_PREFIX.into(), PortError::AuthRejected));
        assert_eq!(has_legacy_data_on(&legacy).await, Err(AppError::AuthRejected));

        // And the port mapping underneath both.
        assert_eq!(app_error_to_port(AppError::Unauthorized), PortError::Unauthorized);
        assert_eq!(app_error_to_port(AppError::AuthRejected), PortError::AuthRejected);
        assert_eq!(read_flag_on(&MemoryPort::new()).await, Ok(None));
        assert_eq!(has_legacy_data_on(&MemoryPort::new()).await, Ok(false));
    }

    /// An unresolved record and an unreachable homeserver go exactly where `Network` goes: the same retries, the same
    /// `IO_ERROR` report, and never the end of the session. The preflight reads keep them typed.
    #[tokio::test]
    async fn every_connection_failure_is_retried_and_reported_alike() {
        let network = || app_error_to_port(AppError::Network);
        for error in [AppError::RecordUnresolved, AppError::HomeserverUnreachable] {
            let failure = || app_error_to_port(error.clone());
            for clears in [false, true] {
                let state = EngineState::new(OWNER.into(), 0);
                let mut calls = 0;
                let result = attempt(&state, &CancelToken::new(), || {
                    calls += 1;
                    let failed = !clears || calls <= NETWORK_RETRIES;
                    std::future::ready(if failed { Err(failure()) } else { Ok(()) })
                })
                .await;
                assert!(matches!(result, Ok(outcome) if outcome.is_ok() == clears));
                assert_eq!(calls, NETWORK_RETRIES + 1);
            }

            let probe = |failure| async {
                let mut port = MemoryPort::new();
                port.fail_exists_path = Some((MIGRATION_FLAG_PATH.into(), failure));
                run_migration(&port, false, CancelToken::new(), 0, |_| {}).await
            };
            let report = probe(failure()).await;
            assert_eq!(report.error_code.as_deref(), Some("IO_ERROR"));
            assert_eq!(report, probe(network()).await);

            let mut port = MemoryPort::new();
            port.fail_get_path = Some((MIGRATION_FLAG_PATH.into(), failure()));
            port.fail_list_prefix = Some((LEGACY_PREFIX.into(), failure()));
            assert_eq!(read_flag_on(&port).await, Err(error.clone()));
            assert_eq!(has_legacy_data_on(&port).await, Err(error.clone()));
        }
    }

    /// A run stopped by cancellation, then one cut short by a failed write, then the user editing migrated objects,
    /// then the resumed run: it writes only what is missing, keeps the edits and writes the flag last. A repeat writes
    /// nothing.
    #[tokio::test]
    async fn interrupted_runs_resume_keep_edits_and_write_the_flag_last() {
        let mut port = MemoryPort::new();
        port.seed("/pub/pubky.app/posts/0035Q4D3H1SF0", br#"{"content":"hello","kind":"short"}"#.to_vec());
        port.seed(&format!("/pub/pubky.app/follows/{OTHER}"), br#"{"created_at":1700000000000}"#.to_vec());
        port.seed(&format!("/pub/pubky.app/mutes/{OTHER}"), br#"{"created_at":1700000000000}"#.to_vec());
        port.seed("/pub/pubky.app/profile.json", br#"{"name":"Alice"}"#.to_vec());
        let post_v1 = "/pub/social/v1/posts/0035Q4D3H1SF0/0035Q4D3H1SF0.json";
        let follow_v1 = format!("/pub/social/v1/follows/{OTHER}.json");
        let profile_v1 = "/pub/social/v1/profile.json";
        let writes_to = |port: &MemoryPort, path: &str| port.writes().iter().filter(|w| w.as_str() == path).count();

        // 1. Cancelled once the first object (the post) is done: the rest waits, and there is no flag.
        let cancel = CancelToken::new();
        let token = cancel.clone();
        let r = run_migration(&port, false, cancel, 0, |e| {
            if e.phase == "migrating" && e.done >= 1 {
                token.cancel();
            }
        })
        .await;
        assert_eq!(r.status, "aborted");
        assert!(port.get_stored(post_v1).is_some());
        assert!(port.get_stored(&follow_v1).is_none(), "nothing after the cancellation");
        assert!(port.get_stored(MIGRATION_FLAG_PATH).is_none());

        // 2. The mute's write fails: everything else lands, the run is `incomplete`, still no flag.
        let failing = PortError::Other("Server status 500".into());
        port.fail_put_path = Some((format!("/priv/social/v1/mutes/{OTHER}.json"), failing));
        let r = run_migration(&port, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "incomplete");
        assert!(port.get_stored(&follow_v1).is_some());
        assert!(port.get_stored(profile_v1).is_some());
        assert!(port.get_stored(MIGRATION_FLAG_PATH).is_none());
        assert_eq!(writes_to(&port, post_v1), 1, "the post written by the cancelled run is not written again");

        // 3. The user edits the migrated profile and post before the next run.
        let edited_profile = br#"{"name":"Alice, edited"}"#.to_vec();
        let original_post = port.get_stored(post_v1).unwrap();
        let edited_post = crate::social_v1::v1_edit_post(
            OWNER.into(),
            "0035Q4D3H1SF0".into(),
            "0035Q4D3H1SF0".into(),
            String::from_utf8(original_post.clone()).unwrap(),
            "hello, edited".into(),
        )
        .unwrap();
        assert_ne!(edited_post.path, post_v1);
        port.seed(profile_v1, edited_profile.clone());
        port.seed(&edited_post.path, edited_post.json.as_bytes());

        // 4. Resumed: only the mute is written, then the flag, last; the edits stay.
        port.fail_put_path = None;
        let before = port.writes().len();
        let r = run_migration(&port, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "done");
        assert_eq!(r.total, 4);
        assert_eq!(
            port.writes()[before..].to_vec(),
            vec![format!("/priv/social/v1/mutes/{OTHER}.json"), MIGRATION_FLAG_PATH.to_string()]
        );
        assert_eq!(port.get_stored(profile_v1), Some(edited_profile));
        assert_eq!(port.get_stored(post_v1), Some(original_post));
        assert_eq!(port.get_stored(&edited_post.path), Some(edited_post.json.into_bytes()));
        let flag = parse_flag_full(&port.get_stored(MIGRATION_FLAG_PATH).unwrap());
        assert_eq!(flag.transform_rev, TRANSFORM_REV);
        for legacy in [
            "pub/pubky.app/posts/0035Q4D3H1SF0".to_string(),
            format!("pub/pubky.app/follows/{OTHER}"),
            format!("pub/pubky.app/mutes/{OTHER}"),
            "pub/pubky.app/profile.json".to_string(),
        ] {
            assert!(flag.migrated.contains(&legacy), "{legacy}");
        }

        // 5. A repeat writes nothing.
        let before = port.writes().len();
        let r = run_migration(&port, false, CancelToken::new(), 0, |_| {}).await;
        assert_eq!(r.status, "already_migrated");
        assert_eq!(port.writes().len(), before);
    }
}

//! Test-only entry points for rust-adapter's instrumented tests on Android: a TLS probe through reqwest's default
//! verifier, one through the relay client's configuration, a query of the TLS gate, a driver that calls `V1MigrationProgressCallback` from a Rust thread,
//! the test library's own JNI `nativeInit`, and the hook that points the app's client at a testnet's relay.
//!
//! Compiled only into an Android build with the off-by-default `android-test-hooks` feature (`target_os = "android"`
//! and the feature, both: on iOS or the host the feature does nothing), and into this crate's own unit tests. Only
//! `scripts/build-android-rust.sh` turns the feature on, for a second library (`libpubky_app_specs_ffi_testing.so`,
//! with its own bindings) that only two instrumentation APKs package: rust-adapter's, and the app's debug one, whose
//! testnet run binds the app's own Kotlin to it (android/README.md, "The account against a testnet"). The app's library, the iOS framework and their
//! bindings never contain any of it, and `scripts/android_rust.py` fails a shipped library or APK that exports a name
//! containing `test_hooks` or `testhooks`: every name here contains one of them, so keep it that way.

use crate::auth::{work, CancelToken, Result};
use crate::social_v1_engine::{V1MigrationProgress, V1MigrationProgressCallback};
use std::time::Duration;

/// How one HTTPS GET of `test_hooks_https_get` or `test_hooks_relay_get` ended: a status, or the error and every error under it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TestHooksHttpsResult {
    /// The response's status, when the request got a response.
    pub status: Option<u16>,
    /// Otherwise the error chain, outermost first, each as `Display (Debug)`: a refused certificate shows as
    /// rustls's `InvalidCertificate(…)` in it.
    pub error_chain: Vec<String>,
}

/// One GET of `url`, through the TLS gate that `http_client()` checks and a reqwest client with reqwest's default TLS
/// (`reqwest::Client::builder().build()`), which is rustls with rustls-platform-verifier. No client the app builds uses
/// that verifier on Android any more (`crate::relay_tls`); this keeps its set-up tested. `AppError::Network` while the gate is closed, as every crate call
/// that needs a client answers before `nativeInit`.
#[uniffi::export(async_runtime = "tokio")]
pub async fn test_hooks_https_get(url: String, timeout_ms: u64) -> Result<TestHooksHttpsResult> {
    crate::platform::TLS.check()?;
    work(CancelToken::new(), async move {
        Ok(get(reqwest::Client::builder(), url, timeout_ms).await)
    })
    .await
}

/// One GET of `url` with the client the app gives pkarr for relay requests on Android (`crate::relay_tls`), but for the
/// proxy variables, which it ignores: trusting only `root` (DER) when there is one, otherwise the bundled roots. Not
/// behind the TLS gate: this client needs nothing from the JVM, and would abort the process here if it did.
#[uniffi::export(async_runtime = "tokio")]
pub async fn test_hooks_relay_get(url: String, root: Option<Vec<u8>>, timeout_ms: u64) -> Result<TestHooksHttpsResult> {
    use crate::relay_tls::{bundled_roots, relay_client_builder};
    let roots = match root {
        Some(root) => {
            let mut roots = rustls::RootCertStore::empty();
            roots.add(root.into()).map_err(|_| crate::auth::AppError::Network)?;
            roots
        }
        None => bundled_roots(),
    };
    let builder = relay_client_builder(roots)?.no_proxy();
    work(CancelToken::new(), async move { Ok(get(builder, url, timeout_ms).await) }).await
}

async fn get(builder: reqwest::ClientBuilder, url: String, timeout_ms: u64) -> TestHooksHttpsResult {
    let outcome = match builder.timeout(Duration::from_millis(timeout_ms)).build() {
        Ok(client) => client.get(url).send().await.map(|response| response.status().as_u16()),
        Err(error) => Err(error),
    };
    match outcome {
        Ok(status) => TestHooksHttpsResult { status: Some(status), error_chain: Vec::new() },
        Err(error) => TestHooksHttpsResult { status: None, error_chain: error_chain(&error) },
    }
}

/// Whether this library's TLS gate is open (`nativeInit` ran in this process).
#[uniffi::export]
pub fn test_hooks_tls_gate_open() -> bool {
    crate::platform::TLS.check().is_ok()
}

/// Calls `callback.on_progress` `count` times, then drops the callback, all on a worker thread of the crate's runtime:
/// where `AppSession::run_social_v1_migration` calls it. Event `index` is `test_hooks_progress_event(index)`. Returns
/// `count` once the callback is dropped.
#[uniffi::export(async_runtime = "tokio")]
pub async fn test_hooks_drive_migration_progress(
    count: u32,
    callback: Box<dyn V1MigrationProgressCallback>,
) -> Result<u32> {
    work(CancelToken::new(), async move {
        for index in 0..count {
            callback.on_progress(test_hooks_progress_event(index));
        }
        drop(callback);
        Ok(count)
    })
    .await
}

/// Every field set, `pass` included; strings with multi-byte UTF-8, numbers past `i64::MAX` (Kotlin's `ULong`). The
/// Kotlin test computes the same values on its own side.
pub(crate) fn test_hooks_progress_event(index: u32) -> V1MigrationProgress {
    const PHASES: [&str; 4] = ["probe", "listing", "migrating", "flag"];
    V1MigrationProgress {
        phase: PHASES[index as usize % PHASES.len()].to_owned(),
        pass: Some(format!("pass {index} – ü 🔑")),
        done: (1u64 << 40) + u64::from(index),
        total: u64::MAX - u64::from(index),
    }
}

fn error_chain(error: &(dyn std::error::Error + 'static)) -> Vec<String> {
    let mut chain = Vec::new();
    let mut current = Some(error);
    while let Some(error) = current {
        chain.push(format!("{error} ({error:?})"));
        current = error.source();
    }
    chain
}

/// The test library's own `nativeInit`, for `app.pubky.rustadapter.testhooks.TestHooksPlatform` in rust-adapter's test
/// APK: the production entry point's body, run against this library's own TLS gate and verifier state.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_pubky_rustadapter_testhooks_TestHooksPlatform_nativeInit<'caller>(
    env: jni::EnvUnowned<'caller>,
    class: jni::objects::JClass<'caller>,
    context: jni::objects::JObject<'caller>,
) {
    crate::platform::Java_app_pubky_rustadapter_RustPlatform_nativeInit(env, class, context)
}

/// The same, for `app.pubky.testhooks.TestHooksNetwork` in the app's debug instrumentation APK.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_pubky_testhooks_TestHooksNetwork_nativeInit<'caller>(
    env: jni::EnvUnowned<'caller>,
    class: jni::objects::JClass<'caller>,
    context: jni::objects::JObject<'caller>,
) {
    crate::platform::Java_app_pubky_rustadapter_RustPlatform_nativeInit(env, class, context)
}

/// Whether the app's client will ask only the relay at `url`, which must be `http://127.0.0.1:<port>`.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_pubky_testhooks_TestHooksNetwork_nativeUseRelay<'caller>(
    mut env: jni::EnvUnowned<'caller>,
    _class: jni::objects::JClass<'caller>,
    url: jni::objects::JString<'caller>,
) -> jni::sys::jboolean {
    env.with_env(|env| -> jni::errors::Result<jni::sys::jboolean> {
        Ok(crate::network::test_hooks_use_relay(&url.try_to_string(env)?).is_ok())
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Mutex};

    struct Recorder(Arc<Mutex<Vec<(V1MigrationProgress, std::thread::ThreadId)>>>);

    impl V1MigrationProgressCallback for Recorder {
        fn on_progress(&self, progress: V1MigrationProgress) {
            self.0.lock().unwrap().push((progress, std::thread::current().id()));
        }
    }

    #[test]
    fn the_driver_calls_back_count_times_off_the_callers_thread_and_drops_the_callback() {
        let events = Arc::new(Mutex::new(Vec::new()));
        let callback = Box::new(Recorder(events.clone()));
        let delivered = futures_executor::block_on(test_hooks_drive_migration_progress(5, callback)).unwrap();
        assert_eq!(delivered, 5);
        let events = Arc::try_unwrap(events).expect("the driver dropped the callback").into_inner().unwrap();
        let expected: Vec<_> = (0..5).map(test_hooks_progress_event).collect();
        assert_eq!(events.iter().map(|(event, _)| event.clone()).collect::<Vec<_>>(), expected);
        assert!(events.iter().all(|(_, thread)| *thread != std::thread::current().id()));
    }

    #[test]
    fn progress_events_set_every_field() {
        let event = test_hooks_progress_event(6);
        assert_eq!(event.phase, "migrating");
        assert_eq!(event.pass.as_deref(), Some("pass 6 – ü 🔑"));
        assert_eq!(event.done, (1 << 40) + 6);
        assert_eq!(event.total, u64::MAX - 6);
    }

    #[test]
    fn a_refused_connection_comes_back_as_an_error_chain_not_a_status() {
        // Port 1 on loopback: nothing listens, so the connection is refused without leaving the host.
        let result =
            futures_executor::block_on(test_hooks_https_get("https://127.0.0.1:1/".into(), 10_000)).unwrap();
        assert_eq!(result.status, None);
        assert!(result.error_chain.len() > 1, "{:?}", result.error_chain);
    }

    #[test]
    fn the_gate_is_open_off_android() {
        assert!(test_hooks_tls_gate_open());
    }
}

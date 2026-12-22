//! The platform's TLS precondition, and its Android entry point.
//!
//! reqwest's default certificate verifier is rustls-platform-verifier. On Android it asks the system's trust store
//! through the JVM, and must first be given the JVM and the application context: a verification before that panics, and
//! with `panic = "abort"` the panic is a crash. No client the crate builds on Android uses it today: pkarr's relay client
//! did, and now checks certificates against bundled roots (`crate::relay_tls`); the SDK's own clients never did; only a
//! test hook still does (`crate::test_hooks`). The gate stays, so that a client that falls back to reqwest's default
//! cannot crash the app. So nothing builds a client until `TLS` is open, neither the first one nor a replacement for a new
//! discovery policy (`ClientSlot::client` and `ClientSlot::set`), nor a discovery probe; each answers
//! `AppError::Network` instead. Elsewhere the gate starts open.
//!
//! The Android app opens it once, from `app.pubky.rustadapter.RustPlatform.nativeInit(context)` (rust-adapter's
//! `PubkyCore.initialize`), before its first call that can reach the network.

use crate::auth::{AppError, Result};
use std::sync::atomic::{AtomicBool, Ordering};

/// Open once the platform's TLS verifier can run. Never closes again.
pub(crate) struct TlsGate(AtomicBool);

impl TlsGate {
    pub(crate) const fn new(open: bool) -> Self {
        Self(AtomicBool::new(open))
    }

    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub(crate) fn open(&self) {
        self.0.store(true, Ordering::Release);
    }

    /// `AppError::Network` until the gate is open: no client, no TLS, no crash.
    pub(crate) fn check(&self) -> Result<()> {
        if self.0.load(Ordering::Acquire) {
            Ok(())
        } else {
            Err(AppError::Network)
        }
    }
}

#[cfg(target_os = "android")]
pub(crate) static TLS: TlsGate = TlsGate::new(false);
#[cfg(not(target_os = "android"))]
pub(crate) static TLS: TlsGate = TlsGate::new(true);

/// `RustPlatform.nativeInit(context: Context)` in rust-adapter (a static method of an `object`). Hands the JVM, the
/// application context and its class loader to rustls-platform-verifier, then opens `TLS`. Idempotent: the verifier
/// keeps the first context it was given. A JNI failure is thrown to Kotlin as a `RuntimeException` and leaves the gate
/// closed.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_app_pubky_rustadapter_RustPlatform_nativeInit<'caller>(
    mut env: jni::EnvUnowned<'caller>,
    _class: jni::objects::JClass<'caller>,
    context: jni::objects::JObject<'caller>,
) {
    env.with_env(|env| -> jni::errors::Result<()> {
        rustls_platform_verifier::android::init_with_env(env, context)?;
        TLS.open();
        Ok(())
    })
    .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_closed_gate_refuses_with_a_network_error_until_opened() {
        let gate = TlsGate::new(false);
        assert_eq!(gate.check(), Err(AppError::Network));
        assert_eq!(gate.check(), Err(AppError::Network));
        gate.open();
        assert_eq!(gate.check(), Ok(()));
        gate.open();
        assert_eq!(gate.check(), Ok(()));
    }

    #[test]
    #[cfg(not(target_os = "android"))]
    fn the_gate_is_open_off_android() {
        assert_eq!(TLS.check(), Ok(()));
    }
}

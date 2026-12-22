//! The app's network discovery policy, and the one HTTP client built from it.
//!
//! Every place that builds or reads the app's shared client goes through `http_client()` here: the public reads, the
//! route report, restore, the legacy revocation and the grant flows. The client owns the PKARR cache and the connection
//! pool, so there is one per process, built lazily on first use, as before this module existed. What is new is that it
//! sits in a slot that `set_network_policy` can refill:
//!
//! - Before the first client exists, setting a policy only stores it, and the first client is built with it. This is
//!   how the app applies its saved policy at start, before it restores a session.
//! - Once a client exists, setting a different policy builds a new client at once and puts it in the slot. New calls
//!   get the new client. A call or a session that already holds the old one keeps it: `PubkyHttpClient` is a handle,
//!   and the old client lives as long as something holds it. So a session restored before the change goes on using
//!   the old client until it is dropped, and a sign-out still revoking in the background is unaffected.
//!
//! The crate never decides when to rebuild: the app calls `set_network_policy` when it wants the change to take effect.
//! The policy is app-wide, not per account, and not persisted here. docs/networking.md, "Discovery policy", has the
//! rules, the defaults and what the policy cannot promise.
//!
//! With no policy ever set, the client is exactly the SDK's default (`PubkyHttpClient::new()`): pkarr's default DHT
//! bootstrap nodes and its default relays. On Android one thing differs, whatever the policy: relay requests check the
//! relay's certificate against roots bundled in the library (`crate::relay_tls`).
//!
//! Everything about the policy lives in this one module, so that it can move if the app adopts pubky-core-ffi.

use crate::auth::{work, AppError, CancelToken, Result};
use crate::platform::{TlsGate, TLS};
use pubky::{PubkyHttpClient, PubkyHttpClientBuilder};
use std::sync::{Mutex, MutexGuard, PoisonError};

/// How the app's client looks up PKARR records (a homeserver's, a user's).
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum DiscoveryMode {
    /// The Mainline DHT and the relays together, the first answer winning: pkarr's default.
    Automatic,
    /// The DHT only, from pkarr's default bootstrap nodes. No relay is asked, so the relay list is not used.
    DhtOnly,
    /// The relays only. No DHT node is started, and no UDP socket is bound for it.
    RelaysOnly,
}

/// The app's discovery policy. One for the whole app, passed with `set_network_policy`.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NetworkPolicy {
    pub discovery: DiscoveryMode,
    /// Relays to ask instead of pkarr's default relays, each an `https://` URL with a host and no user name, password,
    /// query or fragment, written as one (no whitespace, backslash or control character). Empty means pkarr's default
    /// relays. `DhtOnly` asks no relay, but the list is still checked, so
    /// a settings screen can keep it while the DHT alone is chosen.
    pub relays: Vec<String>,
}

/// A checked policy, in the form the slot compares and builds from: relay URLs parsed, in their first order without
/// duplicates, and none kept for `DhtOnly`. Equal policies build the same client. The reverse does not hold: an empty
/// list and pkarr's default relays listed explicitly build the same client but are different policies, so setting one
/// after the other builds a new client.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct Policy {
    discovery: DiscoveryMode,
    /// Empty: the base builder's relays, which in the app are pkarr's defaults.
    relays: Vec<reqwest::Url>,
}

/// Fixed text, as every error in the crate: never the URL the user typed.
fn invalid_relay() -> AppError {
    AppError::Validation {
        message: "Relays must be https:// URLs".into(),
    }
}

/// The text itself, before the URL parser sees it: the parser repairs what a user should not have typed and is not
/// refused for (`https:relay.example`, `https:///relay.example`, backslashes for slashes) and drops tabs, newlines,
/// surrounding spaces and an empty user name or password (`https://@relay.example`, `https://:@relay.example`). So the
/// text must start with `https://` (the scheme in any case), the host must follow at once (not `/` or `\`, and no `@`
/// before the first `/`, `?` or `#`), and it may hold no backslash, whitespace or control character anywhere. An `@`
/// later, in the path, is allowed.
fn well_formed(input: &str) -> bool {
    let Some((scheme, rest)) = input.get(..8).zip(input.get(8..)) else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    scheme.eq_ignore_ascii_case("https://")
        && !rest.starts_with(['/', '\\'])
        && !authority.contains('@')
        && !input
            .chars()
            .any(|c| c == '\\' || c.is_whitespace() || c.is_control())
}

/// A relay URL the user supplied: `https://`, written as such (`well_formed`), with a host, no credentials, no query or
/// fragment (pkarr appends the key to the path and its own query). Anything else is `AppError::Validation`.
fn user_relay(input: &str) -> Result<reqwest::Url> {
    if !well_formed(input) {
        return Err(invalid_relay());
    }
    let url = reqwest::Url::parse(input).map_err(|_| invalid_relay())?;
    let acceptable = url.scheme() == "https"
        && url.host_str().is_some_and(|host| !host.is_empty())
        && url.username().is_empty()
        && url.password().is_none()
        && url.query().is_none()
        && url.fragment().is_none();
    if acceptable {
        Ok(url)
    } else {
        Err(invalid_relay())
    }
}

impl Policy {
    /// What the app gets when no policy was ever set: the SDK's defaults.
    pub(crate) const DEFAULT: Policy = Policy {
        discovery: DiscoveryMode::Automatic,
        relays: Vec::new(),
    };

    fn with(discovery: DiscoveryMode, relays: Vec<reqwest::Url>) -> Self {
        let mut unique: Vec<reqwest::Url> = Vec::with_capacity(relays.len());
        if discovery != DiscoveryMode::DhtOnly {
            for relay in relays {
                if !unique.contains(&relay) {
                    unique.push(relay);
                }
            }
        }
        Self {
            discovery,
            relays: unique,
        }
    }

    /// The exported policy, checked. `AppError::Validation` when any relay is not acceptable (`user_relay`).
    pub(crate) fn checked(policy: &NetworkPolicy) -> Result<Self> {
        let relays = policy
            .relays
            .iter()
            .map(|relay| user_relay(relay))
            .collect::<Result<Vec<_>>>()?;
        Ok(Self::with(policy.discovery, relays))
    }

    /// Tests only: relays taken as they are, so a loopback `http://` relay of the testnet can be named. Never reachable
    /// from the exported API, whose relays must be `https://`. Besides the unit tests, only Android's test library has it
    /// (`test_hooks_use_relay`).
    #[cfg(any(test, all(feature = "android-test-hooks", target_os = "android")))]
    pub(crate) fn unchecked(discovery: DiscoveryMode, relays: &[&str]) -> Self {
        Self::with(
            discovery,
            relays.iter().map(|relay| relay.parse().unwrap()).collect(),
        )
    }

    /// `base` with this policy's discovery applied: in the app the SDK's default builder, in the tests the testnet's.
    /// Only the sources change; bootstrap nodes, timeouts and everything else stay the base's.
    pub(crate) fn configure(
        &self,
        mut base: PubkyHttpClientBuilder,
    ) -> Result<PubkyHttpClientBuilder> {
        let relays: Vec<&str> = self.relays.iter().map(reqwest::Url::as_str).collect();
        let mut refused = false;
        base.pkarr(|pkarr| {
            match self.discovery {
                DiscoveryMode::Automatic => {}
                DiscoveryMode::DhtOnly => {
                    pkarr.no_relays();
                }
                DiscoveryMode::RelaysOnly => {
                    pkarr.no_dht();
                }
            }
            // Already parsed as `https://` (or, in tests, loopback `http://`), so pkarr cannot refuse them; if it did, no
            // client is built rather than one with the default relays.
            if !relays.is_empty() && pkarr.relays(&relays).is_err() {
                refused = true;
            }
            pkarr
        });
        if refused {
            Err(invalid_relay())
        } else {
            Ok(base)
        }
    }
}

/// A client built from `base` with `policy`. `AppError::Network` when the SDK cannot build it (pkarr's DHT socket, the
/// HTTP client). On Android its relay requests go through `crate::relay_tls::relay_client`.
pub(crate) fn build(base: PubkyHttpClientBuilder, policy: &Policy) -> Result<PubkyHttpClient> {
    #[cfg(any(test, target_os = "android"))]
    let base = {
        let (mut base, relay_client) = (base, crate::relay_tls::relay_client()?);
        base.pkarr(|pkarr| pkarr.reqwest_client(relay_client));
        base
    };
    policy
        .configure(base)?
        .build()
        .map_err(|_| AppError::Network)
}

struct SlotState<C> {
    policy: Policy,
    client: Option<C>,
}

/// The app's policy and the client built from it, replaced together under one lock. Generic over the client so its
/// rules can be tested without building one; the app's is a `ClientSlot<PubkyHttpClient>`.
///
/// Every build happens under the lock and before anything in the slot changes, and none can be interrupted: a build is
/// synchronous, with no await inside, so a caller whose task is cancelled either never started one or finished it. The
/// lock is never held across an await. A build and a wait for the lock both block their thread, so the app reaches the
/// slot through `acquire` and `replace`, which run them off the runtime.
pub(crate) struct ClientSlot<C> {
    state: Mutex<SlotState<C>>,
}

impl<C: Clone> ClientSlot<C> {
    pub(crate) const fn new() -> Self {
        Self {
            state: Mutex::new(SlotState {
                policy: Policy::DEFAULT,
                client: None,
            }),
        }
    }

    /// A build that panicked changed nothing (the slot is written only after a build succeeds), so the state behind a
    /// poisoned lock is still whole. The app's library aborts on a panic anyway.
    fn lock(&self) -> MutexGuard<'_, SlotState<C>> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The current client, built with the current policy on first use. Nothing is built until `gate` is open:
    /// `AppError::Network` instead, as before. A failed build leaves the slot empty, and the next call tries again.
    pub(crate) fn client(
        &self,
        gate: &TlsGate,
        build: impl FnOnce(&Policy) -> Result<C>,
    ) -> Result<C> {
        gate.check()?;
        let mut state = self.lock();
        if let Some(client) = &state.client {
            return Ok(client.clone());
        }
        let client = build(&state.policy)?;
        state.client = Some(client.clone());
        Ok(client)
    }

    /// Makes `policy` the slot's policy.
    ///
    /// - The same policy as the current one: nothing happens, and the client (with its caches) stays.
    /// - No client built yet: the policy is stored, nothing is built, and the first `client()` builds with it.
    /// - Otherwise a new client is built at once and replaces the old one. When it cannot be built, or `gate` is closed,
    ///   the error is returned and the previous policy and client stay.
    pub(crate) fn set(
        &self,
        gate: &TlsGate,
        policy: Policy,
        build: impl FnOnce(&Policy) -> Result<C>,
    ) -> Result<()> {
        let mut state = self.lock();
        if state.policy == policy {
            return Ok(());
        }
        if state.client.is_some() {
            gate.check()?;
            state.client = Some(build(&policy)?);
        }
        state.policy = policy;
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn policy(&self) -> Policy {
        self.lock().policy.clone()
    }

    #[cfg(test)]
    pub(crate) fn is_built(&self) -> bool {
        self.lock().client.is_some()
    }
}

/// Checks `policy`, then sets it on `slot`. An invalid policy is `AppError::Validation` and reaches nothing.
pub(crate) fn apply<C: Clone>(
    slot: &ClientSlot<C>,
    gate: &TlsGate,
    policy: &NetworkPolicy,
    build: impl FnOnce(&Policy) -> Result<C>,
) -> Result<()> {
    let policy = Policy::checked(policy)?;
    slot.set(gate, policy, build)
}

/// Runs `f`, which may block its thread, without holding up the rest of a multi-thread runtime: with
/// `tokio::task::block_in_place` the worker hands its other tasks to another thread first. Building a client can block
/// for a while (mainline's `Dht::new` waits for its actor thread, which resolves the default bootstrap host names with a
/// blocking lookup), and a caller waiting for the slot's lock blocks too. Without this, on the crate's two-worker
/// runtime one caller building and another waiting would stop every other task: live sessions, timers, cancellation.
/// Elsewhere (no runtime, or a current-thread one, where `block_in_place` panics) `f` simply runs.
///
/// Never call it from a `LocalSet` driven by a multi-thread runtime's `block_on`: that reports `MultiThread` too, but
/// Tokio does not allow `block_in_place` there, so it panics. The app's calls are safe because `work` spawns them on the
/// crate's own multi-thread runtime.
fn off_the_runtime<T>(f: impl FnOnce() -> T) -> T {
    use tokio::runtime::{Handle, RuntimeFlavor};
    match Handle::try_current().map(|handle| handle.runtime_flavor()) {
        Ok(RuntimeFlavor::MultiThread) => tokio::task::block_in_place(f),
        _ => f(),
    }
}

/// `slot.client`, the lock wait included, off the runtime (`off_the_runtime`).
pub(crate) fn acquire<C: Clone>(
    slot: &ClientSlot<C>,
    gate: &TlsGate,
    build: impl FnOnce(&Policy) -> Result<C>,
) -> Result<C> {
    off_the_runtime(|| slot.client(gate, build))
}

/// `apply`, the lock wait included, off the runtime (`off_the_runtime`).
pub(crate) fn replace<C: Clone>(
    slot: &ClientSlot<C>,
    gate: &TlsGate,
    policy: &NetworkPolicy,
    build: impl FnOnce(&Policy) -> Result<C>,
) -> Result<()> {
    off_the_runtime(|| apply(slot, gate, policy, build))
}

/// The app's one slot.
static CLIENT: ClientSlot<PubkyHttpClient> = ClientSlot::new();

fn app_client(policy: &Policy) -> Result<PubkyHttpClient> {
    build(PubkyHttpClient::builder(), policy)
}

/// The app's current client. None before the platform's TLS verifier can run (`crate::platform::TLS`, closed on Android
/// until the app initialises it): `AppError::Network` instead.
pub(crate) fn http_client() -> Result<PubkyHttpClient> {
    acquire(&CLIENT, &TLS, app_client)
}

/// Sets the app's discovery policy. Call it at start, before the first network call and before a session is restored,
/// with the saved policy: the first client is then built with it. Called again later with a different policy, it
/// builds a new client at once, and every call that starts afterwards uses it; sessions and calls that already hold the
/// old client keep it. The app decides when: from the sign-in and restore-failed screens at once, and for a change
/// made while signed in, at the next launch.
///
/// `AppError::Validation` for a relay that is not acceptable (see `NetworkPolicy::relays`). `AppError::Network` when the
/// new client cannot be built, or on Android before the TLS verifier is initialised while a client already exists. On
/// any error the previous policy and client stay. The same policy again changes nothing.
///
/// Not cancellable. Building a client can take a while: the DHT node resolves its bootstrap host names with a blocking
/// lookup, which the system bounds, not the crate. The build runs to its end once started; it runs off the runtime
/// (`off_the_runtime`), so the crate's other calls go on meanwhile, and calls that need a client wait for it.
#[uniffi::export(async_runtime = "tokio")]
pub async fn set_network_policy(policy: NetworkPolicy) -> Result<()> {
    work(CancelToken::new(), async move {
        replace(&CLIENT, &TLS, &policy, app_client)
    })
    .await
}

/// Android's test library only (`crate::test_hooks`): the app's client asks the testnet's relay at `url` and no DHT node.
/// The slot, the builder and the relay client are the app's own; what is skipped is the check that a relay is `https://`,
/// and only `http://127.0.0.1:<port>` may skip it.
#[cfg(all(feature = "android-test-hooks", target_os = "android"))]
pub(crate) fn test_hooks_use_relay(url: &str) -> Result<()> {
    let port = url.strip_prefix("http://127.0.0.1:").ok_or_else(invalid_relay)?;
    port.parse::<std::num::NonZeroU16>().map_err(|_| invalid_relay())?;
    CLIENT.set(&TLS, Policy::unchecked(DiscoveryMode::RelaysOnly, &[url]), app_client)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{
        atomic::{AtomicUsize, Ordering::SeqCst},
        Arc,
    };
    use std::time::Duration;

    fn policy(discovery: DiscoveryMode, relays: &[&str]) -> NetworkPolicy {
        NetworkPolicy {
            discovery,
            relays: relays.iter().map(ToString::to_string).collect(),
        }
    }

    fn is_validation<T: std::fmt::Debug>(result: Result<T>) {
        assert!(
            matches!(result, Err(AppError::Validation { .. })),
            "{result:?}"
        );
    }

    fn config(policy: &Policy) -> String {
        format!(
            "{:?}",
            policy.configure(PubkyHttpClient::builder()).unwrap()
        )
    }

    /// A client stand-in: which build made it, and with which policy.
    #[derive(Debug)]
    struct Built {
        id: usize,
        policy: Policy,
    }

    type Fake = Arc<Built>;

    /// Builds `Fake`s, counting them, or fails every build while `failing` is set.
    #[derive(Default)]
    struct Builds {
        count: AtomicUsize,
        failing: std::sync::atomic::AtomicBool,
    }

    impl Builds {
        fn build(&self, policy: &Policy) -> Result<Fake> {
            if self.failing.load(SeqCst) {
                return Err(AppError::Network);
            }
            let id = self.count.fetch_add(1, SeqCst) + 1;
            Ok(Arc::new(Built {
                id,
                policy: policy.clone(),
            }))
        }

        fn count(&self) -> usize {
            self.count.load(SeqCst)
        }
    }

    fn open() -> TlsGate {
        TlsGate::new(true)
    }

    #[test]
    fn only_https_relays_with_a_host_are_accepted() {
        for relay in [
            "https://relay.example.com",
            "https://relay.example.com/",
            "https://relay.example.com:8443/pkarr/",
            "https://192.0.2.1/",
            "HTTPS://Relay.Example.COM",
            "https://relay.example.com/path@name",
        ] {
            assert!(
                Policy::checked(&policy(DiscoveryMode::RelaysOnly, &[relay])).is_ok(),
                "{relay}"
            );
        }
        for relay in [
            "",
            " ",
            "relay.example.com",
            "http://relay.example.com/",
            "http://127.0.0.1:15411/",
            "ws://relay.example.com/",
            "file:///etc/hosts",
            "https://",
            "https://user@relay.example.com/",
            "https://user:secret@relay.example.com/",
            "https://relay.example.com/?policy=x",
            "https://relay.example.com/#x",
            "pk:relay",
            // Repaired or trimmed by the URL parser, refused before it.
            "https://@relay.example.com",
            "https://:@relay.example.com",
            "https:relay.example.com",
            "https:/relay.example.com",
            "https:///relay.example.com",
            "https:\\\\relay.example.com",
            "https:\\/relay.example.com",
            "https://\\relay.example.com",
            "https://relay.example.com\\pkarr",
            " https://relay.example.com",
            "https://relay.example.com ",
            "https://relay.example.com/\n",
            "https://relay.\texample.com",
            "https://relay.example.com/pk arr",
            "https://relay.example.com\u{a0}",
            "https://relay\u{0}.example.com",
            "https://relay.example.com/\u{7f}",
            "https:/",
            "https:",
            "https",
        ] {
            for discovery in [
                DiscoveryMode::Automatic,
                DiscoveryMode::DhtOnly,
                DiscoveryMode::RelaysOnly,
            ] {
                is_validation(Policy::checked(&policy(
                    discovery,
                    &["https://relay.example.com/", relay],
                )));
            }
        }
    }

    #[test]
    fn a_policy_is_compared_by_the_client_it_builds() {
        let checked =
            |discovery, relays: &[&str]| Policy::checked(&policy(discovery, relays)).unwrap();
        // Relays only with no list is the default relays, as automatic with no list is the default policy.
        assert_eq!(checked(DiscoveryMode::Automatic, &[]), Policy::DEFAULT);
        assert_eq!(
            checked(DiscoveryMode::RelaysOnly, &[]).relays,
            Vec::<reqwest::Url>::new()
        );
        // The DHT alone keeps no relay.
        assert_eq!(
            checked(DiscoveryMode::DhtOnly, &["https://relay.example.com"]),
            checked(DiscoveryMode::DhtOnly, &[])
        );
        // Spelling and duplicates do not make another policy; order does.
        assert_eq!(
            checked(
                DiscoveryMode::RelaysOnly,
                &[
                    "https://a.example",
                    "HTTPS://A.example/",
                    "https://b.example"
                ]
            ),
            checked(
                DiscoveryMode::RelaysOnly,
                &["https://a.example/", "https://b.example/"]
            )
        );
        assert_ne!(
            checked(
                DiscoveryMode::RelaysOnly,
                &["https://a.example", "https://b.example"]
            ),
            checked(
                DiscoveryMode::RelaysOnly,
                &["https://b.example", "https://a.example"]
            )
        );
        assert_ne!(
            checked(DiscoveryMode::Automatic, &[]),
            checked(DiscoveryMode::RelaysOnly, &[])
        );
    }

    /// With no policy ever set, the app's client is today's: built from the SDK's default builder with nothing changed
    /// (pkarr's default DHT bootstrap and default relays), only on first use, and once per process.
    #[test]
    fn with_no_policy_set_the_client_is_the_sdks_default_built_once_and_lazily() {
        // The app's slot starts with the default policy. No test sets a valid policy on it.
        assert_eq!(CLIENT.policy(), Policy::DEFAULT);
        // The default policy leaves the SDK's builder exactly as `PubkyHttpClient::new()` builds it.
        assert_eq!(
            config(&Policy::DEFAULT),
            format!("{:?}", PubkyHttpClient::builder())
        );
        let default = config(&Policy::DEFAULT);
        assert!(default.contains("bootstrap: None"), "{default}");
        for relay in pubky::pkarr::DEFAULT_RELAYS {
            assert!(default.contains(relay), "{default}");
        }

        // Lazily, and once: nothing is built until the first call, then every call gets that one client.
        let builds = Builds::default();
        let slot = ClientSlot::new();
        assert!(!slot.is_built());
        assert_eq!(builds.count(), 0);
        let first = slot.client(&open(), |p| builds.build(p)).unwrap();
        let second = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!(builds.count(), 1);
        assert!(Arc::ptr_eq(&first, &second));
        assert_eq!(first.policy, Policy::DEFAULT);
    }

    #[test]
    fn each_mode_changes_only_its_sources() {
        let dht_only = config(&Policy::unchecked(DiscoveryMode::DhtOnly, &[]));
        assert!(dht_only.contains(", relays: None,"), "{dht_only}");
        assert!(dht_only.contains(", dht: Some(DhtConfig {"), "{dht_only}");

        let relays_only = config(&Policy::unchecked(DiscoveryMode::RelaysOnly, &[]));
        assert!(relays_only.contains(", dht: None,"), "{relays_only}");
        for relay in pubky::pkarr::DEFAULT_RELAYS {
            assert!(relays_only.contains(relay), "{relays_only}");
        }

        let custom = config(&Policy::unchecked(
            DiscoveryMode::RelaysOnly,
            &["https://relay.example.com"],
        ));
        assert!(custom.contains(", dht: None,"), "{custom}");
        assert!(
            custom.contains(r#"relays: Some(["https://relay.example.com/"])"#),
            "{custom}"
        );

        let automatic = config(&Policy::unchecked(
            DiscoveryMode::Automatic,
            &["https://relay.example.com"],
        ));
        assert!(automatic.contains(", dht: Some(DhtConfig {"), "{automatic}");
        assert!(automatic.contains("bootstrap: None"), "{automatic}");
        assert!(
            automatic.contains(r#"relays: Some(["https://relay.example.com/"])"#),
            "{automatic}"
        );
    }

    #[test]
    fn a_policy_set_before_the_first_client_is_built_with_it() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        let dht = Policy::unchecked(DiscoveryMode::DhtOnly, &[]);
        slot.set(&open(), dht.clone(), |p| builds.build(p)).unwrap();
        assert_eq!(builds.count(), 0, "setting a policy builds nothing");
        assert!(!slot.is_built());
        // Also with the gate closed: nothing is built, so nothing waits for TLS.
        let relays = Policy::unchecked(DiscoveryMode::RelaysOnly, &[]);
        slot.set(&TlsGate::new(false), relays.clone(), |p| builds.build(p))
            .unwrap();
        assert_eq!(builds.count(), 0);
        assert_eq!(slot.policy(), relays);

        let client = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!(builds.count(), 1);
        assert_eq!(client.policy, relays);
    }

    #[test]
    fn setting_the_same_policy_again_keeps_the_client() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        slot.set(&open(), Policy::DEFAULT, |p| builds.build(p))
            .unwrap();
        let before = slot.client(&open(), |p| builds.build(p)).unwrap();
        slot.set(&open(), Policy::DEFAULT, |p| builds.build(p))
            .unwrap();
        let dht = Policy::unchecked(DiscoveryMode::DhtOnly, &[]);
        slot.set(&open(), dht.clone(), |p| builds.build(p)).unwrap();
        let replaced = slot.client(&open(), |p| builds.build(p)).unwrap();
        // The same again, through the exported checks, spelled differently: still the same policy.
        apply(
            &slot,
            &open(),
            &policy(DiscoveryMode::DhtOnly, &["https://ignored.example"]),
            |p| builds.build(p),
        )
        .unwrap();
        let after = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!(builds.count(), 2);
        assert!(!Arc::ptr_eq(&before, &replaced));
        assert!(Arc::ptr_eq(&replaced, &after));
    }

    #[test]
    fn an_invalid_policy_leaves_the_previous_policy_and_client() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        let relays = policy(DiscoveryMode::RelaysOnly, &["https://relay.example.com"]);
        apply(&slot, &open(), &relays, |p| builds.build(p)).unwrap();
        let before = slot.client(&open(), |p| builds.build(p)).unwrap();
        let previous = slot.policy();

        for invalid in [
            policy(DiscoveryMode::Automatic, &["http://relay.example.com"]),
            policy(DiscoveryMode::DhtOnly, &["not a url"]),
            policy(
                DiscoveryMode::RelaysOnly,
                &["https://relay.example.com", "https://"],
            ),
        ] {
            is_validation(apply(&slot, &open(), &invalid, |p| builds.build(p)));
        }
        assert_eq!(slot.policy(), previous);
        assert_eq!(builds.count(), 1);
        assert!(Arc::ptr_eq(
            &before,
            &slot.client(&open(), |p| builds.build(p)).unwrap()
        ));
    }

    /// The app's own build function, on a slot of its own, gives pkarr the Android relay client: the first client and the
    /// one that replaces it for a new policy each read a record from a loopback relay whose certificate only that client
    /// accepts. Relays only, so no DHT node is started.
    #[tokio::test]
    async fn every_client_asks_relays_through_the_relay_client() {
        use crate::relay_tls::fixture::{
            client_trusting, roots, serve_record, with_relay_client, ROOT,
        };
        let relay_client = client_trusting(roots(ROOT)).build().unwrap();
        let slot = ClientSlot::new();
        for replacing in [false, true] {
            assert_eq!(slot.is_built(), replacing);
            let (relay, key) = serve_record().await;
            let policy = Policy::unchecked(DiscoveryMode::RelaysOnly, &[&relay.url()]);
            let client = with_relay_client(Ok(relay_client.clone()), || {
                slot.set(&open(), policy, app_client)?;
                slot.client(&open(), app_client)
            })
            .unwrap();
            let found = client
                .pkarr()
                .resolve(&key, pubky::pkarr::ResolvePolicy::NetworkOnly)
                .await;
            assert!(found.is_ok(), "replacing: {replacing}: {found:?}");
            assert!(relay.answered.await.unwrap());
        }
    }

    #[test]
    fn a_relay_client_that_cannot_be_built_is_a_network_error() {
        let policy = Policy::unchecked(DiscoveryMode::RelaysOnly, &["https://127.0.0.1:1/"]);
        let built = crate::relay_tls::fixture::with_relay_client(Err(AppError::Network), || {
            app_client(&policy).map(|_| ())
        });
        assert_eq!(built, Err(AppError::Network));
    }

    /// The exported entry point refuses before it reaches the app's slot, so this test changes nothing in the process.
    #[tokio::test]
    async fn the_exported_entry_point_refuses_an_invalid_policy() {
        is_validation(
            set_network_policy(policy(
                DiscoveryMode::RelaysOnly,
                &["http://relay.example.com"],
            ))
            .await,
        );
        assert_eq!(CLIENT.policy(), Policy::DEFAULT);
    }

    #[test]
    fn a_failed_build_leaves_the_previous_policy_and_client() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        let before = slot.client(&open(), |p| builds.build(p)).unwrap();
        let dht = Policy::unchecked(DiscoveryMode::DhtOnly, &[]);

        builds.failing.store(true, SeqCst);
        assert_eq!(
            slot.set(&open(), dht.clone(), |p| builds.build(p)),
            Err(AppError::Network)
        );
        assert_eq!(slot.policy(), Policy::DEFAULT);
        assert!(Arc::ptr_eq(
            &before,
            &slot.client(&open(), |p| builds.build(p)).unwrap()
        ));

        // The same policy again, once the build works, replaces the client.
        builds.failing.store(false, SeqCst);
        slot.set(&open(), dht.clone(), |p| builds.build(p)).unwrap();
        let after = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!(after.policy, dht);
        assert_eq!(after.id, 2);
    }

    #[test]
    fn a_failed_first_build_is_tried_again() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        builds.failing.store(true, SeqCst);
        assert_eq!(
            slot.client(&open(), |p| builds.build(p)).map(|_| ()),
            Err(AppError::Network)
        );
        assert!(!slot.is_built());
        builds.failing.store(false, SeqCst);
        assert_eq!(slot.client(&open(), |p| builds.build(p)).unwrap().id, 1);
    }

    /// The TLS gate guards both paths that build: the first client and a replacement.
    #[test]
    fn nothing_is_built_while_the_tls_gate_is_closed() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        let closed = TlsGate::new(false);
        assert_eq!(
            slot.client(&closed, |p| builds.build(p)).map(|_| ()),
            Err(AppError::Network)
        );
        assert_eq!(builds.count(), 0);

        let before = slot.client(&open(), |p| builds.build(p)).unwrap();
        let dht = Policy::unchecked(DiscoveryMode::DhtOnly, &[]);
        assert_eq!(
            slot.set(&closed, dht, |p| builds.build(p)),
            Err(AppError::Network)
        );
        assert_eq!(builds.count(), 1);
        assert_eq!(slot.policy(), Policy::DEFAULT);
        assert!(Arc::ptr_eq(
            &before,
            &slot.client(&open(), |p| builds.build(p)).unwrap()
        ));
    }

    #[test]
    fn a_caller_holding_the_old_client_keeps_it() {
        let builds = Builds::default();
        let slot = ClientSlot::new();
        let held = slot.client(&open(), |p| builds.build(p)).unwrap();
        slot.set(
            &open(),
            Policy::unchecked(DiscoveryMode::RelaysOnly, &[]),
            |p| builds.build(p),
        )
        .unwrap();
        let new = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!((held.id, &held.policy), (1, &Policy::DEFAULT));
        assert_eq!(new.id, 2);
        // The slot dropped its reference; the holder's is the only one left, and it is still the old client.
        assert_eq!(Arc::strong_count(&held), 1);
    }

    /// Readers and writers at once: every reader gets a whole client, one that was built for a policy that was set,
    /// never a half-replaced slot; every build that succeeded was a change of policy; and the slot ends with the client
    /// of the last policy set.
    #[test]
    fn concurrent_callers_see_either_the_old_client_or_the_new_one() {
        let builds = Arc::new(Builds::default());
        let slot = Arc::new(ClientSlot::<Fake>::new());
        let policies = [
            Policy::DEFAULT,
            Policy::unchecked(DiscoveryMode::DhtOnly, &[]),
            Policy::unchecked(DiscoveryMode::RelaysOnly, &[]),
            Policy::unchecked(DiscoveryMode::RelaysOnly, &["https://relay.example.com"]),
        ];
        let start = Arc::new(std::sync::Barrier::new(8));
        let mut threads = vec![];
        for writer in 0..2 {
            let (builds, slot, start, policies) = (
                builds.clone(),
                slot.clone(),
                start.clone(),
                policies.clone(),
            );
            threads.push(std::thread::spawn(move || {
                start.wait();
                for round in 0..200 {
                    let policy = policies[(round + writer) % policies.len()].clone();
                    slot.set(&open(), policy, |p| builds.build(p)).unwrap();
                }
                Vec::new()
            }));
        }
        for _ in 0..6 {
            let (builds, slot, start) = (builds.clone(), slot.clone(), start.clone());
            threads.push(std::thread::spawn(move || {
                start.wait();
                (0..500)
                    .map(|_| slot.client(&open(), |p| builds.build(p)).unwrap())
                    .collect::<Vec<_>>()
            }));
        }
        let seen: Vec<Fake> = threads
            .into_iter()
            .flat_map(|thread| thread.join().unwrap())
            .collect();
        let built = builds.count();
        for client in &seen {
            assert!(client.id >= 1 && client.id <= built, "{client:?}");
            assert!(policies.contains(&client.policy), "{client:?}");
        }
        let last = slot.client(&open(), |p| builds.build(p)).unwrap();
        assert_eq!(last.policy, slot.policy());
        assert_eq!(builds.count(), built, "the last client was already built");
    }

    /// A build that blocks until the test lets it go, and says when it has started.
    struct Gate {
        started: std::sync::mpsc::Sender<()>,
        release: std::sync::mpsc::Receiver<()>,
    }

    fn held_build() -> (
        Gate,
        std::sync::mpsc::Receiver<()>,
        std::sync::mpsc::Sender<()>,
    ) {
        let (started, started_rx) = std::sync::mpsc::channel();
        let (release_tx, release) = std::sync::mpsc::channel();
        (Gate { started, release }, started_rx, release_tx)
    }

    impl Gate {
        fn build(self, builds: &Builds, policy: &Policy) -> Result<Fake> {
            self.started.send(()).unwrap();
            self.release.recv().unwrap();
            builds.build(policy)
        }
    }

    const WAIT: Duration = Duration::from_secs(10);

    /// On a runtime shaped like the crate's (two workers), one caller blocked in a build and another blocked on the
    /// slot's lock still leave the runtime free: a timer and a task unrelated to the slot finish while the build is held.
    /// Without `off_the_runtime` the two callers would hold both workers and nothing else would run until the build
    /// ended.
    #[test]
    fn a_slow_build_does_not_stall_the_runtime() {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap();
        let builds = Arc::new(Builds::default());
        let slot = Arc::new(ClientSlot::<Fake>::new());
        let (gate, started, release) = held_build();

        let (b, s) = (builds.clone(), slot.clone());
        let building = runtime.spawn(async move { acquire(&s, &open(), |p| gate.build(&b, p)) });
        started.recv_timeout(WAIT).expect("the build started");

        // The second caller is taken by the other worker (it was queued before the unrelated work) and waits for the lock.
        let (queued, waiting) = std::sync::mpsc::channel();
        let (b, s) = (builds.clone(), slot.clone());
        let waiter = runtime.spawn(async move {
            queued.send(()).unwrap();
            acquire(&s, &open(), |p| b.build(p))
        });
        waiting.recv_timeout(WAIT).expect("the second caller runs");

        let (done, finished) = std::sync::mpsc::channel();
        runtime.spawn(async move {
            tokio::time::sleep(Duration::from_millis(10)).await;
            tokio::task::yield_now().await;
            done.send(()).unwrap();
        });
        let progressed = finished.recv_timeout(Duration::from_secs(5));
        release.send(()).unwrap();

        let first = runtime.block_on(building).unwrap().unwrap();
        let second = runtime.block_on(waiter).unwrap().unwrap();
        assert!(
            progressed.is_ok(),
            "the runtime stalled while one caller built and another waited"
        );
        assert!(Arc::ptr_eq(&first, &second));
        assert_eq!(builds.count(), 1);
    }

    /// A caller cancelled while its build runs: the build runs to its end and the slot keeps that client, which the next
    /// caller reuses. The cancelled caller gets the client too or `Cancelled`, never a broken slot.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_caller_cancelled_during_its_build_leaves_the_built_client() {
        let builds = Arc::new(Builds::default());
        let slot = Arc::new(ClientSlot::<Fake>::new());
        let (gate, started, release) = held_build();
        let token = CancelToken::new();

        let (b, s, t) = (builds.clone(), slot.clone(), token.clone());
        let caller = tokio::spawn(work(t, async move {
            acquire(&s, &open(), |p| gate.build(&b, p))
        }));
        off_the_runtime(|| started.recv_timeout(WAIT)).expect("the build started");
        token.cancel();
        release.send(()).unwrap();

        let answer = caller.await.unwrap();
        assert_eq!(builds.count(), 1);
        let reused = acquire(&slot, &open(), |p| builds.build(p)).unwrap();
        assert_eq!(builds.count(), 1, "the finished build is reused");
        match answer {
            Ok(client) => assert!(Arc::ptr_eq(&client, &reused)),
            Err(error) => assert_eq!(error, AppError::Cancelled),
        }
    }

    /// A caller cancelled before its turn never builds; one that started a build finished it. However the cancellations
    /// fall, the slot is left with one whole client that the next caller gets.
    #[tokio::test(flavor = "multi_thread")]
    async fn a_cancelled_caller_leaves_the_slot_whole() {
        let builds = Arc::new(Builds::default());
        let slot = Arc::new(ClientSlot::<Fake>::new());

        let cancelled = CancelToken::new();
        cancelled.cancel();
        let (b, s) = (builds.clone(), slot.clone());
        assert_eq!(
            work(cancelled, async move { s.client(&open(), |p| b.build(p)) })
                .await
                .map(|_| ()),
            Err(AppError::Cancelled)
        );
        assert_eq!(builds.count(), 0);
        assert!(!slot.is_built());

        let mut calls = vec![];
        for n in 0..64 {
            let token = CancelToken::new();
            let (b, s, t) = (builds.clone(), slot.clone(), token.clone());
            calls.push(tokio::spawn(async move {
                work(t, async move {
                    if n % 2 == 0 {
                        s.set(
                            &open(),
                            Policy::unchecked(DiscoveryMode::RelaysOnly, &[]),
                            |p| b.build(p),
                        )?;
                    }
                    s.client(&open(), |p| b.build(p))
                })
                .await
            }));
            if n % 3 == 0 {
                token.cancel();
            }
        }
        for call in calls {
            match call.await.unwrap() {
                Ok(_) | Err(AppError::Cancelled) => {}
                other => panic!("{other:?}"),
            }
        }
        let after = slot
            .client(&open(), |p| builds.build(p))
            .expect("the slot still serves a client");
        assert_eq!(after.policy, slot.policy());
        assert!(builds.count() <= 2, "{}", builds.count());
    }
}

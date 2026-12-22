//! The discovery policy (`crate::network`) on the local testnet, under the same guards as the rest of `networking`: no
//! proxy variable, and every client checked to reach loopback only before it is built.
//!
//! The app's own slot builds from the SDK's default builder, which would reach the public DHT and relays, so these tests
//! use a slot of their own whose base is the testnet's builder. Everything else is the app's code: the policy's checks,
//! how it changes the builder, and the slot's rules. The testnet's relay is plain `http://` on loopback, which the
//! exported checks refuse, so a test that names it uses the test-only `Policy::unchecked`.

use super::*;
use crate::network::{ClientSlot, DiscoveryMode, NetworkPolicy, Policy};
use crate::platform::TLS;

/// What a slot in these tests builds: the testnet's builder with claim 2's relay timeout (a relay asked for a record it
/// has not seen asks the DHT first, which takes longer than the testnet's 100 ms), the policy applied, checked to reach
/// loopback only. Each build's configuration is kept in `configs`.
fn on_testnet(
    net: &EphemeralTestnet,
    policy: &Policy,
    configs: &StdMutex<Vec<String>>,
) -> Result<PubkyHttpClient> {
    let mut base = net.client_builder();
    base.pkarr(|pkarr| pkarr.relay_request_timeout(Duration::from_secs(5)));
    let builder = policy.configure(base)?;
    loopback_only(&builder);
    configs.lock().unwrap().push(format!("{builder:?}"));
    builder.build().map_err(|_| AppError::Network)
}

fn checked(discovery: DiscoveryMode) -> Policy {
    Policy::checked(&NetworkPolicy {
        discovery,
        relays: Vec::new(),
    })
    .unwrap()
}

/// The homeserver of `identity`, looked up on `client`.
async fn homeserver_of(client: &PubkyHttpClient, identity: &Keypair) -> Option<pubky::PublicKey> {
    Pubky::with_client(client.clone())
        .get_homeserver_of(&identity.public_key())
        .await
        .unwrap()
}

/// "DHT only" with a relay running: the client asks no relay, and still finds a record published over the DHT only, and
/// the homeserver's record behind it.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn dht_only_policy_resolves_a_fresh_record_with_no_relay() {
    proxies_off();
    let mut net = testnet().await;
    net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);
    let (identity, url) = published_over_dht(&net).await;

    let configs = StdMutex::new(Vec::new());
    let slot = ClientSlot::new();
    slot.set(&TLS, checked(DiscoveryMode::DhtOnly), |p| {
        on_testnet(&net, p, &configs)
    })
    .unwrap();
    let client = slot
        .client(&TLS, |p| on_testnet(&net, p, &configs))
        .unwrap();
    let config = configs.lock().unwrap().clone();
    assert_eq!(config.len(), 1, "one client, built on first use");
    assert!(config[0].contains(", relays: None,"), "{}", config[0]);
    assert!(config[0].contains("bootstrap: Some(["), "{}", config[0]);

    assert_eq!(
        homeserver_of(&client, &identity).await,
        Some(net.homeserver_app().public_key())
    );
    assert_eq!(
        public_get_with_client(url, client).await,
        Ok("found".to_string())
    );
}

/// "Relays only" with the testnet's relay as the list: no DHT node, and the record, published over the DHT only, is
/// found through the relay. The exported checks refuse that relay, which is plain `http://`.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn relays_only_policy_resolves_through_the_testnet_relay_without_the_dht() {
    proxies_off();
    let mut net = testnet().await;
    let relay = net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);
    let (identity, url) = published_over_dht(&net).await;

    assert!(matches!(
        Policy::checked(&NetworkPolicy {
            discovery: DiscoveryMode::RelaysOnly,
            relays: vec![relay.to_string()],
        }),
        Err(AppError::Validation { .. })
    ));

    let configs = StdMutex::new(Vec::new());
    let slot = ClientSlot::new();
    slot.set(
        &TLS,
        Policy::unchecked(DiscoveryMode::RelaysOnly, &[relay.as_str()]),
        |p| on_testnet(&net, p, &configs),
    )
    .unwrap();
    let client = slot
        .client(&TLS, |p| on_testnet(&net, p, &configs))
        .unwrap();
    let config = configs.lock().unwrap().clone();
    assert_eq!(config.len(), 1);
    assert!(config[0].contains(", dht: None,"), "{}", config[0]);
    assert!(
        config[0].contains(&format!("relays: Some([\"{}\"])", relay.as_str())),
        "{}",
        config[0]
    );

    assert_eq!(
        homeserver_of(&client, &identity).await,
        Some(net.homeserver_app().public_key())
    );
    assert_eq!(
        public_get_with_client(url, client).await,
        Ok("found".to_string())
    );
}

/// After a replacement, new calls get the new client, while a session restored on the old one keeps it: it writes,
/// reads and signs out (the grant is then revoked). The first replacement is relays only, with one relay that refuses
/// connections, so a call on the new client cannot find a record that the old client finds; the second, DHT only,
/// shows the next client in the slot working.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn after_a_replacement_new_calls_use_the_new_client_and_a_held_session_signs_out() {
    proxies_off();
    let mut net = testnet().await;
    net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);
    let configs = StdMutex::new(Vec::new());
    let slot = ClientSlot::new();

    // The default policy, on the testnet's sources, and a session restored on the slot's client, as `restore_session`
    // does with the app's.
    let identity = Keypair::random();
    net.sdk()
        .unwrap()
        .signer(identity.clone())
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let secret = v1_record(net.homeserver_app().public_key(), &identity, CAPS);
    let old = slot
        .client(&TLS, |p| on_testnet(&net, p, &configs))
        .unwrap();
    let session = restore_with_client(secret.clone(), old.clone(), CancelToken::new())
        .await
        .unwrap();
    session
        .clone()
        .put_text(
            "/pub/grant/before".into(),
            "before".into(),
            CancelToken::new(),
        )
        .await
        .unwrap();

    let dead_relay = format!("http://127.0.0.1:{}/", refused_port().await);
    slot.set(
        &TLS,
        Policy::unchecked(DiscoveryMode::RelaysOnly, &[dead_relay.as_str()]),
        |p| on_testnet(&net, p, &configs),
    )
    .unwrap();
    assert_eq!(configs.lock().unwrap().len(), 2, "replaced at once");
    assert!(configs.lock().unwrap()[1].contains(", dht: None,"));

    // A record no client has seen yet: the new client cannot find it, the old one can.
    let (_, url) = published_over_dht(&net).await;
    let new = slot
        .client(&TLS, |p| on_testnet(&net, p, &configs))
        .unwrap();
    assert_eq!(
        public_get_with_client(url.clone(), new).await,
        Err(AppError::RecordUnresolved)
    );
    assert_eq!(
        public_get_with_client(url.clone(), old.clone()).await,
        Ok("found".to_string())
    );

    // The session keeps the old client: it writes, reads, and signs out.
    session
        .clone()
        .put_text(
            "/pub/grant/after".into(),
            "after".into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    assert_eq!(
        session
            .clone()
            .get_text("/pub/grant/before".into(), CancelToken::new())
            .await,
        Ok(Some("before".to_string()))
    );
    session.clone().sign_out(CancelToken::new()).await.unwrap();
    assert_eq!(
        restore_with_client(secret, net.client().unwrap(), CancelToken::new())
            .await
            .map(|_| ()),
        Err(AppError::AuthRejected)
    );

    // Replaced again, with the DHT only: new calls use that client, and it finds the record.
    slot.set(&TLS, checked(DiscoveryMode::DhtOnly), |p| {
        on_testnet(&net, p, &configs)
    })
    .unwrap();
    let next = slot
        .client(&TLS, |p| on_testnet(&net, p, &configs))
        .unwrap();
    assert_eq!(configs.lock().unwrap().len(), 3);
    assert_eq!(
        public_get_with_client(url, next).await,
        Ok("found".to_string())
    );
}

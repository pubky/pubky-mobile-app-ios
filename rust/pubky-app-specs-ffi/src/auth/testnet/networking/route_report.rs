//! The route report and the discovery probes (`crate::route_report`) on the local testnet, under the same guards as the
//! rest of `networking`: no proxy variable, and every client and PKARR builder checked to reach loopback only.

use super::*;
use crate::route_report::{
    build_probe, parse_key, route_report_with_client, DiscoverySource, ProbeOutcome,
    ProbeResolution, RouteEndpoint, RouteKind, RouteReport,
};

/// The report for `key` (bare z-base32) on `client`, printed with its timings.
async fn report(key: &str, client: PubkyHttpClient) -> RouteReport {
    let report = route_report_with_client(parse_key(key).unwrap(), client)
        .await
        .unwrap();
    println!("ROUTE {report:?}");
    report
}

/// The direct endpoint first, then the domains, whatever order the record's priorities and pkarr's shuffle gave.
fn ordered(mut endpoints: Vec<RouteEndpoint>) -> Vec<RouteEndpoint> {
    endpoints.sort_by_key(|endpoint| matches!(endpoint, RouteEndpoint::Domain { .. }));
    endpoints
}

/// A homeserver started with no domain: its record has one direct endpoint, and the report's request goes to its key
/// over PubkyTLS and is answered there.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn route_report_on_a_homeserver_without_a_domain_is_direct() {
    proxies_off();
    let mut config = pubky_homeserver::ConfigToml::minimal_test_config();
    config.pkdns.icann_domain = None;
    let net = EphemeralTestnet::builder()
        .config(config)
        .keypair(Keypair::random())
        .build()
        .await
        .unwrap();
    testnet_is_local(&net);
    let homeserver = net.homeserver_app().public_key().z32();
    let port = endpoints(&net, &net.homeserver_app().public_key())
        .await
        .iter()
        .find_map(|endpoint| endpoint.port())
        .expect("the homeserver's direct endpoint");

    let report = report(&homeserver, net.client().unwrap()).await;
    assert_eq!(report.homeserver, homeserver);
    assert_eq!(
        report.endpoints,
        [RouteEndpoint::Direct {
            addresses: vec!["127.0.0.1".into()],
            port: Some(port),
        }]
    );
    assert_eq!(report.route, RouteKind::Direct);
    assert_eq!(report.url, Some(format!("https://{homeserver}/")));
    assert_eq!(report.status, Some(200));
    assert_eq!(report.failure, None);
}

/// The key a session is bound to is the one the report takes. The testnet homeserver's own record has both endpoints;
/// its direct one answers, so the SDK's probe keeps the request on the key and nothing goes to the domain.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn route_report_for_the_session_homeserver_stays_direct_when_it_answers() {
    proxies_off();
    let net = testnet().await;
    testnet_is_local(&net);
    let session = signed_in(&net).await;
    let homeserver = session.homeserver();
    assert_eq!(homeserver, net.homeserver_app().public_key().z32());

    let report = report(&homeserver, net.client().unwrap()).await;
    let endpoints = ordered(report.endpoints.clone());
    assert!(
        matches!(
            endpoints.as_slice(),
            [
                RouteEndpoint::Direct { port: Some(_), .. },
                RouteEndpoint::Domain { name, .. },
            ] if name == "localhost"
        ),
        "{endpoints:?}"
    );
    assert_eq!(report.route, RouteKind::Direct);
    assert_eq!(report.url, Some(format!("https://{homeserver}/")));
    assert_eq!(report.status, Some(200));
}

/// A record with both endpoints whose direct one refuses connections: the report's request goes to the domain, and the
/// report names it. At the domain it is the only request, a `GET /` with no `Authorization` or `Cookie` header: no
/// `/info` probe, and no credential although the client belongs to an app with a session on this homeserver.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn route_report_names_the_domain_after_a_fallback_and_sends_no_credential() {
    let setup = domain_fallback().await;
    let homeserver = setup.homeserver.public_key().z32();

    let report = report(&homeserver, client_trusting_test_ca(&setup.net)).await;
    let arrived = setup.domain.take();
    for request in &arrived {
        println!("ROUTE domain: {request}");
    }
    assert_eq!(
        arrived
            .iter()
            .map(|request| (
                request.method.as_str(),
                request.target.as_str(),
                request.pubky_host.as_deref(),
                request.credentials,
                request.body,
            ))
            .collect::<Vec<_>>(),
        [("GET", "/", Some(homeserver.as_str()), false, 0)]
    );
    assert_eq!(setup.domain.failed_handshakes(), 0);
    assert_eq!(
        ordered(report.endpoints.clone()),
        [
            RouteEndpoint::Direct {
                addresses: vec!["127.0.0.1".into()],
                port: Some(refused_port().await),
            },
            RouteEndpoint::Domain {
                name: "localhost".into(),
                port: Some(setup.domain.port),
            },
        ]
    );
    assert_eq!(
        report.route,
        RouteKind::Domain {
            name: "localhost".into()
        }
    );
    assert_eq!(
        report.url,
        Some(format!("https://localhost:{}/", setup.domain.port))
    );
    assert_eq!(report.status, Some(200));
}

/// A key with no record: the lookup finds no endpoint, the request gets no answer, and the report says unresolved.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn route_report_for_a_key_without_a_record_is_unresolved() {
    proxies_off();
    let net = testnet().await;
    testnet_is_local(&net);
    let missing = Keypair::random().public_key().z32();

    let report = report(&missing, net.client().unwrap()).await;
    assert_eq!(report.endpoints, []);
    assert_eq!(report.route, RouteKind::Unresolved);
    assert_eq!(report.status, None);
    assert!(report.failure.is_some(), "{report:?}");
}

/// The endpoints `record_with_both(_, 7000, 8443)` publishes.
fn both_published() -> [RouteEndpoint; 2] {
    [
        RouteEndpoint::Direct {
            addresses: vec!["127.0.0.1".into()],
            port: Some(7000),
        },
        RouteEndpoint::Domain {
            name: "localhost".into(),
            port: Some(8443),
        },
    ]
}

/// A DHT-only probe and a relay-only probe, each kept for several lookups as the app keeps them: each finds a record
/// published over the DHT a moment before, and each reports a key with no record as not found. The relay-only probe
/// finds the record through the relay, which looked it up on the DHT. A relay timeout of 5 s, pkarr's default, as the
/// app's probe has.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn discovery_probes_each_find_a_fresh_record_and_not_a_missing_one() {
    proxies_off();
    let mut net = testnet().await;
    let relay = net.testnet.create_pkarr_relay().await.unwrap();
    testnet_is_local(&net);

    let mut dht = net.pkarr_client_builder();
    dht.no_relays();
    loopback_only(&dht);
    let config = format!("{dht:?}");
    assert!(config.contains("relays: None"), "{config}");
    assert!(config.contains("bootstrap: Some(["), "{config}");
    let mut relays = net.pkarr_client_builder();
    relays
        .no_dht()
        .relays(&[relay.as_str()])
        .unwrap()
        .relay_request_timeout(Duration::from_secs(5));
    loopback_only(&relays);
    let config = format!("{relays:?}");
    assert!(config.contains("dht: None"), "{config}");
    assert!(
        config.contains(&format!("relays: Some([\"{}\"])", relay.as_str())),
        "{config}"
    );
    let probes = [
        build_probe(&crate::platform::TLS, DiscoverySource::Dht, &dht).unwrap(),
        build_probe(&crate::platform::TLS, DiscoverySource::Relays, &relays).unwrap(),
    ];

    // Published over the DHT only, after both probes exist: neither has seen it.
    let record = Keypair::random();
    dht.build()
        .unwrap()
        .publish(&record_with_both(&record, 7000, 8443))
        .await
        .unwrap();
    let found_key = record.public_key().z32();

    for probe in &probes {
        let source = probe.source();
        for _ in 0..2 {
            let found = probe.clone().resolve(found_key.clone()).await.unwrap();
            println!("PROBE {source:?} found={found:?}");
            assert_eq!(found.outcome, ProbeOutcome::Found, "{source:?}");
            assert_eq!(ordered(found.endpoints), both_published(), "{source:?}");

            let missing = probe
                .clone()
                .resolve(Keypair::random().public_key().z32())
                .await
                .unwrap();
            println!("PROBE {source:?} missing={missing:?}");
            assert_eq!(
                missing,
                ProbeResolution {
                    outcome: ProbeOutcome::NotFound,
                    endpoints: vec![],
                    elapsed_ms: missing.elapsed_ms,
                },
                "{source:?}"
            );
        }
    }
    assert!(matches!(
        probes[0].clone().resolve("garbage".into()).await,
        Err(AppError::Validation { .. })
    ));
}

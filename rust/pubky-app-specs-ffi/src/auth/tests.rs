use super::*;
use std::sync::atomic::{AtomicU64, Ordering::SeqCst};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

fn unauthorized<T>() -> std::result::Result<T, SendError> {
    Err(SendError::App(AppError::Unauthorized))
}

#[tokio::test]
async fn scripted_recovery() {
    for (sequence, refused, expected, sends, forces) in [
        (vec![true, false], false, Ok(()), 2, 0),
        (vec![true, true, false], false, Ok(()), 3, 1),
        (vec![true, true, true, false], false, Ok(()), 4, 1),
        (
            vec![true, true, true, true],
            false,
            Err(AppError::Unauthorized),
            4,
            1,
        ),
        (vec![true, true], true, Err(AppError::AuthRejected), 2, 0),
    ] {
        let metrics = Metrics::default();
        let mutex = Mutex::new(());
        let mut sequence = sequence.into_iter();
        let result = recover(
            &mutex,
            &metrics,
            || async { "redacted".to_string() },
            || async {
                if refused {
                    Err(AppError::AuthRejected)
                } else {
                    Ok(())
                }
            },
            || {
                std::future::ready(if sequence.next().unwrap() {
                    unauthorized()
                } else {
                    Ok(())
                })
            },
        )
        .await;
        assert_eq!(result, expected);
        assert_eq!(metrics.sends.load(SeqCst), sends);
        assert_eq!(metrics.forces.load(SeqCst), forces);
    }
}

#[tokio::test]
async fn changed_snapshot_keeps_force_budget() {
    let bearer = AtomicU64::new(0);
    let sends = AtomicU64::new(0);
    let metrics = Metrics::default();
    let result = recover(
        &Mutex::new(()),
        &metrics,
        || async { bearer.load(SeqCst).to_string() },
        || async { Ok(()) },
        || async {
            let n = sends.fetch_add(1, SeqCst);
            if n == 1 {
                bearer.fetch_add(1, SeqCst);
            }
            if n < 3 {
                unauthorized()
            } else {
                Ok(())
            }
        },
    )
    .await;
    assert_eq!(result, Ok(()));
    assert_eq!(metrics.skipped.load(SeqCst), 1);
    assert_eq!(metrics.forces.load(SeqCst), 1);
}

#[tokio::test(flavor = "multi_thread")]
async fn forces_are_serialized() {
    let mutex = Arc::new(Mutex::new(()));
    let active = Arc::new(AtomicU64::new(0));
    let mut tasks = vec![];
    for _ in 0..8 {
        let mutex = mutex.clone();
        let active = active.clone();
        tasks.push(tokio::spawn(async move {
            let metrics = Metrics::default();
            recover(
                &mutex,
                &metrics,
                || async { "redacted".to_string() },
                || async {
                    assert_eq!(active.fetch_add(1, SeqCst), 0);
                    tokio::time::sleep(Duration::from_millis(5)).await;
                    active.fetch_sub(1, SeqCst);
                    Ok(())
                },
                || async { unauthorized::<()>() },
            )
            .await
        }));
    }
    for task in tasks {
        assert_eq!(task.await.unwrap(), Err(AppError::Unauthorized));
    }
}

/// A connection lost mid-upload takes the 401's path inside the same budget, and ends as `Network` at the cap.
#[tokio::test]
async fn lost_connection_recovery_rules() {
    for (sequence, expected, sends, forces) in [
        (vec![1, 0], Ok(()), 2, 0),
        (vec![1, 2, 0], Ok(()), 3, 1),
        (vec![2, 1, 0], Ok(()), 3, 1),
        (vec![1, 1, 1, 1], Err(AppError::Network), 4, 1),
        (vec![1, 1, 1, 2], Err(AppError::Unauthorized), 4, 1),
        (vec![1, 3], Err(AppError::Network), 2, 0),
        (vec![1, 4], Err(AppError::RecordUnresolved), 2, 0),
        (vec![1, 5], Err(AppError::HomeserverUnreachable), 2, 0),
    ] {
        let metrics = Metrics::default();
        let mutex = Mutex::new(());
        let mut sequence = sequence.into_iter();
        let result = recover(
            &mutex,
            &metrics,
            || async { "x".to_string() },
            || async { Ok(()) },
            || {
                std::future::ready(match sequence.next().unwrap() {
                    0 => Ok(()),
                    1 => Err(SendError::ConnectionLost),
                    2 => unauthorized(),
                    3 => Err(SendError::App(AppError::Network)),
                    4 => Err(SendError::App(AppError::RecordUnresolved)),
                    _ => Err(SendError::App(AppError::HomeserverUnreachable)),
                })
            },
        )
        .await;
        assert_eq!(result, expected);
        assert_eq!(metrics.sends.load(SeqCst), sends);
        assert_eq!(metrics.forces.load(SeqCst), forces);
    }
}

/// A forced refresh that got no answer does not end the upload: it goes on inside the same four sends, and ends as
/// `Network`, not `Unauthorized`, while no refresh got through. A lost refresh is not a completed force. Any other
/// failure of the refresh ends the call at once.
#[tokio::test]
async fn lost_refresh_recovery_rules() {
    use AppError::*;
    // 401s before the upload is accepted, the refreshes' answers in order, result, sends, completed forces
    for (refused, refreshes, expected, sends, forces) in [
        // Lost once: the next send goes through, or is refused and the second refresh is not lost.
        (2, vec![Err(Network)], Ok(()), 3, 0),
        (3, vec![Err(Network), Ok(())], Ok(()), 4, 1),
        // A refresh got through and the homeserver still refuses.
        (4, vec![Err(Network), Ok(())], Err(Unauthorized), 4, 1),
        // Always lost.
        (4, vec![Err(Network), Err(Network)], Err(Network), 4, 0),
        // Refused, or failed with a status, after a lost one.
        (4, vec![Err(Network), Err(AuthRejected)], Err(AuthRejected), 3, 0),
        (4, vec![Err(Network), Err(RateLimited)], Err(RateLimited), 3, 0),
        // The first refresh's own failures.
        (4, vec![Err(AuthRejected)], Err(AuthRejected), 2, 0),
        (4, vec![Err(Forbidden)], Err(Forbidden), 2, 0),
        (4, vec![Err(RateLimited)], Err(RateLimited), 2, 0),
        (4, vec![Err(Server { status: 503 })], Err(Server { status: 503 }), 2, 0),
    ] {
        let label = format!("refused={refused} refreshes={refreshes:?}");
        let metrics = Metrics::default();
        let answers = std::sync::Mutex::new(refreshes.into_iter());
        let attempts = AtomicU64::new(0);
        let result = recover(
            &Mutex::new(()),
            &metrics,
            || async { "x".to_string() },
            || std::future::ready(answers.lock().unwrap().next().expect("one refresh too many")),
            || {
                std::future::ready(if attempts.fetch_add(1, SeqCst) < refused {
                    unauthorized()
                } else {
                    Ok(())
                })
            },
        )
        .await;
        assert_eq!(result, expected, "{label}");
        assert_eq!(metrics.sends.load(SeqCst), sends, "{label}");
        assert_eq!(metrics.forces.load(SeqCst), forces, "{label}");
        assert_eq!(answers.lock().unwrap().next(), None, "{label}");
    }
}

/// A refresh of ours was lost, then another call replaced the bearer: the grant is refreshed, so a later 401 is a 401.
/// Also when that happened during the fourth and last send, which no refresh of ours follows.
#[tokio::test]
async fn a_bearer_replaced_after_a_lost_refresh_counts_as_refreshed() {
    for (replaced_during, skipped) in [(3, 1), (4, 0)] {
        let metrics = Metrics::default();
        let bearer = AtomicU64::new(0);
        let sends = AtomicU64::new(0);
        let result = recover(
            &Mutex::new(()),
            &metrics,
            || async { bearer.load(SeqCst).to_string() },
            || async { Err(AppError::Network) },
            || async {
                if sends.fetch_add(1, SeqCst) + 1 == replaced_during {
                    bearer.fetch_add(1, SeqCst);
                }
                unauthorized::<()>()
            },
        )
        .await;
        assert_eq!(result, Err(AppError::Unauthorized), "send {replaced_during}");
        assert_eq!(metrics.sends.load(SeqCst), 4, "send {replaced_during}");
        assert_eq!(metrics.skipped.load(SeqCst), skipped, "send {replaced_during}");
        assert_eq!(metrics.forces.load(SeqCst), 0, "send {replaced_during}");
    }
}

fn server_error(code: u16) -> pubky::Error {
    pubky::Error::Request(pubky::errors::RequestError::Server {
        status: pubky::StatusCode::from_u16(code).unwrap(),
        message: "SECRET".into(),
        retry_after: Some(Duration::from_secs(7)),
    })
}

fn validation_error() -> pubky::Error {
    pubky::Error::Request(pubky::errors::RequestError::Validation {
        message: "SECRET".into(),
    })
}

/// A real transport error, from a connect to a port nobody listens on.
async fn transport_error() -> pubky::Error {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = listener.local_addr().unwrap();
    drop(listener);
    let error = reqwest::Client::new()
        .get(format!("http://{address}/SECRET"))
        .send()
        .await
        .unwrap_err();
    pubky::Error::Request(pubky::errors::RequestError::Transport(error))
}

/// One SDK failure of each kind, made afresh for each mapping (the SDK's errors are not `Clone`).
async fn sdk_error(kind: &str) -> pubky::Error {
    use pubky::errors::{AuthError, RedirectDenial, RequestError};
    match kind {
        "transport" => transport_error().await,
        "oversized" => pubky::Error::Request(RequestError::Oversized {
            limit: 16,
            label: "SECRET".into(),
        }),
        "decode" => pubky::Error::Request(RequestError::DecodeJson {
            message: "SECRET".into(),
        }),
        "pkarr" => pubky::Error::Pkarr(pubky::errors::PkarrError::InvalidRecord(
            "SECRET".into(),
        )),
        "build: request timeout too long" => pubky::Error::Build(
            PubkyHttpClient::builder()
                .request_timeout(
                    pubky::PubkyHttpClientBuilder::MAX_REQUEST_TIMEOUT + Duration::from_millis(1),
                )
                .build()
                .err()
                .filter(|error| matches!(error, pubky::BuildError::RequestTimeoutTooLong(_)))
                .expect("a timeout past the maximum fails the build"),
        ),
        "parse" => pubky::Error::Parse(reqwest::Url::parse("SECRET").unwrap_err()),
        "expired request" => pubky::Error::Authentication(AuthError::RequestExpired),
        "redirect declined" => pubky::Error::Authentication(AuthError::RedirectDeclined(
            RedirectDenial::AccessDenied,
        )),
        "auth validation" => pubky::Error::Authentication(AuthError::Validation("SECRET".into())),
        "request validation" => validation_error(),
        status => server_error(status.parse().unwrap()),
    }
}

/// Every failure the SDK can report for a stored credential or a storage call, mapped explicitly by both and with
/// nothing of the SDK's text: validation, oversized, decode, timeout and other transport failures, build failures, each
/// status, and the rest.
#[tokio::test]
async fn every_sdk_failure_maps_explicitly_and_redacted() {
    use AppError::*;
    let cases = [
        // kind, storage_error, restore_error
        ("transport", HomeserverUnreachable, HomeserverUnreachable),
        ("oversized", Network, Network),
        ("decode", Network, Network),
        ("pkarr", RecordUnresolved, RecordUnresolved),
        ("build: request timeout too long", Network, Network),
        ("parse", invalid(), invalid()),
        ("expired request", invalid(), invalid()),
        ("redirect declined", invalid(), invalid()),
        ("auth validation", invalid(), AuthRejected),
        ("request validation", invalid(), AuthRejected),
        ("401", Unauthorized, AuthRejected),
        ("403", Forbidden, Forbidden),
        ("404", NotFound, AuthRejected),
        ("410", Server { status: 410 }, Server { status: 410 }),
        ("429", RateLimited, RateLimited),
        ("500", Server { status: 500 }, Server { status: 500 }),
    ];
    for (name, storage, restore) in cases {
        for (operation, mapped, expected) in [
            ("storage", storage_error(sdk_error(name).await), storage),
            ("restore", restore_error(sdk_error(name).await), restore),
        ] {
            assert_eq!(mapped, expected, "{operation} {name}");
            assert!(!format!("{mapped:?}").contains("SECRET"), "{operation} {name}");
            assert!(!mapped.to_string().contains("SECRET"), "{operation} {name}");
        }
    }

    // A homeserver that takes the connection and never answers.
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let held = tokio::spawn(async move { listener.accept().await });
    let timeout = reqwest::Client::new()
        .get(format!("http://{address}/SECRET"))
        .timeout(Duration::from_millis(100))
        .send()
        .await
        .unwrap_err();
    assert!(timeout.is_timeout());
    let mapped = storage_error(pubky::Error::Request(
        pubky::errors::RequestError::Transport(timeout),
    ));
    assert_eq!(mapped, HomeserverUnreachable);
    held.abort();
}

/// A client whose lookups ask nobody: no relay, and a DHT node that knows only a closed port on loopback.
fn offline_client() -> PubkyHttpClient {
    PubkyHttpClient::builder()
        .pkarr(|pkarr| pkarr.no_relays().bootstrap(&["127.0.0.1:1"]))
        .build()
        .unwrap()
}

fn sdk_transport(error: reqwest::Error) -> pubky::Error {
    pubky::Error::Request(pubky::errors::RequestError::Transport(error))
}

/// The failed request's error, by what went wrong: a key host nobody resolves (the SDK's own client, with no DHT node and
/// no relay to ask), a certificate the client refuses, and a connection closed before the answer's body was complete.
#[tokio::test]
async fn transport_failures_are_told_apart_by_type() {
    let client = offline_client();
    let host = pubky::Keypair::random().public_key().z32();
    let unresolved = client
        .request_async(
            pubky::Method::GET,
            format!("https://{host}/info").parse().unwrap(),
        )
        .await
        .unwrap()
        .send()
        .await
        .unwrap_err();
    let mapped = storage_error(sdk_transport(unresolved));
    assert_eq!(mapped, AppError::RecordUnresolved);
    assert!(!format!("{mapped:?} {mapped}").contains(&host));

    use crate::relay_tls::fixture::{client_trusting, serve, VALID};
    let server = serve(VALID, vec![]).await;
    let refused = client_trusting(rustls::RootCertStore::empty())
        .build()
        .unwrap()
        .get(server.url())
        .send()
        .await
        .unwrap_err();
    assert_eq!(
        storage_error(sdk_transport(refused)),
        AppError::HomeserverUnreachable
    );

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        headers(&mut socket).await;
        socket
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nhalf")
            .await
            .unwrap();
    });
    let body = reqwest::Client::new()
        .get(format!("http://{address}/"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap_err();
    assert_eq!(storage_error(sdk_transport(body)), AppError::Network);
    server.await.unwrap();
}

/// A connection refused at `path` of a server nobody runs, and that server's address.
async fn refused_at(path: &str) -> (reqwest::Url, reqwest::Error) {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    drop(listener);
    let error = reqwest::Client::new()
        .get(format!("{base}{path}"))
        .send()
        .await
        .unwrap_err();
    (base.parse().unwrap(), error)
}

/// While a sign-in is approved, only the exchange's own failure is the homeserver's. The relay's stays `Network`, and so
/// does one that does not say where it was going.
#[tokio::test]
async fn an_approval_tells_the_relay_from_the_homeserver() {
    let elsewhere: reqwest::Url = "https://relay.test/inbox".parse().unwrap();
    let exchange = "/auth/grant/session";

    let (_, error) = refused_at(exchange).await;
    assert_eq!(
        approval_error(sdk_transport(error), &elsewhere),
        AppError::HomeserverUnreachable
    );
    let (relay, error) = refused_at("/inbox/channel").await;
    assert_eq!(
        approval_error(sdk_transport(error), &relay),
        AppError::Network
    );
    let (relay, error) = refused_at(exchange).await;
    assert_eq!(
        approval_error(sdk_transport(error), &relay),
        AppError::Network,
        "the relay's own server"
    );
    let (_, error) = refused_at("/inbox/channel").await;
    assert_eq!(
        approval_error(sdk_transport(error), &elsewhere),
        AppError::Network,
        "not the exchange"
    );
    let (_, error) = refused_at(exchange).await;
    assert_eq!(
        approval_error(sdk_transport(error.without_url()), &elsewhere),
        AppError::Network,
        "no address"
    );

    // The user has no homeserver record. The same SDK error is a malformed stored secret at a restore.
    assert_eq!(
        approval_error(validation_error(), &elsewhere),
        AppError::RecordUnresolved
    );
    assert_eq!(restore_error(validation_error()), AppError::AuthRejected);
    // An approval the SDK cannot accept, and a grant the homeserver refuses, are still rejections.
    for refused in ["auth validation", "401", "404"] {
        assert_eq!(
            approval_error(sdk_error(refused).await, &elsewhere),
            AppError::AuthRejected,
            "{refused}"
        );
    }
}

/// An ordinary relay path on a key's host, bare or `_pubky.`, is a relay like any other: such a flow starts, is saved and
/// is restored.
#[tokio::test(flavor = "multi_thread")]
async fn a_relay_addressed_by_a_key_starts_and_restores() {
    let key = pubky::Keypair::random().public_key().z32();
    for host in [key.clone(), format!("_pubky.{key}")] {
        let relay = format!("https://{host}/inbox");
        let flow = start_with_client(
            "/pub/:rw".into(),
            FlowKind::Signin,
            "pubky.app".into(),
            relay.clone(),
            XCallback {
                source: None,
                success: None,
                error: None,
                cancel: None,
            },
            offline_client(),
        )
        .await
        .unwrap();
        assert_eq!(flow.relay.as_str(), relay);
        let state = flow.clone().save().await.unwrap();
        flow.cancel().await.unwrap();

        let restored = restore_flow_with_client(state, offline_client())
            .await
            .unwrap();
        assert_eq!(restored.relay.as_str(), relay);
        restored.cancel().await.unwrap();
    }
}

/// A stored secret that is not one is `AuthRejected`, before any network I/O.
#[tokio::test(flavor = "multi_thread")]
async fn a_malformed_stored_secret_is_rejected() {
    for secret in ["", "garbage", "pubky-grant-credential-v1:a:b:c"] {
        let restored = restore_with_client(secret.into(), offline_client(), CancelToken::new())
            .await
            .map(|_| ());
        assert_eq!(restored, Err(AppError::AuthRejected), "{secret:?}");
    }
}

#[test]
fn error_mapping_is_operation_specific_and_redacted() {
    use pubky::errors::AuthError;
    for code in [401, 404] {
        assert_eq!(restore_error(server_error(code)), AppError::AuthRejected);
    }
    assert_eq!(
        restore_error(server_error(503)),
        AppError::Server { status: 503 }
    );
    assert_eq!(restore_error(server_error(403)), AppError::Forbidden);
    assert_eq!(restore_error(validation_error()), AppError::AuthRejected);
    assert_eq!(
        restore_error(pubky::Error::Authentication(AuthError::Validation(
            "SECRET".into()
        ))),
        AppError::AuthRejected
    );

    assert_eq!(storage_error(server_error(401)), AppError::Unauthorized);
    assert_eq!(storage_error(server_error(403)), AppError::Forbidden);
    assert_eq!(storage_error(server_error(404)), AppError::NotFound);
    assert_eq!(storage_error(server_error(429)), AppError::RateLimited);
    assert_eq!(
        storage_error(server_error(503)),
        AppError::Server { status: 503 }
    );
    assert!(matches!(
        storage_error(validation_error()),
        AppError::Validation { .. }
    ));

    for error in [
        restore_error(server_error(503)),
        storage_error(server_error(401)),
        storage_error(validation_error()),
    ] {
        assert!(!format!("{error:?}").contains("SECRET"));
        assert!(!error.to_string().contains("SECRET"));
    }
}

/// Only a refresh the homeserver refused (401, 404) ends the grant. No status, a success status (a malformed or truncated
/// answer can carry a 200) and an oversized answer are a refresh that did not get through: `Network`, and the session
/// survives.
#[tokio::test]
async fn refresh_mapping() {
    for status in [
        None,
        Some(200),
        Some(204),
        Some(401),
        Some(403),
        Some(404),
        Some(429),
        Some(503),
    ] {
        let error = || {
            pubky::Error::CredentialRefresh(pubky::CredentialRefreshError::Request {
                status: status.map(|s| pubky::StatusCode::from_u16(s).unwrap()),
            })
        };
        let expected = match status {
            None | Some(200) | Some(204) => AppError::Network,
            Some(403) => AppError::Forbidden,
            Some(429) => AppError::RateLimited,
            Some(503) => AppError::Server { status: 503 },
            _ => AppError::AuthRejected,
        };
        assert_eq!(storage_error(error()), expected, "{status:?}");
        assert_eq!(restore_error(error()), expected, "{status:?}");
    }
    let oversized =
        || pubky::Error::CredentialRefresh(pubky::CredentialRefreshError::Oversized { limit: 16 });
    assert_eq!(storage_error(oversized()), AppError::Network);
    assert_eq!(restore_error(oversized()), AppError::Network);

    // The session survives such a refresh: the upload ends in a retryable `Network`, and the next call goes through.
    let metrics = Metrics::default();
    let mutex = Mutex::new(());
    let result = recover(
        &mutex,
        &metrics,
        || async { "redacted".to_string() },
        || async { Err(storage_error(oversized())) },
        || std::future::ready(unauthorized::<()>()),
    )
    .await;
    assert_eq!(result, Err(AppError::Network));
    assert_eq!(metrics.forces.load(SeqCst), 0);
    assert_eq!(
        recover(
            &mutex,
            &metrics,
            || async { "redacted".to_string() },
            || async { Ok(()) },
            || std::future::ready(Ok(())),
        )
        .await,
        Ok(())
    );
}

/// A replayable call: the crate invokes the SDK at most twice on a 401, never forcing a refresh, and stops at once on any
/// other failure. These count invocations of a scripted attempt; what each one sends over HTTP is counted at a real
/// homeserver in `fixture::replayable_calls_counted_at_the_homeserver`.
#[tokio::test]
async fn replay_caps_persistent_401() {
    for (sequence, expected, invocations) in [
        (vec![0], Ok(()), 1),
        (vec![2, 0], Ok(()), 2),
        (vec![2, 2], Err(AppError::Unauthorized), 2),
        (vec![2, 2, 2, 2], Err(AppError::Unauthorized), 2),
        (vec![3], Err(AppError::AuthRejected), 1),
        (vec![2, 3], Err(AppError::AuthRejected), 2),
        (vec![4], Err(AppError::Network), 1),
        (vec![1], Err(AppError::Network), 1),
        (vec![5], Err(AppError::Cancelled), 1),
        (vec![6], Err(AppError::RecordUnresolved), 1),
        (vec![7], Err(AppError::HomeserverUnreachable), 1),
    ] {
        let metrics = Metrics::default();
        let calls = AtomicU64::new(0);
        let mut script = sequence.clone().into_iter();
        let result = replay(&metrics, || {
            calls.fetch_add(1, SeqCst);
            std::future::ready(match script.next().unwrap() {
                0 => Ok(()),
                1 => Err(SendError::ConnectionLost),
                2 => unauthorized(),
                3 => Err(SendError::App(AppError::AuthRejected)),
                4 => Err(SendError::App(AppError::Network)),
                5 => Err(SendError::App(AppError::Cancelled)),
                6 => Err(SendError::App(AppError::RecordUnresolved)),
                _ => Err(SendError::App(AppError::HomeserverUnreachable)),
            })
        })
        .await;
        assert_eq!(result, expected, "{sequence:?}");
        assert_eq!(calls.load(SeqCst), invocations, "{sequence:?}");
        assert_eq!(metrics.sends.load(SeqCst), invocations, "{sequence:?}");
        assert_eq!(metrics.forces.load(SeqCst), 0);
    }
}

/// Cancelling a replayable call stops it between and during invocations, without a further send.
#[tokio::test(flavor = "multi_thread")]
async fn replay_stops_on_cancel() {
    let token = CancelToken::new();
    let started = Arc::new(tokio::sync::Notify::new());
    let calls = Arc::new(AtomicU64::new(0));
    let worker = {
        let token = token.clone();
        let started = started.clone();
        let calls = calls.clone();
        tokio::spawn(work(token, async move {
            let metrics = Metrics::default();
            replay(&metrics, || {
                let started = started.clone();
                let calls = calls.clone();
                async move {
                    calls.fetch_add(1, SeqCst);
                    started.notify_one();
                    tokio::time::sleep(Duration::from_secs(30)).await;
                    unauthorized::<()>()
                }
            })
            .await
        }))
    };
    started.notified().await;
    token.cancel();
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), worker)
            .await
            .unwrap()
            .unwrap(),
        Err(AppError::Cancelled)
    );
    tokio::time::sleep(Duration::from_millis(50)).await;
    assert_eq!(calls.load(SeqCst), 1);
}

/// The confirmation compares the answered URL with the one the write was sent to, and resolves once more on a mismatch,
/// so a transport that changed in between (PKARR, a direct endpoint back after an ICANN fallback) is not a redirect.
#[tokio::test]
async fn write_confirmation_tolerates_a_changed_destination_once() {
    let owner = pubky::Keypair::random().public_key();
    let issuer = pubky::Keypair::random().public_key();
    let direct = issuer_transport_url(&owner, &issuer, "/pub/pubky.app/posts/1").unwrap();
    let mut icann = direct.clone();
    icann.set_host(Some("homeserver.example")).unwrap();
    let mut elsewhere = direct.clone();
    elsewhere.set_path("/elsewhere");
    let unreachable = || async { panic!("a match needs no second resolution") };

    // Answered where it was sent, on either route.
    assert_eq!(confirm_write_url(&direct, &direct, unreachable()).await, Ok(()));
    assert_eq!(confirm_write_url(&icann, &icann, unreachable()).await, Ok(()));
    // Sent on one route, answered on the other, which is where it resolves now.
    assert_eq!(
        confirm_write_url(&direct, &icann, async { Ok(icann.clone()) }).await,
        Ok(())
    );
    assert_eq!(
        confirm_write_url(&icann, &direct, async { Ok(direct.clone()) }).await,
        Ok(())
    );
    // Answered somewhere neither resolution names: a followed redirect.
    assert_eq!(
        confirm_write_url(&direct, &elsewhere, async { Ok(direct.clone()) }).await,
        Err(SendError::App(AppError::Server { status: 300 }))
    );
    assert_eq!(
        confirm_write_url(&direct, &elsewhere, async { Ok(icann.clone()) }).await,
        Err(SendError::App(AppError::Server { status: 300 }))
    );
    // A second resolution that fails is that failure, not a success.
    assert_eq!(
        confirm_write_url(&direct, &icann, async { Err(AppError::Network) }).await,
        Err(SendError::App(AppError::Network))
    );
}

/// The transport URL of an owned write: the SDK's own for the owner's resource, with only the host changed to the issuer.
/// The owner appears once, in the path; names are encoded once; nothing of the owner's PKARR record is involved.
#[test]
fn issuer_transport_url_changes_only_the_host() {
    let owner = pubky::Keypair::random().public_key();
    let issuer = pubky::Keypair::random().public_key();
    for (path, encoded) in [
        ("/pub/pubky.app/posts/1", "/pub/pubky.app/posts/1"),
        ("/priv/social/v1/_migrated.json", "/priv/social/v1/_migrated.json"),
        ("/pub/social/v1/files/My File.png", "/pub/social/v1/files/My%20File.png"),
        ("/pub/a/ü%2F", "/pub/a/%C3%BC%252F"),
        ("/pub/dir/", "/pub/dir/"),
    ] {
        let url = issuer_transport_url(&owner, &issuer, path).unwrap();
        let sdk = pubky::PubkyResource::new(owner.clone(), path)
            .unwrap()
            .to_transport_url()
            .unwrap();
        assert_eq!(url.host_str(), Some(issuer.z32().as_str()), "{path}");
        assert_eq!(url.path(), sdk.path(), "{path}");
        assert_eq!(url.scheme(), sdk.scheme(), "{path}");
        assert_eq!(url.path(), format!("/storage/{}{encoded}", owner.z32()), "{path}");
        assert_eq!(url.as_str().matches(&owner.z32()).count(), 1, "{path}");
    }
    for bad in ["/pub/../x", "/pub//x", ""] {
        assert!(issuer_transport_url(&owner, &issuer, bad).is_err(), "{bad:?}");
    }
}

/// SDK 0.20 holds a path's plain name (`ResourcePath::as_str`) and encodes it once, at the transport. An owned path keeps
/// that plain name, from an absolute path or a `pubky://` address of the owner, and refuses any other owner.
#[test]
fn owned_paths_keep_plain_names() {
    let owner = pubky::Keypair::random().public_key();
    let other = pubky::Keypair::random().public_key();
    for plain in [
        "/pub/social/v1/files/My File.png",
        "/priv/app.pubky/v1/last_read.json",
        "/pub/a/ü",
        "/pub/a/100%25",
    ] {
        assert_eq!(owned_path(&owner, plain).unwrap(), plain);
        assert_eq!(
            owned_path(&owner, &format!("pubky://{}{plain}", owner.z32())).unwrap(),
            plain
        );
        assert_eq!(
            owned_path(&owner, &format!("pubky{}{plain}", owner.z32())).unwrap(),
            plain
        );
        assert!(matches!(
            owned_path(&other, &format!("pubky://{}{plain}", owner.z32())),
            Err(AppError::Validation { .. })
        ));
    }
}

#[test]
fn only_our_own_paths_are_accepted() {
    let owner = pubky::Keypair::random().public_key();
    let other = pubky::Keypair::random().public_key();
    assert_eq!(
        owned_path(&owner, "/pub/pubky.app/posts/1").unwrap(),
        "/pub/pubky.app/posts/1"
    );
    assert_eq!(
        owned_path(
            &owner,
            &format!("pubky://{}/pub/pubky.app/posts/1", owner.z32())
        )
        .unwrap(),
        "/pub/pubky.app/posts/1"
    );
    assert_eq!(
        owned_path(
            &owner,
            &format!("pubky://{}/pub/pubky.app/posts/1", other.z32())
        ),
        Err(AppError::Validation {
            message: "The address belongs to a different pubky".into()
        })
    );
    for bad in [
        "pub/pubky.app/posts/1",
        "https://example.com/x",
        "/pub/../secret",
    ] {
        assert!(
            matches!(owned_path(&owner, bad), Err(AppError::Validation { .. })),
            "{bad}"
        );
    }
}

#[test]
fn secrets_are_redacted_in_debug() {
    let kind = FlowKind::Signup {
        homeserver: "server".into(),
        invite: Some("SECRET-INVITE".into()),
    };
    let text = format!("{kind:?}");
    assert!(text.contains("server"));
    assert!(!text.contains("SECRET-INVITE"));
    assert!(!format!("{:?}", FlowKind::Signin).contains("SECRET"));
}

#[tokio::test(flavor = "multi_thread")]
async fn flow_and_session_debug_print_no_material() {
    let flow = start_with_client(
        "/pub/:rw".into(),
        FlowKind::Signin,
        "pubky.app".into(),
        "http://127.0.0.1:1/inbox".into(),
        XCallback {
            source: None,
            success: None,
            error: None,
            cancel: None,
        },
        PubkyHttpClient::new().unwrap(),
    )
    .await
    .unwrap();
    let text = format!("{flow:?}");
    assert!(!text.contains("pubkyauth"));
    assert!(text.contains("redacted"));
    flow.cancel().await.unwrap();
}

async fn headers(socket: &mut tokio::net::TcpStream) -> Vec<u8> {
    let mut buffer = Vec::new();
    loop {
        let mut byte = [0];
        socket.read_exact(&mut byte).await.unwrap();
        buffer.push(byte[0]);
        if buffer.ends_with(b"\r\n\r\n") {
            return buffer;
        }
    }
}

async fn read_chunked(socket: &mut tokio::net::TcpStream) -> u64 {
    let mut total = 0;
    loop {
        let mut line = vec![];
        loop {
            let byte = socket.read_u8().await.unwrap();
            line.push(byte);
            if line.ends_with(b"\r\n") {
                break;
            }
        }
        let size = usize::from_str_radix(std::str::from_utf8(&line[..line.len() - 2]).unwrap(), 16)
            .unwrap();
        if size == 0 {
            let _ = socket.read_u16().await;
            break;
        }
        let mut buffer = [0; 8192];
        let mut left = size;
        while left > 0 {
            let length = left.min(buffer.len());
            socket.read_exact(&mut buffer[..length]).await.unwrap();
            left -= length;
        }
        socket.read_u16().await.unwrap();
        total += size as u64;
    }
    total
}

async fn local_file(size: u64, name: &str) -> String {
    let path = std::env::temp_dir().join(format!("grant-auth-{name}-{}", std::process::id()));
    let file = tokio::fs::File::create(&path).await.unwrap();
    file.set_len(size).await.unwrap();
    path.to_str().unwrap().into()
}

fn limits(all: Duration) -> UploadLimits {
    UploadLimits {
        before_body: all,
        idle_body: all,
        response: all,
    }
}

/// The real upload path, with a plain client standing in for the SDK's `put`: same body, watchdog and classification.
async fn upload_to(
    url: &str,
    file: &str,
    limits: UploadLimits,
) -> std::result::Result<(), SendError> {
    let url = reqwest::Url::parse(url).unwrap();
    send_file(file, limits, |body| async move {
        let response = reqwest::Client::new()
            .put(url.clone())
            .bearer_auth("not-a-real-bearer")
            .body(body)
            .send()
            .await
            .map_err(|error| {
                if connection_lost(&error) {
                    SendError::ConnectionLost
                } else {
                    SendError::App(AppError::Network)
                }
            })?;
        if !response.status().is_success() {
            return Err(status_error(response.status().as_u16(), false).into());
        }
        check_final_url(&url, response.url())
    })
    .await
}

fn app_result(result: std::result::Result<(), SendError>) -> Result<()> {
    result.map_err(|error| match error {
        SendError::App(error) => error,
        SendError::ConnectionLost => AppError::Network,
    })
}

fn rss(field: &str) -> u64 {
    std::fs::read_to_string("/proc/self/status")
        .unwrap()
        .lines()
        .find(|line| line.starts_with(field))
        .unwrap()
        .split_whitespace()
        .nth(1)
        .unwrap()
        .parse()
        .unwrap()
}

/// Run alone in a fresh process for a meaningful peak: `--lib auth::tests::memory_sink_100mib -- --exact`.
#[tokio::test(flavor = "multi_thread")]
async fn memory_sink_100mib() {
    let file = local_file(100 * 1024 * 1024, "memory").await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/upload", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        headers(&mut socket).await;
        let bytes = read_chunked(&mut socket).await;
        socket
            .write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        bytes
    });
    let baseline = rss("VmRSS:");
    upload_to(&url, &file, limits(Duration::from_secs(3)))
        .await
        .unwrap();
    assert_eq!(server.await.unwrap(), 100 * 1024 * 1024);
    println!(
        "MEMORY baseline_kib={baseline} peak_kib={} growth_kib={}",
        rss("VmHWM:"),
        rss("VmHWM:").saturating_sub(baseline)
    );
    tokio::fs::remove_file(file).await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
async fn stalls_and_cancellation() {
    for mode in [0, 1, 2] {
        let file = local_file(if mode == 1 { 1024 } else { 100 * 1024 * 1024 }, "stall").await;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/upload", listener.local_addr().unwrap());
        let ready = Arc::new(tokio::sync::Notify::new());
        let notify = ready.clone();
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            headers(&mut socket).await;
            if mode == 1 {
                read_chunked(&mut socket).await;
            } else {
                let mut buffer = [0; 8192];
                socket.read_exact(&mut buffer).await.unwrap();
            }
            notify.notify_one();
            tokio::time::sleep(Duration::from_secs(2)).await;
            let mut bytes = 0;
            let mut buffer = [0; 8192];
            loop {
                match tokio::time::timeout(Duration::from_secs(1), socket.read(&mut buffer)).await {
                    Ok(Ok(0)) | Ok(Err(_)) => break,
                    Ok(Ok(n)) => bytes += n,
                    _ => panic!("the upload's connection stayed open"),
                }
            }
            bytes
        });
        let token = CancelToken::new();
        let worker = {
            let token = token.clone();
            let file = file.clone();
            tokio::spawn(async move {
                work(token, async move {
                    app_result(upload_to(&url, &file, limits(Duration::from_millis(300))).await)
                })
                .await
            })
        };
        ready.notified().await;
        let start = std::time::Instant::now();
        if mode == 2 {
            token.cancel();
        }
        assert_eq!(
            worker.await.unwrap(),
            Err(if mode == 2 {
                AppError::Cancelled
            } else {
                AppError::Network
            })
        );
        let elapsed = start.elapsed();
        assert!(elapsed < Duration::from_secs(1));
        println!(
            "TRANSPORT mode={mode} elapsed_ms={} queued_body_bytes={}",
            elapsed.as_millis(),
            server.await.unwrap()
        );
        tokio::fs::remove_file(file).await.unwrap();
    }
}

/// A slow lookup and connect are not a stall: the body's idle timer starts when the body is first polled.
#[tokio::test(flavor = "multi_thread")]
async fn time_before_the_first_body_poll_has_its_own_limit() {
    let file = local_file(1024, "before-body").await;
    let slow_start = UploadLimits {
        before_body: Duration::from_secs(5),
        idle_body: Duration::from_millis(100),
        response: Duration::from_secs(5),
    };
    let sent = send_file(&file, slow_start, |body| async move {
        tokio::time::sleep(Duration::from_millis(400)).await;
        drop(body);
        Ok(())
    })
    .await;
    assert_eq!(sent, Ok(()));

    let never_polled = UploadLimits {
        before_body: Duration::from_millis(100),
        idle_body: Duration::from_secs(5),
        response: Duration::from_secs(5),
    };
    let start = std::time::Instant::now();
    let sent = send_file(&file, never_polled, |body| async move {
        tokio::time::sleep(Duration::from_secs(10)).await;
        drop(body);
        Ok(())
    })
    .await;
    assert_eq!(sent, Err(SendError::App(AppError::Network)));
    assert!(start.elapsed() < Duration::from_secs(2));
    tokio::fs::remove_file(file).await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
async fn redirects_are_errors() {
    for code in [303, 307] {
        let file = local_file(8, "redirect").await;
        let target = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let destination = format!("http://{}/target", target.local_addr().unwrap());
        let mut target = tokio::spawn(async move {
            let (mut socket, _) = target.accept().await.unwrap();
            let received = headers(&mut socket).await;
            assert!(!String::from_utf8_lossy(&received)
                .to_lowercase()
                .contains("authorization:"));
            socket
                .write_all(
                    b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
        });
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/upload", listener.local_addr().unwrap());
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            headers(&mut socket).await;
            socket.write_all(format!("HTTP/1.1 {code} Redirect\r\nLocation: {destination}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await.unwrap();
        });
        assert!(upload_to(&url, &file, limits(Duration::from_secs(2)))
            .await
            .is_err());
        server.await.unwrap();
        match tokio::time::timeout(Duration::from_millis(100), &mut target).await {
            Ok(result) => result.unwrap(),
            Err(_) => {
                target.abort();
                let _ = target.await;
            }
        }
        tokio::fs::remove_file(file).await.unwrap();
    }
}

/// One send of `put_text` or `delete`. An `AppSession` needs a real homeserver and that never redirects a write, so the
/// SDK's `put` and `delete` are stood in for by what they send: a request from the SDK's own client, with its redirect
/// policy. Their status check has nothing to add, a redirect ends in a success here.
/// So these tests prove `send_write`, not that `put_text` and `delete` call it; the testnet tests run those two for real.
async fn write_to(
    client: &PubkyHttpClient,
    method: pubky::Method,
    url: reqwest::Url,
    body: Option<&'static str>,
) -> std::result::Result<(), SendError> {
    send_write(client, method.clone(), url.clone(), async {
        let mut request = client.request_async(method, url).await?;
        if let Some(body) = body {
            request = request.body(body);
        }
        Ok(request.send().await?)
    })
    .await
}

/// The next request on `listener` to start with `line`, read to its end: closing with unread data can reset the
/// connection before the answer is seen. Anything else is skipped, because tools on a developer's machine probe new
/// ports with a `GET /`.
async fn expect_request(listener: &tokio::net::TcpListener, line: &str) -> tokio::net::TcpStream {
    loop {
        let (mut socket, _) = listener.accept().await.unwrap();
        let head = String::from_utf8(headers(&mut socket).await).unwrap();
        if !head.starts_with(line) {
            continue;
        }
        let length = head
            .lines()
            .find_map(|line| {
                line.to_lowercase()
                    .strip_prefix("content-length: ")?
                    .parse()
                    .ok()
            })
            .unwrap_or(0);
        socket.read_exact(&mut vec![0; length]).await.unwrap();
        return socket;
    }
}

/// A write answered by a 303 and the GET it turns into answered by a 200: an error on the first send, without a refresh.
async fn assert_303_is_an_error(method: pubky::Method, body: Option<&'static str>) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let url = reqwest::Url::parse(&format!("http://{address}/pub/pubky.app/posts/1")).unwrap();
    let write = format!("{method} /pub/pubky.app/posts/1 ");
    let server = tokio::spawn(async move {
        let mut socket = expect_request(&listener, &write).await;
        socket.write_all(format!("HTTP/1.1 303 See Other\r\nLocation: http://{address}/elsewhere\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await.unwrap();
        let mut socket = expect_request(&listener, "GET /elsewhere ").await;
        socket
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
    });
    let client = PubkyHttpClient::new().unwrap();
    let metrics = Metrics::default();
    let result = tokio::time::timeout(Duration::from_secs(10), async {
        let result = replay(&metrics, || write_to(&client, method.clone(), url.clone(), body)).await;
        server.await.unwrap();
        result
    })
    .await
    .unwrap();
    assert_eq!(result, Err(AppError::Server { status: 300 }));
    assert_eq!(metrics.sends.load(SeqCst), 1);
    assert_eq!(metrics.forces.load(SeqCst), 0);
}

#[tokio::test(flavor = "multi_thread")]
async fn redirected_text_put_is_an_error() {
    assert_303_is_an_error(pubky::Method::PUT, Some("{\"content\":\"hello\"}")).await;
}

#[tokio::test(flavor = "multi_thread")]
async fn redirected_delete_is_an_error() {
    assert_303_is_an_error(pubky::Method::DELETE, None).await;
}

/// The check compares a URL with itself when nothing redirected: a stored write stays a success.
#[tokio::test(flavor = "multi_thread")]
async fn write_answered_at_its_own_url_succeeds() {
    for (method, body) in [
        (pubky::Method::PUT, Some("{}")),
        (pubky::Method::DELETE, None),
    ] {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/pub/x", listener.local_addr().unwrap());
        let write = format!("{method} /pub/x ");
        let server = tokio::spawn(async move {
            let mut socket = expect_request(&listener, &write).await;
            socket
                .write_all(
                    b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
        });
        let client = PubkyHttpClient::new().unwrap();
        let url = reqwest::Url::parse(&url).unwrap();
        assert_eq!(write_to(&client, method, url, body).await, Ok(()));
        server.await.unwrap();
    }
}

#[tokio::test(flavor = "multi_thread")]
async fn partial_401_reopens_file() {
    let size = 8 * 1024 * 1024;
    let file = local_file(size, "partial").await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/upload", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        headers(&mut socket).await;
        let mut consumed = 0;
        let mut buffer = [0; 8192];
        while consumed < 1024 * 1024 {
            consumed += socket.read(&mut buffer).await.unwrap();
        }
        socket
            .write_all(
                b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            )
            .await
            .unwrap();
        let drain = tokio::spawn(async move {
            let mut buffer = [0; 8192];
            while let Ok(n) = socket.read(&mut buffer).await {
                if n == 0 {
                    break;
                }
            }
        });
        let (mut socket, _) = listener.accept().await.unwrap();
        headers(&mut socket).await;
        let received = read_chunked(&mut socket).await;
        socket
            .write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        drain.abort();
        let _ = drain.await;
        received
    });
    let metrics = Metrics::default();
    recover(
        &Mutex::new(()),
        &metrics,
        || async { "redacted".to_string() },
        || async { Ok(()) },
        || upload_to(&url, &file, limits(Duration::from_secs(3))),
    )
    .await
    .unwrap();
    assert_eq!(server.await.unwrap(), size);
    assert_eq!(metrics.sends.load(SeqCst), 2);
    tokio::fs::remove_file(file).await.unwrap();
}

/// What the real homeserver does: it answers 401 before reading the body and closes with unread data, so the client can
/// see the reset instead of the 401. Whichever it sees, the retry goes out and carries the whole file.
#[tokio::test(flavor = "multi_thread")]
async fn early_401_closed_without_draining_is_retried() {
    let size = 8 * 1024 * 1024;
    let file = local_file(size, "no-drain").await;
    let mut lost = 0;
    let mut answered = 0;
    for _ in 0..25 {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/upload", listener.local_addr().unwrap());
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            headers(&mut socket).await;
            let mut consumed = 0;
            let mut buffer = [0; 8192];
            while consumed < 1024 * 1024 {
                consumed += socket.read(&mut buffer).await.unwrap();
            }
            socket
                .write_all(
                    b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
            drop(socket);
            let (mut socket, _) = listener.accept().await.unwrap();
            headers(&mut socket).await;
            let received = read_chunked(&mut socket).await;
            socket
                .write_all(
                    b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
                .await
                .unwrap();
            received
        });
        let metrics = Metrics::default();
        let saw_lost = AtomicU64::new(0);
        recover(
            &Mutex::new(()),
            &metrics,
            || async { "redacted".to_string() },
            || async { Ok(()) },
            || async {
                let result = upload_to(&url, &file, limits(Duration::from_secs(5))).await;
                if result == Err(SendError::ConnectionLost) {
                    saw_lost.fetch_add(1, SeqCst);
                }
                result
            },
        )
        .await
        .unwrap();
        assert_eq!(server.await.unwrap(), size);
        assert_eq!(metrics.sends.load(SeqCst), 2);
        if saw_lost.load(SeqCst) == 1 {
            lost += 1;
        } else {
            answered += 1;
        }
    }
    println!("NO_DRAIN runs=25 reset_seen={lost} answer_seen={answered}");
    assert!(
        lost > 0,
        "the fixture never made the client see a lost connection"
    );
    tokio::fs::remove_file(file).await.unwrap();
}

/// A failed connect is not a lost 401: one send and no refresh, so a phone without a network stops at once.
#[tokio::test(flavor = "multi_thread")]
async fn connect_error_stops_at_once() {
    let file = local_file(1024, "connect").await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/upload", listener.local_addr().unwrap());
    drop(listener);
    let metrics = Metrics::default();
    let result = recover(
        &Mutex::new(()),
        &metrics,
        || async { "redacted".to_string() },
        || async { panic!("a connect error must not refresh") },
        || upload_to(&url, &file, limits(Duration::from_secs(5))),
    )
    .await;
    assert_eq!(result, Err(AppError::Network));
    assert_eq!(metrics.sends.load(SeqCst), 1);
    assert_eq!(metrics.forces.load(SeqCst), 0);
    tokio::fs::remove_file(file).await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
async fn flow_listener_connection_closes_on_cancel() {
    for approving in [false, true] {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/inbox", listener.local_addr().unwrap());
        let ready = Arc::new(tokio::sync::Notify::new());
        let notify = ready.clone();
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            headers(&mut socket).await;
            notify.notify_one();
            let mut byte = [0];
            assert_eq!(
                tokio::time::timeout(Duration::from_secs(2), socket.read(&mut byte))
                    .await
                    .unwrap()
                    .unwrap(),
                0
            );
        });
        let flow = start_with_client(
            "/pub/:rw".into(),
            FlowKind::Signin,
            "pubky.app".into(),
            url,
            XCallback {
                source: None,
                success: None,
                error: None,
                cancel: None,
            },
            PubkyHttpClient::new().unwrap(),
        )
        .await
        .unwrap();
        ready.notified().await;
        let waiter = if approving {
            let flow = flow.clone();
            Some(tokio::spawn(async move {
                flow.approve(CancelToken::new()).await
            }))
        } else {
            None
        };
        tokio::time::sleep(Duration::from_millis(20)).await;
        flow.cancel().await.unwrap();
        if let Some(waiter) = waiter {
            assert!(matches!(waiter.await.unwrap(), Err(AppError::Cancelled)));
        }
        server.await.unwrap();
    }
}

#[test]
fn has_capabilities_matches_web_and_pubky_common_semantics() {
    let social_v1 =
        "/pub/pubky.app/:rw,/pub/social/v1/:rw,/priv/social/v1/:rw,/priv/app.pubky/v1/:rw";
    assert!(has_capabilities(
        vec![
            "/pub/pubky.app/:rw".into(),
            "/pub/social/v1/:rw".into(),
            "/priv/social/v1/:rw".into(),
            "/priv/app.pubky/v1/:rw".into(),
        ],
        social_v1.into(),
    ));
    assert!(has_capabilities(vec!["/:rw".into()], social_v1.into()));
    assert!(has_capabilities(vec!["/:rwe".into()], social_v1.into()));
    assert!(has_capabilities(
        vec!["/pub/:rw".into(), "/priv/:rw".into()],
        social_v1.into(),
    ));
    // Pre-v1 build 9 session does not cover v1 scopes.
    assert!(!has_capabilities(
        vec!["/pub/pubky.app/:rw".into()],
        social_v1.into(),
    ));
    // Encryption key alone does not grant storage read/write.
    assert!(!has_capabilities(
        vec!["/:e".into()],
        "/pub/pubky.app/:rw".into(),
    ));
    assert!(!has_capabilities(
        vec!["/pub/pubky.app/:e".into()],
        "/pub/pubky.app/:rw".into(),
    ));
    // Directory vs file scope and prefix boundaries.
    assert!(has_capabilities(
        vec!["/priv/social/:rw".into()],
        "/priv/social/item:r".into(),
    ));
    assert!(!has_capabilities(
        vec!["/priv/social/:r".into()],
        "/priv/social/:rw".into(),
    ));
    assert!(!has_capabilities(
        vec!["/priv/social:r".into()],
        "/priv/social/item:r".into(),
    ));
    assert!(has_capabilities(
        vec!["/priv/social:r".into()],
        "/priv/social:r".into(),
    ));
    assert!(!has_capabilities(
        vec!["/priv/social/:r".into()],
        "/priv/social:r".into(),
    ));
    assert!(!has_capabilities(
        vec!["/priv/social/:r".into()],
        "/priv/social-evil/item:r".into(),
    ));
    // Split actions across distinct capabilities and action order.
    assert!(has_capabilities(
        vec!["/priv/:r".into(), "/priv/social/:w".into()],
        "/priv/social/:rw".into(),
    ));
    assert!(has_capabilities(
        vec!["/priv/social/:wr".into()],
        "/priv/social/:rw".into(),
    ));
    // Empty and whitespace.
    assert!(!has_capabilities(vec![], "/priv/social/:r".into()));
    assert!(has_capabilities(vec![], "".into()));
    assert!(has_capabilities(
        vec!["/:rw".into()],
        "/pub/:rw, /priv/:r".into(),
    ));
    // Malformed capabilities always return false.
    for invalid in [
        "/priv/social/:x",
        "/priv/social/:",
        "/priv/social/",
        "priv/social/:rw",
        "/priv//social/:rw",
        "/priv/social/../:rw",
        "",
    ] {
        assert!(
            !has_capabilities(vec![invalid.into()], "/priv/social/:r".into()),
            "granted={invalid:?}"
        );
        if !invalid.is_empty() {
            assert!(
                !has_capabilities(vec!["/:rw".into()], invalid.into()),
                "required={invalid:?}"
            );
        }
    }
}

#[test]
fn owned_path_accepts_private_social_v1_paths() {
    let owner = pubky::Keypair::random().public_key();
    assert_eq!(
        owned_path(&owner, "/priv/social/v1/_migrated.json").unwrap(),
        "/priv/social/v1/_migrated.json"
    );
    assert_eq!(
        owned_path(
            &owner,
            &format!("pubky://{}/priv/app.pubky/v1/settings.json", owner.z32()),
        )
        .unwrap(),
        "/priv/app.pubky/v1/settings.json"
    );
}

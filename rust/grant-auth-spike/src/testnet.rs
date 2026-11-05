use super::*;
use pubky::{ClientId, Keypair};
use pubky_testnet::EphemeralTestnet;
use std::{
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering::SeqCst},
        Arc,
    },
    time::Duration,
};
async fn db(database: &str) -> tokio_postgres::Client {
    let (client, connection) = tokio_postgres::connect(
        &format!("host=localhost user=orlando dbname={database}"),
        tokio_postgres::NoTls,
    )
    .await
    .unwrap();
    tokio::spawn(async move {
        let _ = connection.await;
    });
    client
}
async fn counter() -> tokio_postgres::Client {
    let admin = db("postgres").await;
    let rows = admin
        .query(
            "SELECT datname FROM pg_database WHERE datname LIKE 'pubky_test_%'",
            &[],
        )
        .await
        .unwrap();
    assert_eq!(
        rows.len(),
        1,
        "serial test must own exactly one test database"
    );
    let name: String = rows[0].get(0);
    let c = db(&name).await;
    c.batch_execute("CREATE TABLE spike_mints(n bigint NOT NULL); INSERT INTO spike_mints VALUES(0); CREATE FUNCTION spike_count() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN UPDATE spike_mints SET n=n+1; RETURN NEW; END $$; CREATE TRIGGER spike_count AFTER INSERT ON grant_sessions FOR EACH ROW EXECUTE FUNCTION spike_count();").await.unwrap();
    c
}
async fn count(c: &tokio_postgres::Client) -> i64 {
    c.query_one("SELECT n FROM spike_mints", &[])
        .await
        .unwrap()
        .get(0)
}
fn metric(v: &AtomicU64) -> u64 {
    v.load(SeqCst)
}
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn rotation_burst_soak_upload_revocation() {
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let c = counter().await;
    let sdk = net.sdk().unwrap();
    let signer = sdk.signer(Keypair::random());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let held = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    let secret = held.clone().export_secret().await.unwrap();
    let initial = count(&c).await;
    let _other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    let barrier = Arc::new(tokio::sync::Barrier::new(8));
    let mut tasks = vec![];
    for n in 0..8 {
        let s = held.clone();
        let b = barrier.clone();
        tasks.push(tokio::spawn(async move {
            super::work(CancelToken::new(), async move {
                let first = AtomicBool::new(true);
                s.recover(|| async {
                    let first = first.swap(false, SeqCst);
                    let result = s
                        .session
                        .storage()
                        .put(format!("/pub/spike/burst{n}"), "ok")
                        .await
                        .map(|_| ())
                        .map_err(|e| super::map(e, false));
                    if first {
                        assert_eq!(result, Err(AppError::Unauthorized));
                        b.wait().await;
                    }
                    result
                })
                .await
            })
            .await
        }));
    }
    for t in tasks {
        assert_eq!(t.await.unwrap(), Ok(()));
    }
    assert_eq!(count(&c).await - initial, 2);
    assert_eq!(metric(&held.metrics.forces), 1);
    println!("BURST writes=8 mints=2 recovery_forces=1");
    let start = count(&c).await;
    let force_start = metric(&held.metrics.forces);
    let unauthorized_start = metric(&held.metrics.unauthorized);
    let retry_start = metric(&held.metrics.retries);
    let skipped_start = metric(&held.metrics.skipped);
    let stop = Arc::new(AtomicBool::new(false));
    let writes = Arc::new(AtomicU64::new(0));
    let mut writers = vec![];
    for n in 0..8 {
        let s = held.clone();
        let stop = stop.clone();
        let writes = writes.clone();
        writers.push(tokio::spawn(async move {
            while !stop.load(SeqCst) {
                s.clone()
                    .put_text(
                        format!("/pub/spike/soak{n}"),
                        "ok".into(),
                        CancelToken::new(),
                    )
                    .await
                    .unwrap();
                writes.fetch_add(1, SeqCst);
            }
        }));
    }
    let rotate = {
        let s = held.clone();
        let stop = stop.clone();
        tokio::spawn(async move {
            let mut n = 0;
            while !stop.load(SeqCst) {
                tokio::time::sleep(Duration::from_millis(200)).await;
                s.rotate().await.unwrap();
                n += 1;
            }
            n
        })
    };
    let imports = {
        let secret = secret.clone();
        let client = net.client().unwrap();
        let stop = stop.clone();
        tokio::spawn(async move {
            let mut n = 0;
            while !stop.load(SeqCst) {
                tokio::time::sleep(Duration::from_secs(2)).await;
                restore_with_client(secret.clone(), client.clone(), CancelToken::new())
                    .await
                    .unwrap();
                n += 1;
            }
            n
        })
    };
    tokio::time::sleep(Duration::from_secs(60)).await;
    stop.store(true, SeqCst);
    for w in writers {
        w.await.unwrap();
    }
    let rotations = rotate.await.unwrap();
    let imports = imports.await.unwrap();
    let delta = count(&c).await - start;
    let recovery = metric(&held.metrics.forces) - force_start;
    println!("SOAK writes={} 401s={} retries={} forces={} skipped={} rotations={rotations} imports={imports} mints={delta} failed=0",metric(&writes),metric(&held.metrics.unauthorized)-unauthorized_start,metric(&held.metrics.retries)-retry_start,recovery,metric(&held.metrics.skipped)-skipped_start);
    assert_eq!(delta, rotations + imports + recovery as i64);
    let old = held.session.as_grant().unwrap().current_bearer().await;
    held.rotate().await.unwrap();
    let attempt = AtomicU64::new(0);
    held.recover(|| async {
        if attempt.fetch_add(1, SeqCst) == 0 {
            let resource =
                pubky::PubkyResource::new(held.session.public_key(), "/pub/spike/stale").unwrap();
            let response = held
                .session
                .client()
                .request_async(pubky::Method::PUT, resource.to_transport_url().unwrap())
                .await
                .unwrap()
                .bearer_auth(&old)
                .body("ok")
                .send()
                .await
                .unwrap();
            assert_eq!(response.status(), pubky::StatusCode::UNAUTHORIZED);
            Err(AppError::Unauthorized)
        } else {
            held.session
                .storage()
                .put("/pub/spike/stale", "ok")
                .await
                .map(|_| ())
                .map_err(|e| super::map(e, false))
        }
    })
    .await
    .unwrap();
    assert_eq!(attempt.load(SeqCst), 2);
    let other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    other.sign_out(CancelToken::new()).await.unwrap();
    assert_eq!(
        held.put_text("/pub/spike/revoked".into(), "x".into(), CancelToken::new())
            .await,
        Err(AppError::AuthRejected)
    );
    assert!(matches!(
        restore_with_client(secret, net.client().unwrap(), CancelToken::new()).await,
        Err(AppError::AuthRejected)
    ));
}
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn real_flows() {
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let _counter = counter().await;
    for signup in [false, true] {
        let sdk = net.sdk().unwrap();
        let signer = sdk.signer(Keypair::random());
        signer
            .signup(&net.homeserver_app().public_key(), None)
            .await
            .unwrap();
        let x = XCallback {
            source: Some("pubky.app".into()),
            success: Some("pubkyapp://auth/success?attempt=spike".into()),
            error: Some("pubkyapp://auth/error?attempt=spike".into()),
            cancel: Some("pubkyapp://auth/cancel?attempt=spike".into()),
        };
        let kind = if signup {
            FlowKind::Signup {
                homeserver: net.homeserver_app().public_key().to_string(),
                invite: None,
            }
        } else {
            FlowKind::Signin
        };
        // block_on from a plain thread is deliberately outside any Tokio runtime.
        let client = net.client().unwrap();
        let relay = format!(
            "{}/inbox",
            net.http_relay().local_url().as_str().trim_end_matches('/')
        );
        let flow = std::thread::spawn(move || {
            futures_executor::block_on(start_with_client(
                "/pub/:rw".into(),
                kind,
                "pubky.app".into(),
                relay,
                x,
                client,
            ))
        })
        .join()
        .unwrap()
        .unwrap();
        let original_url = flow.clone().authorization_url().await.unwrap();
        let state = flow.clone().save().await.unwrap();
        flow.clone().cancel().await.unwrap();
        drop(flow);
        tokio::time::sleep(Duration::from_millis(100)).await;
        let client = net.client().unwrap();
        let restored = std::thread::spawn(move || {
            futures_executor::block_on(restore_flow_with_client(state, client))
        })
        .join()
        .unwrap()
        .unwrap();
        let url = restored.clone().authorization_url().await.unwrap();
        assert_eq!(url, original_url);
        for parameter in ["x-source=", "x-success=", "x-error=", "x-cancel="] {
            assert!(url.contains(parameter));
        }
        assert!(url.contains("attempt"));
        signer.approve_auth(&url).await.unwrap();
        let session = tokio::time::timeout(
            Duration::from_secs(15),
            restored.approve(CancelToken::new()),
        )
        .await
        .unwrap()
        .unwrap();
        session
            .put_text("/pub/spike/flow".into(), "ok".into(), CancelToken::new())
            .await
            .unwrap();
    }
    assert!(matches!(
        restore_with_client(
            "malformed".into(),
            net.client().unwrap(),
            CancelToken::new()
        )
        .await,
        Err(AppError::AuthRejected)
    ));
}
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn restore_errors_and_cancel_flow() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let _counter = counter().await;
    let sdk = net.sdk().unwrap();
    let identity = Keypair::random();
    let signer = sdk.signer(identity.clone());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let pop = Keypair::random();
    let hs = net.homeserver_app().public_key();
    let grant = pubky::GrantClaims {
        iss: identity.public_key(),
        client_id: ClientId::new("pubky.app").unwrap(),
        caps: vec![pubky::Capability::root()],
        cnf: pop.public_key(),
        jti: pubky::GrantId::generate(),
        iat: 0,
        exp: 1,
    }
    .sign(&identity, pubky::GRANT_JWS_TYP);
    assert!(matches!(
        pubky::PubkySession::import_grant_secret(
            "pubky-grant-credential-v1:invalid:invalid:invalid",
            Some(net.client().unwrap())
        )
        .await,
        Err(pubky::Error::Request(
            pubky::errors::RequestError::Validation { .. }
        ))
    ));
    assert!(matches!(
        restore_with_client(
            "pubky-grant-credential-v1:invalid:invalid:invalid".into(),
            net.client().unwrap(),
            CancelToken::new()
        )
        .await,
        Err(AppError::AuthRejected)
    ));
    for jws in ["malformed".to_string(), grant] {
        let secret = format!(
            "pubky-grant-credential-v1:{}:{}:{}",
            hs.z32(),
            URL_SAFE_NO_PAD.encode(pop.secret()),
            jws
        );
        assert!(matches!(
            pubky::PubkySession::import_grant_secret(&secret, Some(net.client().unwrap())).await,
            Err(pubky::Error::Authentication(
                pubky::errors::AuthError::Validation(_)
            ))
        ));
        assert!(matches!(
            restore_with_client(secret, net.client().unwrap(), CancelToken::new()).await,
            Err(AppError::AuthRejected)
        ));
    }
    let flow = start_with_client(
        "/pub/:rw".into(),
        FlowKind::Signin,
        "pubky.app".into(),
        format!(
            "{}/inbox",
            net.http_relay().local_url().as_str().trim_end_matches('/')
        ),
        XCallback {
            source: None,
            success: None,
            error: None,
            cancel: None,
        },
        net.client().unwrap(),
    )
    .await
    .unwrap();
    let waiter = {
        let f = flow.clone();
        tokio::spawn(async move { f.approve(CancelToken::new()).await })
    };
    tokio::time::sleep(Duration::from_millis(100)).await;
    let start = std::time::Instant::now();
    flow.cancel().await.unwrap();
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(1), waiter)
            .await
            .unwrap()
            .unwrap(),
        Err(AppError::Cancelled)
    ));
    println!("FLOW_CANCEL elapsed_ms={}", start.elapsed().as_millis());
    let session = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    let secret = session.export_secret().await.unwrap();
    let client = net.client().unwrap();
    drop(signer);
    drop(sdk);
    drop(_counter);
    drop(net);
    assert!(matches!(
        tokio::time::timeout(
            Duration::from_secs(30),
            restore_with_client(secret, client, CancelToken::new())
        )
        .await
        .unwrap(),
        Err(AppError::Network)
    ));
}
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn content_types() {
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let _counter = counter().await;
    let sdk = net.sdk().unwrap();
    let signer = sdk.signer(Keypair::random());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let held = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    for name in ["red.jpg", "red.png", "red.mp4", "blank.pdf"] {
        let file = format!("{}/fixtures/{name}", env!("CARGO_MANIFEST_DIR"));
        let bytes = tokio::fs::read(&file).await.unwrap();
        held.session
            .storage()
            .put("/pub/spike/buffered", bytes)
            .await
            .unwrap();
        held.clone()
            .put_file("/pub/spike/streamed".into(), file, CancelToken::new())
            .await
            .unwrap();
        let buffered = held
            .session
            .storage()
            .get("/pub/spike/buffered")
            .await
            .unwrap();
        let streamed = held
            .session
            .storage()
            .get("/pub/spike/streamed")
            .await
            .unwrap();
        let b = buffered.headers().get("content-type").unwrap();
        let s = streamed.headers().get("content-type").unwrap();
        assert_eq!(b, s);
        println!(
            "CONTENT_TYPE {name} buffered={} streamed={}",
            b.to_str().unwrap(),
            s.to_str().unwrap()
        );
    }
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn cancelled_testnet_upload() {
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let _counter = counter().await;
    let signer = net.sdk().unwrap().signer(Keypair::random());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let held = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    let path = std::env::temp_dir().join(format!("spike-cancel-{}", std::process::id()));
    let f = tokio::fs::File::create(&path).await.unwrap();
    f.set_len(100 * 1024 * 1024).await.unwrap();
    drop(f);
    let cancel = CancelToken::new();
    let task = {
        let held = held.clone();
        let cancel = cancel.clone();
        let file = path.to_str().unwrap().to_string();
        tokio::spawn(async move {
            held.put_file("/pub/spike/cancelled".into(), file, cancel)
                .await
        })
    };
    while metric(&held.metrics.sends) == 0 {
        tokio::task::yield_now().await;
    }
    tokio::time::sleep(Duration::from_millis(10)).await;
    let start = std::time::Instant::now();
    cancel.cancel();
    assert_eq!(
        tokio::time::timeout(Duration::from_secs(1), task)
            .await
            .unwrap()
            .unwrap(),
        Err(AppError::Cancelled)
    );
    let cancel_elapsed = start.elapsed();
    tokio::time::sleep(Duration::from_millis(100)).await;
    let remains = held
        .session
        .storage()
        .exists("/pub/spike/cancelled")
        .await
        .unwrap();
    println!(
        "TESTNET_CANCEL elapsed_ms={} path_exists={remains}",
        cancel_elapsed.as_millis()
    );
    tokio::fs::remove_file(path).await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn streamed_upload_recovery_and_100mib() {
    let net = EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap();
    let _counter = counter().await;
    let sdk = net.sdk().unwrap();
    let signer = sdk.signer(Keypair::random());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let held = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    let secret = held.clone().export_secret().await.unwrap();
    for size in [8 * 1024 * 1024, 100 * 1024 * 1024] {
        let file = std::env::temp_dir().join(format!("spike-{size}"));
        let f = tokio::fs::File::create(&file).await.unwrap();
        f.set_len(size).await.unwrap();
        drop(f);
        if size == 8 * 1024 * 1024 {
            restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
                .await
                .unwrap();
        }
        held.clone()
            .put_file(
                "/pub/spike/file".into(),
                file.to_str().unwrap().into(),
                CancelToken::new(),
            )
            .await
            .unwrap();
        let bytes = sdk
            .public_storage()
            .get(format!(
                "pubky://{}/pub/spike/file",
                held.clone().pubky().await.unwrap()
            ))
            .await
            .unwrap()
            .bytes()
            .await
            .unwrap();
        assert_eq!(bytes.len() as u64, size);
        let expected = tokio::fs::read(&file).await.unwrap();
        assert_eq!(blake3::hash(&bytes), blake3::hash(&expected));
        tokio::fs::remove_file(file).await.unwrap();
        println!("UPLOAD bytes={size} hash_match=true");
    }
}

//! Against a local homeserver, DHT and relay (pubky-testnet). Needs `TEST_PUBKY_CONNECTION_STRING`, a role with CREATEDB,
//! and `--test-threads=1`: each test owns the only `pubky_test_*` database.

use super::*;
use crate::public_read::{
    public_get_with_client, public_list_with_client, resolve_homeserver_with_client,
    resolve_https_records_with_client,
};
use pubky::{ClientId, Keypair};
use pubky_testnet::EphemeralTestnet;
use std::{
    collections::BTreeMap,
    sync::atomic::{AtomicBool, AtomicU64, Ordering::SeqCst},
};

async fn database(name: &str) -> tokio_postgres::Client {
    let url = std::env::var("TEST_PUBKY_CONNECTION_STRING")
        .unwrap_or_else(|_| "postgres://localhost:5432/postgres".into());
    let mut config: tokio_postgres::Config = url.parse().unwrap();
    config.dbname(name);
    let (client, connection) = config.connect(tokio_postgres::NoTls).await.unwrap();
    tokio::spawn(async move {
        let _ = connection.await;
    });
    client
}

/// Counts the grant sessions the homeserver commits, one per mint.
async fn mint_counter() -> tokio_postgres::Client {
    let admin = database("postgres").await;
    let rows = admin
        .query(
            "SELECT datname FROM pg_database WHERE datname LIKE 'pubky_test_%'",
            &[],
        )
        .await
        .unwrap();
    assert_eq!(rows.len(), 1, "each test must own the only test database");
    let name: String = rows[0].get(0);
    let client = database(&name).await;
    client.batch_execute("CREATE TABLE test_mints(n bigint NOT NULL); INSERT INTO test_mints VALUES(0); CREATE FUNCTION test_count_mint() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN UPDATE test_mints SET n=n+1; RETURN NEW; END $$; CREATE TRIGGER test_count_mint AFTER INSERT ON grant_sessions FOR EACH ROW EXECUTE FUNCTION test_count_mint();").await.unwrap();
    client
}

async fn mints(client: &tokio_postgres::Client) -> i64 {
    client
        .query_one("SELECT n FROM test_mints", &[])
        .await
        .unwrap()
        .get(0)
}

fn metric(counter: &AtomicU64) -> u64 {
    counter.load(SeqCst)
}

async fn testnet() -> EphemeralTestnet {
    EphemeralTestnet::builder()
        .with_http_relay()
        .build()
        .await
        .unwrap()
}

async fn signed_in(net: &EphemeralTestnet) -> Arc<AppSession> {
    let signer = net.sdk().unwrap().signer(Keypair::random());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    )
}

impl AppSession {
    /// A refresh driven from outside the recovery path, under the same mutex.
    async fn rotate(&self) -> Result<()> {
        let _guard = self.recovery.lock().await;
        self.force_refresh().await
    }
}

fn no_callbacks() -> XCallback {
    XCallback {
        source: None,
        success: None,
        error: None,
        cancel: None,
    }
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn rotation_burst_soak_upload_revocation() {
    let net = testnet().await;
    let counter = mint_counter().await;
    let held = signed_in(&net).await;
    let secret = held.clone().export_secret().await.unwrap();
    let initial = mints(&counter).await;
    let _other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();

    // Held across a refresh: every first send carries the replaced bearer and fails, then all recover with one force.
    let barrier = Arc::new(tokio::sync::Barrier::new(8));
    let mut tasks = vec![];
    for n in 0..8 {
        let session = held.clone();
        let barrier = barrier.clone();
        tasks.push(tokio::spawn(async move {
            super::work(CancelToken::new(), async move {
                let first = AtomicBool::new(true);
                session
                    .recover(|| async {
                        let first = first.swap(false, SeqCst);
                        let result = session
                            .session
                            .storage()
                            .put(format!("/pub/grant/burst{n}"), "ok")
                            .await
                            .map(|_| ())
                            .map_err(|error| SendError::App(storage_error(error)));
                        if first {
                            assert_eq!(result, Err(SendError::App(AppError::Unauthorized)));
                            barrier.wait().await;
                        }
                        result
                    })
                    .await
            })
            .await
        }));
    }
    for task in tasks {
        assert_eq!(task.await.unwrap(), Ok(()));
    }
    assert_eq!(mints(&counter).await - initial, 2);
    assert_eq!(metric(&held.metrics.forces), 1);
    println!("BURST writes=8 mints=2 recovery_forces=1");

    // Concurrent writers while the bearer is replaced five times a second, and by a second import every two seconds.
    let start = mints(&counter).await;
    let force_start = metric(&held.metrics.forces);
    let unauthorized_start = metric(&held.metrics.unauthorized);
    let retry_start = metric(&held.metrics.retries);
    let skipped_start = metric(&held.metrics.skipped);
    let stop = Arc::new(AtomicBool::new(false));
    let writes = Arc::new(AtomicU64::new(0));
    let mut writers = vec![];
    for n in 0..8 {
        let session = held.clone();
        let stop = stop.clone();
        let writes = writes.clone();
        writers.push(tokio::spawn(async move {
            while !stop.load(SeqCst) {
                session
                    .clone()
                    .put_text(
                        format!("/pub/grant/soak{n}"),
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
        let session = held.clone();
        let stop = stop.clone();
        tokio::spawn(async move {
            let mut rotations = 0;
            while !stop.load(SeqCst) {
                tokio::time::sleep(Duration::from_millis(200)).await;
                session.rotate().await.unwrap();
                rotations += 1;
            }
            rotations
        })
    };
    let imports = {
        let secret = secret.clone();
        let client = net.client().unwrap();
        let stop = stop.clone();
        tokio::spawn(async move {
            let mut imports = 0;
            while !stop.load(SeqCst) {
                tokio::time::sleep(Duration::from_secs(2)).await;
                restore_with_client(secret.clone(), client.clone(), CancelToken::new())
                    .await
                    .unwrap();
                imports += 1;
            }
            imports
        })
    };
    tokio::time::sleep(Duration::from_secs(60)).await;
    stop.store(true, SeqCst);
    for writer in writers {
        writer.await.unwrap();
    }
    let rotations = rotate.await.unwrap();
    let imports = imports.await.unwrap();
    let delta = mints(&counter).await - start;
    let recovery = metric(&held.metrics.forces) - force_start;
    println!(
        "SOAK writes={} 401s={} retries={} forces={} skipped={} rotations={rotations} imports={imports} mints={delta} failed=0",
        metric(&writes),
        metric(&held.metrics.unauthorized) - unauthorized_start,
        metric(&held.metrics.retries) - retry_start,
        recovery,
        metric(&held.metrics.skipped) - skipped_start
    );
    assert_eq!(delta, rotations + imports + recovery as i64);

    // A captured, already-replaced bearer is refused for real, and the retry succeeds.
    let old = held.bearer().await;
    held.rotate().await.unwrap();
    let attempt = AtomicU64::new(0);
    held.recover(|| async {
        if attempt.fetch_add(1, SeqCst) == 0 {
            let resource =
                pubky::PubkyResource::new(held.session.public_key(), "/pub/grant/stale").unwrap();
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
            Err(SendError::App(AppError::Unauthorized))
        } else {
            held.session
                .storage()
                .put("/pub/grant/stale", "ok")
                .await
                .map(|_| ())
                .map_err(|error| SendError::App(storage_error(error)))
        }
    })
    .await
    .unwrap();
    assert_eq!(attempt.load(SeqCst), 2);

    // A revoked grant: the write recovers into the refused exchange, and so does a restore.
    let other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    other.sign_out(CancelToken::new()).await.unwrap();
    assert_eq!(
        held.put_text("/pub/grant/revoked".into(), "x".into(), CancelToken::new())
            .await,
        Err(AppError::AuthRejected)
    );
    assert!(matches!(
        restore_with_client(secret, net.client().unwrap(), CancelToken::new()).await,
        Err(AppError::AuthRejected)
    ));
}

/// Phase 0's probe: a stale bearer on a streamed upload, at every size. Each run replaces the session's bearer first, so
/// a failed row cannot poison the next. The homeserver answers 401 before reading the body and closes.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn stale_bearer_upload_matrix() {
    let net = testnet().await;
    let held = signed_in(&net).await;
    let secret = held.clone().export_secret().await.unwrap();
    let mut total = 0;
    let mut sends_total = 0;
    for (size, runs) in [
        (1u64 << 20, 150),
        (8 << 20, 100),
        (32 << 20, 30),
        (100 << 20, 15),
    ] {
        let file = std::env::temp_dir().join(format!("grant-auth-matrix-{size}"));
        let handle = tokio::fs::File::create(&file).await.unwrap();
        handle.set_len(size).await.unwrap();
        drop(handle);
        let mut results: BTreeMap<String, u32> = BTreeMap::new();
        let mut sends = 0;
        for _ in 0..runs {
            held.rotate().await.unwrap();
            restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
                .await
                .unwrap();
            let before = metric(&held.metrics.sends);
            let result = held
                .clone()
                .put_file(
                    "/pub/grant/matrix".into(),
                    file.to_str().unwrap().into(),
                    CancelToken::new(),
                )
                .await;
            sends += metric(&held.metrics.sends) - before;
            *results.entry(format!("{result:?}")).or_insert(0) += 1;
        }
        println!(
            "MATRIX size_mib={} runs={runs} sends={sends} results={results:?}",
            size >> 20
        );
        assert_eq!(results.get("Ok(())").copied(), Some(runs));
        total += runs;
        sends_total += sends;
        tokio::fs::remove_file(file).await.unwrap();
    }
    println!("MATRIX total_runs={total} total_sends={sends_total} failures=0");
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn real_flows() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    for signup in [false, true] {
        let signer = net.sdk().unwrap().signer(Keypair::random());
        signer
            .signup(&net.homeserver_app().public_key(), None)
            .await
            .unwrap();
        let callbacks = XCallback {
            source: Some("Pubky App".into()),
            success: Some("pubkyapp://auth/success?attempt=test".into()),
            error: Some("pubkyapp://auth/error?attempt=test".into()),
            cancel: Some("pubkyapp://auth/cancel?attempt=test".into()),
        };
        let kind = if signup {
            FlowKind::Signup {
                homeserver: net.homeserver_app().public_key().z32(),
                invite: None,
            }
        } else {
            FlowKind::Signin
        };
        // block_on from a plain thread, deliberately outside any Tokio runtime, as Swift calls it.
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
                callbacks,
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
            .put_text("/pub/grant/flow".into(), "ok".into(), CancelToken::new())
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
    let net = testnet().await;
    let _counter = mint_counter().await;
    let sdk = net.sdk().unwrap();
    let identity = Keypair::random();
    let signer = sdk.signer(identity.clone());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let pop = Keypair::random();
    let homeserver = net.homeserver_app().public_key();
    let expired = pubky::GrantClaims {
        iss: identity.public_key(),
        client_id: ClientId::new("pubky.app").unwrap(),
        caps: vec![pubky::Capability::root()],
        cnf: pop.public_key(),
        jti: pubky::GrantId::generate(),
        iat: 0,
        exp: 1,
    }
    .sign(&identity, pubky::GRANT_JWS_TYP);

    // Malformed structure: `RequestError::Validation`.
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

    // A malformed grant and a locally expired one: `AuthError::Validation`, before any network I/O.
    for jws in ["malformed".to_string(), expired] {
        let secret = format!(
            "pubky-grant-credential-v1:{}:{}:{}",
            homeserver.z32(),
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
        no_callbacks(),
        net.client().unwrap(),
    )
    .await
    .unwrap();
    let waiter = {
        let flow = flow.clone();
        tokio::spawn(async move { flow.approve(CancelToken::new()).await })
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

    // The homeserver gone: `Network`, and the caller keeps the credential.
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
    let net = testnet().await;
    let _counter = mint_counter().await;
    let held = signed_in(&net).await;
    for name in ["red.jpg", "red.png", "red.mp4", "blank.pdf"] {
        let file = format!("{}/fixtures/{name}", env!("CARGO_MANIFEST_DIR"));
        let bytes = tokio::fs::read(&file).await.unwrap();
        held.session
            .storage()
            .put("/pub/grant/buffered", bytes)
            .await
            .unwrap();
        held.clone()
            .put_file("/pub/grant/streamed".into(), file, CancelToken::new())
            .await
            .unwrap();
        let buffered = held
            .session
            .storage()
            .get("/pub/grant/buffered")
            .await
            .unwrap();
        let streamed = held
            .session
            .storage()
            .get("/pub/grant/streamed")
            .await
            .unwrap();
        let buffered = buffered.headers().get("content-type").unwrap();
        let streamed = streamed.headers().get("content-type").unwrap();
        assert_eq!(buffered, streamed);
        println!(
            "CONTENT_TYPE {name} buffered={} streamed={}",
            buffered.to_str().unwrap(),
            streamed.to_str().unwrap()
        );
    }
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn stats_list_delete_and_owner_check() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let held = signed_in(&net).await;
    let owner = held.pubky();
    let path = format!("pubky://{owner}/pub/grant/dir/one");
    held.clone()
        .put_text(path.clone(), "hello".into(), CancelToken::new())
        .await
        .unwrap();
    let stats = held
        .clone()
        .stats(path.clone(), CancelToken::new())
        .await
        .unwrap()
        .unwrap();
    assert_eq!(stats.content_length, Some(5));
    assert!(stats.etag.is_some());
    let listed = held
        .clone()
        .list(
            "/pub/grant/dir/".into(),
            StorageListOptions {
                reverse: false,
                shallow: false,
                limit: Some(10),
                cursor: None,
            },
            CancelToken::new(),
        )
        .await
        .unwrap();
    assert_eq!(listed, vec![path.clone()]);

    let other = Keypair::random().public_key().z32();
    let refused = held
        .clone()
        .put_text(
            format!("pubky://{other}/pub/grant/dir/two"),
            "x".into(),
            CancelToken::new(),
        )
        .await;
    assert!(matches!(refused, Err(AppError::Validation { .. })));

    held.clone()
        .delete(path.clone(), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(
        held.clone()
            .stats(path.clone(), CancelToken::new())
            .await
            .unwrap()
            .map(|_| ()),
        None
    );
    assert_eq!(
        held.delete(path, CancelToken::new()).await,
        Err(AppError::NotFound)
    );
}

#[allow(deprecated)] // Creating the cookie session being migrated away from.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn legacy_cookie_revocation() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let signer = net.sdk().unwrap().signer(Keypair::random());
    let cookie = signer
        .signup_cookie(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let secret = cookie.as_cookie().unwrap().export_secret().unwrap();
    assert!(pubky::Pubky::with_client(net.client().unwrap())
        .restore_session(&secret)
        .await
        .is_ok());

    revoke_legacy_with_client(
        secret.clone(),
        net.client().unwrap(),
        Duration::from_secs(5),
    )
    .await
    .unwrap();
    assert!(pubky::Pubky::with_client(net.client().unwrap())
        .restore_session(&secret)
        .await
        .is_err());

    // A cookie that is already gone, and a grant secret: refused, and the grant stays alive.
    assert!(
        revoke_legacy_with_client(secret, net.client().unwrap(), Duration::from_secs(5))
            .await
            .is_err()
    );
    let held = signed_in(&net).await;
    let grant = held.clone().export_secret().await.unwrap();
    assert!(matches!(
        revoke_legacy_with_client(grant.clone(), net.client().unwrap(), Duration::from_secs(5))
            .await,
        Err(AppError::Validation { .. })
    ));
    assert!(
        restore_with_client(grant, net.client().unwrap(), CancelToken::new())
            .await
            .is_ok()
    );
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn cancelled_testnet_upload() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let held = signed_in(&net).await;
    let path = std::env::temp_dir().join(format!("grant-auth-cancel-{}", std::process::id()));
    let file = tokio::fs::File::create(&path).await.unwrap();
    file.set_len(100 * 1024 * 1024).await.unwrap();
    drop(file);
    let cancel = CancelToken::new();
    let task = {
        let held = held.clone();
        let cancel = cancel.clone();
        let file = path.to_str().unwrap().to_string();
        tokio::spawn(async move {
            held.put_file("/pub/grant/cancelled".into(), file, cancel)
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
    let elapsed = start.elapsed();
    tokio::time::sleep(Duration::from_millis(100)).await;
    let remains = held
        .session
        .storage()
        .exists("/pub/grant/cancelled")
        .await
        .unwrap();
    println!(
        "TESTNET_CANCEL elapsed_ms={} path_exists={remains}",
        elapsed.as_millis()
    );
    tokio::fs::remove_file(path).await.unwrap();
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn streamed_upload_recovery_and_100mib() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let held = signed_in(&net).await;
    let sdk = net.sdk().unwrap();
    let secret = held.clone().export_secret().await.unwrap();
    for size in [8 * 1024 * 1024, 100 * 1024 * 1024] {
        let file = std::env::temp_dir().join(format!("grant-auth-upload-{size}"));
        let handle = tokio::fs::File::create(&file).await.unwrap();
        handle.set_len(size).await.unwrap();
        drop(handle);
        if size == 8 * 1024 * 1024 {
            restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
                .await
                .unwrap();
        }
        held.clone()
            .put_file(
                "/pub/grant/file".into(),
                file.to_str().unwrap().into(),
                CancelToken::new(),
            )
            .await
            .unwrap();
        let bytes = sdk
            .public_storage()
            .get(format!("pubky://{}/pub/grant/file", held.pubky()))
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

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn public_read_get() {
    let net = testnet().await;
    let held = signed_in(&net).await;
    let owner = held.pubky();
    let text = format!("pubky://{owner}/pub/read/text");
    held.clone()
        .put_text(text.clone(), "héllo".into(), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(
        public_get_with_client(text, net.client().unwrap()).await,
        Ok("héllo".to_string())
    );

    held.session
        .storage()
        .put("/pub/read/binary", vec![0xff, 0xfe, 0x00])
        .await
        .unwrap();
    assert_eq!(
        public_get_with_client(
            format!("pubky://{owner}/pub/read/binary"),
            net.client().unwrap()
        )
        .await,
        Ok("base64://4A".to_string())
    );

    assert_eq!(
        public_get_with_client(
            format!("pubky://{owner}/pub/read/missing"),
            net.client().unwrap()
        )
        .await,
        Err(AppError::NotFound)
    );
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn public_read_list() {
    let net = testnet().await;
    let held = signed_in(&net).await;
    let owner = held.pubky();
    for name in ["b", "nested/c", "a"] {
        held.session
            .storage()
            .put(format!("/pub/read/dir/{name}"), "x")
            .await
            .unwrap();
    }
    assert_eq!(
        public_list_with_client(
            format!("pubky://{owner}/pub/read/dir/"),
            net.client().unwrap()
        )
        .await,
        Ok(vec![
            format!("pubky://{owner}/pub/read/dir/a"),
            format!("pubky://{owner}/pub/read/dir/b"),
            format!("pubky://{owner}/pub/read/dir/nested/c"),
        ])
    );

    assert_eq!(
        public_list_with_client(
            format!("pubky://{owner}/pub/read/missing/"),
            net.client().unwrap()
        )
        .await,
        Err(AppError::NotFound)
    );

    // No limit goes out, so a listing stops at the homeserver's default page.
    for n in 0..101 {
        held.session
            .storage()
            .put(format!("/pub/read/many/{n:03}"), "x")
            .await
            .unwrap();
    }
    let listed = public_list_with_client(
        format!("pubky://{owner}/pub/read/many/"),
        net.client().unwrap(),
    )
    .await
    .unwrap();
    assert_eq!(listed.len(), 100);
    assert_eq!(listed[0], format!("pubky://{owner}/pub/read/many/000"));
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn public_read_homeserver() {
    let net = testnet().await;
    let held = signed_in(&net).await;
    let homeserver = net.homeserver_app().public_key().z32();
    assert_eq!(
        resolve_homeserver_with_client(held.pubky(), net.client().unwrap()).await,
        Ok(Some(homeserver.clone()))
    );
    assert_eq!(
        resolve_homeserver_with_client(format!("pubky{}", held.pubky()), net.client().unwrap())
            .await,
        Ok(Some(homeserver))
    );
    assert_eq!(
        resolve_homeserver_with_client(Keypair::random().public_key().z32(), net.client().unwrap())
            .await,
        Ok(None)
    );
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn public_read_https_records() {
    let net = testnet().await;
    let homeserver = net.homeserver_app().public_key().z32();
    let records = resolve_https_records_with_client(homeserver.clone(), net.client().unwrap())
        .await
        .unwrap();
    assert_eq!(
        records
            .iter()
            .map(|record| (record.priority, record.target.as_str()))
            .collect::<Vec<_>>(),
        vec![(1, ""), (10, "localhost")]
    );
    assert!(records.iter().all(|record| record.name == homeserver));
    assert!(records[0].port.is_some());

    // A key nobody published: the lookup failed, which is not the same as an endpoint-less homeserver.
    assert_eq!(
        resolve_https_records_with_client(
            Keypair::random().public_key().z32(),
            net.client().unwrap()
        )
        .await,
        Err(AppError::Network)
    );
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn social_v1_migration_end_to_end() {
    struct NoopProgress;
    impl crate::social_v1_engine::V1MigrationProgressCallback for NoopProgress {
        fn on_progress(&self, _progress: crate::social_v1_engine::V1MigrationProgress) {}
    }

    let net = testnet().await;
    let sdk = net.sdk().unwrap();
    let signer = sdk.signer(Keypair::random());
    let _root = signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let session = AppSession::from_sdk(
        signer
            .signin(ClientId::new("pubky.app").unwrap())
            .await
            .unwrap(),
    );
    let owner = session.pubky();

    assert_eq!(
        session
            .clone()
            .read_migration_flag(CancelToken::new())
            .await
            .unwrap(),
        None
    );
    assert!(!session
        .clone()
        .has_legacy_social_data(CancelToken::new())
        .await
        .unwrap());

    session
        .clone()
        .put_text(
            "/pub/pubky.app/posts/0035Q4D3H1SF0".into(),
            r#"{"content":"hello testnet","kind":"short"}"#.into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    session
        .clone()
        .put_text(
            "/pub/pubky.app/profile.json".into(),
            r#"{"name":"Testnet User"}"#.into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    assert!(session
        .clone()
        .has_legacy_social_data(CancelToken::new())
        .await
        .unwrap());

    let report = session
        .clone()
        .run_social_v1_migration(false, Box::new(NoopProgress), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(report.status, "done");
    assert_eq!(report.transform_rev, 4);
    assert_eq!(report.done, 2);
    assert_eq!(report.total, 2);
    assert_eq!(
        session
            .clone()
            .read_migration_flag(CancelToken::new())
            .await
            .unwrap(),
        Some(4)
    );
    let v1_profile = session
        .sdk_session()
        .storage()
        .get("/pub/social/v1/profile.json")
        .await
        .unwrap()
        .text()
        .await
        .unwrap();
    assert!(v1_profile.contains("Testnet User"));
    assert_eq!(owner, session.pubky());

    let second = session
        .run_social_v1_migration(false, Box::new(NoopProgress), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(second.status, "already_migrated");
}

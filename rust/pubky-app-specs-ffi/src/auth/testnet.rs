//! Against a local homeserver, DHT and relay (pubky-testnet). Needs `TEST_PUBKY_CONNECTION_STRING`, a role with CREATEDB,
//! and `--test-threads=1`: each test owns the only `pubky_test_*` database. Every account is a fresh random key.

use super::{fixture::{v1_record, v2_record}, *};
use crate::public_read::{public_get_with_client, public_list_with_client};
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
    signed_in_as(net, Keypair::random()).await
}

async fn signed_in_as(net: &EphemeralTestnet, identity: Keypair) -> Arc<AppSession> {
    let signer = net.sdk().unwrap().signer(identity);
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
    .await
    .unwrap()
}

impl AppSession {
    /// A refresh driven from outside the recovery path, under the same mutex.
    async fn rotate(&self) -> Result<()> {
        let _guard = self.recovery.lock().await;
        self.force_refresh().await
    }

    /// Whether the homeserver still takes the bearer this session holds, without refreshing it.
    async fn bearer_accepted(&self, path: &str) -> bool {
        let bearer = self.bearer().await;
        let response = self
            .session
            .client()
            .request_async(pubky::Method::GET, self.transport_url(path).unwrap())
            .await
            .unwrap()
            .bearer_auth(bearer)
            .send()
            .await
            .unwrap();
        response.status() != pubky::StatusCode::UNAUTHORIZED
    }
}

/// An unauthenticated GET straight to the issuer, by its key: what the homeserver stored, whatever any session or PKARR
/// record says.
async fn issuer_read(client: &pubky::PubkyHttpClient, session: &AppSession, path: &str) -> Option<String> {
    let response = client
        .request_async(pubky::Method::GET, session.transport_url(path).unwrap())
        .await
        .unwrap()
        .send()
        .await
        .unwrap();
    if response.status() == pubky::StatusCode::NOT_FOUND {
        return None;
    }
    assert!(response.status().is_success(), "{}", response.status());
    Some(response.text().await.unwrap())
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
    // A `/pub` read ignores a bearer the homeserver does not know and answers as for anyone, so the burst reads a
    // private path: the grant also covers `/priv/grant/`, as the app's grant covers its own `/priv/…` paths.
    let identity = Keypair::random();
    net.sdk()
        .unwrap()
        .signer(identity.clone())
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let secret = v1_record(
        net.homeserver_app().public_key(),
        &identity,
        "/pub/:rw,/priv/grant/:rw",
    );
    let held = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    let secret = held.clone().export_secret().await.unwrap();

    // An isolated stale burst: an independent import replaced the held bearer, then eight authenticated reads at once.
    // The SDK refreshes once, under its credential lock, and every read resends with the new bearer.
    held.clone()
        .put_text("/priv/grant/seed".into(), "seeded".into(), CancelToken::new())
        .await
        .unwrap();
    let _other = restore_with_client(secret.clone(), net.client().unwrap(), CancelToken::new())
        .await
        .unwrap();
    assert!(!held.bearer_accepted("/priv/grant/seed").await);
    let initial = mints(&counter).await;
    let sends = metric(&held.metrics.sends);
    // A start barrier, bounded, so the eight reads are in flight together and contend for the one refresh.
    let start_line = Arc::new(tokio::sync::Barrier::new(8));
    let mut tasks = vec![];
    for _ in 0..8 {
        let session = held.clone();
        let start_line = start_line.clone();
        tasks.push(tokio::spawn(async move {
            tokio::time::timeout(Duration::from_secs(10), start_line.wait())
                .await
                .expect("all eight readers start");
            session
                .get_text("/priv/grant/seed".into(), CancelToken::new())
                .await
        }));
    }
    for task in tasks {
        assert_eq!(task.await.unwrap(), Ok(Some("seeded".to_string())));
    }
    assert_eq!(mints(&counter).await - initial, 1);
    assert_eq!(metric(&held.metrics.sends) - sends, 8);
    assert_eq!(metric(&held.metrics.forces), 0);
    println!("BURST reads=8 invocations=8 mints=1 forces=0");

    // Eight writers, at most four PUTs in flight (the test homeserver's per-user upload limit), while the bearer is
    // replaced five times a second by a forced refresh and every two seconds by an independent import.
    let start = mints(&counter).await;
    let send_start = metric(&held.metrics.sends);
    let unauthorized_start = metric(&held.metrics.unauthorized);
    let retry_start = metric(&held.metrics.retries);
    let stop = Arc::new(AtomicBool::new(false));
    let writes = Arc::new(AtomicU64::new(0));
    let in_flight = Arc::new(tokio::sync::Semaphore::new(4));
    let mut writers = vec![];
    for n in 0..8 {
        let session = held.clone();
        let stop = stop.clone();
        let writes = writes.clone();
        let in_flight = in_flight.clone();
        writers.push(tokio::spawn(async move {
            let mut last = None;
            let mut i = 0u64;
            while !stop.load(SeqCst) {
                let value = format!("{n}:{i}");
                let permit = in_flight.acquire().await.unwrap();
                session
                    .clone()
                    .put_text(format!("/pub/grant/soak{n}"), value.clone(), CancelToken::new())
                    .await
                    .unwrap();
                drop(permit);
                writes.fetch_add(1, SeqCst);
                last = Some(value);
                i += 1;
            }
            (n, last)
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
    let mut finals = vec![];
    for writer in writers {
        finals.push(writer.await.unwrap());
    }
    let rotations = rotate.await.unwrap();
    let imports = imports.await.unwrap();
    let delta = mints(&counter).await - start;
    // Independent readback: each writer's last confirmed value is what the issuer holds.
    let reader = net.client().unwrap();
    for (n, last) in finals {
        let last = last.expect("every writer completed at least one write");
        assert_eq!(
            issuer_read(&reader, &held, &format!("/pub/grant/soak{n}")).await,
            Some(last)
        );
    }
    println!(
        "SOAK writes={} invocations={} residual_401s={} replays={} rotations={rotations} imports={imports} mints={delta} sdk_refreshes={} failed=0",
        metric(&writes),
        metric(&held.metrics.sends) - send_start,
        metric(&held.metrics.unauthorized) - unauthorized_start,
        metric(&held.metrics.retries) - retry_start,
        delta - rotations - imports,
    );
    assert!(delta >= rotations + imports);
    assert_eq!(metric(&held.metrics.forces), 0, "no replayable call forces a refresh");

    // A captured, already-replaced bearer is refused for real, and the extra invocation succeeds.
    let old = held.bearer().await;
    held.rotate().await.unwrap();
    let attempt = AtomicU64::new(0);
    held.replay(|| async {
        if attempt.fetch_add(1, SeqCst) == 0 {
            let response = held
                .session
                .client()
                .request_async(
                    pubky::Method::PUT,
                    held.transport_url("/pub/grant/stale").unwrap(),
                )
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
        assert_eq!(session.capabilities(), vec!["/pub/:rw".to_string()]);
        assert!(has_capabilities(session.capabilities(), "/pub/pubky.app/:rw".into()));
        session
            .clone()
            .put_text("/pub/grant/flow".into(), "ok".into(), CancelToken::new())
            .await
            .unwrap();
        // What the app saves, restored by a fresh client: same account, same capabilities, writes work.
        let saved = session.clone().export_secret().await.unwrap();
        assert!(saved.starts_with("pubky-grant-credential-"));
        let restored =
            restore_with_client(saved, net.client().unwrap(), CancelToken::new()).await.unwrap();
        assert_eq!(restored.pubky(), session.pubky());
        assert_eq!(restored.capabilities(), session.capabilities());
        restored
            .put_text("/pub/grant/flow".into(), "again".into(), CancelToken::new())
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
    )
    .await
    .unwrap();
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
        Err(AppError::RecordUnresolved)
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

    // Pages: the cursor is the last address of the previous page, as `listAll` in Swift passes it, and every address
    // carries the owner once.
    for name in ["a", "b", "c", "d", "e"] {
        held.clone()
            .put_text(format!("/pub/grant/pages/{name}"), name.into(), CancelToken::new())
            .await
            .unwrap();
    }
    let mut pages = vec![];
    let mut cursor = None;
    loop {
        let page = held
            .clone()
            .list(
                "/pub/grant/pages/".into(),
                StorageListOptions {
                    reverse: false,
                    shallow: false,
                    limit: Some(2),
                    cursor: cursor.clone(),
                },
                CancelToken::new(),
            )
            .await
            .unwrap();
        if page.is_empty() {
            break;
        }
        cursor = page.last().cloned();
        pages.push(page);
    }
    assert_eq!(
        pages,
        vec![
            vec![
                format!("pubky://{owner}/pub/grant/pages/a"),
                format!("pubky://{owner}/pub/grant/pages/b")
            ],
            vec![
                format!("pubky://{owner}/pub/grant/pages/c"),
                format!("pubky://{owner}/pub/grant/pages/d")
            ],
            vec![format!("pubky://{owner}/pub/grant/pages/e")],
        ]
    );
    for address in pages.iter().flatten() {
        assert_eq!(address.matches(&owner).count(), 1, "{address}");
    }

    // Swift's `listAll` as an account deletion runs it: pages of `limit` until a short or empty page, each cursor the
    // last address of the page before, private trees included; then one DELETE per listed address, and the tree is gone.
    for tree in ["/pub/grant/many/", "/priv/grant/many/"] {
        let mut written = vec![];
        for n in 0..7 {
            let path = format!("{tree}{}/{n:02}", if n % 2 == 0 { "even" } else { "odd" });
            held.clone()
                .put_text(path.clone(), "x".into(), CancelToken::new())
                .await
                .unwrap();
            written.push(format!("pubky://{owner}{path}"));
        }
        written.sort();
        let list_all = |limit: u16| {
            let held = held.clone();
            async move {
                let mut all: Vec<String> = vec![];
                let mut cursor: Option<String> = None;
                let mut requests = 0;
                loop {
                    requests += 1;
                    let page = match held
                        .clone()
                        .list(
                            tree.into(),
                            StorageListOptions {
                                reverse: false,
                                shallow: false,
                                limit: Some(limit),
                                cursor: cursor.clone(),
                            },
                            CancelToken::new(),
                        )
                        .await
                    {
                        Ok(page) => page,
                        Err(AppError::NotFound) => break,
                        Err(error) => panic!("{tree}: {error:?}"),
                    };
                    let full = page.len() == usize::from(limit);
                    all.extend(page);
                    if !full {
                        break;
                    }
                    cursor = all.last().cloned();
                }
                (all, requests)
            }
        };
        let (listed, requests) = list_all(3).await;
        assert_eq!(listed, written, "{tree}");
        assert_eq!(requests, 3, "{tree}: 3 + 3 + 1");
        for address in &listed {
            held.clone()
                .delete(address.clone(), CancelToken::new())
                .await
                .unwrap();
        }
        let (left, _) = list_all(3).await;
        assert!(left.is_empty(), "{tree}: {left:?}");
        for address in &listed {
            assert_eq!(
                held.clone()
                    .stats(address.clone(), CancelToken::new())
                    .await
                    .unwrap()
                    .map(|_| ()),
                None,
                "{address}"
            );
        }
    }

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

/// A legacy cookie session for a disposable account, the way the homeserver's own tests make one now that SDK 0.20 has
/// no cookie sign-up: a grant sign-up for the account, then `POST /session` with a signed `AuthToken`. Returns the secret
/// in the form an earlier build stored (`<pubky>:<cookie>`).
async fn legacy_cookie_secret(net: &EphemeralTestnet) -> String {
    let identity = Keypair::random();
    let signer = net.sdk().unwrap().signer(identity.clone());
    signer
        .signup(&net.homeserver_app().public_key(), None)
        .await
        .unwrap();
    let homeserver = net.homeserver_app().public_key().z32();
    let user = identity.public_key().z32();
    let token = pubky::AuthToken::sign(&identity, vec![pubky::Capability::root()]);
    let response = net
        .client()
        .unwrap()
        .request_async(
            pubky::Method::POST,
            reqwest::Url::parse(&format!("https://{homeserver}/session")).unwrap(),
        )
        .await
        .unwrap()
        .header("pubky-host", &user)
        .body(token.serialize())
        .send()
        .await
        .unwrap();
    assert!(response.status().is_success(), "{}", response.status());
    let cookie = response
        .headers()
        .get_all(reqwest::header::SET_COOKIE)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .filter_map(|value| value.split(';').next()?.split_once('='))
        .find(|(name, _)| *name == user)
        .map(|(_, value)| value.to_string())
        .expect("the homeserver set the session cookie");
    format!("{user}:{cookie}")
}

#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn legacy_cookie_revocation() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let secret = legacy_cookie_secret(&net).await;
    let cookie = pubky::Pubky::with_client(net.client().unwrap())
        .restore_session(&secret)
        .await
        .unwrap();
    // A cookie session is never held: a validation error, not a panic.
    assert!(matches!(
        AppSession::from_sdk(cookie).await,
        Err(AppError::Validation { .. })
    ));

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
    )
    .await
    .unwrap();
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

/// Writes, reads and listings go to the homeserver that issued the session, by its key, whatever the owner's PKARR record
/// says: missing, or pointing at a homeserver that does not exist. A fresh client, so no cached record helps.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn owned_requests_reach_the_issuer_without_the_owner_record() {
    use pubky::pkarr::SignedPacket;
    let net = testnet().await;
    let issuer = net.homeserver_app().public_key();
    for stale in [true, false] {
        let identity = Keypair::random();
        let held = signed_in_as(&net, identity.clone()).await;
        let secret = held.clone().export_secret().await.unwrap();
        let owner = identity.public_key();
        let signer = net.sdk().unwrap().signer(identity.clone());
        if stale {
            let nowhere = Keypair::random().public_key();
            signer.pkdns().publish_homeserver_force(Some(&nowhere)).await.unwrap();
        } else {
            let keypair = pubky::pkarr::Keypair::from_secret_key(&identity.secret());
            let empty = SignedPacket::builder().sign(&keypair).unwrap();
            net.client().unwrap().pkarr().publish(&empty).await.unwrap();
        }
        let fresh = net.client().unwrap();
        let record = pubky::Pubky::with_client(fresh.clone())
            .get_homeserver_of(&owner)
            .await
            .unwrap();
        assert_ne!(record, Some(issuer.clone()), "stale={stale}");

        let session = restore_with_client(secret, fresh.clone(), CancelToken::new())
            .await
            .unwrap();
        let path = "/pub/grant/routed";
        session
            .clone()
            .put_text(path.into(), "issuer".into(), CancelToken::new())
            .await
            .unwrap();
        assert_eq!(
            session.clone().get_text(path.into(), CancelToken::new()).await,
            Ok(Some("issuer".to_string()))
        );
        assert_eq!(issuer_read(&fresh, &session, path).await, Some("issuer".into()));
        // The HEAD before an upload (`stats`) reaches the issuer as the PUT does: absent first, then the stored file.
        assert_eq!(
            session
                .clone()
                .stats("/pub/grant/routed.bin".into(), CancelToken::new())
                .await
                .map(|stats| stats.is_some()),
            Ok(false),
            "stale={stale}"
        );
        let file = std::env::temp_dir().join(format!("grant-auth-routed-{}", std::process::id()));
        tokio::fs::write(&file, b"streamed").await.unwrap();
        session
            .clone()
            .put_file(
                "/pub/grant/routed.bin".into(),
                file.to_str().unwrap().into(),
                CancelToken::new(),
            )
            .await
            .unwrap();
        tokio::fs::remove_file(file).await.unwrap();
        assert_eq!(
            issuer_read(&fresh, &session, "/pub/grant/routed.bin").await,
            Some("streamed".into())
        );
        let stats = session
            .clone()
            .stats("/pub/grant/routed.bin".into(), CancelToken::new())
            .await
            .unwrap()
            .expect("the HEAD finds the file the PUT stored at the issuer");
        assert_eq!(stats.content_length, Some(8));
        assert_eq!(
            session
                .clone()
                .list(
                    "/pub/grant/".into(),
                    StorageListOptions {
                        reverse: false,
                        shallow: true,
                        limit: None,
                        cursor: None
                    },
                    CancelToken::new()
                )
                .await
                .unwrap()
                .len(),
            2
        );
        session
            .clone()
            .delete(path.into(), CancelToken::new())
            .await
            .unwrap();
        assert_eq!(issuer_read(&fresh, &session, path).await, None);
        println!("ISSUER_ROUTING owner_record={} writes=ok", if stale { "stale" } else { "missing" });
    }
}

/// The URL a write is checked against: path-addressed on a homeserver that advertises it, the legacy `/<path>` with a
/// `pubky-host` header on one that does not (here a key with no homeserver behind it, whose `/info` cannot answer).
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn write_urls_follow_the_issuers_addressing() {
    let net = testnet().await;
    let held = signed_in(&net).await;
    let owner = held.session.public_key();
    let client = net.client().unwrap();

    let request = client
        .request_async(pubky::Method::PUT, held.transport_url("/pub/grant/x").unwrap())
        .await
        .unwrap()
        .build()
        .unwrap();
    assert_eq!(request.url().path(), format!("/storage/{}/pub/grant/x", owner.z32()));

    let legacy_issuer = Keypair::random().public_key();
    let request = client
        .request_async(
            pubky::Method::PUT,
            issuer_transport_url(&owner, &legacy_issuer, "/pub/grant/x").unwrap(),
        )
        .await
        .unwrap()
        .build()
        .unwrap();
    assert_eq!(request.url().path(), "/pub/grant/x");
    assert_eq!(
        request.headers().get("pubky-host").unwrap(),
        owner.z32().as_str()
    );
}

/// Records an earlier build saved, as SDK 0.17.1 encoded them for a live grant: `pubky-grant-credential-v1` (a bare
/// grant, what the app's flows produced) and `pubky-grant-credential-v2` (a grant with its signed approval, which 0.17.1
/// exported for a session that kept one). SDK 0.20 restores each with one mint at a real homeserver, writes work, and
/// the record exports back unchanged. An incompatible record is `AuthRejected`, which signs out with the account's local
/// data kept.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn records_saved_by_an_earlier_build_restore() {
    let net = testnet().await;
    let counter = mint_counter().await;
    let homeserver = net.homeserver_app().public_key();
    for version in ["v1", "v2"] {
        let identity = Keypair::random();
        net.sdk()
            .unwrap()
            .signer(identity.clone())
            .signup(&homeserver, None)
            .await
            .unwrap();
        let record = if version == "v1" { v1_record } else { v2_record };
        let saved = record(homeserver.clone(), &identity, ENGINE_CAPS_FOR_TEST);
        assert!(saved.starts_with(&format!("pubky-grant-credential-{version}:")));
        let before = mints(&counter).await;
        let session = restore_with_client(saved.clone(), net.client().unwrap(), CancelToken::new())
            .await
            .unwrap();
        assert_eq!(mints(&counter).await - before, 1, "{version}");
        assert_eq!(session.pubky(), identity.public_key().z32());
        assert!(has_capabilities(session.capabilities(), ENGINE_CAPS_FOR_TEST.into()));
        session
            .clone()
            .put_text("/pub/social/v1/old-record".into(), version.into(), CancelToken::new())
            .await
            .unwrap();
        assert_eq!(
            issuer_read(&net.client().unwrap(), &session, "/pub/social/v1/old-record").await,
            Some(version.to_string())
        );
        assert_eq!(session.export_secret().await.unwrap(), saved, "{version}");

        let mut incompatible = vec![
            saved.replacen(&format!("pubky-grant-credential-{version}"), "pubky-grant-credential-v9", 1),
            saved.replacen(&homeserver.z32(), "not-a-key", 1),
        ];
        if version == "v2" {
            // An approval made for another grant, and one whose signature does not hold.
            let other = v2_record(homeserver.clone(), &identity, ENGINE_CAPS_FOR_TEST);
            let (kept, _) = saved.rsplit_once(':').unwrap();
            let (_, foreign) = other.rsplit_once(':').unwrap();
            incompatible.push(format!("{kept}:{foreign}"));
            let (unsigned, _) = saved.rsplit_once('.').unwrap();
            incompatible.push(format!("{unsigned}.{}", "A".repeat(86)));
        }
        for (n, record) in incompatible.into_iter().enumerate() {
            let before = mints(&counter).await;
            assert!(
                matches!(
                    restore_with_client(record, net.client().unwrap(), CancelToken::new()).await,
                    Err(AppError::AuthRejected)
                ),
                "{version} #{n}"
            );
            assert_eq!(mints(&counter).await, before, "{version} #{n}: refused before any exchange");
        }
    }
}

/// A sign-in or sign-up waiting on Ring when an earlier build was killed, as SDK 0.17.1 saved it: a bare-grant link
/// (no `af` or `epk`, which the app never asked for, and no `spk`, which 0.17.1 did not have) with
/// `approval_key_secret` as 0.17.1 wrote it (`null`), and without the field, as a state written before it existed. SDK 0.20
/// reopens each, gives back the link byte for byte, and the approval yields a working session that saves a `-v1` record.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn pending_flows_saved_by_an_earlier_build_reopen() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    let net = testnet().await;
    let _counter = mint_counter().await;
    let homeserver = net.homeserver_app().public_key();
    let relay = format!(
        "{}/inbox",
        net.http_relay().local_url().as_str().trim_end_matches('/')
    );
    for (signup, approval_key) in [(false, None), (false, Some("null")), (true, None), (true, Some("null"))] {
        let signer = net.sdk().unwrap().signer(Keypair::random());
        signer.signup(&homeserver, None).await.unwrap();
        let client_key = Keypair::random();
        let mut url = reqwest::Url::parse(if signup {
            "pubkyauth://signup_grant"
        } else {
            "pubkyauth://signin_grant"
        })
        .unwrap();
        // In 0.17.1's own order (`append_query_pairs`, then the x-callback), so the link must come back byte for byte.
        url.query_pairs_mut()
            .append_pair("caps", "/pub/grant/:rw")
            .append_pair("relay", &relay);
        if signup {
            url.query_pairs_mut().append_pair("hs", &homeserver.z32());
        }
        url.query_pairs_mut()
            .append_pair("cid", "pubky.app")
            .append_pair("cpk", &client_key.public_key().z32())
            .append_pair("secret", &URL_SAFE_NO_PAD.encode(rand_bytes()))
            .append_pair("x-success", "pubkyapp://auth/success?attempt=old");
        let mut state = serde_json::json!({
            "authorization_url": url.as_str(),
            "client_key_secret": client_key.secret(),
        });
        if let Some(value) = approval_key {
            state["approval_key_secret"] = serde_json::from_str(value).unwrap();
        }
        let label = format!("signup={signup} approval_key_secret={approval_key:?}");
        let flow = restore_flow_with_client(state.to_string(), net.client().unwrap())
            .await
            .unwrap();
        let reopened = flow.clone().authorization_url().await.unwrap();
        assert_eq!(reopened, url.as_str(), "{label}");
        signer.approve_auth(&reopened).await.unwrap();
        let session = tokio::time::timeout(Duration::from_secs(15), flow.approve(CancelToken::new()))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(session.capabilities(), vec!["/pub/grant/:rw".to_string()], "{label}");
        session
            .clone()
            .put_text("/pub/grant/reopened".into(), "ok".into(), CancelToken::new())
            .await
            .unwrap();
        assert!(session.export_secret().await.unwrap().starts_with("pubky-grant-credential-v1:"));
    }
}

fn rand_bytes() -> [u8; 32] {
    Keypair::random().secret()
}

const ENGINE_CAPS_FOR_TEST: &str = crate::social_v1_engine::ENGINE_CAPS;

/// How a writer's attempts ended. `after` is the first attempt that started once `sign_out` had returned (the flag is
/// read before each attempt and set only after `sign_out` returns); every earlier attempt counts as before, in flight or
/// not.
#[derive(Debug, Default)]
struct WriterRun {
    ok_before: u64,
    rejected_before: u64,
    after: Option<Result<()>>,
}

/// Cancelling a replayable call returns `Cancelled` and leaves the session usable. Signing out while four writers run:
/// an attempt that started before the sign-out returned may finish either way, Ok or a refused refresh (`AuthRejected`);
/// a fresh attempt started after it, by every writer, is `AuthRejected`, never the retryable `Unauthorized`; and the
/// grant cannot be restored.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn cancellation_and_sign_out_race() {
    let net = testnet().await;
    let _counter = mint_counter().await;
    let held = signed_in(&net).await;
    let secret = held.clone().export_secret().await.unwrap();

    let cancelled = CancelToken::new();
    cancelled.cancel();
    assert_eq!(
        held.clone()
            .put_text("/pub/grant/cancelled".into(), "x".into(), cancelled)
            .await,
        Err(AppError::Cancelled)
    );
    let racing = CancelToken::new();
    let call = {
        let held = held.clone();
        let racing = racing.clone();
        tokio::spawn(async move {
            held.get_text("/pub/grant/cancelled".into(), racing).await
        })
    };
    racing.cancel();
    assert!(matches!(
        call.await.unwrap(),
        Err(AppError::Cancelled) | Ok(None)
    ));
    held.clone()
        .put_text("/pub/grant/after".into(), "ok".into(), CancelToken::new())
        .await
        .unwrap();

    // `ready` counts writers with a confirmed write; `signed_out` flips once `sign_out` has returned. Every wait is bounded.
    const BOUND: Duration = Duration::from_secs(30);
    let (ready, mut all_ready) = tokio::sync::watch::channel(0usize);
    let ready = Arc::new(ready);
    let (signed_out, signed_out_rx) = tokio::sync::watch::channel(false);
    let mut writers = vec![];
    for n in 0..4 {
        let session = held.clone();
        let ready = ready.clone();
        let mut signed_out = signed_out_rx.clone();
        writers.push(tokio::spawn(async move {
            let mut run = WriterRun::default();
            loop {
                let after = *signed_out.borrow();
                let result = session
                    .clone()
                    .put_text(format!("/pub/grant/race{n}"), "x".into(), CancelToken::new())
                    .await;
                if after {
                    run.after = Some(result);
                    return run;
                }
                match result {
                    Ok(()) => {
                        if run.ok_before == 0 {
                            ready.send_modify(|count| *count += 1);
                        }
                        run.ok_before += 1;
                    }
                    // In flight while the grant went: the next attempt is a fresh one, once `sign_out` has returned.
                    Err(AppError::AuthRejected) => {
                        run.rejected_before += 1;
                        tokio::time::timeout(BOUND, signed_out.wait_for(|done| *done))
                            .await
                            .expect("sign-out returns")
                            .unwrap();
                    }
                    Err(error) => panic!("writer {n} before sign-out: {error:?}"),
                }
            }
        }));
    }
    tokio::time::timeout(BOUND, all_ready.wait_for(|count| *count == 4))
        .await
        .expect("every writer confirms a write")
        .unwrap();
    held.clone().sign_out(CancelToken::new()).await.unwrap();
    signed_out.send(true).unwrap();
    for (n, writer) in writers.into_iter().enumerate() {
        let run = tokio::time::timeout(BOUND, writer)
            .await
            .expect("the writer stops")
            .unwrap();
        println!(
            "RACE writer={n} ok_before={} rejected_before={} after={:?}",
            run.ok_before, run.rejected_before, run.after
        );
        assert!(run.ok_before > 0);
        assert_eq!(run.after, Some(Err(AppError::AuthRejected)), "writer {n}");
    }
    assert!(matches!(
        restore_with_client(secret, net.client().unwrap(), CancelToken::new()).await,
        Err(AppError::AuthRejected)
    ));
}

/// Discovery and transport proofs (docs/networking.md).
mod networking;

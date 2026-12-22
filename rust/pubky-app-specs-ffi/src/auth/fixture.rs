//! The real SDK and `AppSession` against a loopback homeserver that counts what reaches it.
//!
//! The fixture serves PubkyTLS on 127.0.0.1 with its own key, and the client finds it through a PKARR record primed in
//! the client's cache: no DHT, no relay, nothing leaves the machine and no Postgres is needed. Every request is counted
//! where it arrives, so these tests assert real HTTP traffic (storage requests, grant mints and the bearer each carried),
//! never a figure worked out from how often the crate called the SDK. `/info` is answered and not counted. Every key,
//! grant and bearer is made up for the run and nothing is printed.

use super::*;
use pubky::{
    pkarr::{self, dns::rdata::SVCB},
    ClientId, GrantClaims, GrantSessionInfo, GrantSessionResponse, Keypair,
};
use std::{
    collections::{HashMap, VecDeque},
    num::NonZeroUsize,
    sync::Mutex as StdMutex,
};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};

/// One storage request as the fixture received it.
#[derive(Debug, Clone, PartialEq)]
struct Received {
    method: String,
    path: String,
    bearer: Option<String>,
}

#[derive(Default)]
struct State {
    storage: Vec<Received>,
    /// Every `POST /auth/grant/session`, answered or refused.
    mints: u64,
    /// The bearer each answered mint handed out, in order.
    tokens: Vec<String>,
    refuse_mints: bool,
    /// Statuses for the next storage requests, or `NO_ANSWER`. Once it is empty, storage answers as a homeserver would.
    script: VecDeque<u16>,
    /// This many of the next mints are carried out and counted, and their connection closed without an answer.
    lose_mints: u64,
    /// Answers leave the connection open for the client's next request, as a homeserver's do.
    keep_alive: bool,
    files: HashMap<String, Vec<u8>>,
    /// Anything that is neither storage, a mint nor `/info`.
    unexpected: Vec<String>,
}

/// In `State::script`: the request is received and its connection closed cleanly without an answer.
const NO_ANSWER: u16 = 0;

struct Homeserver {
    key: Keypair,
    state: Arc<StdMutex<State>>,
    server: tokio::task::JoinHandle<()>,
}

impl Drop for Homeserver {
    fn drop(&mut self) {
        self.server.abort();
    }
}

impl Homeserver {
    fn with<T>(&self, f: impl FnOnce(&mut State) -> T) -> T {
        f(&mut self.state.lock().unwrap())
    }

    fn storage(&self) -> Vec<Received> {
        self.with(|state| state.storage.clone())
    }

    fn mints(&self) -> u64 {
        self.with(|state| state.mints)
    }

    fn token(&self, n: usize) -> Option<String> {
        self.with(|state| state.tokens.get(n).cloned())
    }
}

/// Starts the fixture and a client that resolves it from a primed cache only.
async fn start() -> (Homeserver, PubkyHttpClient) {
    let key = Keypair::random();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let state = Arc::new(StdMutex::new(State::default()));
    let acceptor = tokio_rustls::TlsAcceptor::from(Arc::new(key.to_rpk_rustls_server_config()));
    let server = {
        let state = state.clone();
        let issuer = key.public_key();
        tokio::spawn(async move {
            while let Ok((socket, _)) = listener.accept().await {
                let acceptor = acceptor.clone();
                let state = state.clone();
                let issuer = issuer.clone();
                tokio::spawn(async move {
                    if let Ok(stream) = acceptor.accept(socket).await {
                        serve(stream, &state, &issuer).await;
                    }
                });
            }
        })
    };

    // The issuer's record: one direct endpoint, on loopback. With no ICANN endpoint the SDK takes PubkyTLS, which only
    // trusts the raw public key the record names.
    let mut direct = SVCB::new(1, ".".try_into().unwrap());
    direct.set_port(port);
    let packet = pkarr::SignedPacket::builder()
        .https(".".try_into().unwrap(), direct, 3600)
        .address(
            ".".try_into().unwrap(),
            std::net::Ipv4Addr::LOCALHOST.into(),
            3600,
        )
        .sign(&key)
        .unwrap();
    let cache = Arc::new(pkarr::InMemoryCache::new(NonZeroUsize::new(8).unwrap()));
    let pkarr_key: &pkarr::Keypair = &key;
    pkarr::Cache::put(cache.as_ref(), &pkarr_key.public_key().into(), &packet);
    let mut builder = PubkyHttpClient::builder();
    builder.pkarr(|pkarr| {
        // A relay nobody listens on: a cache miss fails at once instead of reaching a network.
        pkarr
            .no_default_network()
            .relays(&["http://127.0.0.1:1"])
            .unwrap()
            .cache(cache)
    });
    (Homeserver { key, state, server }, builder.build().unwrap())
}

/// A chunked body (RFC 9112 7.1), without trailers. `None` when the connection ends early or the framing is wrong.
pub(super) async fn read_chunked<R>(stream: &mut R) -> Option<Vec<u8>>
where
    R: tokio::io::AsyncBufRead + Unpin,
{
    let mut body = vec![];
    loop {
        let mut line = String::new();
        if stream.read_line(&mut line).await.ok()? == 0 {
            return None;
        }
        let size = usize::from_str_radix(line.trim_end().split(';').next()?, 16).ok()?;
        let mut chunk = vec![0; size + 2];
        stream.read_exact(&mut chunk).await.ok()?;
        if size == 0 {
            return Some(body);
        }
        body.extend_from_slice(&chunk[..size]);
    }
}

async fn serve<S>(stream: S, state: &StdMutex<State>, issuer: &pubky::PublicKey)
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    let mut stream = BufReader::new(stream);
    while serve_one(&mut stream, state, issuer).await {}
    let _ = stream.shutdown().await;
}

/// One request and its answer. Whether the connection stays open for another.
async fn serve_one<S>(
    stream: &mut BufReader<S>,
    state: &StdMutex<State>,
    issuer: &pubky::PublicKey,
) -> bool
where
    S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin,
{
    let mut head = vec![];
    loop {
        let mut line = String::new();
        if stream.read_line(&mut line).await.unwrap_or(0) == 0 {
            return false;
        }
        if line == "\r\n" {
            break;
        }
        head.push(line.trim_end().to_string());
    }
    let mut request = head[0].split(' ');
    let method = request.next().unwrap_or_default().to_string();
    let target = request.next().unwrap_or_default().to_string();
    let header = |name: &str| {
        head[1..].iter().find_map(|line| {
            let (key, value) = line.split_once(':')?;
            key.eq_ignore_ascii_case(name)
                .then(|| value.trim().to_string())
        })
    };
    // A streamed upload (`put_file`) arrives chunked; everything else with a Content-Length.
    let body =
        if header("transfer-encoding").is_some_and(|value| value.eq_ignore_ascii_case("chunked")) {
            match read_chunked(stream).await {
                Some(body) => body,
                None => return false,
            }
        } else {
            let length = header("content-length").map_or(0, |value| value.parse().unwrap());
            let mut body = vec![0; length];
            if stream.read_exact(&mut body).await.is_err() {
                return false;
            }
            body
        };
    let bearer =
        header("authorization").and_then(|value| value.strip_prefix("Bearer ").map(str::to_string));

    let keep_alive = state.lock().unwrap().keep_alive;
    let (status, answer) = {
        let mut state = state.lock().unwrap();
        if method == "GET" && target == "/info" {
            (200, br#"{"features":["path-addressed-storage"]}"#.to_vec())
        } else if method == "POST" && target == "/auth/grant/session" {
            state.mints += 1;
            if state.refuse_mints {
                (401, Vec::new())
            } else {
                let proof: serde_json::Value = serde_json::from_slice(&body).unwrap();
                let claims = GrantClaims::decode(proof["grant"].as_str().unwrap()).unwrap();
                let now = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap()
                    .as_secs();
                let token = format!("fixture-bearer-{}", state.mints);
                state.tokens.push(token.clone());
                let response = GrantSessionResponse {
                    token,
                    session: GrantSessionInfo {
                        homeserver: issuer.clone(),
                        pubky: claims.iss,
                        client_id: claims.client_id,
                        capabilities: claims.caps,
                        grant_id: claims.jti,
                        token_expires_at: now + 3600,
                        grant_expires_at: claims.exp,
                        created_at: now,
                    },
                };
                if state.lose_mints > 0 {
                    state.lose_mints -= 1;
                    (NO_ANSWER, Vec::new())
                } else {
                    (200, serde_json::to_vec(&response).unwrap())
                }
            }
        } else if target.starts_with("/storage/") {
            state.storage.push(Received {
                method: method.clone(),
                path: target.clone(),
                bearer,
            });
            match state.script.pop_front() {
                Some(status) => (status, Vec::new()),
                None => match method.as_str() {
                    "GET" => match state.files.get(&target) {
                        Some(bytes) => (200, bytes.clone()),
                        None => (404, Vec::new()),
                    },
                    "HEAD" => match state.files.contains_key(&target) {
                        true => (200, Vec::new()),
                        false => (404, Vec::new()),
                    },
                    "DELETE" => match state.files.remove(&target) {
                        Some(_) => (204, Vec::new()),
                        None => (404, Vec::new()),
                    },
                    "PUT" => {
                        state.files.insert(target, body);
                        (201, Vec::new())
                    }
                    _ => (405, Vec::new()),
                },
            }
        } else {
            state.unexpected.push(format!("{method} {target}"));
            (404, Vec::new())
        }
    };
    if status == NO_ANSWER {
        return false;
    }
    let connection = if keep_alive { "keep-alive" } else { "close" };
    let _ = stream
        .write_all(
            format!(
                "HTTP/1.1 {status} Fixture\r\nContent-Length: {}\r\nContent-Type: application/json\r\nConnection: {connection}\r\n\r\n",
                answer.len()
            )
            .as_bytes(),
        )
        .await;
    stream.write_all(&answer).await.is_ok() && stream.flush().await.is_ok() && keep_alive
}

/// A `pubky-grant-credential-v1` secret as SDK 0.17.1 encoded it: `v1:<issuer>:<proof-of-possession secret>:<grant JWS>`,
/// for a grant of `caps` that is live for an hour.
pub(super) fn v1_record(issuer: pubky::PublicKey, identity: &Keypair, caps: &str) -> String {
    let (pop, grant) = grant_for(identity, caps);
    format!(
        "pubky-grant-credential-v1:{}:{}:{grant}",
        issuer.z32(),
        b64(&pop.secret()),
    )
}

/// A `pubky-grant-credential-v2` secret as SDK 0.17.1 encoded it for a session that kept a signed approval:
/// `v2:<issuer>:<proof-of-possession secret>:<grant JWS>:<approval JWS>`. The approval is 0.17.1's
/// `GrantApprovalEnvelope` (`{"version":"v1","grant":…,"encryption_keys":{"version":"v1","keys":[]}}`, fields in that
/// order) signed by the user as `pubky-grant-approval`, built here byte for byte as that version's `sign_jws` does. The
/// app's capabilities have no `e` scope, so its key bundle is empty.
pub(super) fn v2_record(issuer: pubky::PublicKey, identity: &Keypair, caps: &str) -> String {
    #[derive(serde::Serialize)]
    struct Bundle {
        version: &'static str,
        keys: [(); 0],
    }
    #[derive(serde::Serialize)]
    struct Envelope<'a> {
        version: &'static str,
        grant: &'a str,
        encryption_keys: Bundle,
    }
    let (pop, grant) = grant_for(identity, caps);
    let header = serde_json::json!({ "alg": "EdDSA", "typ": "pubky-grant-approval" });
    let envelope = Envelope {
        version: "v1",
        grant: &grant,
        encryption_keys: Bundle {
            version: "v1",
            keys: [],
        },
    };
    let input = format!(
        "{}.{}",
        b64(&serde_json::to_vec(&header).unwrap()),
        b64(&serde_json::to_vec(&envelope).unwrap())
    );
    let signature = identity.sign(input.as_bytes()).to_bytes();
    format!(
        "pubky-grant-credential-v2:{}:{}:{grant}:{input}.{}",
        issuer.z32(),
        b64(&pop.secret()),
        b64(&signature),
    )
}

fn b64(bytes: &[u8]) -> String {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    URL_SAFE_NO_PAD.encode(bytes)
}

fn grant_for(identity: &Keypair, caps: &str) -> (Keypair, String) {
    let pop = Keypair::random();
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();
    let grant = GrantClaims {
        iss: identity.public_key(),
        client_id: ClientId::new("pubky.app").unwrap(),
        caps: caps.split(',').map(|cap| cap.parse().unwrap()).collect(),
        cnf: pop.public_key(),
        jti: pubky::GrantId::generate(),
        iat: now,
        exp: now + 3600,
    }
    .sign(identity, pubky::GRANT_JWS_TYP);
    (pop, grant)
}

const PATH: &str = "/priv/fixture/note";

/// A held session on a fresh fixture: one mint, the restore's, before the scenario starts.
async fn held() -> (Homeserver, Arc<AppSession>, String) {
    let (homeserver, client) = start().await;
    let identity = Keypair::random();
    let secret = v1_record(homeserver.key.public_key(), &identity, "/priv/fixture/:rw");
    let session = restore_with_client(secret, client, CancelToken::new())
        .await
        .unwrap();
    assert_eq!(homeserver.mints(), 1);
    assert!(homeserver.storage().is_empty());
    let storage_path = format!("/storage/{}{PATH}", identity.public_key().z32());
    (homeserver, session, storage_path)
}

#[derive(Clone, Copy, Debug)]
enum Call {
    GetText,
    PutText,
}

async fn call(session: &Arc<AppSession>, call: Call) -> Result<Option<String>> {
    match call {
        Call::GetText => {
            session
                .clone()
                .get_text(PATH.into(), CancelToken::new())
                .await
        }
        Call::PutText => session
            .clone()
            .put_text(PATH.into(), "written".into(), CancelToken::new())
            .await
            .map(|()| None),
    }
}

/// What the fixture saw: each storage request's method and path, and the bearer it carried by mint number (0 is the
/// restore's).
fn seen(homeserver: &Homeserver, storage_path: &str, call: Call) -> Vec<usize> {
    let method = match call {
        Call::GetText => "GET",
        Call::PutText => "PUT",
    };
    homeserver
        .storage()
        .iter()
        .map(|received| {
            assert_eq!(received.method, method);
            assert_eq!(received.path, storage_path);
            let bearer = received
                .bearer
                .as_deref()
                .expect("every storage request carries a bearer");
            (0..)
                .take_while(|n| homeserver.token(*n).is_some())
                .find(|n| homeserver.token(*n).as_deref() == Some(bearer))
                .expect("the bearer is one the fixture minted")
        })
        .collect()
}

/// A replayable call on a real grant session: storage requests and refreshes counted at the homeserver.
///
/// - One 401: the SDK refreshes once and resends with the new bearer. 2 storage requests, 1 refresh.
/// - A 401 that outlives the SDK's resend: the crate invokes the SDK once more, which sends with the bearer it now
///   holds and succeeds. 3 storage requests, 1 refresh.
/// - A 401 on every send while every refresh succeeds: two invocations, each a send, a refresh and a resend, then the
///   retryable `Unauthorized`. 4 storage requests, 2 refreshes.
/// - A refresh the homeserver refuses: `AuthRejected` after the first storage request, and nothing more is sent.
#[tokio::test(flavor = "multi_thread")]
async fn replayable_calls_counted_at_the_homeserver() {
    for call_kind in [Call::GetText, Call::PutText] {
        // statuses scripted for the storage requests, refuse the refresh, result, bearers seen (by mint), refreshes
        let scenarios: Vec<(Vec<u16>, bool, Result<()>, Vec<usize>, u64)> = vec![
            (vec![401], false, Ok(()), vec![0, 1], 1),
            (vec![401, 401], false, Ok(()), vec![0, 1, 1], 1),
            (
                vec![401; 8],
                false,
                Err(AppError::Unauthorized),
                vec![0, 1, 1, 2],
                2,
            ),
            (vec![401; 8], true, Err(AppError::AuthRejected), vec![0], 1),
        ];
        for (script, refuse, expected, bearers, refreshes) in scenarios {
            let label = format!("{call_kind:?} script={script:?} refuse={refuse}");
            let (homeserver, session, storage_path) = held().await;
            homeserver.with(|state| {
                state.script = script.into();
                state.refuse_mints = refuse;
                state.files.insert(storage_path.clone(), b"seeded".to_vec());
            });
            let result = tokio::time::timeout(Duration::from_secs(30), call(&session, call_kind))
                .await
                .unwrap();
            match (&expected, call_kind) {
                (Ok(()), Call::GetText) => assert_eq!(result, Ok(Some("seeded".into())), "{label}"),
                (Ok(()), Call::PutText) => assert_eq!(result, Ok(None), "{label}"),
                (Err(error), _) => assert_eq!(result, Err(error.clone()), "{label}"),
            }
            assert_eq!(
                seen(&homeserver, &storage_path, call_kind),
                bearers,
                "{label}"
            );
            assert_eq!(homeserver.mints() - 1, refreshes, "{label}");
            homeserver.with(|state| {
                assert!(
                    state.unexpected.is_empty(),
                    "{label}: {:?}",
                    state.unexpected
                )
            });
            // A write landed only when the call succeeded.
            let stored = homeserver.with(|state| state.files.get(&storage_path).cloned());
            let written = matches!(call_kind, Call::PutText) && expected.is_ok();
            let expected_bytes: &[u8] = if written { b"written" } else { b"seeded" };
            assert_eq!(stored.as_deref(), Some(expected_bytes), "{label}");
            // Nothing arrives later: the call is over when it returns.
            tokio::time::sleep(Duration::from_millis(50)).await;
            assert_eq!(homeserver.storage().len(), bearers.len(), "{label}");
        }
    }
}

/// A stale streamed upload whose next request is lost: the homeserver answers a 401, leaves the connection open, and then
/// closes it without answering what the client sends next. That is no answer about the grant or the file, so the upload
/// goes on and is stored once, whether the lost request was the forced refresh or the next send.
#[tokio::test(flavor = "multi_thread")]
async fn a_stale_upload_survives_a_connection_closed_under_its_next_request() {
    // what is lost, storage script, mints whose answer is lost, bearers the homeserver saw (by mint), mints, forces
    let scenarios = [
        // The second 401 forces a refresh, which is carried out and never answered. The next send refreshes again first.
        ("the refresh", vec![401, 401], 1, vec![0, 0, 2], 2, 0),
        // The second send is lost instead: the third goes out after the forced refresh.
        ("the next send", vec![401, NO_ANSWER], 0, vec![0, 0, 1], 1, 1),
    ];
    let file =
        std::env::temp_dir().join(format!("grant-auth-fixture-stale-{}", std::process::id()));
    tokio::fs::write(&file, vec![7; 16 << 10]).await.unwrap();
    for (lost, script, lose_mints, bearers, refreshes, forces) in scenarios {
        let (homeserver, session, storage_path) = held().await;
        homeserver.with(|state| {
            state.keep_alive = true;
            state.script = script.into();
            state.lose_mints = lose_mints;
        });
        let result = tokio::time::timeout(
            Duration::from_secs(30),
            session.clone().put_file(
                PATH.into(),
                file.to_str().unwrap().into(),
                CancelToken::new(),
            ),
        )
        .await
        .unwrap();
        assert_eq!(result, Ok(()), "{lost}");
        assert_eq!(
            seen(&homeserver, &storage_path, Call::PutText),
            bearers,
            "{lost}"
        );
        assert_eq!(homeserver.mints() - 1, refreshes, "{lost}");
        let forced = session.metrics.forces.load(std::sync::atomic::Ordering::SeqCst);
        assert_eq!(forced, forces, "{lost}");
        homeserver.with(|state| {
            assert!(state.unexpected.is_empty(), "{lost}: {:?}", state.unexpected);
            assert_eq!(state.files.get(&storage_path), Some(&vec![7; 16 << 10]), "{lost}");
        });
    }
    tokio::fs::remove_file(file).await.unwrap();
}

/// No refresh gets through any more, as on a phone that lost its network during the forced one: one more send, in which
/// the SDK only tries the refresh again and no upload leaves, then the retryable `Network`. Not the whole budget.
#[tokio::test(flavor = "multi_thread")]
async fn refreshes_that_never_get_through_cost_one_more_send() {
    let (homeserver, session, storage_path) = held().await;
    homeserver.with(|state| {
        state.script = vec![401; 8].into();
        state.lose_mints = u64::MAX;
    });
    let file = std::env::temp_dir().join(format!("grant-auth-fixture-gone-{}", std::process::id()));
    tokio::fs::write(&file, b"x").await.unwrap();
    let result = tokio::time::timeout(
        Duration::from_secs(30),
        session.clone().put_file(
            PATH.into(),
            file.to_str().unwrap().into(),
            CancelToken::new(),
        ),
    )
    .await
    .unwrap();
    assert_eq!(result, Err(AppError::Network));
    assert_eq!(seen(&homeserver, &storage_path, Call::PutText), [0, 0]);
    assert_eq!(homeserver.mints() - 1, 2);
    let sends = session.metrics.sends.load(std::sync::atomic::Ordering::SeqCst);
    assert_eq!(sends, 3);
    tokio::fs::remove_file(file).await.unwrap();
}

/// The HEAD before an upload and the upload itself, on a homeserver whose record has only a direct (PubkyTLS) endpoint:
/// no ICANN host, so nothing but the SDK could reach it. The SDK's `stats` reports a 404 and a 410 as absent and nothing
/// else: every other status is an error, which the app treats as "there" (never rolled back). Counted at the homeserver.
#[tokio::test(flavor = "multi_thread")]
async fn media_head_and_put_on_a_direct_only_homeserver() {
    const MEDIA: &str = "/priv/fixture/files/0035Q4D3H1SF0.jpg";
    let (homeserver, session, _) = held().await;
    let owner = session.pubky();
    let storage_path = format!("/storage/{owner}{MEDIA}");
    let address = format!("pubky://{owner}{MEDIA}");
    let head = |cancel: Arc<CancelToken>| {
        let session = session.clone();
        let address = address.clone();
        async move {
            tokio::time::timeout(Duration::from_secs(30), session.stats(address, cancel))
                .await
                .unwrap()
                .map(|stats| stats.is_some())
        }
    };

    // Absent: nothing stored (404), or a 410.
    assert_eq!(head(CancelToken::new()).await, Ok(false));
    homeserver.with(|state| state.script = [410].into());
    assert_eq!(head(CancelToken::new()).await, Ok(false));
    // A 401 the SDK clears with one refresh and resend, still absent.
    homeserver.with(|state| state.script = [401].into());
    assert_eq!(head(CancelToken::new()).await, Ok(false));
    assert_eq!(homeserver.mints(), 2);

    // Every other answer is an error, never "absent".
    for (status, expected) in [
        (500, AppError::Server { status: 500 }),
        (503, AppError::Server { status: 503 }),
        (400, AppError::Server { status: 400 }),
        (403, AppError::Forbidden),
        (429, AppError::RateLimited),
    ] {
        homeserver.with(|state| state.script = [status].into());
        assert_eq!(head(CancelToken::new()).await, Err(expected), "{status}");
    }
    homeserver.with(|state| state.script = vec![401; 8].into());
    assert_eq!(head(CancelToken::new()).await, Err(AppError::Unauthorized));
    homeserver.with(|state| state.script.clear());
    // A cancelled HEAD sends nothing.
    let before = homeserver.storage().len();
    let cancel = CancelToken::new();
    cancel.cancel();
    assert_eq!(head(cancel).await, Err(AppError::Cancelled));
    assert_eq!(homeserver.storage().len(), before);

    // The PUT goes to the same homeserver, streamed; the next HEAD finds the file.
    let file =
        std::env::temp_dir().join(format!("grant-auth-fixture-media-{}", std::process::id()));
    let payload = b"\xff\xd8\xff\xe0\0\x10JFIF\0\xff\xd9";
    tokio::fs::write(&file, payload).await.unwrap();
    session
        .clone()
        .put_file(
            address.clone(),
            file.to_str().unwrap().into(),
            CancelToken::new(),
        )
        .await
        .unwrap();
    tokio::fs::remove_file(&file).await.unwrap();
    assert_eq!(head(CancelToken::new()).await, Ok(true));
    assert_eq!(
        homeserver.with(|state| state.files.get(&storage_path).cloned()),
        Some(payload.to_vec())
    );

    // A rollback DELETE, then absent again.
    session
        .clone()
        .delete(address.clone(), CancelToken::new())
        .await
        .unwrap();
    assert_eq!(head(CancelToken::new()).await, Ok(false));

    let received = homeserver.storage();
    assert!(
        received.iter().all(|request| request.path == storage_path),
        "{received:?}"
    );
    assert_eq!(
        received
            .iter()
            .map(|request| request.method.as_str())
            .collect::<Vec<_>>(),
        [
            vec!["HEAD"; 2],
            vec!["HEAD"; 2],
            vec!["HEAD"; 5],
            vec!["HEAD"; 4],
            vec!["PUT", "HEAD", "DELETE", "HEAD"],
        ]
        .concat()
    );
    homeserver.with(|state| assert!(state.unexpected.is_empty(), "{:?}", state.unexpected));
}

/// The synthetic 0.17.1 records are what SDK 0.20 reads as such, offline: a v2 record carries a signed approval bound to
/// its grant, with the empty key bundle of the app's capabilities, and a v1 record carries none.
#[test]
fn synthetic_earlier_build_records_decode_offline() {
    let identity = Keypair::random();
    let issuer = Keypair::random().public_key();
    let caps = crate::social_v1_engine::ENGINE_CAPS;
    let (claims, keys) = pubky::GrantCredential::restore_encryption_keys(&v2_record(
        issuer.clone(),
        &identity,
        caps,
    ))
    .unwrap()
    .expect("a v2 record carries its approval");
    assert_eq!(claims.iss, identity.public_key());
    assert_eq!(claims.client_id, ClientId::new("pubky.app").unwrap());
    assert_eq!(keys.scopes().len(), 0);
    assert!(
        pubky::GrantCredential::restore_encryption_keys(&v1_record(issuer, &identity, caps))
            .unwrap()
            .is_none()
    );
}

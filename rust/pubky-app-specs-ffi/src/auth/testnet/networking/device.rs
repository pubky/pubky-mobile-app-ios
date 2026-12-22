//! A testnet for a device: a homeserver, relays and a signer that exist only while `serve` runs, for the Android app's
//! account code on an emulator (`scripts/ci-android-emulator.sh testnet`, android/README.md, "The account against a
//! testnet").
//!
//! The device reaches it over `adb reverse`, which carries TCP only and keeps the port numbers. So the device asks one
//! PKARR relay and no DHT node, and every address it is given is 127.0.0.1. The homeserver's record names the port of a
//! [`Gate`] in front of it, which can cut the homeserver off without losing anything it holds.
//!
//! `serve` is `#[ignore]`d: it is a service, not a test. The test below it drives the same service over the same socket
//! with a client configured as the device's is.

use super::*;
use crate::network::{DiscoveryMode, Policy};
use pubky::{deep_links::DeepLink, GrantManager, PubkySession};
use std::sync::OnceLock;
use tokio::{
    net::{TcpListener, TcpStream},
    sync::watch,
};

/// Who the app's grants are issued to (`SignInPolicy.clientId`), and who the service's own session is.
const APP_CLIENT: &str = "pubky.app";
const ADMIN_CLIENT: &str = "testnet.admin";

/// What `account` writes. The device's test expects the same (`TestnetAccountTest`).
const SETTINGS_PATH: &str = "/priv/app.pubky/v1/settings.json";
const SETTINGS: &str = r#"{"privacy":{"blurCensored":false},"updatedAt":1,"version":1}"#;

/// A TCP forwarder on 127.0.0.1 in front of the homeserver. While it is offline its port stays bound and every
/// connection is closed at once, those that were open included.
struct Gate {
    port: u16,
    upstream: Arc<OnceLock<SocketAddr>>,
    online: watch::Sender<bool>,
    /// Connections being forwarded.
    open: Arc<AtomicU64>,
    server: tokio::task::JoinHandle<()>,
}

impl Drop for Gate {
    fn drop(&mut self) {
        self.server.abort();
    }
}

impl Gate {
    /// Bound before the homeserver exists, because the homeserver's record names this port.
    async fn bind() -> Self {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let upstream = Arc::new(OnceLock::new());
        let open = Arc::new(AtomicU64::new(0));
        let (online, state) = watch::channel(true);
        let server = {
            let (upstream, open) = (upstream.clone(), open.clone());
            tokio::spawn(async move {
                while let Ok((mut device, _)) = listener.accept().await {
                    let mut state = state.clone();
                    let Some(upstream) = upstream.get().copied() else {
                        continue;
                    };
                    // Counted before the state is read, so `set` sees this connection or this connection sees `set`.
                    open.fetch_add(1, SeqCst);
                    let open = open.clone();
                    tokio::spawn(async move {
                        if *state.borrow_and_update() {
                            tokio::select! {
                                _ = state.wait_for(|online| !online) => {}
                                _ = async {
                                    if let Ok(mut homeserver) = TcpStream::connect(upstream).await {
                                        let _ = tokio::io::copy_bidirectional(&mut device, &mut homeserver).await;
                                    }
                                } => {}
                            }
                        }
                        drop(device);
                        open.fetch_sub(1, SeqCst);
                    });
                }
            })
        };
        Self {
            port,
            upstream,
            online,
            open,
            server,
        }
    }

    /// Returns once it holds: offline, when no connection is left.
    async fn set(&self, online: bool) {
        self.online.send_replace(online);
        while !online && self.open.load(SeqCst) > 0 {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }
}

/// The account the commands are about, and the service's own root session on it.
struct Account {
    identity: Keypair,
    /// The one account it muted.
    muted: String,
    admin: PubkySession,
}

/// The homeserver's bearer lookups, held up: a lock on the table it looks every request's bearer up in, for as long as
/// `connection` lives.
struct Held {
    connection: tokio_postgres::Client,
    grants: Vec<String>,
}

struct DeviceTestnet {
    net: EphemeralTestnet,
    gate: Gate,
    counter: tokio_postgres::Client,
    /// What the device is given, on 127.0.0.1: the PKARR relay, and the HTTP relay's inbox.
    pkarr_relay: String,
    inbox: String,
    account: Option<Account>,
    held: Option<Held>,
}

type Answer = std::result::Result<String, String>;

fn on_loopback(url: &reqwest::Url) -> String {
    format!("http://127.0.0.1:{}", url.port().expect("a port"))
}

impl DeviceTestnet {
    async fn start() -> Self {
        proxies_off();
        let gate = Gate::bind().await;
        let mut config = pubky_homeserver::ConfigToml::minimal_test_config();
        config.pkdns.icann_domain = None;
        config.pkdns.public_pubky_tls_port = Some(gate.port);
        let mut net = EphemeralTestnet::builder()
            .config(config)
            .keypair(Keypair::random())
            .with_http_relay()
            .build()
            .await
            .unwrap();
        let listener: reqwest::Url = net
            .homeserver_app()
            .client_server()
            .pubky_tls_ip_url_ring()
            .parse()
            .unwrap();
        gate.upstream
            .set((Ipv4Addr::LOCALHOST, listener.port().unwrap()).into())
            .unwrap();
        let pkarr_relay = on_loopback(&net.testnet.create_pkarr_relay().await.unwrap());
        testnet_is_local(&net);
        let inbox = format!("{}/inbox", on_loopback(&net.http_relay().local_url()));
        Self {
            counter: mint_counter().await,
            net,
            gate,
            pkarr_relay,
            inbox,
            account: None,
            held: None,
        }
    }

    fn account(&self) -> std::result::Result<&Account, String> {
        self.account.as_ref().ok_or("no account yet".into())
    }

    /// The app's active grants on the current account, as the homeserver lists them.
    async fn app_grants(&self) -> std::result::Result<Vec<pubky::GrantId>, String> {
        let grants = GrantManager::new(&self.account()?.admin)
            .list()
            .await
            .map_err(|error| error.to_string())?;
        Ok(grants
            .into_iter()
            .filter(|grant| grant.client_id == APP_CLIENT)
            .map(|grant| grant.grant_id)
            .collect())
    }

    async fn new_account(&mut self) -> Answer {
        let fail = |error: pubky::Error| error.to_string();
        let identity = Keypair::random();
        let signer = self.net.sdk().unwrap().signer(identity.clone());
        let homeserver = self.net.homeserver_app().public_key();
        signer.signup(&homeserver, None).await.map_err(fail)?;
        let admin = signer
            .signin(ClientId::new(ADMIN_CLIENT).unwrap())
            .await
            .map_err(fail)?;
        let muted = Keypair::random().public_key().z32();
        for (path, body) in [
            (
                "/pub/social/v1/profile.json".to_string(),
                r#"{"name":"Testnet"}"#,
            ),
            (SETTINGS_PATH.to_string(), SETTINGS),
            (format!("/priv/social/v1/mutes/{muted}.json"), "{}"),
        ] {
            admin.storage().put(path, body).await.map_err(fail)?;
        }
        // A device that asks before the relay has found a record on the DHT is told there is none, and a sign-in without a
        // user record fails. So an account is handed out once the relay serves both records.
        for key in [&homeserver, &identity.public_key()] {
            self.served_by_the_relay(key).await?;
        }
        self.account = Some(Account {
            identity,
            muted,
            admin,
        });
        self.current()
    }

    /// Asks the device's relay for `key`'s record until it has it.
    async fn served_by_the_relay(&self, key: &pubky::PublicKey) -> std::result::Result<(), String> {
        let url = format!("{}/{}", self.pkarr_relay, key.z32());
        let client = reqwest::Client::new();
        let deadline = Instant::now() + Duration::from_secs(15);
        loop {
            match client.get(&url).send().await {
                Ok(response) if response.status().is_success() => return Ok(()),
                _ if Instant::now() > deadline => {
                    return Err("the relay does not find the record".into())
                }
                _ => tokio::time::sleep(Duration::from_millis(50)).await,
            }
        }
    }

    fn current(&self) -> Answer {
        let account = self.account()?;
        Ok(format!(
            "{} {}",
            account.identity.public_key().z32(),
            account.muted
        ))
    }

    /// The fake signer. The SDK sends the approval to whichever relay the link names, so the link is checked first: a
    /// grant sign-in, through this run's relay.
    async fn approve(&self, link: &str) -> Answer {
        let identity = self.account()?.identity.clone();
        // Never the link itself in an answer: it holds the relay secret.
        let Ok(DeepLink::SigninGrant(parsed)) = link.parse() else {
            return Err("not a grant sign-in".into());
        };
        if parsed.params().relay.as_str().trim_end_matches('/') != self.inbox {
            return Err("not this testnet's relay".into());
        }
        let signer = self.net.sdk().unwrap().signer(identity);
        match signer.approve_auth(link).await {
            Ok(()) => Ok(String::new()),
            Err(error) => Err(error.to_string()),
        }
    }

    /// From here every request with a bearer waits in the homeserver, until [`Self::expire`] or any other command.
    async fn hold(&mut self) -> Answer {
        // Asked first: this request has a bearer too.
        let grants = self.app_grants().await?;
        let name: String = self
            .counter
            .query_one("SELECT current_database()::text", &[])
            .await
            .map_err(|error| error.to_string())?
            .get(0);
        let connection = database(&name).await;
        connection
            .batch_execute(
                "BEGIN; SET LOCAL lock_timeout = '5s'; LOCK TABLE grant_sessions IN ACCESS EXCLUSIVE MODE",
            )
            .await
            .map_err(|error| error.to_string())?;
        self.held = Some(Held {
            connection,
            grants: grants.iter().map(ToString::to_string).collect(),
        });
        Ok(String::new())
    }

    /// Forgets every bearer the app holds on the current account, as if they had run out, but only once two of the
    /// requests `held` holds up are at the homeserver together: both were sent with the old bearer, and both are refused.
    /// The grants stay.
    async fn expire(held: Held) -> Answer {
        let fail = |error: tokio_postgres::Error| error.to_string();
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            // A lookup reads (AccessShareLock), a mint would write. One request waits for one lookup.
            let waiting: i64 = held
                .connection
                .query_one(
                    "SELECT count(*) FROM pg_locks WHERE relation = 'grant_sessions'::regclass
                     AND mode = 'AccessShareLock' AND NOT granted",
                    &[],
                )
                .await
                .map_err(fail)?
                .get(0);
            if waiting >= 2 {
                break;
            }
            if Instant::now() > deadline {
                return Err(format!("requests at the homeserver together: {waiting}"));
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        let expired = held
            .connection
            .execute(
                "DELETE FROM grant_sessions WHERE grant_id = ANY($1)",
                &[&held.grants],
            )
            .await
            .map_err(fail)?;
        held.connection
            .batch_execute("COMMIT")
            .await
            .map_err(fail)?;
        Ok(expired.to_string())
    }

    /// Ends the app's access as the user would from another device.
    async fn revoke(&self) -> Answer {
        let grants = self.app_grants().await?;
        let manager = GrantManager::new(&self.account()?.admin);
        for grant in &grants {
            manager
                .revoke(grant)
                .await
                .map_err(|error| error.to_string())?;
        }
        Ok(grants.len().to_string())
    }

    async fn answer(&mut self, line: &str) -> Answer {
        let (command, argument) = line.split_once(' ').unwrap_or((line, ""));
        // Any other command may send a request with a bearer itself, which would wait for the lock.
        if command != "expire" {
            self.held = None;
        }
        match command {
            // -> the new account's pubky and the one it muted
            "account" => self.new_account().await,
            // The same, for a process that did not make it.
            "current" => self.current(),
            "approve" => self.approve(argument).await,
            "offline" | "online" => {
                self.gate.set(command == "online").await;
                Ok(String::new())
            }
            "hold" => self.hold().await,
            // -> how many bearers
            "expire" => Self::expire(self.held.take().ok_or("nothing is held")?).await,
            // Every bearer minted so far, by anyone: compare two answers.
            "mints" => Ok(mints(&self.counter).await.to_string()),
            "grants" => Ok(self.app_grants().await?.len().to_string()),
            "revoke" => self.revoke().await,
            _ => Err("unknown command".into()),
        }
    }

    /// Answers one line per connection, `ok …` or `error …`, one connection at a time.
    async fn control(mut self, listener: TcpListener) {
        const LIMIT: Duration = Duration::from_secs(20);
        while let Ok((socket, _)) = listener.accept().await {
            let mut socket = BufReader::new(socket);
            let mut line = String::new();
            if !matches!(
                tokio::time::timeout(LIMIT, socket.read_line(&mut line)).await,
                Ok(Ok(1..))
            ) {
                continue;
            }
            let answer = tokio::time::timeout(LIMIT, self.answer(line.trim_end()))
                .await
                .unwrap_or_else(|_| Err("timed out".into()));
            let answer = match answer {
                Ok(text) => format!("ok {text}\n"),
                Err(text) => format!("error {}\n", text.replace('\n', " ")),
            };
            let _ =
                tokio::time::timeout(LIMIT, socket.get_mut().write_all(answer.as_bytes())).await;
        }
    }
}

/// Serves until stdin closes, for 20 minutes at most. Writes what a device needs to the file `PUBKY_DEVICE_TESTNET_OUT`
/// names, once everything is up: `control`, `gate`, `pkarr_relay` and `inbox`, one `name=value` a line.
#[tokio::test(flavor = "multi_thread")]
#[ignore = "a service, run by scripts/ci-android-emulator.sh testnet"]
#[pubky_testnet::test]
async fn serve() {
    let out = std::env::var("PUBKY_DEVICE_TESTNET_OUT").expect("PUBKY_DEVICE_TESTNET_OUT");
    let testnet = DeviceTestnet::start().await;
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let ready = format!(
        "control={}\ngate={}\npkarr_relay={}\ninbox={}\n",
        listener.local_addr().unwrap().port(),
        testnet.gate.port,
        testnet.pkarr_relay,
        testnet.inbox
    );
    // Whole or not there.
    std::fs::write(format!("{out}.part"), ready).unwrap();
    std::fs::rename(format!("{out}.part"), &out).unwrap();
    // A thread of its own: tokio's stdin would keep the runtime from ending.
    let (closed, stdin_closed) = tokio::sync::oneshot::channel();
    std::thread::spawn(move || {
        let _ = std::io::copy(&mut std::io::stdin(), &mut std::io::sink());
        let _ = closed.send(());
    });
    tokio::select! {
        _ = testnet.control(listener) => {}
        _ = stdin_closed => println!("DEVICE_TESTNET stdin closed"),
        _ = tokio::time::sleep(Duration::from_secs(20 * 60)) => println!("DEVICE_TESTNET time is up"),
    }
}

async fn ask(control: SocketAddr, line: &str) -> Answer {
    let mut socket = BufReader::new(TcpStream::connect(control).await.unwrap());
    let request = format!("{line}\n");
    socket
        .get_mut()
        .write_all(request.as_bytes())
        .await
        .unwrap();
    let mut answer = String::new();
    socket.read_line(&mut answer).await.unwrap();
    let answer = answer.trim_end();
    match answer.split_once(' ').unwrap_or((answer, "")) {
        ("ok", text) => Ok(text.into()),
        (_, text) => Err(text.into()),
    }
}

async fn number(control: SocketAddr, line: &str) -> i64 {
    ask(control, line).await.unwrap().parse().unwrap()
}

/// What the device does, with a client configured as the device's: one relay and no DHT, and nothing of the testnet's
/// builder. The emulator's run tests the app's own code; this keeps the service, and what the crate answers to each
/// command, tested without one.
#[tokio::test(flavor = "multi_thread")]
#[pubky_testnet::test]
async fn a_relay_only_client_signs_in_restores_and_is_refused_as_the_device_does() {
    tokio::time::timeout(Duration::from_secs(120), as_the_device_does())
        .await
        .expect("the whole scenario within two minutes");
}

async fn as_the_device_does() {
    let testnet = DeviceTestnet::start().await;
    let relay = testnet.pkarr_relay.clone();
    let inbox = testnet.inbox.clone();
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let control = listener.local_addr().unwrap();
    let service = tokio::spawn(testnet.control(listener));
    // A new one each time, as a new process has.
    let client = || {
        let policy = Policy::unchecked(DiscoveryMode::RelaysOnly, &[relay.as_str()]);
        loopback_only(&policy.configure(PubkyHttpClient::builder()).unwrap());
        crate::network::build(PubkyHttpClient::builder(), &policy).unwrap()
    };
    let start = |relay: String| {
        start_with_client(
            "/priv/app.pubky/v1/:rw".into(),
            FlowKind::Signin,
            APP_CLIENT.into(),
            relay,
            no_callbacks(),
            client(),
        )
    };

    let account = ask(control, "account").await.unwrap();
    assert_eq!(ask(control, "current").await, Ok(account.clone()));
    let (pubky, _muted) = account.split_once(' ').unwrap();

    // The signer refuses to answer through any relay but this run's. Port 1: nothing is there if it did.
    let elsewhere = start("http://127.0.0.1:1/inbox".into()).await.unwrap();
    let link = elsewhere.clone().authorization_url().await.unwrap();
    assert_eq!(
        ask(control, &format!("approve {link}")).await,
        Err("not this testnet's relay".into())
    );
    elsewhere.cancel().await.unwrap();

    // Approved after the "process" that started the flow is gone.
    let sign_in = || async {
        let flow = start(inbox.clone()).await.unwrap();
        let state = flow.clone().save().await.unwrap();
        let link = flow.clone().authorization_url().await.unwrap();
        flow.cancel().await.unwrap();
        let flow = restore_flow_with_client(state, client()).await.unwrap();
        ask(control, &format!("approve {link}")).await.unwrap();
        let session = flow.approve(CancelToken::new()).await.unwrap();
        assert_eq!(session.pubky(), pubky);
        assert_eq!(number(control, "grants").await, 1);
        session.export_secret().await.unwrap()
    };
    let restore = |secret: &str| restore_with_client(secret.into(), client(), CancelToken::new());

    let secret = sign_in().await;
    ask(control, "offline").await.unwrap();
    assert_eq!(
        restore(&secret).await.err(),
        Some(AppError::HomeserverUnreachable)
    );
    ask(control, "online").await.unwrap();
    let before = number(control, "mints").await;
    let session = restore(&secret).await.unwrap();
    assert_eq!(number(control, "mints").await, before + 1);

    // A held lock ends with the next command, which has a bearer of its own to be looked up.
    ask(control, "hold").await.unwrap();
    assert_eq!(number(control, "grants").await, 1);

    ask(control, "hold").await.unwrap();
    let reads = futures_util::future::join_all((0..8).map(|_| {
        session
            .clone()
            .get_text(SETTINGS_PATH.into(), CancelToken::new())
    }));
    let (reads, expired) = tokio::join!(reads, ask(control, "expire"));
    assert_eq!(expired, Ok("1".into()));
    for read in reads {
        assert_eq!(read, Ok(Some(SETTINGS.into())));
    }
    assert_eq!(number(control, "mints").await, before + 2);

    assert_eq!(number(control, "revoke").await, 1);
    assert_eq!(number(control, "grants").await, 0);
    assert_eq!(
        session
            .get_text(SETTINGS_PATH.into(), CancelToken::new())
            .await,
        Err(AppError::AuthRejected)
    );
    assert!(matches!(
        restore(&secret).await,
        Err(AppError::AuthRejected)
    ));

    // A second grant for the sign-out: the first has been revoked already.
    let secret = sign_in().await;
    let session = restore(&secret).await.unwrap();
    session.sign_out(CancelToken::new()).await.unwrap();
    assert_eq!(number(control, "grants").await, 0);
    assert!(matches!(
        restore(&secret).await,
        Err(AppError::AuthRejected)
    ));
    service.abort();
}

use super::*;
use std::sync::atomic::{AtomicU64, Ordering::SeqCst};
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
        let m = Metrics::default();
        let mutex = Mutex::new(());
        let mut sequence = sequence.into_iter();
        let result = recover(
            &mutex,
            &m,
            || async { "redacted".into() },
            || async {
                if refused {
                    Err(AppError::AuthRejected)
                } else {
                    Ok(())
                }
            },
            || {
                std::future::ready(if sequence.next().unwrap() {
                    Err(AppError::Unauthorized)
                } else {
                    Ok(())
                })
            },
        )
        .await;
        assert_eq!(result, expected);
        assert_eq!(m.sends.load(SeqCst), sends);
        assert_eq!(m.forces.load(SeqCst), forces);
    }
}
#[tokio::test]
async fn changed_snapshot_keeps_force_budget() {
    let bearer = AtomicU64::new(0);
    let sends = AtomicU64::new(0);
    let m = Metrics::default();
    let r = recover(
        &Mutex::new(()),
        &m,
        || async { bearer.load(SeqCst).to_string() },
        || async { Ok(()) },
        || async {
            let n = sends.fetch_add(1, SeqCst);
            if n == 1 {
                bearer.fetch_add(1, SeqCst);
            }
            if n < 3 {
                Err(AppError::Unauthorized)
            } else {
                Ok(())
            }
        },
    )
    .await;
    assert_eq!(r, Ok(()));
    assert_eq!(m.skipped.load(SeqCst), 1);
    assert_eq!(m.forces.load(SeqCst), 1);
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
            let m = Metrics::default();
            recover(
                &mutex,
                &m,
                || async { "redacted".into() },
                || async {
                    assert_eq!(active.fetch_add(1, SeqCst), 0);
                    tokio::time::sleep(Duration::from_millis(5)).await;
                    active.fetch_sub(1, SeqCst);
                    Ok(())
                },
                || async { Err(AppError::Unauthorized) },
            )
            .await
        }));
    }
    for task in tasks {
        assert_eq!(task.await.unwrap(), Err(AppError::Unauthorized));
    }
}
#[test]
fn error_mapping_is_operation_specific_and_redacted() {
    use pubky::{errors::RequestError, Error};
    for code in [401, 404, 503] {
        let error = || {
            Error::Request(RequestError::Server {
                status: pubky::StatusCode::from_u16(code).unwrap(),
                message: "SECRET".into(),
            })
        };
        assert_eq!(
            map(error(), true),
            if code == 503 {
                AppError::Server { status: 503 }
            } else {
                AppError::AuthRejected
            }
        );
        assert!(!format!("{:?}", map(error(), false)).contains("SECRET"));
    }
    assert_eq!(
        map(
            Error::Request(RequestError::Validation {
                message: "SECRET".into()
            }),
            true
        ),
        AppError::AuthRejected
    );
    assert!(matches!(
        map(
            Error::Request(RequestError::Validation {
                message: "SECRET".into()
            }),
            false
        ),
        AppError::Validation { .. }
    ));
}
use tokio::io::{AsyncReadExt, AsyncWriteExt};
async fn headers(socket: &mut tokio::net::TcpStream) -> Vec<u8> {
    let mut buf = Vec::new();
    loop {
        let mut b = [0];
        socket.read_exact(&mut b).await.unwrap();
        buf.push(b[0]);
        if buf.ends_with(b"\r\n\r\n") {
            return buf;
        }
    }
}
async fn read_chunked(socket: &mut tokio::net::TcpStream) -> u64 {
    let mut total = 0;
    loop {
        let mut line = vec![];
        loop {
            let b = socket.read_u8().await.unwrap();
            line.push(b);
            if line.ends_with(b"\r\n") {
                break;
            }
        }
        let n = usize::from_str_radix(std::str::from_utf8(&line[..line.len() - 2]).unwrap(), 16)
            .unwrap();
        if n == 0 {
            let _ = socket.read_u16().await;
            break;
        }
        let mut buf = [0; 8192];
        let mut left = n;
        while left > 0 {
            let len = left.min(buf.len());
            socket.read_exact(&mut buf[..len]).await.unwrap();
            left -= len;
        }
        socket.read_u16().await.unwrap();
        total += n as u64;
    }
    total
}
async fn local_file(size: u64, name: &str) -> String {
    let path = std::env::temp_dir().join(format!("grant-spike-{name}-{}", std::process::id()));
    let f = tokio::fs::File::create(&path).await.unwrap();
    f.set_len(size).await.unwrap();
    path.to_str().unwrap().into()
}
fn rss(field: &str) -> u64 {
    std::fs::read_to_string("/proc/self/status")
        .unwrap()
        .lines()
        .find(|l| l.starts_with(field))
        .unwrap()
        .split_whitespace()
        .nth(1)
        .unwrap()
        .parse()
        .unwrap()
}
#[tokio::test(flavor = "multi_thread")]
async fn memory_sink_100mib() {
    let file = local_file(100 * 1024 * 1024, "memory").await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/upload", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
        let (mut s, _) = listener.accept().await.unwrap();
        headers(&mut s).await;
        let bytes = read_chunked(&mut s).await;
        s.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        bytes
    });
    let baseline = rss("VmRSS:");
    upload_attempt("", &file, Some(&url), Duration::from_secs(3), None)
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
            let (mut s, _) = listener.accept().await.unwrap();
            headers(&mut s).await;
            if mode == 1 {
                read_chunked(&mut s).await;
            } else {
                let mut b = [0; 8192];
                s.read_exact(&mut b).await.unwrap();
            }
            notify.notify_one();
            tokio::time::sleep(Duration::from_secs(2)).await;
            let mut bytes = 0;
            let mut b = [0; 8192];
            loop {
                match tokio::time::timeout(Duration::from_secs(1), s.read(&mut b)).await {
                    Ok(Ok(0)) | Ok(Err(_)) => break,
                    Ok(Ok(n)) => bytes += n,
                    _ => panic!("worker connection remained open"),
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
                    upload_attempt("", &file, Some(&url), Duration::from_millis(300), None).await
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
#[tokio::test(flavor = "multi_thread")]
async fn redirects_are_errors() {
    for code in [303, 307] {
        let file = local_file(8, "redirect").await;
        let target = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let dest = format!("http://{}/target", target.local_addr().unwrap());
        let mut target = tokio::spawn(async move {
            let (mut s, _) = target.accept().await.unwrap();
            let h = headers(&mut s).await;
            assert!(!String::from_utf8_lossy(&h)
                .to_lowercase()
                .contains("authorization:"));
            s.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .await
                .unwrap();
        });
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/upload", listener.local_addr().unwrap());
        let server = tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            headers(&mut s).await;
            s.write_all(format!("HTTP/1.1 {code} Redirect\r\nLocation: {dest}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").as_bytes()).await.unwrap();
        });
        assert!(
            upload_attempt("", &file, Some(&url), Duration::from_secs(2), None)
                .await
                .is_err()
        );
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
#[tokio::test(flavor = "multi_thread")]
async fn partial_401_reopens_file() {
    let size = 8 * 1024 * 1024;
    let file = local_file(size, "partial").await;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let url = format!("http://{}/upload", listener.local_addr().unwrap());
    let server = tokio::spawn(async move {
        let (mut s, _) = listener.accept().await.unwrap();
        headers(&mut s).await;
        let mut consumed = 0;
        let mut b = [0; 8192];
        while consumed < 1024 * 1024 {
            consumed += s.read(&mut b).await.unwrap();
        }
        s.write_all(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        let drain = tokio::spawn(async move {
            let mut b = [0; 8192];
            while let Ok(n) = s.read(&mut b).await {
                if n == 0 {
                    break;
                }
            }
        });
        let (mut s, _) = listener.accept().await.unwrap();
        headers(&mut s).await;
        let n = read_chunked(&mut s).await;
        s.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();
        drain.abort();
        let _ = drain.await;
        n
    });
    let m = Metrics::default();
    recover(
        &Mutex::new(()),
        &m,
        || async { "redacted".into() },
        || async { Ok(()) },
        || upload_attempt("", &file, Some(&url), Duration::from_secs(3), None),
    )
    .await
    .unwrap();
    assert_eq!(server.await.unwrap(), size);
    assert_eq!(metric_value(&m.sends), 2);
    tokio::fs::remove_file(file).await.unwrap();
}
fn metric_value(v: &AtomicU64) -> u64 {
    v.load(SeqCst)
}
#[test]
fn refresh_mapping() {
    for s in [None, Some(401), Some(404), Some(503)] {
        let error = pubky::Error::CredentialRefresh(pubky::CredentialRefreshError::Request {
            status: s.map(|s| pubky::StatusCode::from_u16(s).unwrap()),
        });
        assert_eq!(
            map(error, false),
            match s {
                None => AppError::Network,
                Some(503) => AppError::Server { status: 503 },
                _ => AppError::AuthRejected,
            }
        );
    }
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
            let mut b = [0];
            assert_eq!(
                tokio::time::timeout(Duration::from_secs(2), socket.read(&mut b))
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
            let f = flow.clone();
            Some(tokio::spawn(
                async move { f.approve(CancelToken::new()).await },
            ))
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

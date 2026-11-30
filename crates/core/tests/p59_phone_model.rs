//! P59: the model a phone is told takes over is the one the PC picks: the
//! roomiest, even when the service has only just started.
//!
//! The real service runs in a thread of this check with a made-up Ollama.
//! It changes this process's environment, so it only runs under
//! `cargo nextest` (one process per check).

use mimir_core::client::Station;
use mimir_core::proto::Call;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::time::{Duration, Instant};

const TESTED: &str = "qwen3.6:35b-a3b-coding";
const ROOMY: &str = "qwen3.6-coder-agent-128k";

fn set(var: &str, value: impl AsRef<std::ffi::OsStr>) {
    // SAFETY: set before the service thread starts, and each check is
    // its own process under nextest.
    unsafe { std::env::set_var(var, value) }
}

/// A made-up Ollama: two models, the second with 128k of room.
fn fake_ollama() {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", l.local_addr().unwrap());
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let mut got = Vec::new();
            let mut buf = [0u8; 2048];
            // The head, and for a question about one model its name.
            loop {
                let text = String::from_utf8_lossy(&got);
                if let Some((head, body)) = text.split_once("\r\n\r\n")
                    && (!head.starts_with("POST") || body.ends_with('}'))
                {
                    break;
                }
                match s.read(&mut buf) {
                    Ok(n) if n > 0 => got.extend_from_slice(&buf[..n]),
                    _ => break,
                }
            }
            let asked = String::from_utf8_lossy(&got);
            let body = if !asked.contains("/api/show") {
                format!(r#"{{"models":[{{"name":"{TESTED}"}},{{"name":"{ROOMY}"}}]}}"#)
            } else if asked.contains(ROOMY) {
                r#"{"parameters":"num_ctx 131072"}"#.to_string()
            } else {
                r#"{"parameters":"top_k 20"}"#.to_string()
            };
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
        }
    });
    set("MIMIR_OLLAMA", url);
}

#[test]
fn p59_the_phone_is_told_the_model_the_pc_picks() {
    if std::env::var_os("NEXTEST_RUN_ID").is_none() {
        eprintln!("Skipped: run it with `cargo nextest run`.");
        return;
    }
    let root = std::env::temp_dir().join(format!("mimir-p59-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    set("HOME", &root);
    for (var, sub) in [
        ("XDG_CONFIG_HOME", "config"),
        ("XDG_DATA_HOME", "data"),
        ("XDG_STATE_HOME", "state"),
        ("XDG_CACHE_HOME", "cache"),
        ("XDG_RUNTIME_DIR", "run"),
        ("CLAUDE_CONFIG_DIR", "claude"),
        ("MIMIR_UPDATES", "updates"),
    ] {
        let p = root.join(sub);
        std::fs::create_dir_all(&p).unwrap();
        set(var, &p);
    }
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(root.join("run"), std::fs::Permissions::from_mode(0o700)).unwrap();
    set("MIMIR_TEST_PROGRAM", std::env::current_exe().unwrap());
    set("MIMIR_TEST_WINDOW", std::env::current_exe().unwrap());
    set("MIMIR_HOSTS", "off");
    set("MIMIR_TALK_KEYFILE", root.join("talk.key"));
    // No real Claude is ever started.
    set("MIMIR_CLAUDE", root.join("no-claude"));
    fake_ollama();

    std::thread::spawn(|| mimir_core::service::run_main("0.15"));
    let path = mimir_core::sockets::control_socket();
    let until = Instant::now() + Duration::from_secs(20);
    let mut st = loop {
        match Station::connect(&path, "0.15", std::sync::Arc::new(|| {})) {
            Ok(s) => break s,
            Err(e) => assert!(Instant::now() < until, "the service didn't start: {e}"),
        }
        std::thread::sleep(Duration::from_millis(50));
    };
    let answer = st.call_wait(Call::Models).expect("no models answer");
    assert_eq!(
        answer["free_model"].as_str(),
        Some(format!("ollama:{ROOMY}").as_str()),
        "{answer}"
    );
    let _ = std::fs::remove_dir_all(&root);
}

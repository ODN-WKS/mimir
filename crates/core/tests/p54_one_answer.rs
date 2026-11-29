//! P54: "Answer online instead" on a chat where nothing was done yet
//! switches the same chat to the online answerer. No second "(continued)"
//! chat, the first message is asked again once, and the PC's model is
//! stopped quietly if it is still answering. Once work was done, the
//! designed hand-over (a new "(continued)" chat) stays.
//!
//! The real service runs in a thread of this check; the stand-in Claude
//! plays recordings, a made-up Ollama lists one model. It changes this
//! process's environment, so it only runs under `cargo nextest` (one
//! process per check).

use mimir_core::client::Station;
use mimir_core::proto::Call;
use mimir_core::task::{Entry, Mode, Status, Task};
use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

const FREE: &str = "qwen3.6:35b-a3b-coding";
const FIRST: &str = "Sort the recipe cards by season.";
const NEW_NOTE: &str = "Answered online from here.";
const OLD_NOTE: &str = "Carried on in a new task online.";
const STOPPED: &str = "You stopped this task.";

struct Home {
    root: PathBuf,
    project: PathBuf,
    streams: PathBuf,
    step: PathBuf,
}

fn set(var: &str, value: impl AsRef<std::ffi::OsStr>) {
    // SAFETY: set before the service thread starts, and each check is
    // its own process under nextest.
    unsafe { std::env::set_var(var, value) }
}

/// A private home with one project; None outside nextest.
fn home(name: &str) -> Option<Home> {
    if std::env::var_os("NEXTEST_RUN_ID").is_none() {
        eprintln!("Skipped: run it with `cargo nextest run`.");
        return None;
    }
    let real = PathBuf::from(std::env::var_os("HOME").expect("HOME"));
    let root = real
        .join(".cache/mimir-checks/p54")
        .join(format!("{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let root = std::fs::canonicalize(&root).unwrap();
    for (k, _) in std::env::vars_os() {
        if let Some(k) = k.to_str()
            && (k == "MIMIRCODE" || k.starts_with("CLAUDE_CODE_"))
        {
            // SAFETY: as in `set`.
            unsafe { std::env::remove_var(k) }
        }
    }
    set("HOME", &root);
    for (var, sub) in [
        ("XDG_CONFIG_HOME", ".config"),
        ("XDG_DATA_HOME", ".local/share"),
        ("XDG_STATE_HOME", ".local/state"),
        ("XDG_CACHE_HOME", ".cache"),
        ("XDG_RUNTIME_DIR", "run"),
        ("CLAUDE_CONFIG_DIR", ".claude"),
        ("MIMIR_UPDATES", "updates"),
    ] {
        let p = root.join(sub);
        std::fs::create_dir_all(&p).unwrap();
        set(var, &p);
    }
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(root.join("run"), std::fs::Permissions::from_mode(0o700)).unwrap();
    let streams = root.join("streams");
    std::fs::create_dir_all(&streams).unwrap();
    let project = root.join("project");
    std::fs::create_dir_all(&project).unwrap();
    let me = std::env::current_exe().unwrap();
    set("MIMIR_CLAUDE", env!("CARGO_BIN_EXE_fake-claude"));
    set("MIMIR_TEST_PROGRAM", &me);
    set("MIMIR_TEST_WINDOW", &me);
    set("STATION_REMOTE_FAST", "1");
    // Runs start straight from the service (no separate keeper program).
    set("MIMIR_HOSTS", "off");
    set("FAKE_CLAUDE_STREAMS", &streams);
    set("MIMIR_TALK_KEYFILE", root.join("talk.key"));
    set("FAKE_CLAUDE_ARGS", root.join("claude-args.log"));
    set("FAKE_CLAUDE_INPUT", root.join("claude-input.log"));
    fake_ollama();
    // Project work set to free.
    let p = project.display().to_string();
    let settings = serde_json::json!({
        "project_engine": "free",
        "projects": [p],
        "last_project": p,
        "remote_projects": [],
        "phone_relays": false,
        "switch_to_free": false,
        "free_model": format!("ollama:{FREE}"),
    });
    let dir = root.join(".config/mimir");
    std::fs::create_dir_all(&dir).unwrap();
    std::fs::write(dir.join("settings.json"), settings.to_string()).unwrap();
    let step = root.join("step");
    Some(Home {
        root,
        project,
        streams,
        step,
    })
}

/// A made-up Ollama that lists one model.
fn fake_ollama() {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    std::thread::spawn(move || {
        for s in l.incoming() {
            let Ok(mut s) = s else { continue };
            let mut buf = [0u8; 2048];
            let _ = s.read(&mut buf);
            let body = format!("{{\"models\":[{{\"name\":\"{FREE}\"}}]}}");
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
        }
    });
    set("MIMIR_OLLAMA", format!("http://127.0.0.1:{port}"));
}

impl Home {
    fn play(&self, as_name: &str, recording: &str) {
        let from = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("tests/streams")
            .join(recording);
        std::fs::copy(from, self.streams.join(as_name)).unwrap();
    }

    /// The stand-in Claude prints only its first `n` lines until let on.
    fn hold(&self, n: u64) {
        std::fs::write(&self.step, n.to_string()).unwrap();
        set("FAKE_CLAUDE_STEP_FILE", &self.step);
    }

    fn let_on(&self) {
        std::fs::write(&self.step, "100000").unwrap();
    }

    /// The service, in a thread of this check, and a client of it.
    fn service(&self) -> Station {
        std::thread::spawn(|| mimir_core::service::run_main("0.15"));
        let path = mimir_core::sockets::control_socket();
        let until = Instant::now() + Duration::from_secs(20);
        loop {
            match Station::connect(&path, "0.15", std::sync::Arc::new(|| {})) {
                Ok(s) => return s,
                Err(e) => assert!(Instant::now() < until, "the service didn't start: {e}"),
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    /// The messages the stand-in Claude was sent, as text.
    fn sent(&self) -> Vec<String> {
        std::fs::read_to_string(self.root.join("claude-input.log"))
            .unwrap_or_default()
            .lines()
            .filter_map(|l| serde_json::from_str::<serde_json::Value>(l).ok())
            .filter_map(|v| {
                let c = &v["message"]["content"];
                c.as_str().map(str::to_string).or_else(|| {
                    c.as_array().map(|a| {
                        a.iter()
                            .filter_map(|p| p["text"].as_str())
                            .collect::<Vec<_>>()
                            .join("")
                    })
                })
            })
            .collect()
    }

    /// The `--model` of each start of the stand-in Claude.
    fn run_models(&self) -> Vec<Option<String>> {
        std::fs::read_to_string(self.root.join("claude-args.log"))
            .unwrap_or_default()
            .lines()
            .filter_map(|l| serde_json::from_str::<Vec<String>>(l).ok())
            .filter(|a| a.iter().any(|x| x == "-p"))
            .map(|a| {
                a.windows(2)
                    .find(|w| w[0] == "--model")
                    .map(|w| w[1].clone())
            })
            .collect()
    }

    /// A chat the phone started in the project, answered by nothing yet:
    /// as kept on disk before the service starts.
    fn phone_chat(&self) -> String {
        self.phone_chat_with(|_| {})
    }

    /// As [`Home::phone_chat`], changed by `f` before it is kept.
    fn phone_chat_with(&self, f: impl FnOnce(&mut Task)) -> String {
        let id = "1700000000-1-1".to_string();
        let mut t = Task::new(
            id.clone(),
            "Sort the recipe cards".into(),
            self.project.display().to_string(),
            1_700_000_000,
        );
        t.started_on_phone = true;
        t.model = Some(format!("ollama:{FREE}"));
        t.add_you(FIRST);
        t.add_note(&format!(
            "Answered by {FREE}, a model on your PC. Your work stays here."
        ));
        t.status = Status::Done;
        f(&mut t);
        let s = mimir_core::store::Store::new(mimir_core::store::Store::default_dir()).unwrap();
        s.save(&t).unwrap();
        id
    }
}

fn until(st: &mut Station, what: &str, mut done: impl FnMut(&Station) -> bool) {
    let end = Instant::now() + Duration::from_secs(20);
    loop {
        st.poll();
        if done(st) {
            return;
        }
        assert!(Instant::now() < end, "never: {what}");
        std::thread::sleep(Duration::from_millis(25));
    }
}

fn task<'a>(st: &'a Station, id: &str) -> &'a Task {
    &st.tasks
        .iter()
        .find(|v| v.task.id == id)
        .unwrap_or_else(|| panic!("no task {id}"))
        .task
}

fn notes(t: &Task) -> Vec<String> {
    t.entries
        .iter()
        .filter_map(|e| match e {
            Entry::Note(n) => Some(n.clone()),
            _ => None,
        })
        .collect()
}

fn yous(t: &Task) -> Vec<String> {
    t.entries
        .iter()
        .filter_map(|e| match e {
            Entry::You(n) => Some(n.clone()),
            _ => None,
        })
        .collect()
}

fn answered(t: &Task) -> bool {
    t.entries.iter().any(|e| matches!(e, Entry::Claude(_)))
}

fn continue_online(st: &mut Station, id: &str) -> String {
    st.call_wait(Call::ContinueOnClaude { task: id.into() })
        .expect("Answer online instead failed")
        .as_str()
        .expect("no task id in the reply")
        .to_string()
}

/// What a and b share once the switch is done: one chat, online, the first
/// message shown once and asked online once, the new note only.
fn one_chat_online(st: &mut Station, h: &Home, id: &str, project: &Path) {
    until(st, "the online answer", |s| {
        s.tasks.len() > 1 || s.tasks.iter().any(|v| answered(&v.task) && !v.busy())
    });
    // A moment for any second chat to show up.
    let end = Instant::now() + Duration::from_millis(500);
    while Instant::now() < end {
        st.poll();
        std::thread::sleep(Duration::from_millis(25));
    }
    assert_eq!(
        st.tasks.len(),
        1,
        "a second chat was made: {:?}",
        st.tasks.iter().map(|v| &v.task.title).collect::<Vec<_>>()
    );
    assert!(
        !st.tasks
            .iter()
            .any(|v| v.task.title.trim_end().ends_with("(continued)"))
    );
    let t = task(st, id);
    assert_eq!(t.model.as_deref(), Some("auto"), "not the online answerer");
    assert_eq!(t.project, project.display().to_string());
    assert_eq!(yous(t), vec![FIRST.to_string()], "the message shown twice");
    let n = notes(t);
    assert!(n.iter().any(|x| x == NEW_NOTE), "no note: {n:?}");
    assert!(!n.iter().any(|x| x == OLD_NOTE), "old note: {n:?}");
    assert!(!n.iter().any(|x| x == STOPPED), "said stopped: {n:?}");
    let online = h
        .run_models()
        .last()
        .cloned()
        .flatten()
        .is_some_and(|m| !m.contains(FREE));
    assert!(online, "the last run wasn't online: {:?}", h.run_models());
}

#[test]
fn a_nothing_done_yet_switches_the_same_chat_online() {
    let Some(h) = home("a") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    let id = h.phone_chat();
    let mut st = h.service();
    until(&mut st, "the phone's chat", |s| {
        s.tasks.iter().any(|v| v.task.id == id)
    });
    let title = task(&st, &id).title.clone();
    let reply = continue_online(&mut st, &id);
    assert_eq!(reply, id, "the reply is not this chat's id");
    one_chat_online(&mut st, &h, &id, &h.project);
    assert_eq!(task(&st, &id).title, title);
    // As kept on the PC: still the phone's chat, in its project.
    let (kept, _) = mimir_core::store::Store::new(mimir_core::store::Store::default_dir())
        .unwrap()
        .load_all();
    let kept = kept.iter().find(|t| t.id == id).expect("not kept");
    assert!(
        kept.started_on_phone,
        "it no longer reads as started on the phone"
    );
    assert_eq!(kept.project, h.project.display().to_string());
    // The stand-in for Claude got the first message exactly once.
    let sent = h.sent();
    assert_eq!(
        sent.iter().filter(|m| m.contains(FIRST)).count(),
        1,
        "{sent:?}"
    );
}

#[test]
fn b_pc_model_still_answering_is_stopped_quietly() {
    let Some(h) = home("b") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    h.play("run-2.jsonl", "live.jsonl");
    // The PC's model has started (its first line) but has not answered.
    h.hold(1);
    let mut st = h.service();
    let id = st
        .new_task(
            &h.project.display().to_string(),
            FIRST,
            &[],
            Mode::Ask,
            None,
            None,
            false,
        )
        .expect("the chat didn't start");
    until(&mut st, "the PC's model working", |s| {
        s.tasks.iter().any(|v| v.task.id == id && v.busy())
    });
    assert!(
        task(&st, &id)
            .model
            .as_deref()
            .is_some_and(|m| m.contains(FREE)),
        "the chat did not start on the PC's model"
    );
    let title = task(&st, &id).title.clone();
    let reply = continue_online(&mut st, &id);
    assert_eq!(reply, id, "the reply is not this chat's id");
    h.let_on();
    one_chat_online(&mut st, &h, &id, &h.project);
    let t = task(&st, &id);
    assert_eq!(t.title, title);
    assert!(
        !matches!(t.status, Status::Stopped),
        "it reads as stopped: {:?}",
        t.status
    );
    // Once to the PC's model, once online: never a third time.
    let sent = h.sent();
    assert_eq!(
        sent.iter().filter(|m| m.contains(FIRST)).count(),
        2,
        "{sent:?}"
    );
    assert_eq!(h.run_models().len(), 2, "{:?}", h.run_models());
}

#[test]
fn c_work_done_keeps_the_designed_hand_over() {
    let Some(h) = home("c") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    h.play("resume.jsonl", "live.jsonl");
    h.play("run-2.jsonl", "live.jsonl");
    h.play("run-3.jsonl", "live.jsonl");
    let mut st = h.service();
    let id = st
        .new_task(
            &h.project.display().to_string(),
            FIRST,
            &[],
            Mode::Ask,
            None,
            None,
            false,
        )
        .expect("the chat didn't start");
    until(&mut st, "the first answer", |s| {
        s.tasks
            .iter()
            .any(|v| v.task.id == id && answered(&v.task) && !v.busy())
    });
    st.send_with(&id, "And the winter ones first.", &[]);
    until(&mut st, "the second message", |s| {
        yous(task(s, &id)).len() == 2
    });
    let new = continue_online(&mut st, &id);
    assert_ne!(new, id, "the hand-over made no new chat");
    until(&mut st, "the new chat", |s| {
        s.tasks.iter().any(|v| v.task.id == new)
    });
    assert!(task(&st, &new).title.ends_with("(continued)"));
    until(&mut st, "the old note", |s| {
        notes(task(s, &id)).iter().any(|n| n == OLD_NOTE)
    });
    assert!(!notes(task(&st, &id)).iter().any(|n| n == NEW_NOTE));
}

/// Each message the stand-in Claude got that holds `what`, by its place.
fn places(sent: &[String], what: &str) -> Vec<(usize, usize)> {
    sent.iter()
        .enumerate()
        .flat_map(|(i, m)| m.match_indices(what).map(move |(at, _)| (i, at)))
        .collect()
}

/// Waits for the online answer, then a moment for anything more to happen.
fn online_answer(st: &mut Station, id: &str) {
    until(st, "the online answer", |s| {
        s.tasks
            .iter()
            .any(|v| v.task.id == id && answered(&v.task) && !v.busy())
    });
    let end = Instant::now() + Duration::from_millis(500);
    while Instant::now() < end {
        st.poll();
        std::thread::sleep(Duration::from_millis(25));
    }
    assert_eq!(st.tasks.len(), 1, "a second chat was made");
}

const SECOND: &str = "hello?";

#[test]
fn d_every_unanswered_message_goes_online_in_order() {
    let Some(h) = home("d") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    let id = h.phone_chat_with(|t| t.add_you(SECOND));
    let mut st = h.service();
    until(&mut st, "the phone's chat", |s| {
        s.tasks.iter().any(|v| v.task.id == id)
    });
    assert_eq!(continue_online(&mut st, &id), id);
    online_answer(&mut st, &id);
    let t = task(&st, &id);
    assert_eq!(
        yous(t),
        vec![FIRST.to_string(), SECOND.to_string()],
        "a message shown twice"
    );
    let sent = h.sent();
    let first = places(&sent, FIRST);
    let second = places(&sent, SECOND);
    assert_eq!(first.len(), 1, "the first message: {sent:?}");
    assert_eq!(second.len(), 1, "the second message: {sent:?}");
    assert!(first[0] < second[0], "not in order: {sent:?}");
}

#[test]
fn e_on_your_pc_until_online_is_back_is_cleared() {
    let Some(h) = home("e") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    let id = h.phone_chat_with(|t| {
        t.ran_out = Some(mimir_core::proto::RanOut {
            back_at: 4_102_444_800,
            claude_model: None,
            on_free: true,
        });
    });
    let mut st = h.service();
    until(&mut st, "the phone's chat", |s| {
        s.tasks.iter().any(|v| v.task.id == id)
    });
    assert!(task(&st, &id).ran_out.is_some(), "the state wasn't set");
    assert_eq!(continue_online(&mut st, &id), id);
    online_answer(&mut st, &id);
    let t = task(&st, &id);
    assert!(
        t.ran_out.is_none(),
        "still on the PC's model: {:?}",
        t.ran_out
    );
    assert!(!matches!(t.status, Status::Stopped));
    assert_eq!(h.run_models().len(), 1, "{:?}", h.run_models());
    let (kept, _) = mimir_core::store::Store::new(mimir_core::store::Store::default_dir())
        .unwrap()
        .load_all();
    let kept = kept.iter().find(|t| t.id == id).expect("not kept");
    assert!(kept.ran_out.is_none(), "kept as on the PC's model");
}

#[test]
fn f_a_second_tap_does_nothing() {
    let Some(h) = home("f") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    h.play("run-2.jsonl", "live.jsonl");
    // The online answer starts but holds until let on.
    h.hold(1);
    let id = h.phone_chat();
    let mut st = h.service();
    until(&mut st, "the phone's chat", |s| {
        s.tasks.iter().any(|v| v.task.id == id)
    });
    assert_eq!(continue_online(&mut st, &id), id);
    until(&mut st, "the online answer starting", |s| {
        s.tasks.iter().any(|v| v.task.id == id && v.busy())
    });
    assert_eq!(continue_online(&mut st, &id), id, "the second tap");
    h.let_on();
    online_answer(&mut st, &id);
    let t = task(&st, &id);
    assert!(!matches!(t.status, Status::Stopped));
    let said = notes(t).iter().filter(|n| *n == NEW_NOTE).count();
    assert_eq!(said, 1, "{:?}", notes(t));
    let sent = h.sent();
    assert_eq!(places(&sent, FIRST).len(), 1, "{sent:?}");
    assert_eq!(h.run_models().len(), 1, "{:?}", h.run_models());
}

/// A fake phone of the owner's, paired with the service and past Hello.
fn paired(st: &mut Station) -> mimir_link::client::Client {
    use mimir_link::client::{Client, generate_key};
    let info = st
        .call_wait(Call::LinkInfo)
        .expect("the link isn't running");
    let pc = info["id"].as_str().unwrap().to_string();
    let p = Client::new(generate_key(), false).unwrap();
    for a in info["bound"].as_array().unwrap() {
        let a: std::net::SocketAddr = a.as_str().unwrap().parse().unwrap();
        let ip: std::net::IpAddr = if a.is_ipv4() {
            [127, 0, 0, 1].into()
        } else {
            std::net::Ipv6Addr::LOCALHOST.into()
        };
        p.add_hint(std::net::SocketAddr::new(ip, a.port()));
    }
    let code = st.call_wait(Call::PairCode).unwrap();
    p.pair_start(code.as_str().unwrap(), "Fake phone")
        .expect("the code was refused");
    until(st, "the pairing ask", |s| s.pairing.is_some());
    let pending = st.pairing.as_ref().unwrap().0;
    st.call_wait(Call::ConfirmPair {
        pending,
        yes: true,
        person: Some(mimir_core::proto::WHOSE_MINE.into()),
    })
    .unwrap();
    p.pair_finish(Duration::from_secs(10)).expect("not paired");
    p.connect(&pc).expect("the paired phone couldn't connect");
    phone_call(
        &p,
        Call::Hello {
            proto: mimir_core::proto::PROTO,
            app_version: "test".into(),
            client_name: "Fake phone".into(),
            env: vec![],
            features: vec![],
        },
    )
    .expect("Hello refused");
    p
}

/// A call from the fake phone and its reply.
fn phone_call(p: &mimir_link::client::Client, call: Call) -> Result<serde_json::Value, String> {
    let want = p.call(call).unwrap();
    let end = Instant::now() + Duration::from_secs(20);
    while Instant::now() < end {
        if let Some(m) = p.next_event(Duration::from_millis(50))
            && let mimir_core::proto::Event::Reply { call_id, result } = m.event
            && call_id == want
        {
            return result;
        }
    }
    panic!("no reply from the PC");
}

#[test]
fn g_from_the_phone_a_looser_approval_mode_becomes_ask() {
    let Some(h) = home("g") else { return };
    h.play("run-1.jsonl", "live.jsonl");
    let id = h.phone_chat_with(|t| t.mode = Mode::NoAsk);
    let mut st = h.service();
    until(&mut st, "the phone's chat", |s| {
        s.tasks.iter().any(|v| v.task.id == id)
    });
    let p = paired(&mut st);
    let reply = phone_call(&p, Call::ContinueOnClaude { task: id.clone() })
        .expect("Answer online instead failed");
    assert_eq!(reply.as_str(), Some(id.as_str()));
    online_answer(&mut st, &id);
    let t = task(&st, &id);
    assert_eq!(t.mode, Mode::Ask, "the approval mode stayed loose");
    // The online run asks first.
    let args = std::fs::read_to_string(h.root.join("claude-args.log")).unwrap_or_default();
    let last = args
        .lines()
        .filter_map(|l| serde_json::from_str::<Vec<String>>(l).ok())
        .rfind(|a| a.iter().any(|x| x == "-p"))
        .expect("no online run");
    let asked = last
        .windows(2)
        .find(|w| w[0] == "--permission-mode")
        .map(|w| w[1].clone());
    assert_eq!(asked.as_deref(), Some(Mode::Ask.cli()), "{last:?}");
}

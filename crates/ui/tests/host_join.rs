//! P60 (owner, 2026-11-29: "still locking me out of chat on version
//! changes"): after an update the new background part runs in a new sandbox
//! with its own process numbers. The chat's host still runs in the old one,
//! so its number means nothing here; only its socket (a shared folder) does.
//! Here that is made by rewriting `host_pid` in the record to a number that
//! is not running.

use mimir_core::approvals::Answer;
use mimir_core::runner::{Config, Runner};
use mimir_core::task::{Entry, Mode, Status};
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

/// A number no process has (above the kernel's largest).
const NOBODY: i64 = 4_999_999;

const HOST_LOST: &str = "This task stopped unexpectedly. Press Continue to carry on.";

struct Env {
    dir: PathBuf,
}

impl Env {
    /// Runs hosted, as on a real PC, so a second runner can take the run over.
    fn new(tag: &str) -> Env {
        let dir = std::env::temp_dir().join(format!("p60-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(dir.join("proj")).unwrap();
        // SAFETY: nextest runs each check in its own process.
        unsafe {
            std::env::set_var("MIMIR_HOSTS", "plain");
            std::env::set_var("MIMIR_TEST_PROGRAM", env!("CARGO_BIN_EXE_mimir"));
            std::env::set_var("XDG_STATE_HOME", dir.join("state"));
            std::env::set_var("XDG_RUNTIME_DIR", dir.join("run"));
            std::env::set_var("STATION_HOST_LINGER_SECS", "1");
        }
        Env { dir }
    }

    /// A recording that waits to be let on (`step`), asks for an OK, takes a
    /// typed message and a change of mode, then waits for Stop.
    fn recording(&self) -> PathBuf {
        let session = "5f1c2e7a-6b3d-4c8e-9a10-11ee0c0f1a2b";
        let line = |v: serde_json::Value| serde_json::json!({"t": 0.0, "line": v.to_string()});
        let input = serde_json::json!({"t": 0.0, "in": ""});
        let lines = [
            input.clone(),
            line(serde_json::json!({"type": "system", "subtype": "init", "session_id": session})),
            line(serde_json::json!({"type": "system", "subtype": "status", "session_id": session})),
            serde_json::json!({"t": 0.0, "hook": {
                "session_id": session, "hook_event_name": "PermissionRequest",
                "tool_name": "Bash", "tool_input": {"command": "touch made-by-test.txt"},
                "cwd": "/work/proj"
            }}),
            input.clone(),
            input,
            serde_json::json!({"t": 0.0, "signal": "INT"}),
            serde_json::json!({"t": 0.0, "exit": 0}),
        ];
        let path = self.dir.join("p60.jsonl");
        let text: String = lines.iter().map(|l| format!("{l}\n")).collect();
        std::fs::write(&path, text).unwrap();
        std::fs::write(self.dir.join("step"), "1").unwrap();
        path
    }

    fn runner(&self) -> Runner {
        let exe = PathBuf::from(env!("CARGO_BIN_EXE_mimir"));
        let fake = exe.with_file_name("fake-claude");
        let path = |n: &str| self.dir.join(n).display().to_string();
        let stream = self.dir.join("p60.jsonl");
        if !stream.exists() {
            self.recording();
        }
        Runner::new(
            Config {
                claude: fake,
                hook_exe: exe,
                socket: self.dir.join("run/approvals.sock"),
                store_dir: self.dir.join("tasks"),
                env: vec![
                    ("FAKE_CLAUDE_STREAM".into(), stream.display().to_string()),
                    ("FAKE_CLAUDE_STEP_FILE".into(), path("step")),
                    ("FAKE_CLAUDE_INPUT".into(), path("input.log")),
                    ("FAKE_CLAUDE_HOOKS".into(), path("hooks.log")),
                ],
            },
            Arc::new(|| {}),
        )
        .unwrap()
    }

    fn log(&self, name: &str) -> String {
        std::fs::read_to_string(self.dir.join(name)).unwrap_or_default()
    }

    /// The one host record: its key and what it says.
    fn record(&self) -> Option<(String, serde_json::Value)> {
        let dir = self.dir.join("state/mimir/hosts");
        std::fs::read_dir(dir)
            .ok()?
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.extension().is_some_and(|x| x == "json"))
            .find_map(|p| {
                let key = p.file_stem()?.to_string_lossy().to_string();
                let v = serde_json::from_str(&std::fs::read_to_string(&p).ok()?).ok()?;
                Some((key, v))
            })
    }

    fn set(&self, key: &str, field: &str, value: serde_json::Value) {
        let p = self.dir.join(format!("state/mimir/hosts/{key}.json"));
        let mut v: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(&p).unwrap()).unwrap();
        v[field] = value;
        std::fs::write(&p, v.to_string()).unwrap();
    }

    /// Starts a task and ends its service, leaving the run in its host.
    /// Its key, and the process numbers of the host and of Claude Code.
    fn left_running(&self) -> (String, i32, i32) {
        let mut r = self.runner();
        r.new_task(&self.dir.join("proj"), "work on");
        until(&mut r, "the run is under way", |r| {
            r.tasks[0].task.session_id.is_some()
                && self
                    .record()
                    .is_some_and(|(_, v)| v["child_pid"].as_i64().is_some())
        });
        r.shutdown();
        drop(r);
        let (key, v) = self.record().expect("a host record");
        let pid = |f: &str| v[f].as_i64().unwrap() as i32;
        let (host, child) = (pid("host_pid"), pid("child_pid"));
        assert!(alive(host) && alive(child));
        (key, host, child)
    }
}

impl Drop for Env {
    fn drop(&mut self) {
        // Only processes this check started.
        if let Some((_, v)) = self.record() {
            for f in ["child_pid", "host_pid"] {
                if let Some(p) = v[f].as_i64().filter(|p| *p > 1 && *p != NOBODY) {
                    let ours = std::fs::read(format!("/proc/{p}/cmdline")).is_ok_and(|c| {
                        let c = String::from_utf8_lossy(&c);
                        c.contains("fake-claude") || c.contains("mimir\0host\0")
                    });
                    if ours {
                        // SAFETY: checked just above.
                        unsafe { libc::kill(p as i32, libc::SIGKILL) };
                    }
                }
            }
        }
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn alive(pid: i32) -> bool {
    std::fs::read_to_string(format!("/proc/{pid}/stat")).is_ok_and(|s| {
        s.rsplit_once(')')
            .is_some_and(|(_, r)| !r.trim_start().starts_with(['Z', 'X']))
    })
}

fn wait_gone(pid: i32, what: &str) {
    let end = Instant::now() + Duration::from_secs(10);
    while alive(pid) {
        assert!(Instant::now() < end, "still running: {what}");
        std::thread::sleep(Duration::from_millis(20));
    }
}

fn until(r: &mut Runner, what: &str, done: impl Fn(&Runner) -> bool) {
    let end = Instant::now() + Duration::from_secs(20);
    loop {
        r.tick();
        if done(r) {
            return;
        }
        assert!(
            Instant::now() < end,
            "timed out waiting for: {what}\n{:#?}",
            r.tasks
                .first()
                .map(|l| (&l.task.status, &l.task.entries, l.running()))
        );
        std::thread::sleep(Duration::from_millis(10));
    }
}

fn tick_for(r: &mut Runner, d: Duration) {
    let end = Instant::now() + d;
    while Instant::now() < end {
        r.tick();
        std::thread::sleep(Duration::from_millis(10));
    }
}

fn has_note(r: &Runner, note: &str) -> bool {
    r.tasks[0]
        .task
        .entries
        .iter()
        .any(|e| matches!(e, Entry::Note(n) if n == note))
}

#[test]
fn p60_a_chat_stays_working_and_steerable_when_the_host_number_is_not_seen() {
    let env = Env::new("join");
    let (key, _host, child) = env.left_running();
    env.set(&key, "host_pid", NOBODY.into());

    let mut r = env.runner();
    assert_eq!(r.tasks[0].task.status, Status::Working, "after the restart");
    assert!(r.tasks[0].running(), "joined: it has its control line");
    assert!(!has_note(&r, HOST_LOST));
    // Quiet moments never read as a lost host.
    tick_for(&mut r, Duration::from_millis(2500));
    assert_eq!(r.tasks[0].task.status, Status::Working);
    assert!(r.tasks[0].running() && !has_note(&r, HOST_LOST));
    let id = r.tasks[0].task.id.clone();

    // An approval is asked and answered.
    std::fs::write(env.dir.join("step"), "99").unwrap();
    until(&mut r, "the question", |r| {
        r.tasks[0].task.status == Status::NeedsYou
    });
    r.answer(&id, Answer::Allow);
    until(&mut r, "the answer reaches Claude Code", |_| {
        env.log("hooks.log").contains("allow")
    });
    // A typed message and a change of mode reach it.
    r.send(&id, "A message after the update.");
    until(&mut r, "the message reaches Claude Code", |_| {
        env.log("input.log").contains("A message after the update.")
    });
    r.set_mode(&id, Mode::Plan);
    until(&mut r, "the mode reaches Claude Code", |_| {
        env.log("input.log").contains("set_permission_mode")
    });
    // Stop ends the run.
    assert!(alive(child));
    r.stop(&id);
    wait_gone(child, "Claude Code after Stop");
    until(&mut r, "the run's end is read", |r| !r.tasks[0].running());
    assert_eq!(r.tasks[0].task.status, Status::Stopped);
    assert!(!has_note(&r, HOST_LOST));
}

#[test]
fn p60_stop_reaches_a_run_not_joined_and_signals_no_foreign_number() {
    let env = Env::new("kill");
    let (key, _host, child) = env.left_running();
    // The child's number in the record now belongs to somebody else here.
    let mut other = std::process::Command::new("sleep");
    std::os::unix::process::CommandExt::process_group(&mut other, 0);
    let mut other = other.arg("60").spawn().unwrap();
    env.set(&key, "host_pid", NOBODY.into());
    env.set(&key, "child_pid", other.id().into());

    mimir_core::host::kill_run(&key);

    wait_gone(child, "Claude Code after Stop on a run not joined");
    assert!(
        other.try_wait().unwrap().is_none(),
        "a number of another sandbox was signalled"
    );
    let _ = other.kill();
    let _ = other.wait();
}

#[test]
fn p60_a_joined_run_never_reads_a_foreign_number_as_its_own() {
    let env = Env::new("pid");
    let (key, _host, child) = env.left_running();
    env.set(&key, "host_pid", NOBODY.into());
    env.set(&key, "child_pid", std::process::id().into());
    let s = mimir_core::process::Session::attach(&key, 0, || {}).unwrap();
    assert_eq!(s.pid(), 0, "a number of another sandbox read as ours");
    assert!(s.descendants().is_empty());
    env.set(&key, "child_pid", child.into());
    drop(s);
    wait_gone(child, "Claude Code after the session was dropped");
}

#[test]
fn p60_a_living_hosts_files_are_never_tidied_away() {
    let env = Env::new("tidy");
    let (key, _host, child) = env.left_running();
    env.set(&key, "host_pid", NOBODY.into());
    let record = env.dir.join(format!("state/mimir/hosts/{key}.json"));
    std::fs::File::options()
        .write(true)
        .open(&record)
        .unwrap()
        .set_modified(std::time::SystemTime::now() - Duration::from_secs(3 * 24 * 3600))
        .unwrap();

    mimir_core::host::tidy_old();

    assert!(record.exists(), "a living host's record was removed");
    assert!(mimir_core::host::socket_path(&key).exists());
    mimir_core::host::kill_run(&key);
    wait_gone(child, "Claude Code");
}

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
    /// Processes this check started, ended with it.
    started: std::cell::RefCell<Vec<i32>>,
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
        Env {
            dir,
            started: Default::default(),
        }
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
                    ("FAKE_CLAUDE_ARGS".into(), path("args.log")),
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
        self.started.borrow_mut().extend([child, host]);
        (key, host, child)
    }
}

impl Drop for Env {
    fn drop(&mut self) {
        for &p in self.started.borrow().iter() {
            let ours = std::fs::read(format!("/proc/{p}/cmdline")).is_ok_and(|c| {
                let c = String::from_utf8_lossy(&c);
                c.contains("fake-claude") || c.contains("mimir\0host\0")
            });
            if ours {
                // SAFETY: checked just above.
                unsafe { libc::kill(p, libc::SIGKILL) };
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

/// What `flatpak-spawn --host` does, as far as these checks need it: the
/// program of a run is a process of its own on "the PC", which goes on when
/// the sandbox's side is gone.
const FLATPAK_SPAWN: &str = r#"#!/bin/sh
long=
while :; do
  case "$1" in
    --host) ;;
    --watch-bus) long=1 ;;
    --directory=*) cd "${1#--directory=}" ;;
    --env=*) export "${1#--env=}" ;;
    --unset-env=*) unset "${1#--unset-env=}" ;;
    *) break ;;
  esac
  shift
done
[ -z "$long" ] && exec "$@"
exec 3<&0
setsid "$@" <&3 &
wait $!
"#;

impl Env {
    /// As [`Env::new`], inside a pretend Flatpak.
    fn flatpak(tag: &str) -> Env {
        use std::os::unix::fs::PermissionsExt;
        let env = Env::new(tag);
        let bin = env.dir.join("bin");
        std::fs::create_dir_all(&bin).unwrap();
        let spawn = bin.join("flatpak-spawn");
        std::fs::write(&spawn, FLATPAK_SPAWN).unwrap();
        std::fs::set_permissions(&spawn, std::fs::Permissions::from_mode(0o755)).unwrap();
        let path = std::env::var("PATH").unwrap_or_default();
        // SAFETY: nextest runs each check in its own process.
        unsafe {
            std::env::set_var("PATH", format!("{}:{path}", bin.display()));
            std::env::set_var("MIMIR_FAKE_FLATPAK", "1");
            std::env::set_var("MIMIR_KEEP_FLATPAK_FOLDERS", "1");
        }
        env
    }

    /// The number the run has on "the PC", once its host wrote it down.
    fn real_pid(&self) -> i32 {
        self.run_other_than(0).0
    }

    /// The numbers (run on "the PC", host) of the run that isn't `old`.
    fn run_other_than(&self, old: i32) -> (i32, i32) {
        let dir = self.dir.join("state/mimir/hosts");
        let end = Instant::now() + Duration::from_secs(10);
        loop {
            let found = std::fs::read_dir(&dir)
                .into_iter()
                .flatten()
                .flatten()
                .filter(|e| e.path().extension().is_some_and(|x| x == "json"))
                .filter_map(|e| std::fs::read_to_string(e.path()).ok())
                .filter_map(|t| serde_json::from_str::<serde_json::Value>(&t).ok())
                .find_map(|v| {
                    let real = v["real_pid"].as_i64()? as i32;
                    let host = v["host_pid"].as_i64()? as i32;
                    (real != old && alive(real)).then_some((real, host))
                });
            if let Some((real, host)) = found {
                self.started.borrow_mut().extend([real, host]);
                return (real, host);
            }
            assert!(Instant::now() < end, "no number on the PC");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

/// Ends a host the hard way: its socket no longer answers, no end is written.
fn kill_host(host: i32) {
    // SAFETY: a host this check started.
    unsafe { libc::kill(host, libc::SIGKILL) };
    wait_gone(host, "the host");
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
}

/// The lost run is over: the chat reads Stopped, and the next message carries
/// the same conversation on as a fresh run, never refused as another app's.
fn carries_on(env: &Env, r: &mut Runner, old: i32) {
    let id = r.tasks[0].task.id.clone();
    let session = r.tasks[0].task.session_id.clone().unwrap();
    assert_eq!(r.tasks[0].task.status, Status::Stopped);
    assert!(has_note(r, HOST_LOST));
    assert!(
        r.own_recent(&id, now()),
        "what it just wrote would read as another app's"
    );
    r.send(&id, "carry on");
    until(r, "a fresh run on the same conversation", |_| {
        env.log("args.log")
            .lines()
            .any(|l| l.contains("--resume") && l.contains(&session))
    });
    assert_eq!(r.tasks[0].task.status, Status::Working);
    assert!(r.tasks[0].running());
    let (second, _) = env.run_other_than(old);
    r.stop(&id);
    until(r, "the fresh run ends after Stop", |r| {
        !alive(second) && !r.tasks[0].running()
    });
}

#[test]
fn p60_a_run_without_a_control_line_is_ended_at_start() {
    let env = Env::flatpak("orph");
    let (_key, host, _child) = env.left_running();
    let real = env.real_pid();
    kill_host(host);
    assert!(alive(real), "Claude Code works on without its host");

    let mut r = env.runner();

    wait_gone(real, "Claude Code with no control line");
    assert!(!r.tasks[0].running());
    let id = r.tasks[0].task.id.clone();
    assert!(
        r.held_stopped(&id),
        "its last words may not turn it Working"
    );
    carries_on(&env, &mut r, real);
}

#[test]
fn p60_a_host_lost_while_joined_leaves_no_run_behind() {
    let env = Env::flatpak("lost");
    let (_key, host, _child) = env.left_running();
    let real = env.real_pid();
    let mut r = env.runner();
    assert!(r.tasks[0].running());

    kill_host(host);

    wait_gone(real, "Claude Code with no control line");
    until(&mut r, "the lost run is read", |r| !r.tasks[0].running());
    carries_on(&env, &mut r, real);
}

#[test]
fn p60_a_number_that_is_not_that_run_any_more_is_left_alone() {
    let env = Env::flatpak("other");
    let (key, host, _child) = env.left_running();
    let real = env.real_pid();
    kill_host(host);
    // After a PC restart the number can belong to something else.
    let mut other = std::process::Command::new("sleep");
    std::os::unix::process::CommandExt::process_group(&mut other, 0);
    let mut other = other.arg("60").spawn().unwrap();
    env.set(&key, "real_pid", other.id().into());

    let r = env.runner();

    assert_eq!(r.tasks[0].task.status, Status::Stopped);
    assert!(has_note(&r, HOST_LOST));
    assert!(
        other.try_wait().unwrap().is_none(),
        "something else was ended"
    );
    assert!(alive(real));
    let _ = other.kill();
    let _ = other.wait();
}

#[test]
fn p60_a_host_that_misses_one_probe_stays_joined() {
    let env = Env::flatpak("stall");
    let (key, host, child) = env.left_running();
    let real = env.real_pid();
    env.set(&key, "host_pid", NOBODY.into());
    let mut r = env.runner();
    assert!(r.tasks[0].running());
    tick_for(&mut r, Duration::from_millis(1200));

    // A stalled moment: one probe times out, the next one is answered.
    // SAFETY: a host this check started.
    unsafe { libc::kill(host, libc::SIGSTOP) };
    tick_for(&mut r, Duration::from_millis(3500));
    // SAFETY: as above.
    unsafe { libc::kill(host, libc::SIGCONT) };
    tick_for(&mut r, Duration::from_millis(2500));

    assert_eq!(r.tasks[0].task.status, Status::Working);
    assert!(r.tasks[0].running(), "joined: it has its control line");
    assert!(!has_note(&r, HOST_LOST));
    assert!(r.tasks[0].task.host.is_some());
    assert!(alive(real));
    let id = r.tasks[0].task.id.clone();
    r.stop(&id);
    wait_gone(child, "Claude Code after Stop");
    until(&mut r, "the run's end is read", |r| !r.tasks[0].running());
    assert_eq!(r.tasks[0].task.status, Status::Stopped);
}

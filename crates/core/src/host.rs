//! A small host per job, so restarts never kill work (Stage 1 design, 4.1).
//! The service starts `mimir host <key>` in a systemd scope of
//! its own; the host starts the real child (Claude Code for a task) and
//! owns its input and output, so the service can stop, restart or update
//! while the child carries on. What the child prints goes to numbered 4 MB
//! chunk files on disk; the service reads them from the offset it saved and
//! talks to the host over a socket only the same user can use.
//!
//! Files, per job `<key>`:
//! *   `<state>/hosts/<key>.json`: the record (the job, the host's and the
//!     child's process ids and start times, the child's exit);
//! *   `<state>/hosts/<key>.out.<n>`: the child's output, bytes
//!     `n·4 MB ..`;
//! *   `<state>/hosts/<key>.log`: the host's own few lines;
//! *   `<runtime>/hosts/<key>.sock`: its socket (0600, same user only).

use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Read, Write};
use std::os::unix::net::{UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// The host protocol this build speaks, and the ones it still knows.
pub const PROTO: u32 = 1;
pub const KNOWN: [u32; 2] = [1, 2];
/// Output chunk size.
pub const CHUNK: u64 = 4 * 1024 * 1024;

/// What the host is asked to run.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct Job {
    /// "task" (a Claude Code task); later "phone" and "keeper".
    pub kind: String,
    pub task_id: String,
    pub program: PathBuf,
    pub args: Vec<String>,
    pub cwd: PathBuf,
    pub env: Vec<(String, String)>,
    /// Variables the child must not get.
    pub env_remove: Vec<String>,
}

/// A host's record.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct Record {
    pub proto: u32,
    pub job: Job,
    pub host_pid: i32,
    pub host_started: Option<u64>,
    pub child_pid: Option<i32>,
    /// In a Flatpak: the number Claude Code has on the PC itself (its
    /// process group is the run). `child_pid` there is only the portal helper.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub real_pid: Option<i32>,
    /// The child ended (its exit code, None by a signal), and all it
    /// printed is on disk.
    #[serde(default, with = "exit_wire")]
    pub exit: Option<Option<i32>>,
    /// The service saved up to here.
    pub out_offset_saved: u64,
}

/// How `Record::exit` is written. A plain `Option<Option<i32>>` writes an end
/// by a signal (`Some(None)`) as null, which reads back as "not ended": the
/// run would look alive until its host went. Not ended is left out; ended by
/// a signal is `"signal"`; an exit code is the number.
mod exit_wire {
    use serde::{Deserialize, Deserializer, Serialize, Serializer};

    #[derive(Serialize, Deserialize)]
    #[serde(untagged)]
    enum Wire {
        Code(i32),
        Signal(String),
    }

    pub fn serialize<S: Serializer>(v: &Option<Option<i32>>, s: S) -> Result<S::Ok, S::Error> {
        match v {
            None => s.serialize_none(),
            Some(Some(c)) => Wire::Code(*c).serialize(s),
            Some(None) => Wire::Signal("signal".into()).serialize(s),
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Option<i32>>, D::Error> {
        Ok(match Option::<Wire>::deserialize(d)? {
            None => None,
            Some(Wire::Code(c)) => Some(Some(c)),
            Some(Wire::Signal(_)) => Some(None),
        })
    }
}

pub fn state_dir() -> PathBuf {
    std::env::var_os("XDG_STATE_HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .unwrap_or_else(|| crate::paths::home().join(".local/state"))
        .join("mimir/hosts")
}

pub fn socket_dir() -> PathBuf {
    crate::sockets::runtime_dir().join("hosts")
}

fn record_path(key: &str) -> PathBuf {
    state_dir().join(format!("{key}.json"))
}

fn chunk_path(key: &str, n: u64) -> PathBuf {
    state_dir().join(format!("{key}.out.{n}"))
}

pub fn socket_path(key: &str) -> PathBuf {
    socket_dir().join(format!("{key}.sock"))
}

fn private_dir(d: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::create_dir_all(d)?;
    std::fs::set_permissions(d, std::fs::Permissions::from_mode(0o700))
}

pub fn read_record(key: &str) -> Option<Record> {
    serde_json::from_str(&std::fs::read_to_string(record_path(key)).ok()?).ok()
}

fn write_record(key: &str, r: &Record) {
    let p = record_path(key);
    let tmp = p.with_extension("json.tmp");
    if std::fs::write(&tmp, serde_json::to_vec(r).unwrap_or_default()).is_ok() {
        let _ = std::fs::rename(tmp, p);
    }
}

/// A process's start time (field 22 of its stat), to tell it from a later
/// process with the same id.
pub fn started_at(pid: i32) -> Option<u64> {
    let s = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    let (_, rest) = s.rsplit_once(')')?;
    rest.split_whitespace().nth(19)?.parse().ok()
}

fn alive(pid: i32) -> bool {
    std::fs::read_to_string(format!("/proc/{pid}/stat"))
        .ok()
        .and_then(|s| {
            s.rsplit_once(')')
                .map(|(_, r)| r.trim_start().chars().next())
        })
        .flatten()
        .is_some_and(|c| c != 'Z' && c != 'X')
}

/// Whether the host's process number is seen here and is still that host.
/// Only then do the record's `host_pid` and `child_pid` mean anything to this
/// process: in a Flatpak the host of before an update runs in the old
/// sandbox, with process numbers of its own.
pub fn host_seen(r: &Record) -> bool {
    alive(r.host_pid) && started_at(r.host_pid) == r.host_started && r.host_started.is_some()
}

/// Whether the host's socket answers with its greeting. The runtime folder
/// is shared by every sandbox, so this reaches a host whose number isn't seen.
pub fn answers(key: &str) -> bool {
    let Ok(s) = UnixStream::connect(socket_path(key)) else {
        return false;
    };
    let mut hello = String::new();
    s.set_read_timeout(Some(Duration::from_secs(2))).is_ok()
        && BufReader::new(s).read_line(&mut hello).is_ok()
        && hello.starts_with("mimir-host ")
}

/// Whether the host of `key` (its record `r`) still runs: its process number
/// is seen, or its socket answers.
pub fn host_alive(key: &str, r: &Record) -> bool {
    host_seen(r) || answers(key)
}

/// How often a host that isn't seen by number is asked over its socket.
const ASK_EVERY: Duration = Duration::from_secs(1);

/// So many questions in a row go unanswered before a followed host counts as
/// gone: one stalled moment under heavy load ends no run.
const MISSES: u8 = 3;

/// [`host_alive`] for a run that is followed closely: the socket is asked at
/// most once a second.
#[derive(Default)]
pub(crate) struct Watch(Option<(Instant, u8)>);

impl Watch {
    pub(crate) fn alive(&mut self, key: &str, r: &Record) -> bool {
        if host_seen(r) {
            self.0 = None;
            return true;
        }
        let misses = match self.0 {
            Some((at, misses)) if at.elapsed() < ASK_EVERY => misses,
            last => {
                let misses = if answers(key) {
                    0
                } else {
                    last.map_or(0, |(_, m)| m).saturating_add(1)
                };
                self.0 = Some((Instant::now(), misses));
                misses
            }
        };
        misses < MISSES
    }
}

/// What [`end_orphan`] found.
#[derive(Debug, PartialEq, Eq)]
pub enum Orphan {
    /// The run is over: ended now, or nothing is left at its number.
    Over,
    /// The host answers after all: nothing was touched.
    Alive,
    /// Nothing could be told: nothing was touched.
    Unknown,
}

/// For a host that is gone without saying how its run ended: in a Flatpak
/// the run on the PC may work on with nobody able to steer it, so it is ended
/// there, but only when the PC's own number still is that run.
pub fn end_orphan(key: &str) -> Orphan {
    if answers(key) {
        return Orphan::Alive;
    }
    let Some(r) = read_record(key) else {
        return Orphan::Unknown;
    };
    let Some(real) = r.real_pid.filter(|p| *p > 1) else {
        return Orphan::Unknown;
    };
    if r.exit.is_some() {
        return Orphan::Unknown;
    }
    let Some(list) = crate::flatpak::host_processes() else {
        return Orphan::Unknown;
    };
    match list.iter().find(|(pid, _)| *pid == real as u32) {
        None => Orphan::Over,
        Some((_, words)) if is_run(&r.job, words) => {
            log(key, &format!("host gone: ending its run ({real})"));
            crate::flatpak::end_host_group(real, Duration::from_secs(3));
            Orphan::Over
        }
        Some(_) => Orphan::Unknown,
    }
}

/// Whether the words of a process on the PC are this job's run: its program,
/// followed by its arguments, which name its conversation or its task. The
/// arguments are compared up to the first that holds other than plain ASCII
/// (`ps` may print such a word differently).
fn is_run(job: &Job, words: &[String]) -> bool {
    let program = job.program.display().to_string();
    let name = job
        .program
        .file_name()
        .map(|n| n.to_string_lossy().to_string())
        .unwrap_or_default();
    let want: Vec<&str> = job
        .args
        .iter()
        .flat_map(|a| a.split_whitespace())
        .take_while(|w| w.bytes().all(|b| b.is_ascii_graphic()))
        .collect();
    // A new conversation has no id yet: the approvals hook in its settings
    // names the task.
    let named = want.contains(&"--resume")
        || job
            .env
            .iter()
            .find(|(k, _)| k == "MIMIR_TASK_ID")
            .is_some_and(|(_, id)| !id.is_empty() && want.iter().any(|w| w.contains(id.as_str())));
    // A script's interpreter comes before the program's own word.
    named
        && words.iter().take(4).enumerate().any(|(i, w)| {
            (*w == program || *w == name)
                && words.len() > i + want.len()
                && words[i + 1..=i + want.len()] == want[..]
        })
}

/// How hosts are started on this PC: "scope" (systemd-run, the normal
/// way), "plain" (a detached process; checks), or "off" (no hosts: work
/// runs inside the service, as before Stage 1).
fn mode() -> String {
    // A Flatpak has no systemd of its own: hosts are plain processes
    // inside the sandbox.
    let default = if crate::flatpak::active() {
        "plain"
    } else {
        "scope"
    };
    std::env::var("MIMIR_HOSTS").unwrap_or_else(|_| default.into())
}

/// Ends the run in a host this service is not joined to (Stop): its
/// process group, if the host's number is seen here; otherwise the host is
/// asked over its socket, and if that doesn't answer either, the run is ended
/// on the PC.
pub fn kill_run(key: &str) {
    let Some(r) = read_record(key) else { return };
    if !host_seen(&r) {
        if r.exit.is_none() {
            match Link::connect(key) {
                Ok(mut l) => {
                    let _ = l.kill();
                }
                Err(_) => {
                    end_orphan(key);
                }
            }
        }
        return;
    }
    if let Some(p) = r.child_pid
        && p > 1
    {
        if let Some(real) = r.real_pid {
            // In a Flatpak the child is only the portal helper: end the run
            // on the PC, then the helper.
            crate::flatpak::end_host_group(real, Duration::from_secs(3));
        }
        // SAFETY: plain kill(2) on the group of a run whose host is seen
        // here (so the id is still that run's).
        unsafe {
            libc::kill(-p, libc::SIGKILL);
            libc::kill(p, libc::SIGKILL);
        }
    }
}

/// Whether jobs run in hosts.
pub fn enabled() -> bool {
    mode() != "off"
}

/// A fresh key for a task's next run.
pub fn new_key(task_id: &str) -> String {
    let ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    format!("t{}-{ms}", crate::needs::short_hash(task_id))
}

/// Starts a host for `job` under `key` and does not wait for it: the child
/// to hand to [`await_link`].
pub fn spawn(key: &str, job: &Job) -> std::io::Result<std::process::Child> {
    use std::process::{Command, Stdio};
    private_dir(&state_dir())?;
    private_dir(&socket_dir())?;
    write_record(
        key,
        &Record {
            proto: PROTO,
            job: job.clone(),
            ..Default::default()
        },
    );
    let me = crate::paths::own_program();
    let mut cmd = if mode() == "plain" {
        let mut c = Command::new(&me);
        c.args(["host", key]);
        c
    } else {
        let uid = unsafe { libc::getuid() };
        let mut c = Command::new("systemd-run");
        c.args(["--user", "--scope", "--quiet", "--collect"])
            .arg("--slice=mimir-sessions.slice")
            .arg(format!("--unit=mimir-host-{key}"))
            .arg("--")
            .arg(&me)
            .args(["host", key])
            .env("XDG_RUNTIME_DIR", format!("/run/user/{uid}"))
            .env(
                "DBUS_SESSION_BUS_ADDRESS",
                format!("unix:path=/run/user/{uid}/bus"),
            );
        // The host itself needs the service's runtime folder.
        if let Some(r) = std::env::var_os("XDG_RUNTIME_DIR") {
            c.env("MIMIR_HOST_RUNTIME", r);
        }
        c
    };
    crate::process::without_systemd(&mut cmd);
    std::os::unix::process::CommandExt::process_group(&mut cmd, 0);
    cmd.stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
}

/// Waits (up to 5 s) until the host started by [`spawn`] answers on its
/// socket. Slow: never call it on the service's thread. On failure the
/// host is ended; its record is left for the caller to remove.
pub fn await_link(key: &str, mut child: std::process::Child) -> std::io::Result<Link> {
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        if let Ok(l) = Link::connect(key) {
            // systemd-run becomes the host; a plain host is our child:
            // either way, collected when it ends.
            std::thread::spawn(move || {
                let _ = child.wait();
            });
            return Ok(l);
        }
        if child.try_wait().ok().flatten().is_some() || Instant::now() > deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(std::io::Error::other("the host didn't start"));
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

/// Starts a host for `job` under `key`, and waits until its socket answers.
pub fn start(key: &str, job: &Job) -> std::io::Result<Link> {
    let r = spawn(key, job).and_then(|c| await_link(key, c));
    if r.is_err() {
        let _ = std::fs::remove_file(record_path(key));
    }
    r
}

/// The service's line to one host.
pub struct Link {
    pub key: String,
    stream: UnixStream,
    pub proto: u32,
}

impl Link {
    /// Connects to a running host (after a restart too).
    pub fn connect(key: &str) -> std::io::Result<Link> {
        let s = UnixStream::connect(socket_path(key))?;
        s.set_read_timeout(Some(Duration::from_secs(2)))?;
        let mut hello = String::new();
        BufReader::new(s.try_clone()?).read_line(&mut hello)?;
        let proto: u32 = hello
            .trim()
            .strip_prefix("mimir-host ")
            .and_then(|n| n.parse().ok())
            .ok_or_else(|| std::io::Error::other("not a host"))?;
        if !KNOWN.contains(&proto) {
            return Err(std::io::Error::other("a host this build doesn't know"));
        }
        Ok(Link {
            key: key.to_string(),
            stream: s,
            proto,
        })
    }

    fn say(&mut self, v: serde_json::Value) -> std::io::Result<()> {
        writeln!(self.stream, "{v}")?;
        self.stream.flush()
    }

    /// One line to the child's input.
    pub fn send_line(&mut self, line: &str) -> std::io::Result<()> {
        self.say(serde_json::json!({ "send": line }))
    }

    pub fn close_input(&mut self) -> std::io::Result<()> {
        self.say(serde_json::json!({ "close": true }))
    }

    /// A signal to the child (SIGINT ends Claude Code's turn).
    pub fn signal(&mut self, sig: i32) -> std::io::Result<()> {
        self.say(serde_json::json!({ "signal": sig }))
    }

    /// Ends the child and everything it started.
    pub fn kill(&mut self) -> std::io::Result<()> {
        self.say(serde_json::json!({ "kill": true }))
    }

    /// Everything before `offset` is saved: earlier chunks can go.
    pub fn saved(&mut self, offset: u64) -> std::io::Result<()> {
        self.say(serde_json::json!({ "saved": offset }))
    }

    /// The child's end was read: the host can tidy up and go.
    pub fn collected(&mut self) -> std::io::Result<()> {
        self.say(serde_json::json!({ "collected": true }))
    }
}

/// Reads a host's output from `offset` on as it grows: complete lines,
/// and the offset after them. None while nothing new is there.
pub fn read_from(key: &str, offset: u64) -> Option<(Vec<String>, u64)> {
    let mut buf = vec![];
    let mut at = offset;
    loop {
        let n = at / CHUNK;
        let Ok(mut f) = std::fs::File::open(chunk_path(key, n)) else {
            break;
        };
        use std::io::Seek;
        if f.seek(std::io::SeekFrom::Start(at - n * CHUNK)).is_err() {
            break;
        }
        let mut more = vec![];
        let _ = f.read_to_end(&mut more);
        if more.is_empty() {
            break;
        }
        at += more.len() as u64;
        buf.extend(more);
        if !at.is_multiple_of(CHUNK) {
            break;
        }
    }
    let end = buf.iter().rposition(|b| *b == b'\n')? + 1;
    let lines = String::from_utf8_lossy(&buf[..end])
        .lines()
        .map(str::to_string)
        .collect();
    Some((lines, offset + end as u64))
}

/// The total bytes the host has written.
pub fn written(key: &str) -> u64 {
    let mut n = 0;
    let mut total = 0;
    while let Ok(m) = std::fs::metadata(chunk_path(key, n)) {
        total = n * CHUNK + m.len();
        n += 1;
    }
    total
}

/// Removes a finished host's files.
pub fn remove_files(key: &str) {
    let mut n = 0;
    while std::fs::remove_file(chunk_path(key, n)).is_ok() || n < 1 {
        n += 1;
    }
    for p in [
        record_path(key),
        state_dir().join(format!("{key}.log")),
        socket_path(key),
    ] {
        let _ = std::fs::remove_file(p);
    }
}

/// Leftovers older than a day (a host gone without tidying up).
pub fn tidy_old() {
    let Ok(d) = std::fs::read_dir(state_dir()) else {
        return;
    };
    let day = Duration::from_secs(24 * 3600);
    for e in d.flatten() {
        let p = e.path();
        let Some(name) = p.file_name().map(|n| n.to_string_lossy().to_string()) else {
            continue;
        };
        let Some(key) = name.strip_suffix(".json") else {
            continue;
        };
        let old = e
            .metadata()
            .and_then(|m| m.modified())
            .ok()
            .and_then(|t| t.elapsed().ok())
            .is_some_and(|a| a > day);
        if old && !answers(key) && read_record(key).is_none_or(|r| !host_seen(&r)) {
            remove_files(key);
        }
    }
}

// ---------- The host itself ----------

fn log(key: &str, what: &str) {
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(state_dir().join(format!("{key}.log")))
    {
        let _ = writeln!(f, "{} {what}", crate::needs::now());
    }
}

/// How long a host waits, after its child ended, for the service to read
/// the end (`STATION_HOST_LINGER_SECS` for checks).
fn linger() -> Duration {
    std::env::var("STATION_HOST_LINGER_SECS")
        .ok()
        .and_then(|s| s.parse().ok())
        .map(Duration::from_secs)
        .unwrap_or(Duration::from_secs(600))
}

/// `mimir host <key>`: runs the job in `<key>.json` until it ends
/// and its end is collected.
pub fn main(args: &[String]) -> i32 {
    let Some(key) = args.first().cloned() else {
        eprintln!("usage: mimir host <key>");
        return 2;
    };
    if let Some(r) = std::env::var_os("MIMIR_HOST_RUNTIME") {
        // SAFETY: before any thread starts.
        unsafe { std::env::set_var("XDG_RUNTIME_DIR", r) };
    }
    // Its own session: the service's end can't reach it through a terminal
    // or a signal to its group.
    unsafe { libc::setsid() };
    match run(&key) {
        Ok(()) => 0,
        Err(e) => {
            log(&key, &format!("stopped: {e}"));
            1
        }
    }
}

/// The command a host runs for `job`. In a Flatpak the host itself lives
/// in the sandbox, but Claude Code must run on the PC with the person's
/// own PATH, HOME and tools (git, build tools, adb): it goes through the
/// host portal, which brings the PC's environment and only the variables
/// the job sets or removes.
pub(crate) fn job_command(job: &Job, in_flatpak: bool) -> std::process::Command {
    let mut cmd = std::process::Command::new(&job.program);
    cmd.args(&job.args).current_dir(&job.cwd);
    crate::process::without_systemd(&mut cmd);
    for k in &job.env_remove {
        cmd.env_remove(k);
    }
    for (k, v) in &job.env {
        cmd.env(k, v);
    }
    if in_flatpak {
        crate::flatpak::wrap_for_host_tracked(cmd)
    } else {
        cmd
    }
}

fn run(key: &str) -> std::io::Result<()> {
    use std::os::unix::process::CommandExt;
    use std::process::Stdio;
    let mut rec = read_record(key).ok_or_else(|| std::io::Error::other("no record"))?;
    let sock = socket_path(key);
    let _ = std::fs::remove_file(&sock);
    let listener = UnixListener::bind(&sock)?;
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&sock, std::fs::Permissions::from_mode(0o600))?;
    }
    let job = rec.job.clone();
    let mut cmd = job_command(&job, crate::flatpak::active());
    cmd.stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(if crate::flatpak::active() {
            Stdio::piped()
        } else {
            Stdio::null()
        })
        .process_group(0);
    // SAFETY: prctl is async-signal-safe: the child never runs on with
    // nobody holding its pipes.
    unsafe {
        cmd.pre_exec(|| {
            libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM);
            Ok(())
        });
    }
    let mut child = cmd.spawn()?;
    let pid = child.id() as i32;
    rec.host_pid = std::process::id() as i32;
    rec.host_started = started_at(rec.host_pid);
    rec.child_pid = Some(pid);
    write_record(key, &rec);
    log(key, &format!("started {} ({pid})", job.program.display()));
    let stdin = Arc::new(Mutex::new(child.stdin.take()));
    // In a Flatpak: the PC's own number for the run, reported first on
    // stderr; the rest of stderr is read and dropped.
    let real = Arc::new(std::sync::atomic::AtomicI32::new(0));
    if let Some(mut err) = child.stderr.take() {
        let (real, k) = (real.clone(), key.to_string());
        std::thread::spawn(move || {
            let mut r = BufReader::new(&mut err);
            let mut first = String::new();
            if r.read_line(&mut first).is_ok()
                && let Some(n) = first
                    .trim()
                    .strip_prefix(crate::flatpak::PID_MARK)
                    .and_then(|n| n.parse::<i32>().ok())
                && n > 1
            {
                real.store(n, std::sync::atomic::Ordering::SeqCst);
                if let Some(mut rec) = read_record(&k) {
                    rec.real_pid = Some(n);
                    write_record(&k, &rec);
                }
            }
            let _ = std::io::copy(&mut r, &mut std::io::sink());
        });
    }
    let mut out = child.stdout.take().expect("piped");
    // The child's output, to the chunk files.
    let k = key.to_string();
    let copier = std::thread::spawn(move || {
        let mut at = 0u64;
        let mut buf = vec![0u8; 64 * 1024];
        let mut file: Option<(u64, std::fs::File)> = None;
        loop {
            let n = match out.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => n,
            };
            let mut data = &buf[..n];
            while !data.is_empty() {
                let c = at / CHUNK;
                if file.as_ref().is_none_or(|(fc, _)| *fc != c) {
                    use std::os::unix::fs::OpenOptionsExt;
                    match std::fs::OpenOptions::new()
                        .create(true)
                        .append(true)
                        .mode(0o600)
                        .open(chunk_path(&k, c))
                    {
                        Ok(f) => file = Some((c, f)),
                        Err(_) => return,
                    }
                }
                let room = ((c + 1) * CHUNK - at) as usize;
                let take = room.min(data.len());
                if let Some((_, f)) = &mut file
                    && f.write_all(&data[..take]).is_err()
                {
                    return;
                }
                at += take as u64;
                data = &data[take..];
            }
        }
    });
    let collected = Arc::new(std::sync::atomic::AtomicBool::new(false));
    let saved = Arc::new(Mutex::new(0u64));
    // The service's commands.
    {
        let stdin = stdin.clone();
        let collected = collected.clone();
        let saved = saved.clone();
        let real = real.clone();
        let k = key.to_string();
        let me = unsafe { libc::getuid() };
        std::thread::spawn(move || {
            for c in listener.incoming().flatten() {
                if peer_uid(&c) != Some(me) {
                    continue;
                }
                let (stdin, collected, saved, real, k) = (
                    stdin.clone(),
                    collected.clone(),
                    saved.clone(),
                    real.clone(),
                    k.clone(),
                );
                std::thread::spawn(move || serve(c, pid, &real, &stdin, &collected, &saved, &k));
            }
        });
    }
    let status = child.wait();
    let _ = copier.join();
    let code = status
        .ok()
        .and_then(|s| exit_code(s.code(), crate::flatpak::active()));
    let mut rec = read_record(key).unwrap_or(rec);
    rec.exit = Some(code);
    write_record(key, &rec);
    log(key, &format!("ended ({code:?})"));
    let until = Instant::now() + linger();
    while !collected.load(std::sync::atomic::Ordering::SeqCst) && Instant::now() < until {
        std::thread::sleep(Duration::from_millis(100));
    }
    let _ = std::fs::remove_file(&sock);
    if collected.load(std::sync::atomic::Ordering::SeqCst) {
        remove_files(key);
    }
    Ok(())
}

fn peer_uid(s: &UnixStream) -> Option<u32> {
    let mut cred = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut len = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: getsockopt writes at most `len` bytes into `cred`.
    let rc = unsafe {
        libc::getsockopt(
            std::os::fd::AsRawFd::as_raw_fd(s),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            &mut cred as *mut _ as *mut libc::c_void,
            &mut len,
        )
    };
    (rc == 0).then_some(cred.uid)
}

type Input = Arc<Mutex<Option<std::process::ChildStdin>>>;

/// What a finished child's end is saved as (None: it died by a signal).
/// Through `flatpak-spawn` a signal death comes back as the shell's number
/// for it (143 for TERM, 137 for KILL; measured on this PC, also when the
/// program on the PC is the one signalled): read that as a signal, so a stop
/// stays "You stopped this task".
pub(crate) fn exit_code(code: Option<i32>, in_flatpak: bool) -> Option<i32> {
    match code {
        Some(c) if in_flatpak && (129..=192).contains(&c) => None,
        c => c,
    }
}

fn serve(
    mut c: UnixStream,
    pid: i32,
    real: &std::sync::atomic::AtomicI32,
    stdin: &Input,
    collected: &std::sync::atomic::AtomicBool,
    saved: &Mutex<u64>,
    key: &str,
) {
    if writeln!(c, "mimir-host {PROTO}").is_err() {
        return;
    }
    let Ok(r) = c.try_clone() else { return };
    for line in BufReader::new(r).lines().map_while(Result::ok) {
        let Ok(v) = serde_json::from_str::<serde_json::Value>(&line) else {
            continue;
        };
        if let Some(t) = v["send"].as_str()
            && let Ok(mut g) = stdin.lock()
            && let Some(i) = g.as_mut()
        {
            let _ = writeln!(i, "{t}");
            let _ = i.flush();
        }
        if v["close"].as_bool() == Some(true)
            && let Ok(mut g) = stdin.lock()
        {
            *g = None;
        }
        if let Some(sig) = v["signal"].as_i64() {
            let r = real.load(std::sync::atomic::Ordering::SeqCst);
            if r > 1 {
                // The program on the PC itself (the portal helper only
                // passes some signals on).
                crate::flatpak::host_cmd("kill")
                    .arg(format!("-{sig}"))
                    .arg(r.to_string())
                    .stdin(std::process::Stdio::null())
                    .stdout(std::process::Stdio::null())
                    .stderr(std::process::Stdio::null())
                    .status()
                    .ok();
            } else {
                // SAFETY: a signal to the child this host started.
                unsafe { libc::kill(pid, sig as i32) };
            }
        }
        if v["kill"].as_bool() == Some(true) {
            let r = real.load(std::sync::atomic::Ordering::SeqCst);
            if r > 1 {
                // The run on the PC: TERM to its group, wait, then KILL.
                crate::flatpak::end_host_group(r, Duration::from_secs(3));
            }
            // SAFETY: the child's own process group.
            unsafe { libc::kill(-pid, libc::SIGTERM) };
            std::thread::sleep(Duration::from_millis(500));
            unsafe { libc::kill(-pid, libc::SIGKILL) };
        }
        if let Some(n) = v["saved"].as_u64()
            && let Ok(mut s) = saved.lock()
            && n > *s
        {
            // Whole chunks before it are done with; never cut a file still
            // being written.
            for c in (*s / CHUNK)..(n / CHUNK) {
                let _ = std::fs::remove_file(chunk_path(key, c));
            }
            *s = n;
            if let Some(mut r) = read_record(key) {
                r.out_offset_saved = n;
                write_record(key, &r);
            }
        }
        if v["collected"].as_bool() == Some(true) {
            collected.store(true, std::sync::atomic::Ordering::SeqCst);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn p60_only_that_very_run_is_taken_for_the_job() {
        let words = |s: &str| -> Vec<String> { s.split_whitespace().map(str::to_string).collect() };
        let job = Job {
            program: "/home/p/.local/bin/claude".into(),
            args: vec![
                "-p".into(),
                "--resume".into(),
                "abc-1".into(),
                "--append-system-prompt".into(),
                "Mímir shows\nit".into(),
            ],
            ..Default::default()
        };
        let run = "/home/p/.local/bin/claude -p --resume abc-1 --append-system-prompt";
        assert!(is_run(&job, &words(&format!("{run} M??mir shows it"))));
        assert!(is_run(&job, &words(&format!("node {run} x"))));
        // Another conversation, another program, or only its first words.
        assert!(!is_run(&job, &words(&run.replace("abc-1", "abc-2"))));
        assert!(!is_run(&job, &words(&run.replace("bin/claude", "bin/vim"))));
        assert!(!is_run(&job, &words("/home/p/.local/bin/claude -p")));
        assert!(!is_run(&job, &words("sleep 60")));
        // Words that name neither a conversation nor a task: not told apart.
        let bare = Job {
            args: vec!["-p".into()],
            ..job.clone()
        };
        assert!(!is_run(&bare, &words(run)));
    }

    #[test]
    fn claude_runs_on_the_pc_when_the_host_is_in_a_flatpak() {
        let job = Job {
            kind: "task".into(),
            task_id: "t".into(),
            program: "/home/p/.local/bin/claude".into(),
            args: vec!["-p".into()],
            cwd: "/home/p/proj".into(),
            env: vec![("MIMIR_TASK".into(), "1".into())],
            env_remove: vec!["INVOCATION_ID".into()],
        };
        let words = |c: &std::process::Command| -> Vec<String> {
            c.get_args()
                .map(|s| s.to_string_lossy().to_string())
                .collect()
        };
        let c = job_command(&job, true);
        assert_eq!(c.get_program(), "flatpak-spawn");
        let a = words(&c);
        assert_eq!(a[0], "--host");
        assert!(a.contains(&"--directory=/home/p/proj".to_string()));
        assert!(a.contains(&"--env=MIMIR_TASK=1".to_string()));
        assert!(a.contains(&"--unset-env=INVOCATION_ID".to_string()));
        // No sandbox variable is handed on: the PC's own PATH and HOME stay.
        assert!(
            !a.iter()
                .any(|w| w.starts_with("--env=PATH") || w.starts_with("--env=HOME"))
        );
        assert_eq!(&a[a.len() - 2..], ["/home/p/.local/bin/claude", "-p"]);
        // Outside a Flatpak it is started directly, as before.
        let d = job_command(&job, false);
        assert_eq!(d.get_program(), "/home/p/.local/bin/claude");
        assert_eq!(d.get_current_dir().unwrap().to_str(), Some("/home/p/proj"));
    }

    /// In a Flatpak the run is watched over the portal (a KILLed helper
    /// takes the program with it) and reports its own number on the PC.
    #[test]
    fn a_flatpak_run_is_watched_and_reports_its_pc_number() {
        let job = Job {
            kind: "task".into(),
            task_id: "t".into(),
            program: "/p/claude".into(),
            args: vec!["-p".into()],
            cwd: "/p".into(),
            ..Default::default()
        };
        let c = job_command(&job, true);
        let a: Vec<String> = c
            .get_args()
            .map(|s| s.to_string_lossy().to_string())
            .collect();
        assert!(a.contains(&"--watch-bus".to_string()));
        let i = a.iter().position(|w| w == "sh").expect("shell wrapper");
        assert!(a[i + 2].contains(crate::flatpak::PID_MARK.trim_end()));
        assert!(a[i + 2].contains("exec"));
    }

    /// The window's PATH and D-Bus address are the sandbox's: a task that runs
    /// on the PC through the portal never gets them (nor the sandbox's XDG
    /// folders); the PC's own stand. Desktop variables that are the same on
    /// both sides still go.
    #[test]
    fn a_flatpak_task_never_gets_the_sandbox_environment() {
        let job = Job {
            kind: "task".into(),
            task_id: "t".into(),
            program: "/p/claude".into(),
            cwd: "/p".into(),
            env: vec![
                ("PATH".into(), "/app/bin:/usr/bin".into()),
                (
                    "DBUS_SESSION_BUS_ADDRESS".into(),
                    "unix:path=/run/flatpak/bus".into(),
                ),
                ("XDG_RUNTIME_DIR".into(), "/run/user/1000".into()),
                ("XDG_DATA_HOME".into(), "/home/p/.var/app/x/data".into()),
                ("FLATPAK_ID".into(), "x".into()),
                ("WAYLAND_DISPLAY".into(), "wayland-0".into()),
                ("MIMIR_TASK".into(), "1".into()),
            ],
            ..Default::default()
        };
        let a: Vec<String> = job_command(&job, true)
            .get_args()
            .map(|s| s.to_string_lossy().to_string())
            .collect();
        for bad in ["--env=PATH", "--env=DBUS", "--env=XDG_", "--env=FLATPAK_"] {
            assert!(!a.iter().any(|w| w.starts_with(bad)), "{bad}: {a:?}");
        }
        assert!(
            !a.iter()
                .any(|w| w.contains("/app/bin") || w.contains("/run/flatpak"))
        );
        assert!(a.contains(&"--env=WAYLAND_DISPLAY=wayland-0".to_string()));
        assert!(a.contains(&"--env=MIMIR_TASK=1".to_string()));
        // Outside a Flatpak nothing is dropped.
        let d = job_command(&job, false);
        assert!(d.get_envs().any(|(k, _)| k == "PATH"));
    }

    /// Through flatpak-spawn a signal death arrives as 128 + the signal.
    #[test]
    fn a_signal_death_through_the_portal_reads_as_a_signal() {
        assert_eq!(exit_code(Some(143), true), None);
        assert_eq!(exit_code(Some(137), true), None);
        assert_eq!(exit_code(Some(2), true), Some(2));
        assert_eq!(exit_code(Some(0), true), Some(0));
        assert_eq!(exit_code(Some(143), false), Some(143));
        assert_eq!(exit_code(None, true), None);
        // And saved, it reads back as ended by a signal.
        let r = Record {
            exit: Some(exit_code(Some(143), true)),
            ..Default::default()
        };
        let back: Record = serde_json::from_str(&serde_json::to_string(&r).unwrap()).unwrap();
        assert_eq!(back.exit, Some(None));
    }

    #[test]
    fn an_end_by_signal_is_saved_as_ended() {
        for exit in [None, Some(None), Some(Some(0)), Some(Some(137))] {
            let r = Record {
                exit,
                ..Default::default()
            };
            let back: Record = serde_json::from_str(&serde_json::to_string(&r).unwrap()).unwrap();
            assert_eq!(back.exit, exit);
        }
    }

    /// A real host whose process dies by a signal (what Mimir's own stop
    /// does after the grace time): the record says it ended, at once.
    #[test]
    fn a_host_whose_process_dies_by_signal_records_the_end() {
        let dir = std::env::temp_dir().join(format!("mimir-host-sig-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        // SAFETY: the only test that sets these; no other thread reads them yet.
        unsafe {
            std::env::set_var("XDG_STATE_HOME", dir.join("state"));
            std::env::set_var("XDG_RUNTIME_DIR", &dir);
            std::env::set_var("STATION_HOST_LINGER_SECS", "0");
        }
        private_dir(&state_dir()).unwrap();
        private_dir(&socket_dir()).unwrap();
        let key = "tsig-1";
        write_record(
            key,
            &Record {
                proto: PROTO,
                job: Job {
                    kind: "task".into(),
                    task_id: "t".into(),
                    program: "/bin/sh".into(),
                    args: vec!["-c".into(), "kill -TERM $$".into()],
                    cwd: dir.clone(),
                    ..Default::default()
                },
                ..Default::default()
            },
        );
        run(key).unwrap();
        let r = read_record(key).expect("record kept");
        assert_eq!(r.exit, Some(None), "ended by a signal, and saved as ended");
        let _ = std::fs::remove_dir_all(&dir);
    }
}

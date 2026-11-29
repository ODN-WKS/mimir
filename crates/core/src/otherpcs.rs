//! The other PCs on the owner's list: how busy each one is. One `ssh` child
//! per PC runs a fixed, read-only `sh` loop there that prints a line of plain
//! numbers every 3 s; this PC does the sums. Only those numbers are ever read
//! from it: nothing is run, shown as text or logged.
//!
//! The list is read from the settings file itself and nowhere else, so an edit
//! counts while the service runs, and no app can send one in.

use crate::settings::OtherPc;
use mimir_proto::{TruthOtherPc, TruthStats};
use std::io::Read;
use std::os::fd::AsRawFd;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// At most this many other PCs.
pub const MAX_PCS: usize = 8;
const MAX_NAME: usize = 40;
const MAX_LINE: usize = 512;
/// A PC is online while its newest good line is younger than this; a child
/// that says nothing good for this long is ended.
const FRESH: Duration = Duration::from_secs(15);
/// The wait before an ended child is started again.
const AGAIN: Duration = Duration::from_secs(15);
/// How often the settings' list is looked at.
const LOOK: Duration = Duration::from_secs(5);

/// Runs on the other PC. It only reads. No single quotes or backslashes: it
/// travels inside single quotes (see [`remote_arg`]).
///
/// A line: processor time total and idle, memory total and available (kB),
/// processors, graphics load, processor and graphics temperature
/// (millidegrees), `-` for what can't be read. The temperatures follow
/// `pcstats::cpu_temp_in` and `pcstats::gpu_temp_in`.
const SCRIPT: &str = r#"
export LC_ALL=C
while :; do
  total=; idle=; n=0
  while read -r k a b c d e f g h rest; do
    case $k in
      cpu) total=$((a+b+c+d+e+f+g+h)); idle=$((d+e));;
      cpu[0-9]*) n=$((n+1));;
      *) break;;
    esac
  done < /proc/stat
  [ -n "$total" ] || exit 1
  mt=; ma=
  while read -r k v rest; do
    case $k in
      MemTotal:) mt=$v;;
      MemAvailable:) ma=$v;;
    esac
  done < /proc/meminfo
  gpu=-
  for f in /sys/class/drm/card*/device/gpu_busy_percent; do
    v=
    read -r v 2>/dev/null < "$f"
    case $v in ""|*[!0-9]*) continue;; esac
    if [ "$gpu" = - ] || [ "$v" -gt "$gpu" ]; then gpu=$v; fi
  done
  sum=0; cnt=0; pkg=; amd=; gt=
  for chip in /sys/class/hwmon/hwmon*; do
    name=
    read -r name 2>/dev/null < "$chip/name"
    case $name in coretemp|k10temp|zenpower|amdgpu) ;; *) continue;; esac
    tdie=; tctl=; first=
    for t in "$chip"/temp*_input; do
      v=
      read -r v 2>/dev/null < "$t"
      case $v in ""|0|*[!0-9]*) continue;; esac
      label=
      read -r label 2>/dev/null < "${t%_input}_label"
      case $name in
        coretemp)
          case $label in
            "Core "*) sum=$((sum+v)); cnt=$((cnt+1));;
            Package*) [ -n "$pkg" ] || pkg=$v;;
          esac;;
        amdgpu)
          if [ "$label" = edge ]; then
            if [ -z "$gt" ] || [ "$v" -gt "$gt" ]; then gt=$v; fi
          fi;;
        *)
          [ -n "$first" ] || first=$v
          case $label in
            Tdie) tdie=$v;;
            Tctl) tctl=$v;;
          esac;;
      esac
    done
    case $name in
      k10temp|zenpower) [ -n "$amd" ] || amd=${tdie:-${tctl:-$first}};;
    esac
  done
  if [ "$cnt" -gt 0 ]; then ct=$((sum/cnt)); else ct=${pkg:-$amd}; fi
  echo "$total $idle $mt $ma $n $gpu ${ct:--} ${gt:--}" || exit 0
  sleep 3
done
"#;

/// The one argument the other PC's login shell gets: `sh` runs the script,
/// whatever that shell is.
fn remote_arg() -> String {
    format!("exec sh -c '{SCRIPT}'")
}

/// The command that reaches one PC. Inside a Flatpak it is the PC's own
/// `ssh`, and `--watch-bus` ends it with the app.
fn command(ssh: &[String]) -> Command {
    let mut c = if crate::flatpak::active() {
        let mut c = Command::new("flatpak-spawn");
        c.args(["--host", "--watch-bus", "ssh"]);
        c
    } else {
        Command::new("ssh")
    };
    c.args([
        "-T",
        "-o",
        "BatchMode=yes",
        "-o",
        "ConnectTimeout=5",
        "-o",
        "ServerAliveInterval=5",
        "-o",
        "ServerAliveCountMax=2",
    ])
    .args(ssh)
    .arg(remote_arg());
    c
}

/// The list as it counts: names trimmed and cut, empty entries skipped, no
/// entry twice, at most [`MAX_PCS`].
pub fn clean(list: &[OtherPc]) -> Vec<OtherPc> {
    let mut out: Vec<OtherPc> = vec![];
    for p in list {
        let name: String = p.name.trim().chars().take(MAX_NAME).collect();
        let pc = OtherPc {
            name: name.trim_end().to_string(),
            ssh: p.ssh.clone(),
        };
        if pc.name.is_empty() || pc.ssh.is_empty() || out.contains(&pc) {
            continue;
        }
        out.push(pc);
        if out.len() == MAX_PCS {
            break;
        }
    }
    out
}

/// The list in the settings file. None when the file can't be read just now
/// (half written, a typo): the list in use stays.
fn list_in(path: &Path) -> Option<Vec<OtherPc>> {
    #[derive(serde::Deserialize)]
    struct Only {
        #[serde(default, deserialize_with = "crate::settings::other_pcs_list")]
        other_pcs: Vec<OtherPc>,
    }
    match std::fs::read(path) {
        Ok(bytes) => serde_json::from_slice::<Only>(&bytes)
            .ok()
            .map(|o| clean(&o.other_pcs)),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Some(vec![]),
        Err(_) => None,
    }
}

/// What following a changed list takes: the readers to end, and to start.
pub fn plan(running: &[OtherPc], wanted: &[OtherPc]) -> (Vec<OtherPc>, Vec<OtherPc>) {
    let not_in = |a: &[OtherPc], b: &[OtherPc]| -> Vec<OtherPc> {
        a.iter().filter(|p| !b.contains(p)).cloned().collect()
    };
    (not_in(running, wanted), not_in(wanted, running))
}

/// One line's raw numbers.
#[derive(Debug, Clone, Copy, PartialEq)]
struct Sample {
    total: u64,
    idle: u64,
    mem_total: u64,
    mem_used: u64,
    threads: Option<u32>,
    gpu: Option<f32>,
    cpu_temp_c: Option<i32>,
    gpu_temp_c: Option<i32>,
}

/// A line from the other PC, or None when it is anything but the eight
/// numbers the script prints.
fn parse(line: &str) -> Option<Sample> {
    if line.len() > MAX_LINE {
        return None;
    }
    let w: Vec<&str> = line.split_ascii_whitespace().collect();
    let [total, idle, mem_kb, avail_kb, n, gpu, cpu_t, gpu_t] = w[..] else {
        return None;
    };
    let num = |s: &str| s.parse::<u64>().ok();
    let maybe = |s: &str| match s {
        "-" => Some(None),
        _ => s.parse::<i64>().ok().map(Some),
    };
    // Millidegrees to whole degrees; zero or below is no sensor.
    let degrees = |v: Option<i64>| {
        v.filter(|v| *v > 0)
            .map(|v| (v.min(200_000) as f64 / 1000.0).round() as i32)
    };
    let bytes = |kb: u64| kb.saturating_mul(1024).min(1 << 50);
    let mem_total = bytes(num(mem_kb)?);
    if mem_total == 0 {
        return None;
    }
    let threads = num(n)?.min(4096) as u32;
    Some(Sample {
        total: num(total)?,
        idle: num(idle)?,
        mem_total,
        mem_used: mem_total - bytes(num(avail_kb)?).min(mem_total),
        threads: (threads > 0).then_some(threads),
        gpu: maybe(gpu)?.map(|g| g.clamp(0, 100) as f32),
        cpu_temp_c: degrees(maybe(cpu_t)?),
        gpu_temp_c: degrees(maybe(gpu_t)?),
    })
}

/// What was last heard from one PC.
#[derive(Default)]
struct Heard {
    prev: Option<Sample>,
    reading: Option<(TruthStats, Instant)>,
}

impl Heard {
    /// Takes a line in; false when it was dropped. The load is the change
    /// between two lines, so the first one gives no reading yet.
    fn line(&mut self, line: &str, now: Instant) -> bool {
        let Some(s) = parse(line) else { return false };
        if let Some(p) = self.prev.replace(s)
            && let Some(total) = s.total.checked_sub(p.total).filter(|t| *t > 0)
        {
            let idle = s.idle.saturating_sub(p.idle).min(total);
            let stats = TruthStats {
                cpu: ((total - idle) as f64 / total as f64 * 100.0) as f32,
                mem_used: s.mem_used,
                mem_total: s.mem_total,
                gpu: s.gpu,
                threads: s.threads,
                cpu_temp_c: s.cpu_temp_c,
                gpu_temp_c: s.gpu_temp_c,
            };
            self.reading = Some((stats, now));
        }
        true
    }

    /// The PC as the truth carries it.
    fn facts(&self, name: &str, now: Instant) -> TruthOtherPc {
        let stats = self
            .reading
            .as_ref()
            .filter(|(_, at)| now.saturating_duration_since(*at) < FRESH)
            .map(|(s, _)| s.clone());
        TruthOtherPc {
            name: name.to_string(),
            online: stats.is_some(),
            stats,
        }
    }
}

/// Cuts what the child writes into lines, never keeping more than one
/// line's worth: an over-long line is thrown away whole.
#[derive(Default)]
struct Lines {
    buf: Vec<u8>,
    over: bool,
}

impl Lines {
    fn push(&mut self, bytes: &[u8]) -> Vec<String> {
        let mut out = vec![];
        for &b in bytes {
            if b == b'\n' {
                if !self.over {
                    out.push(String::from_utf8_lossy(&self.buf).into_owned());
                }
                self.buf.clear();
                self.over = false;
            } else if self.buf.len() >= MAX_LINE {
                self.over = true;
            } else {
                self.buf.push(b);
            }
        }
        out
    }
}

/// One PC's reader thread.
struct Reader {
    pc: OtherPc,
    heard: Arc<Mutex<Heard>>,
    stop: Arc<AtomicBool>,
    thread: JoinHandle<()>,
}

type Make = fn(&[String]) -> Command;

fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Waits `d`, or less when told to stop.
fn pause(d: Duration, stop: &AtomicBool) {
    let until = Instant::now() + d;
    while Instant::now() < until && !stop.load(Ordering::Relaxed) {
        std::thread::sleep(Duration::from_millis(100));
    }
}

/// One child from start to end: until it ends, goes silent or is stopped.
fn follow(mut cmd: Command, heard: &Mutex<Heard>, stop: &AtomicBool) {
    cmd.stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    // The child goes when this thread does, however the service ends.
    // SAFETY: prctl is safe to call between fork and exec.
    unsafe {
        cmd.pre_exec(|| {
            libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL);
            Ok(())
        });
    }
    let Ok(mut child) = cmd.spawn() else { return };
    // A new child's first line has nothing to be compared with.
    lock(heard).prev = None;
    if let Some(mut out) = child.stdout.take() {
        let mut lines = Lines::default();
        let mut buf = [0u8; 1024];
        let mut last_good = Instant::now();
        while !stop.load(Ordering::Relaxed) && last_good.elapsed() < FRESH {
            let mut fd = libc::pollfd {
                fd: out.as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: one valid pollfd, for a pipe that stays open here.
            if unsafe { libc::poll(&mut fd, 1, 200) } <= 0 {
                continue;
            }
            match out.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    for line in lines.push(&buf[..n]) {
                        if lock(heard).line(&line, Instant::now()) {
                            last_good = Instant::now();
                        }
                    }
                }
            }
        }
    }
    let _ = child.kill();
    let _ = child.wait();
}

impl Reader {
    fn start(pc: OtherPc, make: Make) -> Option<Reader> {
        let heard = Arc::new(Mutex::new(Heard::default()));
        let stop = Arc::new(AtomicBool::new(false));
        let (ssh, h, s) = (pc.ssh.clone(), heard.clone(), stop.clone());
        let thread = std::thread::Builder::new()
            .name("other-pc".into())
            .spawn(move || {
                while !s.load(Ordering::Relaxed) {
                    follow(make(&ssh), &h, &s);
                    pause(AGAIN, &s);
                }
            })
            .ok()?;
        Some(Reader {
            pc,
            heard,
            stop,
            thread,
        })
    }

    fn end(self) {
        self.stop.store(true, Ordering::Relaxed);
        let _ = self.thread.join();
    }
}

/// The names in the list's order, each with what was heard.
type Shown = Vec<(String, Arc<Mutex<Heard>>)>;

/// Follows the list while it lives; dropping it ends every child.
pub struct Watch {
    shown: Arc<Mutex<Shown>>,
    stop: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

impl Watch {
    /// Follows the list in the settings file at `path`.
    pub fn start(path: PathBuf) -> Watch {
        Self::start_with(path, command, LOOK)
    }

    fn start_with(path: PathBuf, make: Make, look: Duration) -> Watch {
        let shown: Arc<Mutex<Shown>> = Arc::default();
        let stop = Arc::new(AtomicBool::new(false));
        let (out, s) = (shown.clone(), stop.clone());
        let thread = std::thread::Builder::new()
            .name("other-pcs".into())
            .spawn(move || {
                let mut readers: Vec<Reader> = vec![];
                while !s.load(Ordering::Relaxed) {
                    if let Some(wanted) = list_in(&path) {
                        let running: Vec<OtherPc> = readers.iter().map(|r| r.pc.clone()).collect();
                        let (end, start) = plan(&running, &wanted);
                        let (gone, kept): (Vec<_>, Vec<_>) =
                            readers.into_iter().partition(|r| end.contains(&r.pc));
                        readers = kept;
                        gone.into_iter().for_each(Reader::end);
                        readers.extend(start.into_iter().filter_map(|pc| Reader::start(pc, make)));
                        *lock(&out) = wanted
                            .iter()
                            .filter_map(|pc| readers.iter().find(|r| &r.pc == pc))
                            .map(|r| (r.pc.name.clone(), r.heard.clone()))
                            .collect();
                    }
                    pause(look, &s);
                }
                // Told all at once, then waited for.
                for r in &readers {
                    r.stop.store(true, Ordering::Relaxed);
                }
                readers.into_iter().for_each(Reader::end);
            })
            .ok();
        Watch {
            shown,
            stop,
            thread,
        }
    }

    /// Every PC on the list as it is now, for the truth.
    pub fn facts(&self) -> Vec<TruthOtherPc> {
        let now = Instant::now();
        lock(&self.shown)
            .iter()
            .map(|(name, heard)| lock(heard).facts(name, now))
            .collect()
    }
}

impl Drop for Watch {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pc(name: &str, host: &str) -> OtherPc {
        OtherPc {
            name: name.into(),
            ssh: vec![host.into()],
        }
    }

    /// 1000 ticks pass, 750 of them idle: 25% busy. 31,250,000 kB are
    /// 32,000,000,000 bytes, 23,437,500 kB free leave 8,000,000,000 used.
    const FIRST: &str = "5000 4000 31250000 23437500 24 3 41200 37600";
    const SECOND: &str = "6000 4750 31250000 23437500 24 3 41200 37600";

    #[test]
    fn other_pcs_two_good_lines_give_the_reading() {
        let now = Instant::now();
        let mut h = Heard::default();
        assert!(h.line(FIRST, now));
        assert!(h.line(SECOND, now));
        let f = h.facts("Workshop PC", now);
        assert!(f.online);
        assert_eq!(
            f.stats,
            Some(TruthStats {
                cpu: 25.0,
                mem_used: 8_000_000_000,
                mem_total: 32_000_000_000,
                gpu: Some(3.0),
                threads: Some(24),
                cpu_temp_c: Some(41),
                gpu_temp_c: Some(38),
            })
        );
        let s = parse("1 1 1000 500 4 - - -").unwrap();
        assert_eq!((s.gpu, s.cpu_temp_c, s.gpu_temp_c), (None, None, None));
    }

    #[test]
    fn other_pcs_bad_long_negative_and_huge_lines_are_dropped_or_clamped() {
        for bad in [
            "",
            "hello",
            "1 2 3",
            "1 1 1000 500 4 - - - extra",
            "-1 1 1000 500 4 - - -",
            "1 -1 1000 500 4 - - -",
            "1 1 -1000 500 4 - - -",
            "1 1 0 0 4 - - -",
            "1 1 1000 500 -4 - - -",
            "99999999999999999999999 1 1000 500 4 - - -",
            "1 1 1000 500 4 99999999999999999999999 - -",
            "1 1 1000 500 4 x - -",
            "1.5 1 1000 500 4 - - -",
        ] {
            assert_eq!(parse(bad), None, "{bad}");
        }
        let long = format!("1 1 1000 500 4 - - {}1", "0".repeat(600));
        assert_eq!(parse(&long), None);
        let max = u64::MAX;
        let s = parse(&format!("{max} {max} {max} {max} {max} 5000 999999999 -5")).unwrap();
        assert_eq!((s.mem_total, s.mem_used), (1 << 50, 0));
        assert_eq!(s.threads, Some(4096));
        assert_eq!(s.gpu, Some(100.0));
        assert_eq!((s.cpu_temp_c, s.gpu_temp_c), (Some(200), None));
        assert_eq!(parse("1 1 1000 500 0 -7 0 -").unwrap().gpu, Some(0.0));

        // More idle than time passed, and counters going back: no panic.
        let now = Instant::now();
        let mut h = Heard::default();
        h.line("100 10 1000 500 4 - - -", now);
        h.line("200 900 1000 500 4 - - -", now);
        assert_eq!(h.facts("a", now).stats.unwrap().cpu, 0.0);
        let mut h = Heard::default();
        h.line("200 900 1000 500 4 - - -", now);
        h.line("100 10 1000 500 4 - - -", now);
        assert!(!h.facts("a", now).online);

        // An over-long line is thrown away whole; the next one still reads.
        let mut l = Lines::default();
        assert!(l.push(&vec![b'1'; 4000]).is_empty());
        assert!(l.push(b"1 1 1000 500 4 - - -\nab").is_empty());
        assert_eq!(l.push(b"c\n"), vec!["abc".to_string()]);
    }

    #[test]
    fn other_pcs_the_script_runs_here() {
        if !Path::new("/proc/stat").exists() {
            return;
        }
        assert!(!SCRIPT.contains('\'') && !SCRIPT.contains('\\'));
        // The argument as the other PC's shell would get it.
        let mut child = Command::new("sh")
            .arg("-c")
            .arg(remote_arg())
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            // The script's `sleep` outlives the kill for a moment: it must
            // not hold the test run's own pipe.
            .stderr(Stdio::null())
            .spawn()
            .unwrap();
        let out = std::io::BufReader::new(child.stdout.take().unwrap());
        let lines: Vec<String> = std::io::BufRead::lines(out)
            .take(2)
            .map(Result::unwrap)
            .collect();
        let _ = child.kill();
        let _ = child.wait();
        println!("this PC's lines: {lines:?}");
        println!(
            "pcstats here: processor {:?} C, graphics {:?} C",
            crate::pcstats::cpu_temp_in(Path::new("/sys/class/hwmon")),
            crate::pcstats::gpu_temp_in(Path::new("/sys/class/hwmon"))
        );
        let now = Instant::now();
        let mut h = Heard::default();
        assert!(h.line(&lines[0], now), "{lines:?}");
        assert!(h.line(&lines[1], now), "{lines:?}");
        let s = h.facts("here", now).stats.expect("a reading");
        assert!(s.mem_total > 0 && s.mem_used <= s.mem_total);
        assert!((0.0..=100.0).contains(&s.cpu), "{}", s.cpu);
        assert!(s.threads.is_some_and(|t| t > 0));
    }

    #[test]
    fn other_pcs_one_line_is_no_reading_and_15_silent_seconds_are_offline() {
        let now = Instant::now();
        let mut h = Heard::default();
        h.line(FIRST, now);
        let f = h.facts("Attic PC", now);
        assert!(!f.online && f.stats.is_none());
        h.line(SECOND, now);
        assert!(h.facts("Attic PC", now + Duration::from_secs(14)).online);
        // A dropped line keeps nobody online.
        h.line("nonsense", now + Duration::from_secs(14));
        let f = h.facts("Attic PC", now + Duration::from_secs(15));
        assert!(!f.online && f.stats.is_none());
        assert_eq!(f.name, "Attic PC");
    }

    #[test]
    fn other_pcs_the_list_is_cleaned_and_a_change_ends_and_starts_readers() {
        let mut list = vec![
            pc("  ", "a"),
            OtherPc {
                name: "No way in".into(),
                ssh: vec![],
            },
            pc(&format!("  {}  ", "n".repeat(60)), "b"),
        ];
        list.extend((0..12).map(|i| pc(&format!("PC {i}"), "h")));
        let c = clean(&list);
        assert_eq!(c.len(), MAX_PCS);
        assert_eq!(c[0].name, "n".repeat(40));
        assert_eq!(c[1].name, "PC 0");

        let (a, b, c) = (pc("Workshop PC", "w"), pc("Attic PC", "a"), pc("Shed", "s"));
        let (end, start) = plan(&[a.clone(), b.clone()], &[b.clone(), c.clone()]);
        assert_eq!((end, start), (vec![a.clone()], vec![c]));
        // A new way in is a new reader; no change does nothing.
        let moved = pc("Workshop PC", "elsewhere");
        let (end, start) = plan(std::slice::from_ref(&a), std::slice::from_ref(&moved));
        assert_eq!((end, start), (vec![a.clone()], vec![moved]));
        let (end, start) = plan(&[a.clone(), b.clone()], &[a, b]);
        assert!(end.is_empty() && start.is_empty());
    }

    /// A local `sh` stands in for `ssh`: no network.
    #[test]
    fn other_pcs_an_edit_of_the_file_is_followed_while_running() {
        if !Path::new("/proc/stat").exists() {
            return;
        }
        fn here(_: &[String]) -> Command {
            let mut c = Command::new("sh");
            c.arg("-c").arg(remote_arg());
            c
        }
        let dir = std::env::temp_dir().join(format!("mimir-otherpcs-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join("settings.json");
        let w = Watch::start_with(path.clone(), here, Duration::from_millis(100));
        let until = |done: &dyn Fn(&[TruthOtherPc]) -> bool| {
            let end = Instant::now() + Duration::from_secs(20);
            while !done(&w.facts()) {
                assert!(Instant::now() < end, "{:?}", w.facts());
                std::thread::sleep(Duration::from_millis(100));
            }
        };
        assert!(w.facts().is_empty());
        std::fs::write(
            &path,
            r#"{"other_pcs":[{"name":"Workshop PC","ssh":["x"]},7]}"#,
        )
        .unwrap();
        until(&|f| f.len() == 1 && f[0].online);
        // A half-written file changes nothing.
        std::fs::write(&path, "{\"other_pcs\":[").unwrap();
        std::thread::sleep(Duration::from_millis(500));
        assert_eq!(w.facts().len(), 1);
        std::fs::write(&path, "{}").unwrap();
        until(&|f| f.is_empty());
        drop(w);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn other_pcs_ssh_gets_a_list_of_arguments() {
        if crate::flatpak::active() {
            return;
        }
        let c = command(&["-i".into(), "/k y".into(), "me@workshop.local".into()]);
        assert_eq!(c.get_program(), "ssh");
        let a: Vec<_> = c.get_args().map(|s| s.to_string_lossy()).collect();
        assert_eq!(
            a[..12],
            [
                "-T",
                "-o",
                "BatchMode=yes",
                "-o",
                "ConnectTimeout=5",
                "-o",
                "ServerAliveInterval=5",
                "-o",
                "ServerAliveCountMax=2",
                "-i",
                "/k y",
                "me@workshop.local"
            ]
        );
        assert_eq!(a.len(), 13);
        assert_eq!(a[12], remote_arg());
    }
}

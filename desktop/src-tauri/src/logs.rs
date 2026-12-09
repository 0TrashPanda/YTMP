//! The logs of what the app runs next to its window (module.rs): the host's and the module's
//! output, in the app's log folder, a file per day (`host-2026-12-08.log`, and
//! `host-2026-12-08-2.log` when a day's file grows past [MAX_FILE]). Kept [KEEP_DAYS] days and at
//! most [MAX_TOTAL] together, the oldest go first: like the Android app (7 days, 20 MB). Up to
//! 0.60.2 each start of the app emptied `host.log` and `module.log`, so a problem from before a
//! restart was gone.

use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime};

/// Days of logs kept, today included.
pub const KEEP_DAYS: u64 = 7;
/// All the log files together stay below this; the oldest go first.
const MAX_TOTAL: u64 = 20 * 1024 * 1024;
/// A file grows to about this much, then the day goes on in a next part.
const MAX_FILE: u64 = 2 * 1024 * 1024;

/// The app's log folder.
pub fn dir(app: &tauri::AppHandle) -> PathBuf {
    use tauri::Manager;
    app.path().app_log_dir().unwrap_or_else(|_| std::env::temp_dir())
}

/// When the app started, for [step].
static STARTED: OnceLock<Instant> = OnceLock::new();
/// The app's own log (`app-<day>.log`): the steps of its start.
static APP_LOG: OnceLock<Arc<Log>> = OnceLock::new();

/// The app starts now (the first line of `main`): [step] counts from here.
pub fn mark_start() {
    STARTED.get_or_init(Instant::now);
}

/// A step of the app's start in its own log, with the seconds since [mark_start]
/// (docs/implementation/apps/desktop-startup.md): `----- 21:37:33 1.42 s: window shown -----`.
pub fn step(app: &tauri::AppHandle, text: &str) {
    let since = STARTED.get_or_init(Instant::now).elapsed().as_secs_f64();
    APP_LOG.get_or_init(|| Log::new(dir(app), "app")).note(&format!("{since:.2} s: {text}"));
}

/// One program's log (`host` or `module`), written from the threads that read its output.
pub struct Log {
    dir: PathBuf,
    name: &'static str,
    open: Mutex<Open>,
}

#[derive(Default)]
struct Open {
    day: String,
    part: u32,
    file: Option<File>,
    bytes: u64,
}

impl Log {
    pub fn new(dir: PathBuf, name: &'static str) -> Arc<Log> {
        let _ = fs::create_dir_all(&dir);
        // The logs from before 7-day logs: one per start, emptied by the next.
        let _ = fs::remove_file(dir.join(format!("{name}.log")));
        Arc::new(Log { dir, name, open: Mutex::new(Open::default()) })
    }

    /// Writes [line] (ending in a newline, or one is added) to today's file.
    pub fn write(&self, line: &[u8]) {
        let mut open = self.open.lock().unwrap();
        let day = today();
        if open.file.is_none() || open.day != day || open.bytes >= MAX_FILE {
            let part = if open.day == day { open.part + 1 } else { 1 };
            self.open_file(&mut open, day, part);
        }
        let Some(file) = open.file.as_mut() else { return };
        let mut written = file.write(line).unwrap_or(0) as u64;
        if !line.ends_with(b"\n") {
            written += file.write(b"\n").unwrap_or(0) as u64;
        }
        open.bytes += written;
    }

    /// A line of the app's own (the program stopped, the app started), with the time.
    pub fn note(&self, text: &str) {
        self.write(format!("----- {} {text} -----\n", chrono::Local::now().format("%H:%M:%S")).as_bytes());
    }

    /// Writes everything [output] says, line by line, in a thread of its own, until it ends.
    pub fn follow(self: &Arc<Self>, output: impl Read + Send + 'static) {
        let log = self.clone();
        std::thread::spawn(move || {
            let mut reader = BufReader::new(output);
            let mut line = Vec::new();
            loop {
                line.clear();
                match reader.read_until(b'\n', &mut line) {
                    Ok(0) | Err(_) => break,
                    Ok(_) => log.write(&line),
                }
            }
        });
    }

    /// Today's file: the part given, or a later one when that one is full already (the app
    /// started again on the same day). Old logs go first.
    fn open_file(&self, open: &mut Open, day: String, mut part: u32) {
        loop {
            let path = self.dir.join(file_name(self.name, &day, part));
            let bytes = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
            if bytes < MAX_FILE {
                open.file = File::options().create(true).append(true).open(&path).ok();
                open.bytes = bytes;
                break;
            }
            part += 1;
        }
        open.day = day;
        open.part = part;
        prune(&self.dir, SystemTime::now());
    }
}

fn today() -> String {
    chrono::Local::now().format("%Y-%m-%d").to_string()
}

fn file_name(name: &str, day: &str, part: u32) -> String {
    if part <= 1 { format!("{name}-{day}.log") } else { format!("{name}-{day}-{part}.log") }
}

/// The log files in [dir] (of any program), oldest first.
fn log_files(dir: &Path) -> Vec<(PathBuf, SystemTime, u64)> {
    let mut files: Vec<_> = fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter(|entry| entry.file_name().to_string_lossy().ends_with(".log"))
        .filter_map(|entry| {
            let meta = entry.metadata().ok()?;
            meta.is_file().then(|| (entry.path(), meta.modified().unwrap_or(SystemTime::UNIX_EPOCH), meta.len()))
        })
        .collect();
    files.sort_by(|a, b| a.1.cmp(&b.1).then_with(|| a.0.cmp(&b.0)));
    files
}

/// Removes the logs last written more than [KEEP_DAYS] days before [now], then the oldest until
/// all of them are below [MAX_TOTAL] (never the newest: it's being written).
fn prune(dir: &Path, now: SystemTime) {
    let oldest = now.checked_sub(Duration::from_secs(KEEP_DAYS * 24 * 60 * 60)).unwrap_or(SystemTime::UNIX_EPOCH);
    let mut files = log_files(dir);
    files.retain(|(path, modified, _)| *modified >= oldest || fs::remove_file(path).is_err());
    let mut total: u64 = files.iter().map(|f| f.2).sum();
    for (path, _, bytes) in files.iter().take(files.len().saturating_sub(2)) {
        if total <= MAX_TOTAL {
            break;
        }
        if fs::remove_file(path).is_ok() {
            total -= bytes;
        }
    }
}

/// The end of [name]'s logs, at most [max] bytes, over as many files as that takes (oldest
/// first), each starting with its file name. None when there's no log.
pub fn read_end(dir: &Path, name: &str, max: usize) -> Option<String> {
    let prefix = format!("{name}-");
    let files: Vec<_> = log_files(dir).into_iter().filter(|f| f.0.file_name().is_some_and(|n| n.to_string_lossy().starts_with(&prefix))).collect();
    let mut parts = Vec::new();
    let mut left = max;
    for (path, _, _) in files.iter().rev() {
        if left == 0 {
            break;
        }
        let Ok(bytes) = fs::read(path) else { continue };
        let start = bytes.len().saturating_sub(left);
        left -= bytes.len() - start;
        let file = path.file_name().unwrap_or_default().to_string_lossy();
        parts.push(format!("--- {file}{} ---\n{}", if start > 0 { " (its end)" } else { "" }, String::from_utf8_lossy(&bytes[start..])));
    }
    if parts.is_empty() {
        return None;
    }
    parts.reverse();
    Some(parts.concat())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("ytmp-logs-test-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn touch(path: &Path, bytes: usize, age_days: u64) {
        fs::write(path, vec![b'x'; bytes]).unwrap();
        let at = SystemTime::now() - Duration::from_secs(age_days * 24 * 60 * 60);
        File::options().write(true).open(path).unwrap().set_modified(at).unwrap();
    }

    #[test]
    fn logs_older_than_a_week_go_and_the_rest_stay() {
        let dir = scratch("age");
        touch(&dir.join("host-old.log"), 10, 8);
        touch(&dir.join("module-old.log"), 10, 8);
        touch(&dir.join("host-week.log"), 10, 6);
        touch(&dir.join("host-today.log"), 10, 0);
        touch(&dir.join("notes.txt"), 10, 30);
        prune(&dir, SystemTime::now());
        let mut left: Vec<_> = fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        assert_eq!(left, ["host-today.log", "host-week.log", "notes.txt"]);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn too_much_log_loses_the_oldest_first() {
        let dir = scratch("size");
        let mb = 1024 * 1024;
        for (i, name) in ["host-a.log", "host-b.log", "host-c.log", "module-d.log", "host-e.log"].iter().enumerate() {
            touch(&dir.join(name), 6 * mb, 5 - i as u64);
        }
        prune(&dir, SystemTime::now());
        let mut left: Vec<_> = fs::read_dir(&dir).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        left.sort();
        assert_eq!(left, ["host-c.log", "host-e.log", "module-d.log"]);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn a_day_goes_on_in_a_next_file_and_a_restart_appends() {
        let dir = scratch("parts");
        let log = Log::new(dir.clone(), "host");
        let line = vec![b'y'; 1024 * 1024];
        for _ in 0..3 {
            log.write(&line);
        }
        drop(log);
        let log = Log::new(dir.clone(), "host");
        log.note("the app started");
        let day = today();
        assert!(dir.join(format!("host-{day}.log")).exists());
        let second = fs::read_to_string(dir.join(format!("host-{day}-2.log"))).unwrap();
        assert!(second.contains("the app started"), "a restart goes on in the part that isn't full");
        let end = read_end(&dir, "host", 100).unwrap();
        assert!(end.ends_with("the app started -----\n"));
        assert!(end.starts_with(&format!("--- host-{day}-2.log (its end) ---")));
        assert_eq!(read_end(&dir, "module", 100), None);
        fs::remove_dir_all(&dir).unwrap();
    }
}

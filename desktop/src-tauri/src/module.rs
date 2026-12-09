//! What the app runs next to its window, each on a free port of 127.0.0.1 with a new key,
//! started again when it stops and stopped with the app: the YouTube Music module (ytm-module/,
//! Python) and this computer's host (desktop/host/, Kotlin on a Java runtime of its own: the
//! music on this computer, the song cache, later speakers). The page reaches them only through
//! the app ([module_request], the `ytmphost` protocol): WebKitGTK won't let an https page fetch
//! http://127.0.0.1, and the page never sees the ports or the keys.

use std::io::{BufRead, BufReader, Read};
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use tauri::{AppHandle, Manager};

use crate::logs::{self, Log};

/// Which program: the module or the host.
#[derive(Clone, Copy, PartialEq)]
pub enum Kind {
    Module,
    Host,
}

/// Both of them, as the app's state.
pub struct Sidecars {
    pub module: Module,
    pub host: Module,
}

impl Sidecars {
    pub fn new() -> Self {
        Sidecars { module: Module::new(Kind::Module), host: Module::new(Kind::Host) }
    }

    pub fn of(&self, kind: Kind) -> &Module {
        if kind == Kind::Module { &self.module } else { &self.host }
    }

    pub fn stop(&self) {
        self.host.stop();
        self.module.stop();
    }
}

/// The port this computer's host would rather have (see [Module::new]).
const HOST_PORT: u16 = 41771;

pub struct Module {
    kind: Kind,
    pub port: u16,
    key: String,
    ready: AtomicBool,
    stopping: AtomicBool,
    child: Mutex<Option<Child>>,
    #[cfg(windows)]
    job: Option<job::Job>,
}

#[derive(serde::Serialize)]
pub struct Answer {
    status: u16,
    body: String,
}

impl Module {
    fn new(kind: Kind) -> Self {
        // The host on the same port each start when it's free: its own page (offline) keeps what
        // it saved in the window (the browser keeps that per address and port).
        let preferred = if kind == Kind::Host { TcpListener::bind(("127.0.0.1", HOST_PORT)).ok().map(|_| HOST_PORT) } else { None };
        let port = preferred
            .or_else(|| TcpListener::bind("127.0.0.1:0").and_then(|l| l.local_addr()).map(|a| a.port()).ok())
            .unwrap_or(8401);
        let mut bytes = [0u8; 24];
        getrandom::fill(&mut bytes).expect("random key");
        let key = bytes.iter().map(|b| format!("{b:02x}")).collect();
        Module {
            kind,
            port,
            key,
            ready: AtomicBool::new(false),
            stopping: AtomicBool::new(false),
            child: Mutex::new(None),
            #[cfg(windows)]
            job: job::Job::new(),
        }
    }

    fn name(&self) -> &'static str {
        if self.kind == Kind::Module { "YTM module" } else { "Host" }
    }

    /// Starts it, and keeps it running (in a thread of its own) until [stop].
    pub fn start(app: &AppHandle, kind: Kind) {
        let app = app.clone();
        std::thread::spawn(move || {
            let module = app.state::<Sidecars>().inner().of(kind);
            let log = Log::new(logs::dir(&app), if kind == Kind::Module { "module" } else { "host" });
            log.note(&format!("YTMP {} started", app.package_info().version));
            let mut wait = Duration::from_secs(1);
            while !module.stopping.load(Ordering::SeqCst) {
                let started = Instant::now();
                match module.spawn(&app, &log) {
                    Ok(child) => {
                        #[cfg(windows)]
                        if let Some(job) = &module.job {
                            if !job.add(&child) {
                                eprintln!("{}: can't tie it to the app; it may outlive a crash", module.name());
                            }
                        }
                        *module.child.lock().unwrap() = Some(child);
                    }
                    Err(e) => {
                        eprintln!("{}: can't start it: {e}", module.name());
                        log.note(&format!("can't start it: {e}"));
                    }
                }
                module.wait_ready();
                // How long it took to answer (docs/implementation/apps/desktop-startup.md).
                let answered = if module.ready.load(Ordering::SeqCst) { "answers" } else { "doesn't answer" };
                log.note(&format!("{answered} after {:.2} s", started.elapsed().as_secs_f64()));
                logs::step(&app, &format!("{} {answered}", module.name()));
                // Watch it; when it stops on its own, start it again (a little later each time).
                loop {
                    std::thread::sleep(Duration::from_millis(500));
                    let mut child = module.child.lock().unwrap();
                    match child.as_mut().map(|c| c.try_wait()) {
                        Some(Ok(None)) => continue,
                        _ => {
                            *child = None;
                            break;
                        }
                    }
                }
                module.ready.store(false, Ordering::SeqCst);
                if module.stopping.load(Ordering::SeqCst) {
                    break;
                }
                wait = if started.elapsed() > Duration::from_secs(60) { Duration::from_secs(1) } else { (wait * 2).min(Duration::from_secs(30)) };
                eprintln!("{} stopped, starting it again in {} s", module.name(), wait.as_secs());
                log.note(&format!("stopped, starting it again in {} s", wait.as_secs()));
                std::thread::sleep(wait);
            }
        });
    }

    pub fn stop(&self) {
        self.stopping.store(true, Ordering::SeqCst);
        if let Some(mut child) = self.child.lock().unwrap().take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }

    fn spawn(&self, app: &AppHandle, log: &Arc<Log>) -> std::io::Result<Child> {
        let mut command = match self.kind {
            Kind::Module => self.module_command(app),
            Kind::Host => self.host_command(app),
        };
        command
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        }
        #[cfg(target_os = "linux")]
        unsafe {
            use std::os::unix::process::CommandExt;
            // Stops with the app, also when the app is killed.
            command.pre_exec(|| {
                libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGTERM);
                Ok(())
            });
        }
        let mut child = command.spawn()?;
        if let Some(out) = child.stdout.take() {
            log.follow(out);
        }
        if let Some(err) = child.stderr.take() {
            log.follow(err);
        }
        Ok(child)
    }

    /// This computer's host (desktop/host/): the app's Java runtime, its music and cache in the
    /// data folder's `host/`, YouTube through the module.
    fn host_command(&self, app: &AppHandle) -> Command {
        let (java, lib) = host_runtime(app);
        let data = app.path().app_data_dir().unwrap_or_else(|_| std::env::temp_dir());
        let module = &app.state::<Sidecars>().module;
        let mut command = Command::new(java);
        // Out of memory, a JVM limps on with dead threads (its web server gone): exit instead,
        // and the watch above starts it again.
        command
            .args(["-XX:+UseSerialGC", "-Xss512k", "-XX:TieredStopAtLevel=1", "-Xmx256m", "-XX:+ExitOnOutOfMemoryError", "-Xshare:auto", "-cp"])
            .arg(plain(&lib.join("*")))
            .arg("dev.trashpanda.ytmp.desktop.DesktopHostKt")
            .env("YTMP_HOST_PORT", self.port.to_string())
            .env("YTMP_HOST_KEY", &self.key)
            .env("YTMP_HOST_DIR", data.join("host"))
            .env("YTMP_HOST_WINDOW_BASE", crate::HOST_BASE.trim_end_matches('/'))
            .env("YTMP_MODULE_URL", format!("http://127.0.0.1:{}", module.port))
            .env("YTMP_MODULE_KEY", &module.key)
            .env("YTMP_DEVICE", crate::device(app).0)
            .env_remove("JAVA_TOOL_OPTIONS");
        // The web app bundled with the app: the host's own page, for playing offline.
        if let Some(web) = web_app(app) {
            command.env("YTMP_HOST_WEB", web);
        }
        command
    }

    fn module_command(&self, app: &AppHandle) -> Command {
        let (python, deno) = runtime(app);
        let data = app.path().app_data_dir().unwrap_or_else(|_| std::env::temp_dir());
        let mut command = Command::new(python);
        command
            .args(["-m", "ytmp_ytm.http"])
            .env("YTMP_MODULE_KEY", &self.key)
            .env("YTMP_YTM_HOST", "127.0.0.1")
            .env("YTMP_YTM_PORT", self.port.to_string())
            .env("YTMP_YTM_UPDATE_DIR", data.join("ytm-updates"))
            // The AppImage's AppRun sets these for its own folder; the bundled Python finds its own.
            .env_remove("PYTHONHOME")
            .env_remove("PYTHONPATH")
            .env_remove("PYTHONDONTWRITEBYTECODE")
            .env("PYTHONNOUSERSITE", "1")
            .env("PYTHONPYCACHEPREFIX", pycache(app));
        if let Some(deno) = deno {
            let path = std::env::var_os("PATH").unwrap_or_default();
            let paths = std::iter::once(deno).chain(std::env::split_paths(&path));
            command.env("PATH", std::env::join_paths(paths).unwrap_or(path)).env("YTMP_YTM_JS_RUNTIME", "deno");
        } else if let Ok(runtime) = std::env::var("YTMP_YTM_JS_RUNTIME") {
            command.env("YTMP_YTM_JS_RUNTIME", runtime);
        }
        command
    }

    fn wait_ready(&self) {
        // A short connect timeout: on Windows a connection to a port nobody listens on yet isn't
        // refused, it's tried again for 2 s, so a try made just before the program listens
        // only got through at Windows' next retry, ~0.5 s late (docs/implementation/apps/desktop-startup.md).
        // On this computer a program that listens accepts within a millisecond.
        let health_check = ureq::AgentBuilder::new().timeout_connect(Duration::from_millis(150)).timeout(Duration::from_secs(2)).build();
        let health = if self.kind == Kind::Module { "health" } else { "api/health" };
        let url = format!("http://127.0.0.1:{}/{health}", self.port);
        let until = Instant::now() + Duration::from_secs(60);
        while Instant::now() < until && !self.stopping.load(Ordering::SeqCst) {
            if self.child.lock().unwrap().is_none() {
                return;
            }
            if health_check.get(&url).call().is_ok() {
                self.ready.store(true, Ordering::SeqCst);
                return;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    }

    fn wait(&self) -> Result<(), String> {
        let until = Instant::now() + Duration::from_secs(30);
        while !self.ready.load(Ordering::SeqCst) {
            if Instant::now() > until {
                return Err(if self.kind == Kind::Module { "the YouTube Music module didn't start" } else { "this computer's host didn't start" }.into());
            }
            std::thread::sleep(Duration::from_millis(200));
        }
        Ok(())
    }

    fn request(&self, method: &str, path: &str) -> ureq::Request {
        let url = format!("http://127.0.0.1:{}/{}", self.port, path.trim_start_matches('/'));
        ureq::request(method, &url).set("Authorization", &format!("Bearer {}", self.key)).timeout(Duration::from_secs(90))
    }

    /// [method] to the module, with a JSON [body] if any.
    fn call(&self, method: &str, path: &str, body: Option<&str>) -> Result<Answer, String> {
        self.wait()?;
        let request = self.request(method, path);
        let answer = match body {
            Some(body) => request.set("Content-Type", "application/json").send_string(body),
            None => request.call(),
        };
        match answer {
            Ok(r) => Ok(Answer { status: r.status(), body: r.into_string().map_err(|e| e.to_string())? }),
            Err(ureq::Error::Status(status, r)) => Ok(Answer { status, body: r.into_string().unwrap_or_default() }),
            Err(e) => Err(e.to_string()),
        }
    }

    /// A request of the window (`ytmphost://`) to the host: [method], [path] with its query,
    /// the headers that matter, a body. Status, headers, bytes. A song comes a few MB at a time
    /// (the app keeps each answer in memory): an open range asks for at most [PIECE].
    pub fn forward(&self, method: &str, path: &str, range: Option<&str>, content_type: Option<&str>, body: &[u8]) -> (u16, Vec<(String, String)>, Vec<u8>) {
        if let Err(e) = self.wait() {
            return (503, vec![], e.into_bytes());
        }
        let mut request = self.request(method, path);
        let range = range.map(|r| piece(path, r)).or_else(|| path.starts_with("/api/audio/").then(|| format!("bytes=0-{}", PIECE - 1)));
        if let Some(range) = &range {
            request = request.set("Range", range);
        }
        if let Some(content_type) = content_type {
            request = request.set("Content-Type", content_type);
        }
        let response = match if body.is_empty() { request.call() } else { request.send_bytes(body) } {
            Ok(r) | Err(ureq::Error::Status(_, r)) => r,
            Err(e) => return (502, vec![], e.to_string().into_bytes()),
        };
        let status = response.status();
        let headers = ["Content-Type", "Content-Range", "Accept-Ranges", "Cache-Control"]
            .iter()
            .filter_map(|name| response.header(name).map(|v| (name.to_string(), v.to_string())))
            .collect();
        let mut bytes = Vec::new();
        let _ = response.into_reader().take(64 * 1024 * 1024).read_to_end(&mut bytes);
        (status, headers, bytes)
    }
}

/// [path] without Windows' `\?\` long-path prefix (Tauri's resource folder has it): Java's
/// `lib\*` classpath doesn't find the jars behind it.
fn plain(path: &std::path::Path) -> std::ffi::OsString {
    let text = path.as_os_str().to_string_lossy();
    text.strip_prefix(r"\\?\").map(Into::into).unwrap_or_else(|| path.as_os_str().to_owned())
}

/// What one answer to the window holds at most of a song.
const PIECE: u64 = 4 * 1024 * 1024;

/// `bytes=N-` (or a range longer than [PIECE]) of a song becomes `bytes=N-(N+PIECE-1)`; the player asks on.
fn piece(path: &str, range: &str) -> String {
    if !path.starts_with("/api/audio/") {
        return range.to_string();
    }
    let Some((start, end)) = range.trim().strip_prefix("bytes=").and_then(|r| r.split_once('-')) else { return range.to_string() };
    let Ok(start) = start.parse::<u64>() else { return range.to_string() };
    let last = start + PIECE - 1;
    match end.parse::<u64>() {
        Ok(end) if end <= last => range.to_string(),
        _ => format!("bytes={start}-{last}"),
    }
}

/// The bundled Java runtime and the host's libraries (desktop/scripts/bundle_host.py), or for
/// development YTMP_DESKTOP_JAVA (else the `java` on PATH) and desktop/host/build/install.
/// The web app bundled with the app (desktop/scripts/bundle_host.py), or for development the
/// one built in frontend/build.
fn web_app(app: &AppHandle) -> Option<PathBuf> {
    let resources = app.path().resource_dir().map(|d| d.join("resources")).unwrap_or_default();
    let bundled = resources.join("web");
    if bundled.join("index.html").exists() {
        return Some(bundled);
    }
    let built = PathBuf::from(concat!(env!("CARGO_MANIFEST_DIR"), "/../../frontend/build"));
    built.join("index.html").exists().then_some(built)
}

fn host_runtime(app: &AppHandle) -> (PathBuf, PathBuf) {
    let resources = app.path().resource_dir().map(|d| d.join("resources")).unwrap_or_default();
    let java = resources.join(if cfg!(windows) { "java/bin/java.exe" } else { "java/bin/java" });
    let lib = resources.join("host/lib");
    if java.exists() && lib.exists() {
        return (java, lib);
    }
    let java = std::env::var_os("YTMP_DESKTOP_JAVA").map(PathBuf::from).unwrap_or_else(|| PathBuf::from("java"));
    let lib = std::env::var_os("YTMP_DESKTOP_HOST_LIB").map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(concat!(env!("CARGO_MANIFEST_DIR"), "/../host/build/install/desktop-host/lib")));
    (java, lib)
}

/// The bundled Python and Deno (desktop/scripts/bundle_module.py), or for development the
/// Python in YTMP_DESKTOP_PYTHON (ytm-module/.venv/bin/python) and no Deno.
fn runtime(app: &AppHandle) -> (PathBuf, Option<PathBuf>) {
    let resources = app.path().resource_dir().map(|d| d.join("resources")).unwrap_or_default();
    let python = resources.join(if cfg!(windows) { "python/python.exe" } else { "python/bin/python3.13" });
    if python.exists() {
        let deno = resources.join("deno");
        return (python, deno.exists().then_some(deno));
    }
    let dev = std::env::var_os("YTMP_DESKTOP_PYTHON").map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(concat!(env!("CARGO_MANIFEST_DIR"), "/../../ytm-module/.venv/bin/python")));
    (dev, None)
}

/// Where the module's Python keeps its bytecode (`PYTHONPYCACHEPREFIX`): the app's folder may
/// not be writable (the AppImage), and an update replaces it.
fn pycache(app: &AppHandle) -> PathBuf {
    app.path().app_cache_dir().unwrap_or_else(|_| std::env::temp_dir()).join("pycache")
}

/// Says this version's Python code has been compiled (`compiled-0.61.0` in [pycache]).
fn compiled_stamp(app: &AppHandle) -> PathBuf {
    pycache(app).join(format!("compiled-{}", app.package_info().version))
}

/// The bundled Python's library (its standard library and the module's packages), if the app has
/// its own Python.
fn python_lib(app: &AppHandle) -> Option<PathBuf> {
    let resources = app.path().resource_dir().map(|d| d.join("resources")).ok()?;
    let lib = resources.join(if cfg!(windows) { "python/Lib" } else { "python/lib/python3.13" });
    lib.is_dir().then_some(lib)
}

/// The first start of this version (after an install or an update): its Python code isn't
/// compiled yet. Compiling it as the module starts made that start ~2 s slower (3.35 s instead
/// of 1.1 s, docs/implementation/apps/desktop-startup.md); the splash window does it instead,
/// as the end of the update ([compile]).
pub fn needs_compiling(app: &AppHandle) -> bool {
    python_lib(app).is_some() && !compiled_stamp(app).exists()
}

/// Compiles the bundled Python's code to bytecode in [pycache], on all processors (~2.6 s on
/// the owner's PC, against 8.8 s on one), telling [progress] how far it is (0–1). At most a
/// minute; the module starts meanwhile.
pub fn compile(app: &AppHandle, progress: impl Fn(f64)) {
    let Some(lib) = python_lib(app) else { return };
    let total = count_py(&lib).max(1);
    let (python, _) = runtime(app);
    let mut command = Command::new(python);
    command
        .args(["-m", "compileall", "-j", "0"])
        .arg(&lib)
        .env_remove("PYTHONHOME")
        .env_remove("PYTHONPATH")
        .env_remove("PYTHONDONTWRITEBYTECODE")
        .env("PYTHONNOUSERSITE", "1")
        .env("PYTHONPYCACHEPREFIX", pycache(app))
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    let Ok(mut child) = command.spawn() else { return };
    #[cfg(windows)]
    if let Some(job) = &app.state::<Sidecars>().module.job {
        job.add(&child);
    }
    // A line per file it compiles.
    let (tx, rx) = std::sync::mpsc::channel();
    if let Some(out) = child.stdout.take() {
        std::thread::spawn(move || {
            for line in BufReader::new(out).lines().map_while(Result::ok) {
                if line.starts_with("Compiling ") && tx.send(()).is_err() {
                    break;
                }
            }
        });
    }
    let until = Instant::now() + Duration::from_secs(60);
    let (mut done, mut shown, mut finished) = (0usize, -1i64, true);
    loop {
        match rx.recv_timeout(until.saturating_duration_since(Instant::now())) {
            Ok(()) => {
                done += 1;
                let part = (done as f64 / total as f64).min(1.0);
                if (part * 100.0) as i64 != shown {
                    shown = (part * 100.0) as i64;
                    progress(part);
                }
            }
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                let _ = child.kill();
                finished = false;
                break;
            }
        }
    }
    let _ = child.wait();
    // Done (a file that doesn't compile is left out; the module compiles nothing else): the
    // next start doesn't do it again. The last version's stamp goes.
    if finished {
        for entry in std::fs::read_dir(pycache(app)).into_iter().flatten().flatten() {
            if entry.file_name().to_string_lossy().starts_with("compiled-") {
                let _ = std::fs::remove_file(entry.path());
            }
        }
        let _ = std::fs::write(compiled_stamp(app), b"");
    }
}

/// The `.py` files in [dir] and its folders.
fn count_py(dir: &std::path::Path) -> usize {
    std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .map(|entry| {
            let path = entry.path();
            if path.is_dir() {
                count_py(&path)
            } else {
                usize::from(path.extension().is_some_and(|e| e == "py"))
            }
        })
        .sum()
}

/// Windows has no PR_SET_PDEATHSIG: the module (and the Deno it starts) goes in a job that
/// Windows ends when its last handle closes. The app never closes it, so that happens when the
/// app ends, also when it crashes or is ended in Task Manager.
#[cfg(windows)]
mod job {
    use std::os::windows::io::AsRawHandle;
    use std::process::Child;

    use windows_sys::Win32::Foundation::HANDLE;
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation, SetInformationJobObject,
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    };

    pub struct Job(HANDLE);

    // A job handle can be used from any thread.
    unsafe impl Send for Job {}
    unsafe impl Sync for Job {}

    impl Job {
        pub fn new() -> Option<Job> {
            unsafe {
                let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
                if job.is_null() {
                    return None;
                }
                let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
                info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
                let size = std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32;
                if SetInformationJobObject(job, JobObjectExtendedLimitInformation, &info as *const _ as *const _, size) == 0 {
                    return None;
                }
                Some(Job(job))
            }
        }

        /// Puts [child] in the job (right after it started: what it starts itself joins too).
        pub fn add(&self, child: &Child) -> bool {
            unsafe { AssignProcessToJobObject(self.0, child.as_raw_handle() as HANDLE) != 0 }
        }
    }
}

/// A request to the module for the page: `path` like `search?q=…`, GET unless [method] says
/// otherwise, with a JSON [body]; answers its status and body.
#[tauri::command]
pub async fn module_request(app: AppHandle, path: String, method: Option<String>, body: Option<String>) -> Result<Answer, String> {
    let method = method.filter(|m| ["GET", "POST", "PUT", "DELETE"].contains(&m.as_str())).unwrap_or_else(|| "GET".into());
    tauri::async_runtime::spawn_blocking(move || app.state::<Sidecars>().module.call(&method, &path, body.as_deref()))
        .await
        .map_err(|e| e.to_string())?
}

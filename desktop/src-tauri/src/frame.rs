// The app's window (docs/implementation/apps/desktop-app.md, "Its own title bar"): no system frame, but
// its own title bar (desktop/setup/titlebar.html, with the update arrow) above the web app,
// each in a web view of its own. Closing it first lets the page stop playing the room
// (`before_quit`), so the room doesn't play on for nobody.

use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::Mutex;
use std::time::Duration;

use tauri::webview::{NewWindowResponse, PageLoadEvent};
use tauri::window::WindowBuilder;
use tauri::{AppHandle, LogicalPosition, LogicalSize, Manager, PhysicalPosition, PhysicalSize, WebviewBuilder, WebviewUrl, Window, WindowEvent};
use tauri_plugin_opener::OpenerExt;

use crate::{save, updates, State};

/// The title bar's height (logical pixels).
pub const BAR: f64 = 32.0;

/// Every web view of the app gets the same arguments: WebView2 refuses a second set in the same
/// profile. WebView2's own media controls would show as "msedgewebview2.exe": the app shows them
/// instead (media.rs). The first three are Tauri's defaults, which this replaces. Sound may start
/// without a tap: the app opens playing where it left off.
#[cfg(windows)]
pub const BROWSER_ARGS: &str = "--disable-features=msWebOOUI,msPdfOOUI,msSmartScreenProtection,HardwareMediaKeyHandling --autoplay-policy=no-user-gesture-required";

/// The window: [HIDDEN] until its page has loaded (or a while has passed anyway), then
/// [SHOWN]; [HELD] while a new version found at the start installs behind the splash window.
static WINDOW: AtomicU8 = AtomicU8::new(HIDDEN);
const HIDDEN: u8 = 0;
const SHOWN: u8 = 1;
const HELD: u8 = 2;
/// Closing: the page has been told, the app ends.
static QUITTING: AtomicBool = AtomicBool::new(false);
/// What the title bar last heard: 0 not yet, 1 normal, 2 maximized.
static MAXIMIZED: AtomicU8 = AtomicU8::new(0);

/// Waits for the page's answer when the app closes (`quit_ready`).
#[derive(Default)]
pub struct QuitWait(Mutex<Option<std::sync::mpsc::Sender<()>>>);

/// Opens the window, hidden until the page has loaded (the splash window shows meanwhile).
/// [bridge]: the script that gives the web app `window.YtmpDesktop`.
pub fn open(app: &AppHandle, bridge: &str) -> tauri::Result<Window> {
    let width = 1280.0;
    let height = 820.0;
    let window = WindowBuilder::new(app, "main")
        .title("YTMP")
        .inner_size(width, height)
        .min_inner_size(360.0, 560.0)
        // Without YTMP's title bar, the system's own frame (frame::show_title_bar).
        .decorations(!title_bar_shown(app))
        .visible(false)
        .build()?;

    let bar = WebviewBuilder::new("titlebar", WebviewUrl::App("titlebar.html".into()));
    #[cfg(windows)]
    let bar = bar.additional_browser_args(BROWSER_ARGS);
    window.add_child(bar, LogicalPosition::new(0.0, 0.0), LogicalSize::new(width, BAR))?;

    let opener = app.clone();
    let page = WebviewBuilder::new("app", WebviewUrl::App("index.html".into()))
        .initialization_script(bridge)
        // Links that open a new window (YouTube, GitHub, …) go to the browser.
        .on_new_window(move |url, _| {
            let _ = opener.opener().open_url(url.as_str(), None::<&str>);
            NewWindowResponse::Deny
        })
        .on_page_load(|webview, payload| {
            // Only the origin: the offline page's address holds a ticket.
            let origin = payload.url().origin().ascii_serialization();
            if payload.event() == PageLoadEvent::Finished {
                crate::logs::step(webview.app_handle(), &format!("page loaded: {origin}"));
                // The setup page shows the window itself when it stays (`open_saved`): mostly it
                // goes on to your server's page right away, and the window shows that one.
                if !is_setup_page(payload.url()) {
                    show(webview.app_handle());
                }
            } else {
                crate::logs::step(webview.app_handle(), &format!("page loading: {origin}"));
            }
        });
    #[cfg(windows)]
    let page = page.additional_browser_args(BROWSER_ARGS);
    window.add_child(page, LogicalPosition::new(0.0, BAR), LogicalSize::new(width, height - BAR))?;
    #[cfg(target_os = "linux")]
    pin_title_bar(app);
    if !title_bar_shown(app) {
        if let Some(title) = app.get_webview("titlebar") {
            let _ = title.hide();
        }
    }
    layout(&window);

    let resized = window.clone();
    window.on_window_event(move |event| match event {
        WindowEvent::Resized(_) | WindowEvent::ScaleFactorChanged { .. } => layout(&resized),
        WindowEvent::CloseRequested { api, .. } => {
            api.prevent_close();
            if QUITTING.swap(true, Ordering::SeqCst) {
                return; // Already on its way out.
            }
            let app = resized.app_handle().clone();
            tauri::async_runtime::spawn(async move {
                before_quit(&app, false).await;
                app.exit(0);
            });
        }
        _ => {}
    });

    // A page that never finishes loading still gets its window.
    let later = app.clone();
    tauri::async_runtime::spawn(async move {
        updates::sleep(Duration::from_secs(20)).await;
        show(&later);
    });
    Ok(window)
}

/// The setup page (desktop/setup/index.html), not a page of a server.
fn is_setup_page(url: &tauri::Url) -> bool {
    url.scheme() == "tauri" || url.host_str() == Some("tauri.localhost")
}

/// The page has loaded: the window shows and the splash window goes.
pub fn show(app: &AppHandle) {
    if WINDOW.compare_exchange(HIDDEN, SHOWN, Ordering::SeqCst, Ordering::SeqCst).is_err() {
        return;
    }
    crate::logs::step(app, "window shown");
    if let Some(window) = app.get_window("main") {
        let _ = window.show();
        let _ = window.set_focus();
    }
    updates::close_splash(app);
}

/// On Linux, Tauri puts a window's web views in a GTK box that shares the height between them
/// (`set_position`/`set_size` do nothing there), so the title bar's view got as much room as
/// the page, with the bar in its middle. The title bar's view gets its 32 px and no more; the
/// page under it takes the rest. Showing the window shows all its views (GTK's `show_all`), a
/// hidden title bar too (*Show the title bar* off): only `show_title_bar` shows or hides it.
#[cfg(target_os = "linux")]
fn pin_title_bar(app: &AppHandle) {
    use gtk::prelude::*;
    let Some(title) = app.get_webview("titlebar") else { return };
    let _ = title.with_webview(|webview| {
        let view = webview.inner();
        view.set_size_request(-1, BAR as i32);
        view.set_vexpand(false);
        view.set_no_show_all(true);
        if let Some(parent) = view.parent().and_then(|p| p.downcast::<gtk::Box>().ok()) {
            parent.set_child_packing(&view, false, true, 0, gtk::PackType::Start);
        }
    });
}

/// Whether YTMP's own title bar shows (*Settings → App → Show the title bar*).
fn title_bar_shown(app: &AppHandle) -> bool {
    !app.state::<State>().settings.lock().unwrap().hide_title_bar
}

/// *Settings → App → Show the title bar*: [on] shows YTMP's title bar or hides it, at once;
/// says whether it shows. Hidden, the page takes the whole window and the window gets the
/// system's own frame: Windows' title bar, or on Linux what the desktop draws (nothing on tiling
/// desktops like Hyprland, which move and close windows with keys).
#[tauri::command]
pub fn show_title_bar(app: AppHandle, on: Option<bool>) -> bool {
    let Some(on) = on else { return title_bar_shown(&app) };
    app.state::<State>().settings.lock().unwrap().hide_title_bar = !on;
    save(&app);
    if let Some(title) = app.get_webview("titlebar") {
        // Tauri shows a view with GTK's `show_all`, which skips the title bar (pin_title_bar).
        #[cfg(target_os = "linux")]
        let _ = title.with_webview(move |webview| {
            use gtk::prelude::*;
            if on { webview.inner().show() } else { webview.inner().hide() }
        });
        #[cfg(not(target_os = "linux"))]
        let _ = if on { title.show() } else { title.hide() };
    }
    if let Some(window) = app.get_window("main") {
        let _ = window.set_decorations(!on);
        layout(&window);
    }
    on
}

/// The title bar over the full width at the top, the page under it (the whole window without it).
fn layout(window: &Window) {
    let Ok(size) = window.inner_size() else { return };
    let scale = window.scale_factor().unwrap_or(1.0);
    let bar = if title_bar_shown(window.app_handle()) { (BAR * scale).round() as u32 } else { 0 };
    let app = window.app_handle();
    if let Some(title) = app.get_webview("titlebar") {
        let _ = title.set_position(PhysicalPosition::new(0, 0));
        let _ = title.set_size(PhysicalSize::new(size.width, bar));
        let maximized = window.is_maximized().unwrap_or(false);
        let state = if maximized { 2 } else { 1 };
        if MAXIMIZED.swap(state, Ordering::SeqCst) != state {
            let _ = title.eval(format!("window.maximized && window.maximized({maximized})"));
        }
    }
    if let Some(page) = app.get_webview("app") {
        let _ = page.set_position(PhysicalPosition::new(0, bar as i32));
        let _ = page.set_size(PhysicalSize::new(size.width, size.height.saturating_sub(bar)));
    }
}

/// A new version is offered: the arrow shows in the title bar.
pub fn update_ready(app: &AppHandle, version: &str) {
    if let Some(title) = app.get_webview("titlebar") {
        let version = serde_json::to_string(version).unwrap_or_default();
        let _ = title.eval(format!("window.updateReady && window.updateReady({version})"));
    }
}

/// The new version can't be had after all (its download failed): the arrow goes.
pub fn update_gone(app: &AppHandle) {
    if let Some(title) = app.get_webview("titlebar") {
        let _ = title.eval("window.updateGone && window.updateGone()");
    }
}

/// The window has been shown (the page loaded, or a while passed).
pub fn shown() -> bool {
    WINDOW.load(Ordering::SeqCst) == SHOWN
}

/// A new version found at the start, before the window has shown: the window stays hidden
/// while it installs. False when the window is already showing.
pub fn hold() -> bool {
    WINDOW.compare_exchange(HIDDEN, HELD, Ordering::SeqCst, Ordering::SeqCst).is_ok()
}

/// A new version is installing behind the splash window: nothing navigates the page meanwhile
/// (the setup page's `open_saved` may still be under way).
pub fn held() -> bool {
    WINDOW.load(Ordering::SeqCst) == HELD
}

/// The held window's page stops (after `before_quit`), so it doesn't play behind the splash window.
pub fn stop_page(app: &AppHandle) {
    if let Some(page) = app.get_webview("app") {
        let _ = page.navigate(tauri::Url::parse("about:blank").unwrap());
    }
}

/// The update didn't download after all: the page opens again (your server's, through the setup
/// page), and the window shows once it has loaded.
pub fn release(app: &AppHandle) {
    if WINDOW.compare_exchange(HELD, HIDDEN, Ordering::SeqCst, Ordering::SeqCst).is_err() {
        return;
    }
    let setup = if cfg!(windows) { "http://tauri.localhost/index.html" } else { "tauri://localhost/index.html" };
    if let Some(page) = app.get_webview("app") {
        let _ = page.navigate(tauri::Url::parse(setup).unwrap());
    }
}

/// The app is closing ([for_update]: to install a new version): the page stops playing the room
/// first (frontend/src/lib/appQuit.ts). A closed app sends no goodbye, and the room would keep
/// a device that played for a minute and more. Waits for the page, a moment at most.
pub async fn before_quit(app: &AppHandle, for_update: bool) {
    let Some(page) = app.get_webview("app") else { return };
    let (tx, rx) = std::sync::mpsc::channel();
    *app.state::<QuitWait>().0.lock().unwrap() = Some(tx);
    let script = format!("window.__ytmpQuit ? window.__ytmpQuit({for_update}) : window.__TAURI_INTERNALS__.invoke('quit_ready')");
    if page.eval(script).is_err() {
        return;
    }
    let _ = tauri::async_runtime::spawn_blocking(move || rx.recv_timeout(Duration::from_millis(2500))).await;
}

/// The page is done before the app closes (`before_quit`).
#[tauri::command]
pub fn quit_ready(app: AppHandle) {
    if let Some(tx) = app.state::<QuitWait>().0.lock().unwrap().take() {
        let _ = tx.send(());
    }
}

/// The title bar's buttons.
#[tauri::command]
pub fn window_action(app: AppHandle, action: String) {
    let Some(window) = app.get_window("main") else { return };
    let _ = match action.as_str() {
        "minimize" => window.minimize(),
        "maximize" if window.is_maximized().unwrap_or(false) => window.unmaximize(),
        "maximize" => window.maximize(),
        "close" => window.close(),
        _ => Ok(()),
    };
}

#[derive(serde::Serialize)]
pub struct FrameState {
    /// The version that's ready to install, if any.
    update: Option<String>,
    maximized: bool,
}

/// The title bar just loaded: what it should show.
#[tauri::command]
pub fn frame_state(app: AppHandle) -> FrameState {
    let maximized = app.get_window("main").and_then(|w| w.is_maximized().ok()).unwrap_or(false);
    FrameState { update: updates::found_version(&app), maximized }
}

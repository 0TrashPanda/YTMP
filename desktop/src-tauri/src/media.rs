//! The system's media controls for the page's player: Windows' media overlay (media keys, the
//! volume flyout, the lock screen) and on Linux MPRIS (the desktop's media widget, media keys).
//!
//! The web views' own are no use here. WebView2 names its player after itself
//! ("msedgewebview2.exe"), so it's off (frame.rs, `HardwareMediaKeyHandling`). WebKitGTK's MPRIS
//! showed no song in the real app (0.60.2) and depends on the WebKitGTK the AppImage carries
//! (Ubuntu 22.04's). So the initialization script ([SCRIPT]) gives the page a Media Session of the app's
//! own, which passes everything to [update]; the app shows it as itself (the `souvlaki` crate: the
//! window's HWND on Windows, the session bus on Linux), and a button pressed there goes back to
//! the page's handlers (`window.__ytmpMediaAction`). The web app doesn't know: it uses the Media
//! Session API as in any browser.

use std::sync::Mutex;
use std::time::Duration;

use souvlaki::{MediaControlEvent, MediaControls, MediaMetadata, MediaPlayback, MediaPosition, PlatformConfig, SeekDirection};
use tauri::{AppHandle, Manager, Window};

pub struct Media(Mutex<Option<MediaControls>>);

// Windows' media controls are agile COM objects: usable from any thread. (On Linux they're a
// channel to souvlaki's D-Bus thread, Send and Sync already.)
#[cfg(windows)]
unsafe impl Send for Media {}
#[cfg(windows)]
unsafe impl Sync for Media {}

/// What the page's Media Session says now (the initialization script sends it on every change).
#[derive(serde::Deserialize, Debug, Default)]
pub struct State {
    title: Option<String>,
    artist: Option<String>,
    album: Option<String>,
    artwork: Option<String>,
    /// "playing", "paused" or "none".
    state: String,
    /// Seconds, from setPositionState.
    duration: Option<f64>,
    position: Option<f64>,
}

/// Sets up the controls for [window]; without them (an error) the media keys do nothing.
pub fn setup(app: &AppHandle, window: &Window) {
    let controls = config(window).and_then(|config| MediaControls::new(config).map_err(|e| e.to_string()));
    let mut controls = match controls {
        Ok(controls) => controls,
        Err(e) => {
            eprintln!("media controls: {e}");
            app.manage(Media(Mutex::new(None)));
            return;
        }
    };
    let handle = app.clone();
    // On Linux this starts souvlaki's D-Bus thread (no session bus: that thread ends, the
    // controls do nothing, the app goes on).
    let attached = controls.attach(move |event| {
        if matches!(event, MediaControlEvent::Raise) {
            if let Some(window) = handle.get_window("main") {
                let _ = window.unminimize();
                let _ = window.show();
                let _ = window.set_focus();
            }
            return;
        }
        if let (Some(call), Some(page)) = (page_call(&event), handle.get_webview("app")) {
            let _ = page.eval(call);
        }
    });
    if let Err(e) = attached {
        eprintln!("media controls: {e}");
    }
    let _ = controls.set_playback(MediaPlayback::Stopped);
    app.manage(Media(Mutex::new(Some(controls))));
}

#[cfg(windows)]
fn config(window: &Window) -> Result<PlatformConfig<'static>, String> {
    let hwnd = window.hwnd().map_err(|e| e.to_string())?;
    Ok(PlatformConfig { display_name: "YTMP", dbus_name: "ytmp", hwnd: Some(hwnd.0 as *mut std::ffi::c_void) })
}

/// MPRIS: the player is `org.mpris.MediaPlayer2.ytmp` on the session bus, named "YTMP" (one app
/// at a time, so one name is enough).
#[cfg(not(windows))]
fn config(_window: &Window) -> Result<PlatformConfig<'static>, String> {
    Ok(PlatformConfig { display_name: "YTMP", dbus_name: "ytmp", hwnd: None })
}

/// The page's Media Session handler a button in the system's controls calls, as script for the
/// page; `None` for buttons the page has no handler for.
fn page_call(event: &MediaControlEvent) -> Option<String> {
    let (action, seconds) = match event {
        MediaControlEvent::Play => ("play", None),
        MediaControlEvent::Pause => ("pause", None),
        MediaControlEvent::Toggle => ("toggle", None),
        MediaControlEvent::Next => ("nexttrack", None),
        MediaControlEvent::Previous => ("previoustrack", None),
        MediaControlEvent::Stop => ("stop", None),
        MediaControlEvent::Seek(SeekDirection::Forward) => ("seekforward", None),
        MediaControlEvent::Seek(SeekDirection::Backward) => ("seekbackward", None),
        MediaControlEvent::SeekBy(SeekDirection::Forward, by) => ("seekforward", Some(by.as_secs_f64())),
        MediaControlEvent::SeekBy(SeekDirection::Backward, by) => ("seekbackward", Some(by.as_secs_f64())),
        MediaControlEvent::SetPosition(MediaPosition(at)) => ("seekto", Some(at.as_secs_f64())),
        _ => return None,
    };
    let seconds = seconds.map_or("undefined".to_string(), |s| s.to_string());
    Some(format!("window.__ytmpMediaAction && window.__ytmpMediaAction({action:?}, {seconds})"))
}

/// What the system's controls show for [update]: the song and whether it plays.
fn shown(update: &State) -> (MediaMetadata<'_>, MediaPlayback) {
    let duration = update.duration.filter(|d| d.is_finite() && *d > 0.0).map(Duration::from_secs_f64);
    let metadata = MediaMetadata {
        // Empty, not left out: left out keeps the last song's.
        title: Some(update.title.as_deref().unwrap_or("")),
        artist: Some(update.artist.as_deref().unwrap_or("")),
        album: Some(update.album.as_deref().unwrap_or("")),
        cover_url: update.artwork.as_deref().filter(|url| url.starts_with("http")),
        duration,
    };
    let progress = update.position.filter(|p| p.is_finite() && *p >= 0.0).map(|p| MediaPosition(Duration::from_secs_f64(p)));
    let playback = match update.state.as_str() {
        "playing" => MediaPlayback::Playing { progress },
        "paused" => MediaPlayback::Paused { progress },
        _ => MediaPlayback::Stopped,
    };
    (metadata, playback)
}

/// The page's Media Session changed (main.rs, `media_update`).
pub fn update(app: &AppHandle, update: State) {
    let Some(media) = app.try_state::<Media>() else { return };
    let mut controls = media.0.lock().unwrap();
    let Some(controls) = controls.as_mut() else { return };
    let (metadata, playback) = shown(&update);
    let _ = controls.set_metadata(metadata);
    let _ = controls.set_playback(playback);
}

/// The initialization script's part: `navigator.mediaSession` (and `MediaMetadata` where the web
/// view has none) of the app's own, which passes the page's metadata, `playbackState` and
/// `setPositionState` (only when they change) to `media_update`, and the system's buttons back
/// to the page's handlers. The web view's own Media Session never hears of it, so it shows
/// nothing of its own (WebView2's is off as well, frame.rs).
pub const SCRIPT: &str = r#"
  (() => {
    const handlers = {};
    let metadata = null;
    let playbackState = 'none';
    let position = null;
    let pending = false;
    let last = '';
    const send = () => {
      if (pending) return;
      pending = true;
      queueMicrotask(() => {
        pending = false;
        const meta = metadata;
        const art = meta && meta.artwork && meta.artwork.length ? meta.artwork[meta.artwork.length - 1].src : null;
        let artwork = null;
        try { artwork = art ? new URL(art, location.href).href : null; } catch (e) { /* not an address */ }
        const update = {
          title: meta ? meta.title : null,
          artist: meta ? meta.artist : null,
          album: meta ? meta.album : null,
          artwork,
          state: playbackState,
          duration: position ? position.duration : null,
          position: position ? position.position : null,
        };
        // The page sets the same state again and again: only changes go to the app.
        const text = JSON.stringify(update);
        if (text === last) return;
        last = text;
        invoke('media_update', { update }).catch(() => {});
      });
    };
    if (typeof window.MediaMetadata !== 'function') {
      window.MediaMetadata = class MediaMetadata {
        constructor(init) {
          init = init || {};
          this.title = init.title || '';
          this.artist = init.artist || '';
          this.album = init.album || '';
          this.artwork = Array.isArray(init.artwork) ? init.artwork.map((a) => ({ src: String(a.src), sizes: a.sizes || '', type: a.type || '' })) : [];
        }
      };
    }
    const session = {
      get metadata() { return metadata; },
      set metadata(value) { metadata = value || null; send(); },
      get playbackState() { return playbackState; },
      set playbackState(value) {
        if (value !== 'playing' && value !== 'paused' && value !== 'none') return;
        playbackState = value;
        send();
      },
      setActionHandler(action, handler) {
        if (handler) handlers[action] = handler;
        else delete handlers[action];
      },
      setPositionState(state) {
        position = state && state.duration ? { duration: state.duration, position: state.position || 0 } : null;
        send();
      },
      setMicrophoneActive() {},
      setCameraActive() {},
    };
    Object.defineProperty(navigator, 'mediaSession', { configurable: true, enumerable: true, get: () => session });
    window.__ytmpMediaAction = (action, seconds) => {
      if (action === 'toggle') action = playbackState === 'playing' ? 'pause' : 'play';
      const handler = handlers[action];
      if (handler) handler({ action, seekTime: seconds, seekOffset: seconds });
    };
  })();
"#;

#[cfg(test)]
mod tests {
    use super::*;

    fn state(title: Option<&str>, artwork: Option<&str>, state: &str) -> State {
        State {
            title: title.map(String::from),
            artist: Some("Artist".into()),
            album: None,
            artwork: artwork.map(String::from),
            state: state.into(),
            duration: Some(200.0),
            position: Some(12.5),
        }
    }

    #[test]
    fn a_playing_song_shows_with_its_art() {
        let update = state(Some("Song"), Some("https://lh3.googleusercontent.com/x=w544-h544"), "playing");
        let (metadata, playback) = shown(&update);
        assert_eq!(metadata.title, Some("Song"));
        assert_eq!(metadata.artist, Some("Artist"));
        assert_eq!(metadata.album, Some(""));
        assert_eq!(metadata.cover_url, Some("https://lh3.googleusercontent.com/x=w544-h544"));
        assert_eq!(metadata.duration, Some(Duration::from_secs(200)));
        assert_eq!(playback, MediaPlayback::Playing { progress: Some(MediaPosition(Duration::from_secs_f64(12.5))) });
    }

    #[test]
    fn nothing_playing_clears_the_song() {
        let nothing = state(None, Some("data:image/png;base64,AAAA"), "none");
        let (metadata, playback) = shown(&nothing);
        assert_eq!(metadata.title, Some(""));
        // Only art the controls can fetch.
        assert_eq!(metadata.cover_url, None);
        assert_eq!(playback, MediaPlayback::Stopped);
    }

    #[test]
    fn a_length_that_isnt_one_is_left_out() {
        let mut update = state(Some("Song"), None, "paused");
        update.duration = Some(f64::INFINITY);
        update.position = Some(f64::NAN);
        let (metadata, playback) = shown(&update);
        assert_eq!(metadata.duration, None);
        assert_eq!(playback, MediaPlayback::Paused { progress: None });
    }

    #[test]
    fn the_page_gets_what_its_session_sends() {
        let update: State = serde_json::from_value(serde_json::json!({
            "title": "Song", "artist": "A", "album": null, "artwork": null,
            "state": "playing", "duration": null, "position": null
        }))
        .unwrap();
        assert_eq!(update.title.as_deref(), Some("Song"));
        assert_eq!(update.state, "playing");
    }

    #[test]
    fn buttons_call_the_pages_handlers() {
        assert_eq!(page_call(&MediaControlEvent::Toggle).unwrap(), r#"window.__ytmpMediaAction && window.__ytmpMediaAction("toggle", undefined)"#);
        assert_eq!(page_call(&MediaControlEvent::Next).unwrap(), r#"window.__ytmpMediaAction && window.__ytmpMediaAction("nexttrack", undefined)"#);
        assert_eq!(
            page_call(&MediaControlEvent::SetPosition(MediaPosition(Duration::from_millis(61500)))).unwrap(),
            r#"window.__ytmpMediaAction && window.__ytmpMediaAction("seekto", 61.5)"#
        );
        assert_eq!(page_call(&MediaControlEvent::Raise), None);
        assert_eq!(page_call(&MediaControlEvent::Quit), None);
    }
}

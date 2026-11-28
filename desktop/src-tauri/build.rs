fn main() {
    // The app's own commands, so capabilities can allow them (the server's origin gets one at runtime).
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(
        tauri_build::AppManifest::new().commands(&["open_saved", "connect", "change_server", "open_nearby_room", "open_home", "media_update", "module_request", "pick_folder", "open_logs", "read_logs", "check_updates", "quit_ready", "window_action", "frame_state", "splash_state", "update_info", "open_update", "close_update", "install_update", "ask_before_updating", "show_title_bar", "open_offline"]),
    ))
    .expect("tauri build");
}

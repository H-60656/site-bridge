const COMMANDS: &[&str] = &[
  "ping",
  "get_device_info",
  "get_network_info",
  "get_battery_info",
  "enter_immersive",
  "exit_immersive",
  "set_status_bar_text_style",
  "set_navigation_bar_button_style",
  "set_status_bar_background_color",
  "set_navigation_bar_background_color",
  "lock_orientation",
  "unlock_orientation",
  "show_toast",
  "set_keep_screen_on",
  "move_task_to_back",
  "set_screen_brightness",
  "get_screen_brightness",
  "set_volume",
  "get_volume",
  "pick_folder",
  "share",
  "open_file",
  "set_download_service",
];

fn main() {
  tauri_plugin::Builder::new(COMMANDS)
    .android_path("android")
    .ios_path("ios")
    .build();
}

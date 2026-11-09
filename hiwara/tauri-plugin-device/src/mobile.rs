use serde::de::DeserializeOwned;
use tauri::{
  plugin::{PluginApi, PluginHandle},
  AppHandle, Runtime,
};

use crate::models::*;

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_device);

// initializes the Kotlin or Swift plugin classes
pub fn init<R: Runtime, C: DeserializeOwned>(
  _app: &AppHandle<R>,
  api: PluginApi<R, C>,
) -> crate::Result<Device<R>> {
  #[cfg(target_os = "android")]
  let handle = api.register_android_plugin("com.plugin.device", "DevicePlugin")?;
  #[cfg(target_os = "ios")]
  let handle = api.register_ios_plugin(init_plugin_device)?;
  Ok(Device(handle))
}

/// Access to the device APIs.
pub struct Device<R: Runtime>(PluginHandle<R>);

impl<R: Runtime> Device<R> {
  pub fn ping(&self, payload: PingRequest) -> crate::Result<PingResponse> {
    self
      .0
      .run_mobile_plugin("ping", payload)
      .map_err(Into::into)
  }

  pub fn get_device_info(&self) -> crate::Result<DeviceInfoResponse> {
    self
      .0
      .run_mobile_plugin("getDeviceInfo", ())
      .map_err(Into::into)
  }

  pub fn get_network_info(&self) -> crate::Result<NetworkInfoResponse> {
    self
      .0
      .run_mobile_plugin("getNetworkInfo", ())
      .map_err(Into::into)
  }

  pub fn get_battery_info(&self) -> crate::Result<BatteryInfoResponse> {
    self
      .0
      .run_mobile_plugin("getBatteryInfo", ())
      .map_err(Into::into)
  }

  pub fn enter_immersive(&self) -> crate::Result<ImmersiveResponse> {
    self
      .0
      .run_mobile_plugin("enterImmersive", ())
      .map_err(Into::into)
  }

  pub fn exit_immersive(&self) -> crate::Result<ImmersiveResponse> {
    self
      .0
      .run_mobile_plugin("exitImmersive", ())
      .map_err(Into::into)
  }

  pub fn set_status_bar_text_style(&self, payload: SetStatusBarTextStyleRequest) -> crate::Result<SetStyleResponse> {
    self
      .0
      .run_mobile_plugin("setStatusBarTextStyle", payload)
      .map_err(Into::into)
  }

  pub fn set_navigation_bar_button_style(&self, payload: SetNavigationBarButtonStyleRequest) -> crate::Result<SetStyleResponse> {
    self
      .0
      .run_mobile_plugin("setNavigationBarButtonStyle", payload)
      .map_err(Into::into)
  }

  pub fn set_status_bar_background_color(&self, payload: SetStatusBarBackgroundColorRequest) -> crate::Result<SetStyleResponse> {
    self
      .0
      .run_mobile_plugin("setStatusBarBackgroundColor", payload)
      .map_err(Into::into)
  }

  pub fn set_navigation_bar_background_color(&self, payload: SetNavigationBarBackgroundColorRequest) -> crate::Result<SetStyleResponse> {
    self
      .0
      .run_mobile_plugin("setNavigationBarBackgroundColor", payload)
      .map_err(Into::into)
  }

  pub fn lock_orientation(&self, payload: LockOrientationRequest) -> crate::Result<OrientationResponse> {
    self
      .0
      .run_mobile_plugin("lockOrientation", payload)
      .map_err(Into::into)
  }

  pub fn unlock_orientation(&self) -> crate::Result<OrientationResponse> {
    self
      .0
      .run_mobile_plugin("unlockOrientation", ())
      .map_err(Into::into)
  }

  pub fn show_toast(&self, payload: ShowToastRequest) -> crate::Result<ShowToastResponse> {
    self
      .0
      .run_mobile_plugin("showToast", payload)
      .map_err(Into::into)
  }

  pub fn move_task_to_back(&self) -> crate::Result<MoveTaskToBackResponse> {
    self
      .0
      .run_mobile_plugin("moveTaskToBack", ())
      .map_err(Into::into)
  }

  pub fn set_keep_screen_on(&self, payload: SetKeepScreenOnRequest) -> crate::Result<SetKeepScreenOnResponse> {
    self
      .0
      .run_mobile_plugin("setKeepScreenOn", payload)
      .map_err(Into::into)
  }

  pub fn set_screen_brightness(&self, payload: SetScreenBrightnessRequest) -> crate::Result<SetScreenBrightnessResponse> {
    self
      .0
      .run_mobile_plugin("setScreenBrightness", payload)
      .map_err(Into::into)
  }

  pub fn get_screen_brightness(&self) -> crate::Result<GetScreenBrightnessResponse> {
    self
      .0
      .run_mobile_plugin("getScreenBrightness", ())
      .map_err(Into::into)
  }

  pub fn set_volume(&self, payload: SetVolumeRequest) -> crate::Result<SetVolumeResponse> {
    self
      .0
      .run_mobile_plugin("setVolume", payload)
      .map_err(Into::into)
  }

  pub fn get_volume(&self) -> crate::Result<GetVolumeResponse> {
    self
      .0
      .run_mobile_plugin("getVolume", ())
      .map_err(Into::into)
  }

  pub fn pick_folder(&self, payload: PickFolderRequest) -> crate::Result<PickFolderResponse> {
    self
      .0
      .run_mobile_plugin("pickFolder", payload)
      .map_err(Into::into)
  }

  pub fn share(&self, payload: ShareRequest) -> crate::Result<ShareResponse> {
    self
      .0
      .run_mobile_plugin("share", payload)
      .map_err(Into::into)
  }

  pub fn open_file(&self, payload: OpenFileRequest) -> crate::Result<OpenFileResponse> {
    self
      .0
      .run_mobile_plugin("openFile", payload)
      .map_err(Into::into)
  }

  pub fn set_download_service(&self, payload: DownloadServiceRequest) -> crate::Result<DownloadServiceResponse> {
    self
      .0
      .run_mobile_plugin("setDownloadService", payload)
      .map_err(Into::into)
  }
}
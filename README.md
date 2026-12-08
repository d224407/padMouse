# 🎮 Gamepad Mouse · PadMouse

**Turn your gamepad into a mouse for Android.**

Move the cursor with the left stick · Click with A · Scroll with the right stick · Fully offline · No Accessibility Service required.

[![No Internet](https://img.shields.io/badge/internet-not%20required-lightgrey.svg)](#-security)

## ✨ Why this project

Most “gamepad as mouse” apps rely on Android's Accessibility Service. Android may revoke this permission in various situations, causing the cursor to stop working until the permission is manually enabled again. Some apps also require an internet connection or include ads.

PadMouse takes a different approach:

- **Shizuku authorization, no Accessibility Service** — authorize once; permission is not routinely revoked.
- **UHID virtual mouse** — registers a real mouse device at the kernel level. The system draws the cursor and handles scrolling, including in reading apps.
- **No network permission** — the APK does not declare `android.permission.INTERNET`.
- **Open source** — the complete source code is available here and can be built and audited independently.

## 🕹 Features

| Module | Capability |
|---|---|
| Cursor | Native system cursor (UHID mode) or custom floating cursor (compatibility mode) |
| Movement | Left stick control; configurable dead zone, speed, and acceleration curve |
| Scrolling | Scroll vertically with the right stick |
| Mouse buttons | Freely bind A/B/X/LB/RB to left click, right click, middle click, scroll up/down, or hold left/right button |
| System actions | Back, Home, Recents, volume, brightness, and screenshot; bind each to any gamepad button |
| Exclusive mode | Kernel-level `EVIOCGRAB`; gamepad events are sent only to this app, avoiding conflicts with games |
| Mode switching | Hold L3 (rebindable) to switch between Mouse and Game modes; Game mode fully returns the gamepad to the system |
| Recovery | Automatically reconnects if Shizuku is killed; stops automatically if authorization is revoked |

## 🏗 Architecture

- `MainActivity`: authorization guidance, button bindings, tuning controls, and status display.
- `MouseService`: persistent foreground service.
- `GamepadReader`: reads `/dev/input`.
- `Mapper`: maps stick movement to cursor movement and scrolling.
- `PadMouseUserService`: Shizuku UserService running with shell privileges.
- `UhidMouse`: creates the virtual mouse through `/dev/uhid`.
- `injectInputEvent`: injects input events.
- `EVIOCGRAB`: native ioctl implementation for exclusive gamepad access.

The mapping engine runs in the service rather than the Activity. If it lived in the Activity, it would stop with the UI lifecycle when the app went into the background. Using the gamepad while another app is in the foreground is a core use case.

## 🚀 Getting started

### Requirements

- Android 11+ (API 30+); Android 13+ recommended.
- [Shizuku](https://shizuku.rikka.app/) installed and its service running.
- A supported gamepad (Xbox, PlayStation, or generic HID; Bluetooth and USB are supported).

### Setup

1. Install the APK and open the app.
2. Tap **Grant All Permissions**, then tap **Allow** in the Shizuku dialog.
   - The app uses Shizuku to enable overlay and notification permissions automatically; you do not need to open system settings.
3. **MIUI / HyperOS users: required.** Open auto-start management and allow auto-start.
   - Also go to **Settings → Battery & performance → App battery saver / App settings → Gamepad Mouse → No restrictions** (labels may vary by OS version).
   - Without this, the system may freeze the service after switching to another app. The cursor may disappear and buttons may stop responding.
4. Connect the gamepad and tap **Start Gamepad Mouse**.
5. Move the left stick; the cursor should appear.

### Default controls

| Gamepad input | Action |
|---|---|
| Left stick | Move cursor |
| Right stick | Scroll vertically |
| **A** | Left click (hold for 350 ms to start dragging) |
| **B** | Right click |
| **X** | Middle click |
| **LB / RB** | Scroll up / down |
| **LT / RT** | Hold left / right mouse button |
| **Start** | Back |
| **Select** | Home |
| **Xbox button** | Recent apps |
| **D-pad ↑ / ↓** | Brightness up / down |
| **D-pad ← / →** | Volume down / up |
| **Hold L3** | Switch Mouse / Game mode |
| **LB + RB** | Screenshot |

All bindings can be changed in the app's settings. Screenshot supports a button combination; pressing LB or RB individually still scrolls. The combination detection window is 90 ms.

## 🔐 Permissions

| Permission | Purpose | Grant method |
|---|---|---|
| Shizuku | Inject input events, access `/dev/input`, and create UHID devices | Tap Allow once; authorization persists |
| Overlay | Draw the cursor in compatibility mode | Automatically granted through Shizuku `appops` |
| Notifications | Persistent foreground-service notification with a Stop action | Automatically granted through Shizuku `pm grant` |
| **Auto-start / battery whitelist** | **Prevent background suspension** | **Must be configured manually** |

Auto-start and battery-management policies are vendor-specific. Shizuku cannot configure every vendor's private mechanism. These settings generally need to be enabled only once.

## 🛡 Security

- **The APK does not request `android.permission.INTERNET`** — it has no network access and cannot upload data.
- **No Accessibility Service** — there is no `BIND_ACCESSIBILITY_SERVICE` declaration.
- **No data collection or upload**, ads, accounts, or analytics.
- Permissions are disclosed in the app, and the source code can be audited.

## ⚠️ Known limitations

### System cursor may not appear in some apps

Some vendor ROMs (observed on HyperOS) have a `PointerChoreographer` system component that may fail to obtain a valid input-device ID when switching windows and therefore refuse to draw the cursor. This is system behavior that the app cannot bypass. For example, the cursor may disappear after switching to certain messaging or reading apps and return after opening the notification shade.

Two cursor backends are available in Settings:

- **UHID virtual mouse (recommended):** native system cursor and native scrolling; works in most situations.
- **Touch injection + custom cursor:** broad compatibility, but scrolling may be limited in some apps.

## License

See [LICENSE](LICENSE).

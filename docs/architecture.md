# How Vuelta works

[Overview](../README.md) · [Build and test](build.md) · [K2001N protocols](protocols.md)

Vuelta has one set of views and two hosts. On macOS, Blood draws the dashboard in a Metal window with sample data. On Android, a Java activity supplies live state and a C renderer draws the same views with OpenGL ES 2.0.

## Workspace

| Package | Start here | Responsibility |
| --- | --- | --- |
| [Core](../packages/core/) | [app.blood](../packages/core/app.blood) | Application state, navigation, messages and actions |
| [Graphite](../packages/graphite/) | [tokens.blood](../packages/graphite/tokens.blood) | Typography, color, controls, cards and vector drawing |
| [Preview](../packages/preview/) | [main.blood](../packages/preview/main.blood) | Desktop window and offscreen screenshots |
| [Icon sheet](../packages/icon_sheet/) | [main.blood](../packages/icon_sheet/main.blood) | Visual regression tests for the icon set |

The Android entry point is [DashActivity.java](../android/java/org/blooddash/car/DashActivity.java). The [manifest](../android/AndroidManifest.xml) registers it as both an app and a Home activity. Android still owns the system services, installed apps and stock reverse camera.

## From touch to playback

1. Android sends a touch to [host.c](../android/jni/host.c). The host maps surface pixels to the dashboard’s 1024 × 600 coordinate system.
2. [lib.blood](../packages/core/lib.blood) passes the event to the scene. A tap on the player or a horizontal swipe produces a message for `on` in [app.blood](../packages/core/app.blood).
3. The model chooses the active playback source and queues an action. The activity drains the queue and routes transport controls to Bluetooth or an Android media session.
4. The bridge reports the new playback state. The next frame updates the [player card](../packages/graphite/home_cards.blood).

Numeric actions use `dash_pop_action`. Commands carrying UTF-8 data, such as keyboard input, use `dash_pop_command` and a separate payload buffer. The [core package manifest](../packages/core/package.blood) lists the exported functions. Keep it in sync with the JNI host when changing the boundary.

## Where to make a change

| Area | Files |
| --- | --- |
| Settings, credits and device information | [settings_views.blood](../packages/core/settings_views.blood), [about.blood](../packages/core/about.blood), [brand.blood](../packages/graphite/brand.blood) |
| Calls, quick controls and notifications | [overlays.blood](../packages/core/overlays.blood), [toasts.blood](../packages/core/toasts.blood) |
| Installed apps and storage | [app_library.blood](../packages/core/app_library.blood), [files_view.blood](../packages/core/files_view.blood) |
| Dimming, trips and speed-based volume | [solar.blood](../packages/core/solar.blood), [trips.blood](../packages/core/trips.blood), [scv.blood](../packages/core/scv.blood) |
| Keys and vehicle diagnostics | [keymap.blood](../packages/core/keymap.blood), [obd.blood](../packages/core/obd.blood) |
| Equalizer and balance | [audio_pads.blood](../packages/graphite/audio_pads.blood) |

Tests live alongside the code in `*_tests.blood` files and in [lib.blood](../packages/core/lib.blood). The [build guide](build.md#development-checks) covers checks and visual regression testing.

## Android build

```text
Blood core → wasm32 → wasm2c → C
                               + JNI host → NDK Clang → libblood_dash.so
Android bridges → javac → D8 → classes.dex
                               + native libraries, manifest and assets → vuelta.apk
```

The intermediate WebAssembly module lets the NDK target both 32-bit and 64-bit ARM. The device executes compiled native code. The library name and Android package ID are stable across the Vuelta rename.

## Rendering on the Mali-400

The host copies flat instance buffers from the scene. Compile-time assertions in [host.c](../android/jni/host.c) check their sizes.

| Buffer | Bytes per item | Contents |
| --- | ---: | --- |
| `QuadInst` | 80 | Rounded panels, borders and gradients |
| `StrokeInst` | 64 | Lines, curves and arcs |
| `TriInst` | 64 | Filled vector artwork |
| `TextRun` | 64 | Text spans referencing the UTF-8 buffer |
| `IconRun` | 48 | Legacy icon atlas references |
| `ClipRect` | 32 | Scissors and rounded clip regions |

The Android renderer draws the base layer first and the overlay layer second. Each layer follows the scene’s draw order. Dedicated shaders handle rounded rectangles, colored geometry and atlas textures. The CPU converts premultiplied linear half-float colors to sRGB before drawing. Image runs are counted by the scene but the Android host currently skips them.

The layout stays at 1024 × 600 logical points. On a 2048 × 1200 surface, touch locations scale down by two and the renderer doubles the font atlas resolution. The activity measures Inter and JetBrains Mono and sends the glyph advances and cap heights to [DashText](../packages/core/text.blood). The 128-glyph atlas covers printable ASCII and selected symbols and accented letters. The [Phosphor generator](../scripts/gen-phosphor-icons.py) converts SVGs to canvas calls at build preparation time.

The surface uses `RENDERMODE_WHEN_DIRTY`. The return value of `dash_frame` tells the host whether buffers changed (bit 0), another frame is needed now (bit 1), or a timer is pending (bit 2).

## Vehicle interfaces

The [Android adapters](../android/java/org/blooddash/car/) isolate firmware-specific behavior. The [protocol reference](protocols.md) records the broadcasts, properties and serial messages observed on K2001N firmware.

| Adapter | Boundary |
| --- | --- |
| BluetoothBridge, CarPlayWatchdog | GOC pairing, call audio, playback and ZLink connection state. The stock Bluetooth service owns the UART while active. |
| HardwareControl | NWD audio, display, ignition events, steering wheel keys and saved preferences. Android audio effects provide a fallback on some boards. |
| GpsMonitor | Position, speed, heading and trip statistics. The model uses location and time for solar dimming. |
| ObdBridge | USB ELM327 over FTDI, CP210x, CH340 or PL2303. Tries 38400 baud, then 9600. Reads speed, RPM, voltage, coolant temperature and fault codes. |
| WifiBridge, FilesBridge, AppManagerBridge | Wi-Fi networks, mounted storage and installed applications |
| NotificationBridge, MediaSessionBridge, OverlayService | Notification access, local playback and the floating return button |
| SystemHealthBridge | Memory, storage and temperature readings, diagnostic exports and settings backups |

Wireless CarPlay occupies the single Wi-Fi radio on the target board. Use wired CarPlay when the head unit also needs a hotspot. The GOC metadata interface provides title and artist without cover art. Engine readings depend on the external adapter.

See the [physical hardware checklist](build.md#hardware-checklist) before relying on a particular firmware or USB adapter.

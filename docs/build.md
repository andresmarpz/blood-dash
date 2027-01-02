# Build and install Vuelta

[Overview](../README.md) · [Architecture](architecture.md) · [Hardware protocols](protocols.md)

Run these commands from the repository root. The desktop preview needs only macOS and [Blood 0.0.27](https://github.com/anomalyco/blood/releases/tag/v0.0.27). The Android toolchain is separate.

## Preview on macOS

```sh
blood --version
./scripts/preview.sh
./scripts/preview.sh --snap
```

The first script opens a 1024 × 600 Metal window with sample data. The second writes a still to `build/preview.png`. Pass a path after `--snap` to choose another destination. The preview renders the same Blood views as Android, without access to the car’s hardware.

## Build for Android

Install the following tools on the build machine.

| Tool | Required components |
| --- | --- |
| Blood 0.0.27 | Compiler with the `wasm32-unknown-unknown` target |
| JDK | JDK 17, including `javac` and `keytool` |
| WABT | `wasm2c`, its headers and runtime C sources |
| Android SDK | Platform 25, Build Tools, Platform Tools and NDK r27 |
| Shell | Bash and `zip` |

Put `blood`, `wasm2c` and `adb` on your path. Set `ANDROID_HOME` or `ANDROID_SDK_ROOT` when the SDK is outside `$HOME/Library/Android/sdk`. The build also accepts `JAVA_HOME`, `ANDROID_NDK_HOME`, `ANDROID_BUILD_TOOLS` and `ANDROID_PLATFORM` (the path to `android.jar`).

For WABT layouts that differ from Homebrew, point `WASM2C_DIR` at the directory containing `wasm-rt-impl.c` and `wasm-rt-mem-impl.c`, and `WASM_RT_INCLUDE` at the directory containing `wasm-rt.h`.

```sh
./scripts/build-apk.sh
```

The result is **`build/vuelta.apk`**, with stripped libraries for `arm64-v8a` and `armeabi-v7a`. Each build replaces that file. Use `--fast` for ARM64 only at `-Os`, or choose an ABI with `--abi armeabi-v7a`. The default optimization is `-O3`.

The script generates a local debug key at `build/debug.keystore`. Keep the key to update an existing installation. Do not publish it. The application ID remains `org.blooddash.car` so installations signed with the same key retain their data.

## Run the emulator

Use an ARM64 Android 7.1.1 virtual device. To use an existing AVD, supply its name.

```sh
BLOOD_AVD=my_arm64_avd ./scripts/emu-run.sh --snap build/emulator.png
```

For the default profiles, create a landscape AVD named `lifan320` at 1024 × 600 and 160 dpi. The script derives `lifan320_hidpi` at 2048 × 1200 and 320 dpi from its configuration.

```sh
./scripts/emu-run.sh             # High-density display
./scripts/emu-run.sh --1x        # Original head unit resolution
./scripts/emu-run.sh --headless  # Start without a window
```

The emulator script builds the ARM64 APK, installs it on the selected AVD and launches Vuelta. Rebuild for both architectures before moving to a physical unit.

## Install on a head unit

Park the vehicle, connect the unit over USB and authorize the computer for ADB. Keep the original launcher installed.

```sh
adb devices
./scripts/deploy.sh
```

This builds both architectures, installs the APK and opens Vuelta. If several devices are connected, pass `-s SERIAL`. Use `--no-build` to install a previously built compatible APK.

1. Check the [hardware checklist](#hardware-checklist) before changing the default launcher.
2. Choose **Vuelta** in Android’s Home settings, or run `./scripts/deploy.sh --no-build --set-home`.
3. To switch back, choose the original launcher in the same Android settings before uninstalling Vuelta.

### Permissions and backups

Location enables GPS and Wi-Fi scanning. Storage access enables file management and exports. Notification access enables the notification list and local media controls. The floating **Return to Vuelta** button needs permission to draw over other apps. Some system tools require root or vendor privileges.

Use **Settings → System → Health** for diagnostics and backups. Vuelta writes `vuelta-settings.json` to a mounted USB drive or the Vuelta folder in Downloads. Restore looks for the current backup first, then checks the original `blood-dash-settings.json` locations. Review diagnostic exports before sharing them.

### Hardware checklist

The emulator tests navigation, rendering and input. These checks need a physical unit with the corresponding hardware.

- Verify NWD volume, EQ, backlight and steering wheel controls on the installed firmware.
- Confirm call audio, media controls and the Bluetooth handoff when ZLink connects and disconnects.
- Check the stock reverse camera, headlight dimming and ignition sleep and wake behavior.
- Confirm an outdoor GPS fix and a saved parking location.
- Test USB mount and eject. For OBD-II, check the adapter chipset and baud rate against the [bridge notes](architecture.md#vehicle-interfaces).

## Development checks

```sh
blood check
blood test
./scripts/icon-sheet.sh --verify
```

The icon check uses macOS Metal and compares the render with the [reference sheet](../tests/golden/icon-sheet.png). After changing a source SVG, run `python3 scripts/gen-phosphor-icons.py`, inspect the output of `./scripts/icon-sheet.sh`, then run `./scripts/icon-sheet.sh --update-golden` if the changes are intentional.

The optional [ZRAM](../scripts/setup-zram.sh) and [video app](../scripts/setup-video.sh) utilities modify system settings or installed apps. Read their `--help` output before use. Neither is required for the launcher.

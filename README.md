<p align="center">
  <img src="docs/images/vuelta.jpg" width="100%" alt="Vuelta — a red hatchback on a winding coastal road at dusk">
</p>

<p align="center">
  <strong>A native Android launcher for Allwinner T3 / K2001N head units.</strong>
</p>

<p align="center">
  <a href="https://blood-lang.org/"><img src="docs/images/blood.svg" alt="Written in Blood"></a>
  <a href="docs/build.md"><img src="docs/images/android.svg" alt="Android 7.1+"></a>
  <a href="LICENSE"><img src="docs/images/license.svg" alt="MIT License"></a>
</p>

Vuelta puts CarPlay, music and the current trip on one 1024 × 600 screen. Swipe down for brightness and volume, swipe up for pinned apps, or tap the speedometer to switch between trip data, a compass and engine readings.

<p align="center">
  <a href="docs/images/home.png"><img src="docs/images/home.png" width="49%" alt="Home with CarPlay, music controls and the GPS speedometer"></a>
  <a href="docs/images/about.png"><img src="docs/images/about.png" width="49%" alt="About Vuelta with credits and a shortcut to device information"></a>
</p>

## On the road

- **Music and calls.** Control Bluetooth or Android playback, take a call and return to ZLink. Tune the three-band equalizer or adjust the balance and fader.
- **After dark.** Dim the display with the headlights or local sunset. Night Panel keeps only the essentials lit.
- **Between trips.** Review the last 15 trips and find your parked car using GPS. Both work offline.

## Try it

On macOS, install [Blood 0.0.27](https://github.com/anomalyco/blood/releases/tag/v0.0.27) and run the dashboard with sample data.

```sh
git clone https://github.com/andresmarpz/vuelta.git
cd vuelta
./scripts/preview.sh
```

For Android, follow the [build and installation guide](docs/build.md). Try Vuelta as an ordinary app before setting it as Home.

## Hardware

Vuelta targets the K2001N running Android 7.1. CarPlay requires an existing ZLink installation. Steering wheel buttons, audio controls and the reverse camera depend on the unit’s firmware. Engine readings require a USB ELM327 adapter.

The interface has been tested in the Android emulator. Physical head unit and adapter testing is still open. See the [hardware checklist](docs/build.md#hardware-checklist) for details.

## Inside Vuelta

[Blood](https://blood-lang.org/) handles layout, gestures and application state. The Android build compiles that code to native ARM libraries and draws the interface with OpenGL ES 2.0.

[Architecture](docs/architecture.md) · [K2001N protocols](docs/protocols.md) · [Build and test](docs/build.md)

## License

Vuelta is released under the [MIT License](LICENSE). It uses [Inter](assets/fonts/Inter-LICENSE.txt), [JetBrains Mono](assets/fonts/JetBrainsMono-OFL.txt) and [Phosphor Icons](assets/icons/phosphor/LICENSE).

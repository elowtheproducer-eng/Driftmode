# DriftMode

Standalone Android app for **Drift Mode** — a low-latency virtual steering wheel with a latched angle for drifting in Xbox racing games while viewing the game on your main monitor.

Extracted from Gyrostream's Xbox Remote Play WebRTC, input-gate, DSCP/ADPF socket-tuning, and OS low-latency layers with all unrelated gyro/layout/lab features removed.

## Features
- **Latched Virtual Steering Wheel (`DriftEngine`)**: Stick X controls rate of change with a nonlinear curve; releasing the stick holds the steering angle cleanly without jitter.
- **Cross-Through Boost**: Multiplier when pushing the stick against the held angle for fast left-to-right transitions.
- **Stick-Gated Center Snap**: Configurable physical button (intercepted so it is never forwarded to Xbox) + large on-screen touch backup, with a configurable ramp time and stick-gate radius.
- **Optional Slow Decay**: Toggleable idle return-to-centre with delay countdown ring.
- **Max Lock Limit & Per-Game Output Curve**: Adjustable lock cap and output curve mapping with side-by-side Wheel vs Xbox Output readouts and saved game/car presets.
- **Peripheral-Vision Landscape HUD**: State-coloured border glow, wheel dial + stick input dot, linear L/R bar, 6 state chips, deg/s rate readout, and soft centre-crossing audio click (no haptics).
- **Low-Latency Xbox Bridge**: 125/250 Hz `THREAD_PRIORITY_URGENT_AUDIO` input loop, `InputGate` newest-wins + 20 ms button edge preservation, WebRTC DSCP EF (`0xB8`), `SO_PRIORITY`, ADPF thread census, `GameManager` uninterruptible mode, and `WIFI_MODE_FULL_LOW_LATENCY`.
- **Practice Mode**: Test and tune your controller and presets offline without connecting to an Xbox.

## Building & CI
GitHub Actions workflow (`.github/workflows/build.yml`) runs:
1. `native-host`: CMake + `DM_MALLOC_TRAP=ON` + CTest (`test_net_tune`)
2. `jvm-tests`: `gradle :app:testDebugUnitTest --no-daemon` (`DriftEngineTest`, `InputGateTest`, `AuthProtocolTest`)
3. `apk`: `gradle :app:assembleDebug --no-daemon` -> `driftmode-debug-apk` artifact

## Notes
- **Gradle wrapper:** not included. CI uses `gradle/actions/setup-gradle` (Gradle 8.11.1). To build locally, open in Android Studio or run `gradle wrapper --gradle-version 8.11.1` once and commit the result.
- **Azure client ID:** set the `AZURE_CLIENT_ID` repo secret (or `local.properties`) to use your own app registration; the build falls back to a default.
- **Video:** the phone does not display the game. WebRTC still decodes the incoming video into a no-op sink to keep the Xbox session healthy.
- **Snap button:** the chosen snap button is consumed by the app and is never sent to the Xbox while Drift Mode is on.

## Stage 2: Telemetry Drift Assist (Forza Horizon 6)
A second steering mode next to the hold-wheel (selectable per preset, quick **Assist: ON/OFF** button on the overlay). It reads the game's "Data Out" UDP telemetry and shapes the steering the game receives: tap-tap corrections become smooth glides and the car holds a wider, steadier angle.

- **Game setup:** Settings > HUD and Gameplay > Data Out **On**, Data Out IP Address = the phone's Wi-Fi IP (shown in the Setup card; give the phone a DHCP reservation), Data Out IP Port = the app's port (default **20440**, never 5200 to 5300).
- **Check it first:** the top chip shows `TELEMETRY LIVE (xx Hz)`; the Debug screen shows `Speed` next to `hypot(vx, vz)` (red if the packet offsets are wrong), packet length and packets/s.
- **Files:** `telemetry/` (packet parser, UDP receiver), `assist/` (`StickShaper`, `AssistController`, `AssistTuning`, CSV `TelemetryLogger`), `ui/AssistPanels.kt`.
- **Tuning:** turn on *Record CSV log*; files land in the app's external files dir (`Android/data/com.driftmode/files`). The default gains are starting values to be fitted from those logs.

## Changelog (merged build)
- Input loop uses absolute-deadline scheduling, so it holds 125/250 Hz instead of sagging to work time plus sleep.
- UI telemetry is published as one coherent per-tick snapshot instead of nine separately read fields.
- Engine ignores NaN/Infinity input, and caps a stalled tick to 50 ms so the wheel cannot jump.
- Snap gate radius now works when larger than the stick deadzone: a running snap ramp is only cancelled when the stick leaves the gate.
- New per-preset settings: Output Scale and Invert Steering Output.
- Added tests for the gate behaviour, non-finite input, stall cap, output scale/invert, decay-off, telemetry and preset JSON round-trip.

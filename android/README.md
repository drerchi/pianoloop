# PianoLoop — Android app

A thin native shell around the PianoLoop web app. The synth and UI are the same
`index.html` (loaded in a WebView from GitHub Pages, so it auto-updates), but the
**BLE-MIDI connection is handled natively** through Android's `MidiManager` /
`BluetoothMidiService`. That stack manages the Bluetooth link properly, which fixes
the periodic disconnects seen with the browser's Web Bluetooth.

## How it connects
- `MainActivity` exposes `window.AndroidMidi` to the page.
- The page's **Connect** button calls `AndroidMidi.connect()` when running in the app.
- Native code scans BLE for the MIDI service, opens the device with
  `MidiManager.openBluetoothDevice(...)`, and forwards decoded MIDI to the page via
  `window.__nativeMidi(status, data1, data2)`.
- Connection state is reported via `window.__nativeMidiStatus(state)`.

## Build
Built in CI — see `.github/workflows/android.yml`. Each push to `android/**` produces
`app-debug.apk`, published to the GitHub Release tagged `apk` and as a workflow artifact.

Local build (needs JDK 17 + Android SDK 34):
```
cd android
gradle assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

## Install on the phone
1. Download `app-debug.apk` from the latest Release.
2. Allow "install unknown apps" for your browser/file manager when prompted.
3. Open PianoLoop, power on the keyboard, tap **Connect keyboard**, allow Bluetooth.

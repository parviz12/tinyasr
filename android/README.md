# TinyASR Offline for Android

This Android wrapper packages the TinyASR web client, WebAssembly runtime, and the Persian/English and German/French model packs into one APK.

## Build
The GitHub Actions workflow `.github/workflows/android-apk.yml` copies the required assets from `web/` and `models/`, then builds a debug APK. Download the `tinyasr-android-debug-apk` artifact from the completed workflow run.

## Runtime design
The app serves packaged assets from a loopback HTTP origin and adds COOP/COEP headers needed by the threaded WebAssembly path. The app requests Android microphone permission when recording begins. The browser file chooser is enabled for local audio-file transcription.

## Important
A successful CI build verifies compilation and packaging, not device-level microphone, file-picker, WebAssembly threading, or offline runtime behavior. Test on a physical Android device with Wi-Fi and mobile data disabled after installation.

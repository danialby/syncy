# Audio Capture Test

Tiny Android app (minSdk 29, no dependencies) that records 10 seconds of another
app's playback audio via AudioPlaybackCapture and tells you whether the audio was
captured or silent (blocked). Purpose: check if Spotify etc. allow capture.

## Get the APK with GitHub Actions
1. Create a new private GitHub repo and push this folder to it (`main` branch).
2. Open the repo > Actions > "Build debug APK" (it runs on every push, or press "Run workflow").
3. When it finishes, open the run and download the `audio-capture-test-apk` artifact (zip).
4. Unzip, copy `app-debug.apk` to the phone, install (allow "install unknown apps").

## Test
1. Start playing Spotify.
2. Open Audio Capture Test, pick Spotify in the list, tap Record 10 s.
3. Allow the screen-capture dialog (on Android 14+ choose "Entire screen").
4. After 10 s the app shows the peak level: SILENT = blocked or nothing played.

# Sonata for Android

This folder is the Android app. It shows the Sonata screens (copied in from the main project when the APK is built, so they work offline) and adds the native parts:

- `PlaybackService.java` plays the music with Media3 ExoPlayer, so it keeps going in the background with the media notification, lock-screen and headset controls. It also handles the sleep timer and skips songs that can't play.
- `MainActivity.java` shows the screens, finds the songs on the phone through Android's music library, serves their cover pictures, and handles sharing, deleting and the back button. Its `Bridge` class is what the screens call (as `window.SonataNative`).

GitHub Actions builds and signs the APK (`.github/workflows/android.yml`). The build number becomes the app version, so each new APK installs over the last one.

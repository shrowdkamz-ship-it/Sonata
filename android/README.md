# Sonata for Android

This folder is the Android app. It's a [Trusted Web Activity](https://developer.chrome.com/docs/android/trusted-web-activity): it opens the Sonata web app full screen in Chrome, so web updates reach the app without a new APK.

- `app/src/main/res/values/strings.xml` holds the web app's address.
- The app is linked to the website by `https://shrowdkamz-ship-it.github.io/.well-known/assetlinks.json`, which must list this app's signing-key fingerprint. If the key ever changes, update that file too.
- GitHub Actions builds and signs the APK (`.github/workflows/android.yml`). The build number becomes the app version, so each new APK installs over the last one.

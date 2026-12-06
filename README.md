<p align="center">
  <img src="icons/icon-192.png" width="96" height="96" alt="Sonata logo">
</p>

<h1 align="center">Sonata</h1>

<p align="center">
  A music player for the songs already on your phone or computer.<br>
  Cover-colour backgrounds, synced lyrics, playlists. Works offline, with no account or uploads.
</p>

<table align="center"><tr>
<td align="center" width="260"><b>📱 On Android</b><br><br><a href="https://github.com/shrowdkamz-ship-it/Sonata/releases"><b>Download the app (APK)</b></a><br><sub>Pick a version, then download its <code>.apk</code></sub></td>
<td align="center" width="260"><b>💻 On a computer</b><br><br><a href="https://github.com/shrowdkamz-ship-it/Sonata/releases?q=%22Sonata+for+PC%22&expanded=true"><b>Download for Windows</b></a><br><sub>Pick a version, then download its <code>.exe</code></sub></td>
</tr></table>

<p align="center">
  <img src="docs/screenshots/home.png" width="200" alt="Home screen with today's mix">
  <img src="docs/screenshots/player.png" width="200" alt="Now playing with the cover-colour background">
  <img src="docs/screenshots/lyrics.png" width="200" alt="Synced lyrics following the song">
  <img src="docs/screenshots/playlist.png" width="200" alt="A playlist page">
</p>

## On a computer

Open the [Sonata for PC versions](https://github.com/shrowdkamz-ship-it/Sonata/releases?q=%22Sonata+for+PC%22&expanded=true) (Windows), pick one (the newest is at the top) and download its `Sonata-PC-Setup-….exe`, run it, then choose your music folder. Sonata opens in its own window from the Start menu or desktop and works offline. It has its own updates, separate from the phone app, and tells you when a new PC version is out.

The first time, Windows may say "Windows protected your PC" because the app isn't signed yet. Click **More info → Run anyway**.

## Features

- **Plays your own music.** On Android, Sonata finds every song on your phone by itself and picks up new downloads when you reopen it. Covers and artist names come straight from the files, and nothing is uploaded anywhere.
- **A real Android player.** Keeps playing in the background, with the media notification, lock-screen controls, and headset and Bluetooth buttons. Works fully offline.
- **Cover-colour backgrounds.** The player picks the main colours from each song's cover and fills the screen with a slow-moving gradient that changes with every song.
- **Synced lyrics.** Swipe up on the player for lyrics that follow the song line by line. Tap any line to jump to that moment. Lyrics can be found on the web, imported from an `.lrc` file, or pasted in, and they stay saved for offline use.
- **Today's mix.** The home screen builds a fresh mix every day. Play it in order, shuffle it, or browse what's in it.
- **Smart search.** Finds the right song even with typos ("midnigt drve" finds "Midnight Drive").
- **Shelves.** All songs, Recent, Favorites, Most replayed (top 100), Albums and Playlists, with a drag scroller for long lists. Shelves can be hidden and reordered.
- **Playlists.** Create, rename, reorder by hand, sort, favourite, shuffle, and give them a custom cover.
- **Queue.** See what's up next and drag songs into any order while you listen.
- **Song menu.** Add to a playlist, play next, add to the queue, share, see track details, jump to the album or artist, or delete the file.
- **Player settings.** Sleep timer, play speed, skip silence, and light or dark mode (plus crossfade in the web version).
- **Skips broken files.** If a song can't play, Sonata says so and moves on to the next one.
- **Tells you about updates.** The Android app shows a banner when a newer version is out.

<p align="center">
  <img src="docs/screenshots/search.png" width="200" alt="Search with shelves">
  <img src="docs/screenshots/search-typo.png" width="200" alt="Search finding a song despite a typo">
  <img src="docs/screenshots/settings.png" width="200" alt="Settings">
  <img src="docs/screenshots/welcome.png" width="200" alt="First launch">
</p>

## Install

**Android app**

1. Open the [versions page](https://github.com/shrowdkamz-ship-it/Sonata/releases) on your phone, pick a version (phone versions are called "Sonata 1.0.x"; "Sonata for PC" is the Windows app) and download its `.apk` file. Every version stays available, and [CHANGELOG.md](CHANGELOG.md) says what changed in each one.
2. Open it to install. If Android asks, allow installs from your browser or file manager.
3. Open Sonata and tap **Allow access to your music**. Allowing notifications too gives you the playback controls.
4. When an update is out, Sonata shows a banner. Tap it, download the new APK and install it over the old one. Your playlists, favourites and lyrics stay.

**Web app**

For a laptop or desktop, get [Sonata for PC](https://github.com/shrowdkamz-ship-it/Sonata/releases?q=%22Sonata+for+PC%22&expanded=true) (Windows): pick a version and download its `.exe`.

## Privacy

Your music never leaves your device, and there's no account. Playlists, favourites and lyrics are stored on the device itself. Sonata only goes online for two things: a song's title and artist when you tap **Search the web** for lyrics (sent to [LRCLIB](https://lrclib.net)), and a quick check on GitHub for a newer version of the Android app.

The Android app asks for two permissions: access to your music, to find your songs, and notifications, to show the playback controls.

## How it's built

The screens are a single web page with no framework and no build step. The Android app bundles that page inside the APK and adds native parts written in Java: [Media3 ExoPlayer](https://developer.android.com/media/media3) for playback and the media notification, and Android's music library for finding songs and covers.

```
index.html                 the screens: layout, styles and logic (shared by web and Android)
vendor/                    the font and the tag reader, bundled for offline use
manifest.json, sw.js       web app install details and offline support
icons/                     app icons
android/                   the Android app: player service, music library, bridge to the screens
.github/workflows/         builds a signed APK whenever the app changes
docs/screenshots/          images used in this README
```

**Updating the app.** Every change to the app (`index.html`, `vendor/`, `icons/` or `android/`) automatically builds a new signed APK and publishes it under Releases. The web version updates as soon as GitHub Pages republishes.

**Building the APK yourself.** The workflow needs two repository secrets: `SONATA_KEYSTORE_B64` (the signing key, base64-encoded) and `SONATA_STORE_PASSWORD`. Keep the same key forever, because Android only accepts updates signed with the key that signed the first install. If a build fails, its log is saved to the `build-logs` branch.

## Credits

- [jsmediatags](https://github.com/aadsm/jsmediatags) reads song titles, artists and covers from the files.
- [LRCLIB](https://lrclib.net) provides lyrics from the web.
- [Media3 ExoPlayer](https://github.com/androidx/media) plays the music on Android.
- [Plus Jakarta Sans](https://fonts.google.com/specimen/Plus+Jakarta+Sans) is the typeface.

## Author

Made by **Kenzo**.

Ideas, questions or bug reports are welcome: email [shrowdkamz@gmail.com](mailto:shrowdkamz@gmail.com) or [open an issue](https://github.com/shrowdkamz-ship-it/Sonata/issues).

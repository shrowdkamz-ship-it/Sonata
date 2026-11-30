<p align="center">
  <img src="icons/icon-192.png" width="96" height="96" alt="Sonata logo">
</p>

<h1 align="center">Sonata</h1>

<p align="center">
  A music player for the songs already on your phone.<br>
  Cover-colour backgrounds, synced lyrics, playlists, and no account or uploads.
</p>

<p align="center">
  <a href="https://shrowdkamz-ship-it.github.io/Sonata/"><b>Open the web app</b></a>
  &nbsp;·&nbsp;
  <a href="https://github.com/shrowdkamz-ship-it/Sonata/releases/latest"><b>Download the Android app</b></a>
</p>

<p align="center">
  <img src="docs/screenshots/home.png" width="200" alt="Home screen with today's mix">
  <img src="docs/screenshots/player.png" width="200" alt="Now playing with the cover-colour background">
  <img src="docs/screenshots/lyrics.png" width="200" alt="Synced lyrics following the song">
  <img src="docs/screenshots/playlist.png" width="200" alt="A playlist page">
</p>

## Features

- **Plays your own music.** Point Sonata at your music folder once. Songs, covers and artist names are read straight from the files, and nothing is uploaded anywhere.
- **Cover-colour backgrounds.** The player picks the main colours from each song's cover and fills the screen with a slow-moving gradient that changes with every song.
- **Synced lyrics.** Swipe up on the player for lyrics that follow the song line by line. Tap any line to jump to that moment. Lyrics can be found on the web, imported from an `.lrc` file, or pasted in, and they stay saved for offline use.
- **Today's mix.** The home screen builds a fresh mix every day. Play it in order, shuffle it, or browse what's in it.
- **Smart search.** Finds the right song even with typos ("midnigt drve" finds "Midnight Drive").
- **Shelves.** All songs, Recent, Favorites, Most replayed (top 100), Albums and Playlists, with a drag scroller for long lists. Shelves can be hidden and reordered.
- **Playlists.** Create, rename, reorder by hand, sort, favourite, shuffle, and give them a custom cover.
- **Queue.** See what's up next and drag songs into any order while you listen.
- **Song menu.** Add to a playlist, play next, add to the queue, share, see track details, jump to the album or artist, or delete the file.
- **Player settings.** Sleep timer, play speed, crossfade, skip silence, lock-screen controls, and light or dark mode.
- **Skips broken files.** If a song can't play, Sonata says so and moves on to the next one.

<p align="center">
  <img src="docs/screenshots/search.png" width="200" alt="Search with shelves">
  <img src="docs/screenshots/search-typo.png" width="200" alt="Search finding a song despite a typo">
  <img src="docs/screenshots/settings.png" width="200" alt="Settings">
  <img src="docs/screenshots/welcome.png" width="200" alt="First launch">
</p>

## Install

**Android app**

1. Open the [latest release](https://github.com/shrowdkamz-ship-it/Sonata/releases/latest) on your phone and download the `.apk` file.
2. Open it to install. If Android asks, allow installs from your browser or file manager.
3. To update, install the newer APK over the old one. Your songs, playlists and lyrics stay.

**Web app**

Open [shrowdkamz-ship-it.github.io/Sonata](https://shrowdkamz-ship-it.github.io/Sonata/) in Chrome, then choose **Add to Home screen** from Chrome's menu.

> Sonata needs **Chrome on Android** (or a desktop Chromium browser) to open your music folder. Other browsers can still play songs you pick one by one.

## Privacy

Your music never leaves your phone. Sonata keeps its library, playlists, favourites and lyrics in your browser's own storage. The only thing ever sent out is a song's title and artist, and only when you tap **Search the web** for lyrics, which asks [LRCLIB](https://lrclib.net).

## How it's built

Sonata is a single-page web app with no framework and no build step, packaged for Android as a [Trusted Web Activity](https://developer.chrome.com/docs/android/trusted-web-activity), so the app always runs the latest version of the website.

```
index.html                 the whole app: layout, styles and logic
manifest.json, sw.js       install details and offline support
icons/                     app icons
android/                   the Android app (Trusted Web Activity)
.github/workflows/         builds a signed APK on every Android change
docs/screenshots/          images used in this README
```

**Updating the app.** Changes to `index.html` reach both the web app and the Android app as soon as GitHub Pages republishes, with no new APK needed. A new APK is only built when something in `android/` changes, or when the **Build Android app** workflow is run by hand from the Actions tab. It's published to Releases automatically.

**Building the APK yourself.** The workflow needs two repository secrets: `SONATA_KEYSTORE_B64` (the signing key, base64-encoded) and `SONATA_STORE_PASSWORD`. Keep the same key forever, because Android only accepts updates signed with the key that signed the first install.

## Credits

- [jsmediatags](https://github.com/aadsm/jsmediatags) reads song titles, artists and covers from the files.
- [LRCLIB](https://lrclib.net) provides lyrics from the web.
- [Android Browser Helper](https://github.com/GoogleChrome/android-browser-helper) powers the Android app.
- [Plus Jakarta Sans](https://fonts.google.com/specimen/Plus+Jakarta+Sans) is the typeface.

## Author

Made by **Kenzo**.

Ideas, questions or bug reports are welcome: email [shrowdkamz@gmail.com](mailto:shrowdkamz@gmail.com) or [open an issue](https://github.com/shrowdkamz-ship-it/Sonata/issues).

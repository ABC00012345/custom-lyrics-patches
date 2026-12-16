# Spotify Custom LRC Lyrics

A [Morphe](https://morphe.software/) patch for Spotify on Android that replaces Spotify's lyrics with your own local `.lrc` (or `.txt`) files — for both online Spotify tracks and Spotify Local Files.

## Features

- **Online Spotify tracks & Local Files** — displays your custom lyrics both in the line under the cover artwork and in the full Now Playing lyrics card (including for `spotify:local:` tracks, where Spotify normally hides the lyrics card).
- **Synced & enhanced LRC** — supports standard line-synced LRC (`[mm:ss.xx] text`), multiple timestamps per line, and enhanced word-level timing (`<mm:ss.xx>word`).
- **Metadata & plain text** — supports `[offset:+/-ms]`, `[la:xx]` / `[language:xx]`, and unsynced plain-text lyrics.
- **Broad encoding support** — handles UTF-8 (with or without BOM), UTF-16 LE/BE, and ISO-8859-1 fallback.
- **Fully offline** — builds Spotify's internal lyrics model directly in memory, so no backend lyrics request is made for matched tracks.

## Compatibility

- **App:** Spotify (`com.spotify.music`)
- **Version:** `9.2.8.2987` (`arm64-v8a`, version code `149442989`)

> Because this patch targets obfuscated Spotify classes, it is specific to version `9.2.8.2987`.

## Installation & Usage

1. Download the `.mpp` patch bundle from Releases (or build it from source below).
2. Patch a clean Spotify `9.2.8.2987` APK using Morphe Manager or Morphe Desktop/CLI.
3. Install the patched APK and open Spotify once. The extension automatically creates the lyrics folder and a quick-reference `README.txt` inside it:

   ```text
   /sdcard/Android/data/com.spotify.music/files/lyrics/
   ```

4. Place your `.lrc` or `.txt` files in that folder using one of the naming schemes below.

### Naming Spotify Tracks

Name the file after the 22-character Spotify track ID (the part after `/track/` in a Spotify share link, e.g. `https://open.spotify.com/track/6rqhFgbbKwnb9MLmUQDhG6`):

```text
6rqhFgbbKwnb9MLmUQDhG6.lrc
```

You can also place the file inside a subfolder named `<trackId>/lyrics.lrc` (or any `.lrc`/`.txt` inside `<trackId>/`).

With `adb`:

```bash
adb push song.lrc /sdcard/Android/data/com.spotify.music/files/lyrics/6rqhFgbbKwnb9MLmUQDhG6.lrc
```

### Naming Local Files (`spotify:local:`)

Spotify Local Files do not have a Spotify track ID. Name the `.lrc` file using the track metadata instead (checked in this order):

```text
Artist - Title.lrc
Title.lrc
Artist - Album - Title.lrc
Album - Title.lrc
```

- Matching is case-insensitive as a fallback.
- Illegal filename characters (`/ \ : * ? " < > |`) are replaced with `_`.

### Custom Mapping (`index.txt`)

You can optionally create an `index.txt` file in the `lyrics/` folder to map any Spotify track ID, `spotify:track:` / `spotify:local:` URI, or `Artist - Title` key to any relative filename (using `=` or `|`):

```text
# Spotify tracks
6rqhFgbbKwnb9MLmUQDhG6 = Queen - Bohemian Rhapsody.lrc

# Local files
Artist - Title = custom-folder/my-song.lrc
spotify:local:Artist:Album:Title:240 = my-song.lrc
```

> **Tip:** Files are reloaded automatically when modified. If Spotify keeps showing previously cached lyrics, switch to another track and back or force-stop Spotify.

## Building from Source

### Requirements

- **JDK 21**
- **Android SDK** (`platforms;android-36`, `build-tools;36.0.0`)

### Build

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
./gradlew buildAndroid
```

The compiled patch bundle is written to:

```text
patches/build/libs/patches-1.0.0.mpp
```

## Supported LRC Format Examples

Standard synced LRC:

```lrc
[offset:+100]
[la:en]
[00:12.50]First line of the song
[00:16.20]Second line of the song
```

Enhanced word-level timing:

```lrc
[00:12.50]<00:12.50>First <00:13.10>line <00:13.80>of <00:14.20>the <00:14.60>song
```

## License

Licensed under the [GNU General Public License v3.0](LICENSE).

This project is an independent patch compatible with Morphe and is not affiliated with or endorsed by Spotify or the Morphe project. See [NOTICE](NOTICE) for details.

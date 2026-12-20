# Air Player

A small, fast video player for Android TV boxes. It is built for slow hardware and very large files, where heavier players stall when you seek.

- **Seeking that keeps up.** Hold ◀ or ▶ and the position races ahead, faster the longer you hold. Only the newest position is sent to the decoder, so seeks never pile up. A seek lands on a nearby key frame when there is one (instant) and decodes to the exact spot when there is not.
- **Hardware decoding** straight onto the screen surface (Media3 ExoPlayer + the box's own decoders), with software audio decoders (AC3, E-AC3, DTS, TrueHD) for files the box cannot decode itself.
- **Capped memory use**, so a high-bitrate file cannot exhaust a 2 GB box.
- **Playback history**: every file you played, newest first, with the date, where you stopped or "watched". Open one to carry on; hold OK or press Menu on a row to remove it, or clear the whole list.
- File browser for internal storage, USB drives and SD cards; resume where you stopped; "Continue watching"; plays the next file in the folder; picks up `.srt` / `.ass` / `.vtt` subtitles next to the video.
- Opens from other apps too ("Open with" for video files and http links).

## Remote keys

| Key | Action |
| --- | --- |
| ◀ / ▶ | Back / forward 10 s. Hold to scrub, speed grows while held |
| OK | Play / pause |
| ▲ or Menu | Audio track, subtitles, speed, picture size, seek mode, file info |
| ▼ | Show / hide the time bar |
| 0–9 | Jump to 0 %–90 % |
| Ch+ / Ch− | Forward / back 10 minutes |
| Rewind / Fast-forward | 30 s steps, hold to scrub |

## Install

Download the APK from [Releases](../../releases) and install it on the box (for example `adb install AirPlayer.apk`, or send it with a file-transfer app and open it).

Needs Android 6 or newer. The APK holds 32-bit and 64-bit ARM code.

## Build

JDK 17+ and the Android SDK (platform 35):

```bash
./gradlew :app:assembleRelease
```

Without a `keystore.properties` file the build is signed with the debug key.

## Status

Tested on an Android TV 14 emulator; not yet on a real TV box. See [CHANGELOG.md](CHANGELOG.md).

## License

MIT for this source. The APK also bundles [Jellyfin's Media3 FFmpeg decoder](https://github.com/jellyfin/jellyfin-androidx-media) (GPL-3.0) and AndroidX Media3 (Apache-2.0).

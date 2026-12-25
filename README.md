# Lumen

A small, fast photo gallery and editor for Android, laid out like the iOS Photos app.
It was made for a Pixel 8 on GrapheneOS and needs Android 14 or later.

It has no internet permission, no Google services, no trackers and no third-party libraries.

<p>
<img src="docs/library.png" width="24%" alt="Library grid">
<img src="docs/collections.png" width="24%" alt="Collections">
<img src="docs/viewer.png" width="24%" alt="Photo viewer">
<img src="docs/editor.png" width="24%" alt="Editor">
</p>

## What it does

- **Library:** a pinch-to-zoom grid, Years / Months / All, and swipe to select.
- **Collections:** On This Day, albums, favourites, media types, hidden photos, duplicates and Recently Deleted.
- **Search:** by date, folder, album, file name and type, for example `december 2025`.
- **Viewer:** zoom into full detail, film strip, video playback, and an info sheet with camera data.
- **Editor:** Auto, light and colour controls, filters, crop, straighten, perspective, flip, rotate and markup.
- **Video:** trim without re-encoding.

Edits can be undone later. Lumen keeps the original, and "Revert to Original" restores the exact file.
Ultra HDR data, camera data and location survive an edit.

## What it does not do

- No AI tools (Clean Up, Extend, Reframe) and no people or pet recognition.
- No Live Photos, slideshows, star ratings or keywords.
- No colour edits for video.
- HEIC and RAW edits are saved as a new JPEG.

## Good to know

- **Hidden** hides photos inside Lumen only. Other apps can still see them.
- Albums, the hidden list and the stored originals live inside the app. Uninstalling Lumen removes them. Your photos, including edited ones, stay.

## Measurements

Taken on a virtual phone with a Pixel 8 sized screen, Android 17 and about 3,000 photos. A real phone will differ.

| What | Result |
|---|---|
| App file | under 0.3 MB |
| Cold start | 129–156 ms |
| Memory while browsing | about 42 MB, not counting graphics memory |
| Late frames in fast scrolling | 1 of 382 |
| Saving a 50 MP edit | 1.6 s |

## Build

You need JDK 21 and the Android SDK (platform 37.2).

```bash
./gradlew assembleRelease
```

The app is written to `app/build/outputs/apk/release/app-release.apk`.

Without a signing key the build uses your local Android debug key. To use your own, set
`LUMEN_KEYSTORE`, `LUMEN_KEYSTORE_PASSWORD` and `LUMEN_KEY_ALIAS`.
Android only installs an update that is signed with the same key as the installed app.

## How it stays light

- The library index is kept in plain number arrays, not one object per photo.
- One custom view draws the whole grid.
- Thumbnails live in a fixed 40 MB cache, with tiny previews in a memory-mapped file.
- The editor runs one GPU shader for both the preview and the full-size save.

Lumen is an independent project. It is not made by or connected to Apple or Google.

## Licence

MIT. See [LICENSE](LICENSE).

DiskUsage
=========

DiskUsage is an Android app that shows which files and folders take up the most space. It
draws a diagram in which each folder is sized in proportion to its content, with several
levels of subfolders visible at once; tap to zoom into a folder. Its purpose is finding and
cleaning up space hogs — it is not a general-purpose file manager.

This is a fork of [WhiredPlanck/diskusage](https://github.com/WhiredPlanck/diskusage), itself a
continuation of the original [DiskUsage by Ivan Volosyuk](https://github.com/IvanVolosyuk/diskusage).

<img src="extra/screenshot_data_scan.png" alt="Root scan of /data drilled down to DCIM/Camera" width="300">

## Changes in this fork

- **Scanning shows real content instead of a large "System data" block.**
  The internal storage root is derived correctly (it broke when the package name changed), and
  root scans work again: the native scanner is a proper executable, runs in the global mount
  namespace so `/data/data` and similar are included, and counts bind-mounted or hard-linked
  data only once.
- **Root mount picker:** single-file mounts are hidden (Magisk modules add hundreds), the rest is
  shown as a collapsible tree with a filter field, and entries can be starred as favourites.

  <img src="extra/screenshot_mount_picker.png" alt="Mount picker with favourites and root mount tree" width="300">
- **"Show" opens files anywhere:** files on the SD card no longer crash the app, and with root,
  files only root can read (e.g. inside `Android/data`) open as well — directly where possible,
  otherwise via a temporary copy.
- The primary volume is labelled "Internal storage"; the scan progress shows the percentage above
  the bar.

## Notes

- Since Android 11 no app can read other apps' `Android/data` / `Android/obb` folders, even with
  "All files access". Without root, that space is shown as "Apps" (internal storage) or
  "System data" (SD card). With root, scan the raw volume instead: `/data/media` (internal) or
  `/mnt/media_rw/<card id>` (SD card) in the "Root required" list.
- Root features use `su` (tested with Magisk).

## Building

Requires JDK 17+ and the Android SDK (compileSdk 34; minSdk 21).

```bash
./gradlew assembleDebug    # app/build/outputs/apk/debug/diskusage-v<version>-debug.apk
./gradlew installDebug     # build and install on a connected device
```

The debug build uses the package id `com.google.android.diskusage.debug`, so it can be installed
next to a release build.

The native scanner (`app/src/main/jni/scan.c`) is shipped prebuilt in `app/src/main/jniLibs/`.
After changing `scan.c`, rebuild it with the Android NDK:

```bash
scripts/build_libscan.sh   # macOS host; uses $ANDROID_NDK_HOME, default ~/Library/Android/sdk/ndk/25.2.9519653
```

## License

GNU General Public License, version 2 or later — see [COPYING.txt](COPYING.txt).

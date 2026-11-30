# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

DiskUsage is an Android app that scans storage and shows directories/files sized proportionally in a zoomable diagram, to help find space hogs. This is the actively-maintained fork (`github.com/WhiredPlanck/diskusage`); the codebase is mid-modernization — new code is Kotlin, legacy code is Java (Kotlin/Java interop throughout).

Single Gradle module `:app`. Package `com.google.android.diskusage`. minSdk 21, targetSdk 30, compileSdk 34.

## Build & Run

```bash
./gradlew assembleDebug        # build debug APK
./gradlew assembleRelease      # build release APK (unsigned, no minify)
./gradlew installDebug         # build + install on connected device/emulator
./gradlew lint                 # Android lint (config in app/lint.xml)
./gradlew test                 # JUnit unit tests (junit only; no test sources currently exist)
./gradlew clean
```

APKs are named `diskusage-v<versionName>-<variant>.apk` (e.g. `app/build/outputs/apk/debug/diskusage-v5.0-alpha1-debug.apk`). The debug build has `applicationIdSuffix ".debug"` (package `com.google.android.diskusage.debug`) so it installs next to a store/F-Droid copy, which is signed with a different key.

**Native scanner is a prebuilt, not a Gradle build step.** `app/src/main/jni/scan.c` is compiled by `scripts/build_libscan.sh` (NDK clang, `-pie`, all 4 ABIs) into `app/src/main/jniLibs/<abi>/libscan.so`, which Gradle packages verbatim. **Re-run the script whenever `scan.c` changes.** `externalNativeBuild`/`Android.mk` is intentionally not used: `BUILD_SHARED_LIBRARY` yields a `.so` with entry point 0x0 and no `INTERP` (exits with SIGILL when executed), and `BUILD_EXECUTABLE` output can't be named `*.so`, so Gradle won't package it. Check a binary with `llvm-readelf -hl` (needs a non-zero entry point plus `Requesting program interpreter: /system/bin/linker64`). `packagingOptions.jniLibs.useLegacyPackaging = true` extracts it to the native lib dir, from which Android 10+ allows exec. Gradle strips the `.so` when packaging, so its md5 in the APK differs from `jniLibs/`; that's expected.

Requires **JDK 17+** (AGP 8.3.2).

**Release signing:** `assembleRelease` is signed only if the Gradle properties `DISKUSAGE_STORE_FILE`, `DISKUSAGE_STORE_PASSWORD`, `DISKUSAGE_KEY_ALIAS`, `DISKUSAGE_KEY_PASSWORD` exist (keep them outside the repo, e.g. `~/.gradle/gradle.properties`); otherwise the release APK is unsigned. Verify with `build-tools/<ver>/apksigner verify --print-certs <apk>`. Release builds run `lintVitalRelease`; `ExpiredTargetSdkVersion` (Play's targetSdk ≥ 33 rule) is downgraded to a warning in `app/lint.xml` because releases go to GitHub, not Play. Release APKs use package `com.google.android.diskusage` like upstream/F-Droid builds, so an existing install with another key must be uninstalled first.

**Publishing a release:** push an annotated tag `v*` (`git tag -a --cleanup=verbatim v<x> -F notes.md && git push origin v<x>`; without `--cleanup=verbatim` git drops `## heading` lines as comments). `.github/workflows/release.yml` builds and signs on GitHub (secrets `DISKUSAGE_KEYSTORE_BASE64`, `DISKUSAGE_STORE_PASSWORD`, `DISKUSAGE_KEY_ALIAS`, `DISKUSAGE_KEY_PASSWORD`), fails unless the APK's certificate matches `EXPECTED_CERT_SHA256`, attests build provenance for the APK (`actions/attest-build-provenance`; verify a download with `gh attestation verify <apk> -R ZeRo-244/diskusage`), and publishes the release with the APK + `.sha256`; the tag message becomes the release notes. Force-pushing an existing tag rebuilds and replaces its release. Change `EXPECTED_CERT_SHA256` only if the signing key is deliberately replaced.

## Architecture

Two-activity flow, plus a data-source abstraction and dual rendering backends.

**Activities** (`ui/`):
- `SelectActivity` — launcher screen; lists mount points / storage targets and hands off to the viewer via intent extras (`DiskUsage.KEY_KEY`, `STATE_KEY`).
- `DiskUsage extends LoadableActivity` — main viewer. Owns the scan lifecycle and a `FileSystemState`. `LoadableActivity` caches parsed scan state statically across activity restarts (`resetStoredStates()` clears it).
- `DiskUsageViewModel` — holds view state for `DiskUsage`.
- Auxiliary: `DeleteActivity`, `ShowHideMountPointsActivity`, `PermissionRequestActivity` (storage permission flow — the app uses `MANAGE_EXTERNAL_STORAGE` / legacy external storage).

**Scanning** (`core/`) — produces a tree of `FileSystemEntry`:
- `Scanner.java` — pure-Java walk using `android.system.Os.lstat`, running as the app (no root).
- `NativeScanner.java` — parses the stdout of the `libscan.so` executable (`NativeScannerStream.kt`). Format: a leading NUL byte, then records `D|F name\0 blocks\0 bytes\0` and `Z` to close a directory. For root mount points it runs `su --mount-master -c libscan <root>`. `--mount-master` matters: in the app's own mount namespace `/data/data`, `/data/user_de` etc. are separate tmpfs mounts, so the scanner's same-`st_dev` check skipped them.
- `scan.c` deduplicates by (dev, inode): every directory, plus files with `st_nlink > 1`. Without this, bind mounts on the same filesystem were counted twice (e.g. `/data/user/0` is a bind mount of `/data/data`, which added 21 GiB).
- **A native scan failure silently falls back to the Java scanner** (`DiskUsage.scan()` catches `RuntimeException`). Symptom: a root scan that shows almost everything as "System data". Check logcat for `NativeScanner failed`. Both root-scan bugs fixed here were hidden this way (the non-runnable `.so`, and a commented-out leading-NUL skip).
- "System data" = `statfs` used minus what the scan found. A large block means the scan couldn't read something, not that something is hidden.

**Storage access limits (Android 11+), which explain most "System data" blocks:** even with All-files access (`MANAGE_EXTERNAL_STORAGE`, grant via `adb shell appops set <pkg> MANAGE_EXTERNAL_STORAGE allow`), no app can read `Android/data` or `Android/obb` on any volume. On internal storage this space is attributed via `StorageStatsManager` (the "Apps" block, which holds aggregate numbers only, so it can't be drilled into). On a removable SD card (`hasApps()` is false) it ends up in "System data". The root-scannable raw paths are `/mnt/media_rw/<uuid>` (SD) and `/data/media/<user>` (internal).

**Mount points** (`filesystem/mnt/`): `MountPoint` derives storage roots by stripping `/Android/data/<packageName>/files` from `getExternalFilesDirs()`. The package name must come from `context.getPackageName()`: a hard-coded name broke the `.debug` build, leaving the "storage card" root pointing at the app's private dir. `RootMountPoint` reads `/proc/mounts`, drops duplicate lines and **bind-mounted single files** (Magisk modules create ~1500 of these under `/system`). `SelectActivity` shows them as a collapsible tree (nested under the nearest listed ancestor, `/` excluded) with a filter field and favourites (`favourites` SharedPreferences; a starred entry moves out of the tree).

**Opening files ("Show", `DiskUsage.view()`):** viewers read through this app's `FileProvider`, i.e. with this app's uid, SELinux domain (`untrusted_app_30`) and mount namespace, not as root. `provider_paths.xml` therefore needs `<root-path>` (without it `getUriForFile` throws for anything outside `/storage/emulated/0`; that crash looked like a "rescan"). For files the app can't read:
1. Map raw paths to app-readable ones: `/mnt/media_rw/<uuid>/…` → `/storage/<uuid>/…`, `/data/media/<u>/…` → `/storage/emulated/<u>/…`.
2. `Android/data` (SD and internal): vold's sdcardfs views `/mnt/pass_through/<user>/{<uuid>,emulated}` have group `everybody` (all apps are members) and SELinux type `sdcardfs` (readable by app domains); only the 0700 parent dir blocks apps. Root bind-mounts the view into `files/sdview/<volume>` **inside the app's own mount namespace** (`nsenter -t <pid> -m`), then the original file is opened with no copy. toybox `mount -o remount,bind,ro` fails with EBUSY (and toybox `-o bind,ro` silently stays rw), so the read-only step uses `/data/adb/magisk/busybox mount -o remount,bind,ro`. Use the `/data/data/<pkg>` form of the path: the remount finds the mount under that name.
3. Anything else (e.g. `/data/data/<other app>`): stream via `su cat` into `cache/root_view/` (app-owned, so no chown/SELinux fixups) and open the copy; files over 100 MB ask first.

Also: the upstream ViewModel refactor (2bd0df1) enabled Rescan where it meant Show in `DiskUsageMenu.updateMenu()`; fixed. ("Show" is labelled "Open" now; the string id is still `button_show`.)

**Press-and-hold menu** (Open / Share / Copy path / Delete):
- Detection is in `FileSystemState.onTouchEvent`: ACTION_DOWN schedules a timer on the main-thread `handler` (`ViewConfiguration.getLongPressTimeout()`); movement past the drag threshold, a second finger, or ACTION_UP cancels it. Touch events may run on the GPU render thread, hence the volatile `longPressFired`, which makes the following ACTION_UP skip the tap/zoom. `DiskUsage.showEntryMenu()` builds the menu.
- Entry kinds: scanned files **and directories** are `FileSystemFile` (`isDeletable()` true); the scan root is a non-deletable `FileSystemRoot`; "Apps" and a package's apk/data/cache children are plain synthetic `FileSystemEntry` nodes without a real path (Open only); `FileSystemEntrySmall` ("N small files") stands for its parent.
- `requestDelete()`: if the app can delete (non-root mount, parent writable, not under `Android/data|obb`) it uses the existing `askForDeletion()` → `BackgroundDelete`; otherwise, with root, `su --mount-master rm -rf` after a confirmation showing the full path. `rootDeleteRefusal()` blocks system partitions, storage/user/app-data roots (`/data/media/<u>`, `/mnt/media_rw/<uuid>`, `/data/data`, …) and anything containing a mount point (read from `/proc/self/mounts` in the global namespace right before deleting). Keep these lists conservative.
- Open and Share share the root-only routes via `withFileUri()` + the `FileUriAction` callback.
- While a search is active, directories get no Delete: the filtered tree shows only part of a folder's content.

**Search pitfalls** (both fixed): `filter()` returns null when nothing matches, so `SearchManager` must cast with `as FileSystemSuperRoot?` (a non-null cast crashed on every no-match search). And returning from another activity (share sheet, viewer) reloads the scan state: `DiskUsageMenu.wrapAndSetContentView()` must re-apply a restored search, otherwise the search box shows a query while the diagram is unfiltered and taps/long-presses hit entries the user thinks are filtered out.

**Filesystem model** (`filesystem/entity/`): `FileSystemEntry` is the base node. Subclasses model node kinds: `FileSystemFile`, `FileSystemPackage` (installed app; only aggregate apk/data/cache sizes), `FileSystemFreeSpace`, `FileSystemSystemSpace`, `FileSystemSpecial`, `FileSystemRoot`/`FileSystemSuperRoot` (tree roots). `FileSystemEntrySmall` is a compact leaf grouping many small files ("Show" on it opens the parent dir).

**Rendering** — `FileSystemState` drives one of two interchangeable views implementing the `FileSystemView` interface:
- `ui/FileSystemViewCPU` — `Canvas`-based `View`.
- `opengl/FileSystemViewGPU` — OpenGL `SurfaceView` with a background `RenderingThread` (`opengl/`: `RendererManager`, `DrawingCache`).
`ui/Cursor` tracks the selected/zoomed node.

**Data-source abstraction** (`datasource/`): `DataSource` is an abstract facade over `PackageManager`, `StatFs`, and file access, so scanning logic doesn't touch Android APIs directly. `DefaultDataSource` (in `datasource/fast/`) is the production impl. Swap implementations via `DataSource.override(...)` — this is the seam for testing/instrumentation. Interfaces (`PortableFile`, `LegacyFile`, `StatFsSource`, `PkgInfo`, `AppInfo`, `AppStats`) each have a `*Impl` in `datasource/fast/`.

**Utils** (`utils/`, mostly Kotlin): `IOHelper`, `PathHelper`, `AppHelper`, `DeviceHelper`, `AppIconCache` (uses `appiconloader`), `Menu`.

## Conventions

- Logging: use Timber (`com.jakewharton.timber:timber`), initialized in `DiskUsageApplication`. New code should call `Timber` rather than `android.util.Log`.
- View access: `viewBinding` is enabled (e.g. `ActivityCommonBinding`) — prefer generated bindings over `findViewById`.
- Toasts/resources: Splitties (`splitties-toast`, `splitties-resources`).
- Coroutines are available (`kotlinx-coroutines-android`) for async work in Kotlin code.
- `datasource/AppStatsCallback` and `aidl/.../IPackageStatsObserver.aidl` support querying installed-app disk usage via `PackageManager`.

## Notes

- `app/src/main/scripts/mimetypes.py` is a dev-time helper to regenerate the MIME-type resource; not part of the build.
- Sources live under `app/src/main/java/` (both `.java` and `.kt`), configured via an explicit `srcDir`.

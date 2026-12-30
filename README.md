# Strata

A desktop-class browser for Android tablets, with Spaces, a sidebar of pins, saved tabs and folders,
Split View, Peek, a command palette and built-in ad blocking powered by Brave's
[adblock-rust](https://github.com/brave/adblock-rust). It is written in Kotlin (Jetpack Compose) with a Rust
content-blocking core, and runs on Android System WebView.

The feature set and design follow [Crest](https://github.com/crest-browser/Crest) (MPL-2.0), which is
Mac/iOS only. Strata is an independent Android implementation with its own name and icon; see
[`docs/crest-parity-spec.md`](docs/crest-parity-spec.md) and [`docs/PARITY.md`](docs/PARITY.md).

<p>
  <img src="docs/screenshots/wide-sidebar.png" width="49%" alt="Strata on a tablet: the sidebar with pins, a folder, open tabs and a Split View group">
  <img src="docs/screenshots/wide-palette.png" width="49%" alt="The command palette">
</p>
<p>
  <img src="docs/screenshots/wide-studio.png" width="49%" alt="Space Studio with the thirteen color sets">
  <img src="docs/screenshots/compact-tabs.png" width="23%" alt="Compact layout: the tab viewer">
  <img src="docs/screenshots/compact-page.png" width="23%" alt="Compact layout: page with the bottom address bar">
</p>

## Sync with Zen Browser

Settings → Sync → **Sign In** with the Mozilla account you use in Zen (or scan Zen's *Connect another
device* QR code with your camera). Strata then shows Zen's open tabs under *Other Devices*, appears in
Zen's synced tabs, receives tabs sent from Zen, shares history with one chosen Space, and can import
Zen's spaces (pinned tabs, essentials, folders, splits) and bookmarks. Protocol notes:
[`docs/zen-sync-protocol.md`](docs/zen-sync-protocol.md).

## Install with Obtainium

1. In Obtainium, tap **Add App** and paste this repository's URL.
2. Obtainium picks up every GitHub Release built by CI (`strata-<version>.apk`).

Requires Android 8.0+ (designed and tested for Android 13+) and an up-to-date Android System WebView
(Space isolation uses WebView profiles, available in recent WebView versions).

## Build

```bash
./scripts/fetch-filters.sh                 # bundled filter lists + uBlock scriptlet resources
./gradlew :app:assembleDebug               # builds the Rust library via cargo-ndk, then the APK
```

Requirements: JDK 21, Android SDK 36, NDK 28.2, Rust with the Android targets and `cargo-ndk`, Node 22.
Use `-PrustAbis=arm64-v8a` to build a single ABI while developing.

## Release signing

CI release APKs require the private key from these repository secrets; CI never falls back to the public
development key in `app/debug-shared.keystore`. A non-release run without the secrets skips the APK after
its tests. The release gate also checks the signing certificate against the installed-release pin.

| Secret | Value |
| --- | --- |
| `STRATA_KEYSTORE_BASE64` | base64 of the `.jks` keystore |
| `STRATA_KEYSTORE_PASSWORD` | keystore password |
| `STRATA_KEY_ALIAS` | key alias |
| `STRATA_KEY_PASSWORD` | key password |

Local builds can use `keystore.properties` or the same `STRATA_*` environment variables. To require a
private key for a local release build too, run `./gradlew -PrequireReleaseSigning=true :app:assembleRelease`.

## Layout

```text
app/                 Android app (Kotlin, Compose)
  engine/            WebView pool, per-Space profiles, page scripts, downloads, trackpad input
  adblock/           adblock-rust bindings, filter lists, updater
  data/              session store (Spaces, tabs, folders, splits), history/archive DB, settings
  ui/                sidebar, compact layout, command palette, Peek, Split View, Studio, settings
  assets/js/         content script (cosmetic filtering, media, link status), Block Element, Readability
rust/adblock-jni/    JNI bridge to adblock-rust
sync/                Firefox Sync / Mozilla account client (syncs with Zen Browser)
scripts/             filter list fetcher, uBlock resource builder
docs/                Crest parity spec, Zen sync protocol notes
```

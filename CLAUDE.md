# Strata — notes for agents

Strata is a desktop-class Android tablet browser (Kotlin + Jetpack Compose on Android System WebView) that
mirrors the design and features of Crest (Mac/iOS, MPL-2.0). `docs/crest-parity-spec.md` is the reference
for how things should look and behave; `docs/PARITY.md` tracks what is done. Never use Crest's name, icon
or brand assets.

## Build and test

```bash
./scripts/fetch-filters.sh                                   # filter lists + uBO resources into app/src/main/assets/filters (needed once)
./gradlew :app:assembleDebug -PrustAbis=arm64-v8a            # one ABI is much faster locally
./gradlew :sync:test                                          # Firefox Sync client (pure JVM, 59 tests)
./gradlew :app:testDebugUnitTest                              # Robolectric logic + UI tests
./gradlew :app:recordRoborazziDebug                           # renders the real UI to app/screenshots/*.png
(cd rust/adblock-jni && cargo test --release --lib)           # adblock-rust bridge
(cd rust/adblock-jni && cargo build --release --lib)          # host library: NativeBlockingTest is skipped without it
```

Needs JDK 21, Android SDK 36, NDK 28.2 (`ANDROID_NDK_HOME`), Rust with Android targets + `cargo-ndk`, Node 22.
`-PskipRust` skips the cargo build when `app/src/main/jniLibs` is already populated.

There is no emulator in the cloud container: verify UI changes with the Roborazzi screenshots
(`app/src/test/.../ScreenshotTest.kt`) and read the PNGs. Add a screenshot or a Compose UI test for new UI.

CI (`.github/workflows/build.yml`) runs the tests, builds a signed release APK and publishes a GitHub
Release on pushes to `main` and `claude/zealous-pasteur-a2pnzh` (Obtainium installs from Releases).
Version = `0.1.<run number>`.

## Architecture

- `StrataApp` owns the singletons: `Settings`, `HistoryDb`, `BrowserStore`, `ContentBlocker`, `Favicons`,
  `Downloads`, `TabEngine`, `SyncController`.
- `data/BrowserStore` — the source of truth for Spaces, tabs, folders, Split View groups and windows
  (`SessionState`, immutable, a `StateFlow`), persisted as JSON with debounced atomic writes. Private
  Space tabs are never written. `HistoryDb` (SQLite) holds history, the Archive, per-site settings and
  download records, partitioned by a Space's `storageId` (Sub-Spaces share it).
- `engine/TabEngine` — one `BrowserWebView` per loaded tab, shared by all windows through
  `MutableContextWrapper`; attached into Compose `AndroidView` `FrameLayout`s by `PageSlot`. LRU unloading
  (`maxLive`), `saveState`/`restoreState`, crash recovery (`onRenderProcessGone`), permission prompts
  (`TabSession.prompt`), downloads, Peek pages. Each Space maps to a WebView `Profile` (`engine/Profiles`).
- Blocking: `shouldInterceptRequest` → `ContentBlocker.match` → JNI → `rust/adblock-jni` (adblock-rust).
  Cosmetic filtering runs in `assets/js/content.js` (document-start script, talks to `JsBridge` under a
  random name). uBO scriptlets are document-start scripts restricted to each origin (see
  `prepareScriptlets`), so page CSP can't block them. Chromium gives document-start scripts to a frame
  when it is created, so they must be registered *before* a navigation starts (load, restoreState,
  shouldOverrideUrlLoading) and are kept per origin plus www./m. siblings; the first page of a new
  WebView waits up to 4 s for the blocker. Lists: `adblock/FilterLists`, updated by `FilterUpdateWorker`.
  To see what the engine does for a page: `(cd rust/adblock-jni && cargo run --release --example inspect --
  ../../app/src/main/assets/filters https://m.youtube.com/)`.
- UI: `BrowserActivity` (the main window) and `WindowActivity`…`WindowActivity6` (extra windows, one slot
  each: separate tasks with their own affinity, launched with NEW_TASK + MULTIPLE_TASK — document launches
  get folded into the current task on some systems, and HyperOS drops a task from Recents whenever another
  with the same affinity comes to the front; `windowSlot` picks a free slot) host `BrowserScreen`.
  Closed windows keep their `WindowState` (`closedAt`) and are reopened from All Windows (`WindowsDialog`).
  The main window is never forgotten and only ever runs in `BrowserActivity`: `switchToWindow` starts it with
  `toMainWindow`, never `windowIntent`.
  Custom Tabs (links apps open in an in-app view): `CustomTabsServiceImpl` advertises support; a VIEW
  intent with the Custom Tabs session extra is redirected to `CustomTabActivity` in the caller's task (with
  NEW_TASK, in a task of its own: `customTabInOwnTask`), a
  `BrowserActivity` in Custom Tab mode (`WindowController.customTab`, `CustomTabLayout`, bottom/side sheets
  via window size). Its pages are `Tab.hidden` (never listed; `tabsIn` skips them) until "Open in Strata". Each window has
  a `WindowController` (UI state + every browser action). Wide (≥600dp) = `Sidebar` + page card;
  compact = `CompactLayout` (bottom toolbar + tab viewer). Overlays: `CommandPalette`, `PeekOverlay`,
  `SiteControls`, `StudioOverlay`, `ReaderOverlay`, `SyncDialog`, utility panel (Archive/History/
  Downloads/Devices). Tokens in `ui/theme` (`Metrics`, `Palettes`, `SpaceThemes`).
- Input: `engine/BrowserWebView` handles trackpad swipe navigation and right click; `input/Shortcuts` maps
  keyboard shortcuts; `ui/components/browserClickable` is the shared tap/long-press/right-click/drag gesture.
- Sync: `sync/` is a pure-JVM Firefox Sync + Mozilla account client (`docs/zen-sync-protocol.md`);
  `app/.../sync/SyncController` wires it to the store. It never writes `meta/global` or `crypto/keys`.
  History deleted on the tablet is deliberately not deleted in Zen (the owner's decision); the other way round it is.

## Conventions

- Mutate state only through `BrowserStore`/`Settings` methods; UI reads `store.state` via `collectAsState`.
- `TabSession` fields are Compose state: write them on the main thread (post from WebView/JS threads).
- Gate every `WebViewCompat`/`WebSettingsCompat` call with `WebViewFeature.isFeatureSupported`.
- Anything callable from page JavaScript must be harmless; side effects need a nonce (see `JsBridge`).
  Pages can read the bridge's name, so it is per WebView (`bridge.name`), never one shared value.
- Keep the main thread free of disk/network work (favicons, history queries, list builds are async).
- HistoryDb writes go through its `write { }` helper, never `writer.execute`: a write that fails (storage full)
  is logged and counted instead of closing the app. `BrowserStore` saves 400 ms after the last change and at
  most 2 s after the first; a failed save keeps the last good file and is tried again. A page's title goes to
  the store at once for its first three changes, then at most every 5 s: show `TabSession.title` for a loaded
  tab.
- Tab history: `TabEngine` writes each tab's back/forward state on its own thread, about 3 s after a page
  commits, when a tab is unloaded and when the app leaves. Only private tabs' states stay in memory. Drop one
  with `forgetState`, never by deleting the file.
- Delete a folder through `StrataApp.deleteFolder`, not the store, so its pages close too. Deleted Spaces'
  WebView profiles are recorded by name and removed at the next start (`Profiles.deleteAtNextStart`): never
  purge every unowned `space-*` profile. Clearing a site's data covers its whole registrable domain, and the
  notice must say so.
- Page settings an open tab can follow belong in `TabEngine.applyPageSettings`. Bridge answers that depend on
  saved site settings are given only for the tab's own site, or the one it is opening (`JsBridge.ownPage`): a page
  its service worker answers never reaches `shouldInterceptRequest`.
- The window activities take every configuration change themselves (`configChanges`): a rebuilt window reloads
  its page and loses typed text. Keep the 8 entries the same, and `SettingsActivity` close to them.
- Page WebViews live in a `PageContainer` (`ui/page`): while the page area keeps resizing (sidebar or
  Split View drag, sidebar slide, keyboard animation, window resize) it holds the WebView's size,
  clipped and pinned to the edge that isn't moving, and applies the new size once changes stop for
  140 ms. Resizing WebView every frame stalled heavy pages so a drag showed only its start and end.
- `AndroidView(update = …)` re-runs whenever snapshot state read inside it changes. `PageSlot` reads only
  `hostWindowId` and `error` on purpose; `TabEngine.attach` runs under `Snapshot.withoutReadObservation`.
  It runs again when a notice comes or goes, while the session has the mode and identity of the site that was asked
  for, not of the page underneath: anything in `attachInternal` that can reload is only for a page that moved.
  A crashed page is never recreated automatically more than once a minute (`onRenderProcessGone`).
- A layer over the page that scrolls or takes pointer input keeps trackpad swipes and mouse buttons from the page
  view under it: `ErrorOverlay` scrolls only when it doesn't fit.
- Tabs with typed text unload last (`TabEngine.hiddenTabs`), and not at all when Strata itself finds memory low
  (`sparable`); only Android's own critical signal, or too many loaded tabs, can still take one.
- Tests: the blocker always counts as ready on the JVM; hold the first page with `TabEngine.blockerReady`.
  Robolectric fakes `Activity.currentFocus` (read `window.currentFocus`), and its key map is US only (subclass
  `KeyEvent` for other layouts). A dialog with a Material text field never goes idle in a window about 400dp wide
  there (Material's own, not Strata's): test those dialogs in a wide window.
- A page the palette opens or switches to takes the keyboard (`WindowController.focusPage`; one not on
  screen yet gets it from `pageAttached`, which `PageSlot`'s update calls without reading state), and so
  does the page under a Peek that had the keyboard when it closes (or the tab it becomes).
  Robolectric's WebView never takes focus (`requestFocus` goes to a stub engine) and keeps a zero size:
  tests stand in for focus with `WindowController.requestPageFocus` and `pageHasKeyboard`.
- Every WebView needs `onRenderProcessGone` returning true (Reader and sign-in WebViews included),
  otherwise a renderer OOM kill takes the whole app down.
- Media bars: `TabEngine.nowPlaying` (newest first) shown as one swipeable bar (`NowPlaying`, a pager with
  dots) in the sidebar and the compact tab sheet; a tab that starts playing comes to the front.
- Locks: `StrataApp.lockRequired` (a Space's `lockWithBiometrics`, shared by its Sub-Space group; private
  browsing by `AppSettings.lockPrivate`) and `isLocked` (not unlocked since the app last went to the
  background: `unlockedSpaces` holds storage ids). Entering private browsing with no private tabs unlocks it.
- Text naming a page outside its own Space asks `WindowController.hidesPagesOf(space)` (media bars, All
  Windows); the media notification hides Spaces with a lock even while they are unlocked. Sync never lists a
  locked Space's open tabs.
- Settings > Appearance is also the app's night mode (`StrataApp.applyThemeMode`, Android 12+): pages take
  `prefers-color-scheme` and Dark pages from it.
- The sync account is read in the background at start: `sync.account` is null until then, and code that needs it
  joins `savedAccount`. A pass saves the account last, after the downloaded history is written, so an
  interrupted pass is downloaded again.
- Crash reports (`util/CrashReports`): uncaught exceptions are written to `filesDir/crashes`, and Android's
  `ApplicationExitInfo` adds native crashes, ANRs and low-memory kills; Settings > About lists them with
  Copy. Local only, never sent. Ask for one when a crash can't be reproduced. Release builds shorten names:
  each release carries `mapping-<version>.txt.gz` for R8's `retrace`.
- `MediaService` shows `TabEngine.mediaOwner` (the newest tab playing with sound: `MediaState.playing` means
  audible, a muted autoplay loop doesn't count) via `MediaService.sync`, keeps the foreground through the 30 s
  grace after a pause, and must call `startForeground` before it can stop.
- Background playback: Chromium pauses video in hidden pages, so while media plays `BrowserWebView`
  keeps telling WebView its window is visible (`syncMediaVisibility`) and `TabEngine.detach` parks a
  playing tab in the window's `mediaHolder` instead of removing it. Don't call `onPause()` on those.
- Never rely on `resolveActivity` for external links (Android 11+ package visibility); try and catch.
- Window extras (`EXTRA_WINDOW`, `EXTRA_PRIVATE`, …) go only to the non-exported `WindowActivity` slots: the
  exported `BrowserActivity` drops them, and `ShortcutActivity` reopens a named window only with
  `BrowserActivity.TOKEN`. `windowIntent` also puts the id in the data (`strata-window:<id>`), because Android
  keeps tasks over a restart without their extras: read a window's id with `namedWindow(intent)`, a task's with
  `windowInTask(baseIntent)`.
- Motion: overlays use `OverlayTransition` (backdrop fades; sheets slide up in compact, spring from their
  anchor in wide; `rememberLast` keeps content while leaving). The compact tab swipe (`TabSwipe`) slides
  page + address with the neighbour's snapshot (`TabEngine.snapshot`, captured on detach in compact
  windows). Composables hear of a selection a frame or more after `select`: a committed swipe stays slid
  out until the page and the address report the new tab (`pageShows`/`addressShows`), then resets in
  one frame; the compact address reads the collected state, not `store.current`. Sidebar docking and rows animate (`AnimatedVisibility`, `animateItem`). The compact tab
  viewer is a `TabSheet` over the page that follows the finger (up from the toolbar, down from the
  sheet or by pulling its list past the top). Compact overlays close by dragging down (`SheetDrag`)
  and by a tap or swipe around them (`dismissBackdrop`, a sibling under the sheet, so the page never
  gets the touch). Gesture handlers inside a moving sheet still see 1:1 deltas.
- Window chrome spacing comes from `windowChromeInsets` (system bars + cutout, incl. desktop captions);
  floating windows (`WindowController.floatingWindow`, smaller than the screen both ways) also keep room
  for the window handle/resize bar HyperOS draws over the content without reporting insets. The
  keyboard is its separate `keyboard` part (what it covers beyond `bottom`), added once by whatever
  must stay above it — never also `imePadding()`/`safeDrawing` on the same layout, which counted it
  twice and squashed the page to nothing (and lost the focused field) when the keyboard opened.
- Launcher entries are activity-aliases of `BrowserActivity` (`.LauncherColorful`, `.LauncherMaterialYou`;
  exactly one enabled, switched by `util/AppIcons` from Settings > Theme > App icon). `BrowserActivity`
  itself has no LAUNCHER category; launcher shortcuts (`xml/shortcuts`) live on the aliases. Icons are
  vectors: `ic_launcher_*` (colorful globe + monochrome themed layer) and `ic_launcher_material_*`
  (system_accent colors in drawable-v31 / drawable-night-v31, baseline colors as the fallback).
- `LocalSpaceColors` is a dynamic composition local fed by `animateSpaceColors`: switching Spaces fades
  the colors (backgrounds are always three stops while animating).
- Space themes with `paletteId == Palettes.MATERIAL_ID` follow the device's Material You colors
  (`SystemPalette`, refreshed on start, resume and configuration changes) and the app's dark mode; pass `dark`
  to `SpaceThemes.resolve` and key `remember` on `SystemPalette.tones`.
- Desktop mode Automatic follows the window: `TabEngine.refreshDesktopModes` runs when a window crosses 600dp
  and reloads the page on screen in the other mode, at its own address (`desktopVersion`: only a page on a
  mobile host moves to the site's desktop host; the address it was first requested at can be a one-time link). A
  page with playing media, fullscreen video or something typed (`TabSession.edited`, reported once by
  content.js) isn't reloaded: it switches on its next navigation. A site's Desktop choice is stored only while
  it differs from the window's default.
- Password managers (Bitwarden) fill pages through the Android autofill framework. Compose's semantic
  autofill stays off (`ComposeUiFlags.isSemanticAutofillEnabled = false` in `StrataApp`): with it on, the
  Compose host reports its text fields as virtual children and Android skips the WebViews entirely.
  Compose UI 1.11 removed that flag, so Compose stays on 1.10 (BOM 2026.03.01) until a replacement is
  checked with Bitwarden on a device (`docs/upstream-state.json` lists deferred updates).
  Passkeys use `WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER` + `CREDENTIAL_MANAGER_SET_ORIGIN`.
- `browserClickable` keeps one gesture running across recompositions (callbacks via
  `rememberUpdatedState`, keyed only on which handlers exist): keying it on the lambdas restarted it
  whenever a mouse hovered, which lost drags. Dragged sidebar rows are pinned in the list
  (`PinnableContainer`) so auto-scroll can't dispose them mid-drag.
- A `pointerInput` gesture must be keyed on every state object it writes or reads (not just on
  stable ids): the sidebar resize handle was keyed on `left` only, kept writing the width state from
  before the last resize, and every resize after the first showed only its start and end.
- Pins drag like tab rows (`SidebarDragState.handler(…, pinTopInWindow)`): dropped in the list a pin is
  unpinned there (`placeTab` sets SAVED/TEMP by section); let go over the pins it stays a pin.
- Multiple selection (`WindowController.multiSelection`): Ctrl/Cmd-click toggles, Shift-click picks
  a range in `visibleTabOrder`; `browserClickable(onModifiedClick)` passes the keyboard modifiers.
  Right-clicking a picked tab opens `PickedTabsMenu`; Esc clears; Ctrl+W closes the picked tabs.
- With `onDrag` + `onContextMenu` + `onMenuDismiss`, a touch hold opens the menu at once (finger still
  down); moving on calls `onMenuDismiss` and drags. Without `onMenuDismiss` the menu opens on lifting.
- `browserClickable` drag deltas are window coordinates from where the finger went down, so an element
  that moves with its own drag (dragged rows, Spaces, split tabs) tracks the finger 1:1.
- Split View arrangements are a tree (`model/SplitTree.kt`: `SplitNode.Pane` / `SplitNode.Box(stacked,
  children, sizes)`, as Zen's split nodes), stored in `SplitGroup.tree`; `SplitGroup.arrangement` builds it
  from the older `layout`/`weights`/`rowSplit`/`colSplits` when null and always holds exactly `tabIds`
  (kept in reading order by `arranged`). Dragging a pane's grip onto another pane's edge docks it there
  (`SplitTree.dock`), onto its middle or grip swaps them; the dragged pane stays put, dimmed, while a
  title card follows the pointer (a pane that moves under its own grip makes pointer coordinates
  unreliable). Presets (`setSplitLayout`: side by side, stacked, grid for 3–4) come from the focused
  pane's strip, the sidebar's split header and the palette. Every box has dividers (`SplitTree.resize`).
  Sidebar reordering (`setSplitOrder`) keeps the shape (a single row/column keeps sizes with their tabs).
- Never `return@key` (or other labeled returns) out of a composable inline lambda: the Compose
  compiler emits an invalid `<anonymous>` method and the class fails to load.
- `browserClickable` ignores events a child consumed. Sheets close on a backdrop tap, so this is what
  keeps taps inside a sheet (or inside an embedded WebView) from closing it — don't loosen it.
- Once a touch hold registers, `browserClickable` owns the rest of that touch (it consumes it in the Initial
  pass), so a button inside the element isn't pressed when the finger lifts. A drag that ends with an already
  consumed lift was cancelled (system gesture, element gone) and must change nothing.
- A trackpad's click arrives as a finger with the primary button pressed: use `PointerEvent.isMousePress(down)`,
  not `PointerType.Mouse`, to tell a mouse or trackpad from a touch. A mouse wheel never drags a sheet
  (`watchWheel`): it ends without a fling, so nothing would let the sheet go.
- Menus and dialogs opened from the sidebar compose `KeepSidebar(c)`: a sidebar revealed by hovering stays while
  there are any. Open a list (History, Archive, Downloads, Devices) from outside the sidebar with
  `WindowController.showUtility`, which brings the sidebar or tab viewer on screen.
- `WindowController.select` puts away what covers the page (`clearCovers`, `closePeek`), and anything that opens
  a page from outside the window (links, shares, notifications) calls `closeOverlays()` first. Tabs a page opens
  are shown through `showOpened`: opened from the Peek, the Peek's page becomes a tab first (same id, so
  `openerId` holds).
- `BrowserScreen` is always laid out left to right (Custom Tabs keep the device's direction): gestures use
  screen coordinates and the sidebar's edge is a setting.
- A host shown on one line is cut at its start with `hostOverflow(url)`, never at its end: the end names the
  site.
- Shortcuts: `Shortcuts.handle` gives a website with the keyboard every shortcut whose key isn't in
  `browserKeys` first (`WindowController.giveToPage`); one it doesn't use comes back through
  `WebViewClient.onUnhandledKeyEvent` and `takeBack` lets it run once. Arrow and zoom keys must stay in
  `browserKeys` (WebView acts on them itself). `whileLocked` and `inCustomTab` name bindings by label: rename
  them together. `HeldKeys` keeps what is typed while the palette opens and replays it into its field.
- `Urls.fixup` takes a dotted name for an address only with a known ending (`TopLevelDomains`, IANA's list from
  npm `tlds`; refresh it now and then); `Urls.address` where an address is certain.
- Trackpad swipe navigation: the page scrolls first. `BrowserWebView` navigates only after the page reports a
  sideways overscroll in that gesture (`onOverScrolled` with clampedX), as pull to refresh does vertically.
- Page zoom: above 100% through the page's viewport meta tag, below 100% (and where the meta tag has no effect)
  as CSS zoom from a constructed style sheet. View pixels to page pixels must divide by `visualViewport.scale`
  too. Back at 100%, a page wider than its window must show its whole width again: taking our scale out of the
  tag doesn't do that by itself (`restore`).
- Printing: the page's own print() prints the tab; a frame or a written pop-up hands its document over as HTML
  (`printPage`), printed from an off-screen, scriptless WebView (`TabEngine.openForPrinting`). `picker.js` must
  not use innerHTML or a style element (Trusted Types, strict style policies).
- `browserClickable` exposes OnClick/OnLongClick to accessibility services, so scrims and sheet surfaces use
  pointer-only `absorbTaps`; its `keyboard = true` (focus, Enter/Space, ring) is for windows without a page.
  It merges its children into one node: icons inside take a null description, and `state`/`selected` say the rest.
- Identity (`engine/UserAgents`) must look exactly like Google Chrome: brand list from Chromium's GREASE
  algorithm with "Google Chrome", the current stable version (versionhistory API, cached), `window.chrome` from
  `content.js`, no `X-Requested-With`. Embedded-looking identities get captchas and "This browser or app may not
  be secure". Google sign-in falls back to a Firefox identity once. Match what Chrome on Android really reports
  (checked against Chromium's source): `window.chrome` is only `loadTimes` + `csi` (anonymous natives, no
  `chrome.app`); tablets report form factor Desktop; desktop-site mode reports Linux/x86/64-bit
  (`platformHints`). Bot checks (Cloudflare) treat a wrapped built-in as automation, because a Proxy prints as
  `function () { [native code] }`, without its name. So `content.js` wraps natives (print, open, click,
  createObjectURL, revokeObjectURL, media `play`, `document.hidden`) only after the first real input or audible
  playback, and never on a challenge page or in a captcha frame. It lends print() to same-origin frames and
  blank pop-ups the same way, but an empty about:blank frame shows its natives throughout (print() is ours there
  only once something is written into it): Cloudflare makes one to look at untouched built-ins. A page's own
  print(text) is left alone. Service workers always send
  WebView's own user agent (no API changes it): a site that challenges the same tab again within 5 minutes of a
  solve gets WebView's own identity (`SITE_IDENTITY`=`webview`, per base domain and Space,
  `UserAgents.apply(native = true)`), and Site Controls switches it either way. Only the challenged tab reloads;
  the site's other tabs switch when they next load a page. Back, Forward and Reload never reach `load` or
  `shouldOverrideUrlLoading`: `prepareIdentity` sets the target site's identity first.
- Downloads show where they went: `Downloads.start`/`saveBytes` (pass the tab id and the Space's storage id;
  without a storage id a saved file isn't listed) announce `Downloads.started` (a toast only when no window
  listens); the window showing that tab (`WindowController.onDownloadStarted`) flies a card
  (`ui/overlays/DownloadFlight.kt`) from the tap (or the page's middle) to the button registered with
  `Modifier.downloadTarget` ("archive", else the compact "tabs"; off-screen bounds are empty, so a closed tab
  viewer or hidden sidebar doesn't count). It lands as `newDownloads` (the Archive badge, cleared by opening
  Downloads; Archive opens on Downloads while it shows). No target: a notice with Show. Robolectric: call
  `waitForIdle()` between `advanceTimeBy` steps or the card never lays out. Files Strata saves itself (blob:,
  data:, web archives) are recorded under MediaStore's id, negated: DownloadManager must never get a negative
  id. The name in a page's `<a download>` reaches it through `JsBridge.downloadName`; the server's own file name
  wins. Save Image and Download Linked File go through `WindowController.downloadPicked`, which asks the address
  for its type (HEAD) when it doesn't show one.
- Tidy (`tidy/`, Settings › Tabs, off by default): `TidyModel` is Model2Vec potion-base-8M (MIT) packed to int8
  by `scripts/build-tidy-model.mjs` into `assets/tidy` (fetched, pinned and checked by `fetch-filters.sh`; not
  in git; a build without it hides Tidy). Its WordPiece tokenizer matches Hugging Face's token for token
  (`TidyTest`). `Tidy.plan`: tab text (title minus a trailing site name, site and path words, the page's meta
  description from `TabSession.description`, in memory only) → vectors centered on half the tabs' mean and
  half a fixed background (the set's mean alone made a one-topic set lump the rest together) → average-linkage
  clustering at 0.25, tuned so a tab stays loose rather than filed wrongly. Folders it makes are
  `Folder.tidy`; a later Tidy fills those (by similarity or name) and never folders the user made.
- The address field shows `TabSession.url`, which the page callbacks keep current. `TabEngine.syncFromPage`
  re-reads the committed back/forward entry (not `getUrl()`, which names a typed address still loading) when a
  page is shown, finishes loading, is unloaded or its window resumes. A restored page shows what was on screen
  and the field follows it; only an address given while the tab was unloaded or its first page still waited for
  the blocker (`navigateTo`, `pendingUrl`) goes ahead, or, for history read from disk, a newer stored address
  (the app died in use). A tab's stored address changes only when a page opens, never from `onPageFinished`,
  which WebView also calls for loads that opened nothing (Stop, a 204, a link handed to an app). Failed loads
  aren't visits: `doUpdateVisitedHistory` and `onReceivedTitle` also run for error pages.
- Developer tools: Eruda (`assets/js/eruda.js`, MIT, bundled) injected with `evaluateJavascript` by
  `TabEngine.setDevTools`; `TabSession.devTools` re-injects it (closed) after each navigation. Eruda's
  `show(name)` only switches panels: call `show()` first. Its UMD wrapper gets no define/module/exports, so a
  page's AMD loader can't capture it; a pass-through Trusted Types default policy is added only when opened.
- Don't add analytics or network calls beyond the page, filter list updates, search suggestions (opt-in)
  and sync.
- HTTPS-First (`AppSettings.httpsUpgrade`, on by default): `TabEngine.httpsFirst` upgrades every http://
  address, from `load` (apps, restored tabs, history) and `shouldOverrideUrlLoading` (links), except local hosts
  (`isLocalHost`) and sites the user chose to open over HTTP (site setting `SITE_HTTP`). When the upgrade fails
  (no connection, no answer within 8 s, bad certificate, or a redirect back to http) the page shows
  `PageError.Insecure` instead of falling back silently. Cleartext is allowed in the manifest for that. A bad
  certificate, a redirect, a timeout or a blocked link opens nothing, so the page underneath is still there and
  Back returns to it (`coversPage`); a refused connection leaves an error page in the back/forward list
  (`failedMainUrl`, `failedUpgrades`), which Back and Forward skip. Ask `TabEngine.canGoBack`, never
  `webView.canGoBack()`.
- A tab's blocking context (page URL, level, blocked count) switches on its main-frame request in
  `TabEngine.intercept` (network thread), not in the posted page callbacks; every top-level navigation is
  also matched as a document (`$document` rules and bare `||host^` rules block the page, as uBO does).
- uBO's own lists come from uAssetsCDN's `*.min.txt` files, which are complete. The source files in uAssets
  are mostly `!#include` lines, which adblock-rust reads as comments: until 0.1.76 three quarters of the
  uBlock filters never loaded. `core::apply_conditions` leaves out the `!#if` sections written for other
  browsers (Strata counts as uBO on Chromium; `env_mobile` keeps both sides).
- adblock-rust needs its `css-validation` feature: without it uBO procedural operators (`:has-text`,
  `:upward`, …) come out as plain CSS selectors. content.js writes one CSS rule per selector, because one
  unsupported selector in a grouped rule voids the whole group. `core::build_engine` stores procedural
  arguments shifted into private-use code points (cssparser rewrites `\s`, `\d`, …): read cosmetic results
  through `core::url_cosmetic_resources` / `restore_procedural_args`.

## Known gaps (see docs/PARITY.md)

On-device translation (interim: Google Translate proxy), a built-in password manager (autofill comes from
the system service, e.g. Bitwarden), Quick Window card, drag
onto the Space picker, folder hover cards, interactive Getting Started workspace, heraldic crest builder
and sidebar patterns, grain texture, custom filter-list URLs, Firefox Sync passwords UI.

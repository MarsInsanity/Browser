# Crest parity tracker

Status of every Crest capability in Strata. The detailed reference for each item is
[`crest-parity-spec.md`](crest-parity-spec.md) (section numbers in brackets).

Legend: ✅ done · 🟡 partial · ⏳ not started · ➖ not applicable on Android

## Spaces and structure

| Feature | Status | Notes |
| --- | --- | --- |
| Spaces with own cookies, storage, history, archive, tabs, settings [1.2] | ✅ | Each Space maps to an androidx.webkit `Profile` (needs a WebView with MULTI_PROFILE; older WebViews share storage and Settings warns). |
| Sub-Spaces sharing sign-ins/history/permissions [1.4] | ✅ | `Space.storageId` shared; set in Studio → Privacy or when creating a Space. |
| Private browsing (ephemeral, no history, purple look) [1.5] | ✅ | Glasses button / Ctrl+Shift+N. Profile wiped on leave and at launch. |
| Locked Spaces (biometrics/screen lock) [1.5] | 🟡 | Setting + `BrowserActivity.authenticate()` exist; the switch-time gate and blurred locked sidebar are not wired yet. |
| Pins grid, saved tabs with home URL, divider, current tabs [2.3] | ✅ | Balanced rows, "/" away-from-home indicator (double-tap returns), unload (–) / delete. Pins' menu always offers Reset Pinned Tab (pinned address, fresh history) and, when away, Replace Pinned URL with Current, as in Zen; Edit Pinned/Saved URL… types the address in (for links that redirect straight to a sign-in page). Ctrl+W on a pin resets it and stays on it. |
| Nested folders (saved and current) [1.7] | ✅ | Create, rename, color, nest, move between sections, archive contents. Folder icons (symbols) supported in model; picker UI pending. |
| Groups (current-section folders) | 🟡 | Current folders act as groups; "Convert to Group" wording/UI not separate. |
| Split View 2–4 pages, resizable, focus ring [4.7] | ✅ | Wide: columns with drag dividers. Compact: shows focused card (bubbles not yet). |
| Archive with reasons, restore, retention [1.9] | ✅ | Close/clear/cleanup → Archive; restore; per-Space cleanup 12h/24h/7d/30d/Never; retention. Reason filters pending. |
| Keep Loaded [4.8] | ✅ | Exempt from memory unloading. |
| Clear / Clear All with undo [4.8] | ✅ | |
| Drag and drop reordering [4.10] | 🟡 | Long-press-drag (touch) or press-drag (mouse): reorder tabs and folders, move across the divider, file into folders, drop on a tab to make a folder, drop on the pins to pin. Drag a tab onto the page opens Split View. Pins reorder via Move Left/Right. Dragging onto the Space picker ⏳. |
| Multi-select batch actions | ✅ | Keyboard and mouse: Ctrl/Cmd-click toggles, Shift-click picks a range; right-click a picked tab for Split View (2–4), Pin, Move to Space, Close or Delete; Ctrl+W closes them, Esc clears. |

## Chrome and layout

| Feature | Status | Notes |
| --- | --- | --- |
| iPad layout: sidebar beside page card, border 0–10, corner 13 [2.2] | ✅ | Docked/floating, left or right edge, resizable 164–380dp, hover-edge reveal with a trackpad; on touch an edge handle (tap or inward swipe, excluded from the system back gesture) floats it until a tap outside, Back or picking a tab. |
| iPhone layout: page + bottom toolbar + tab viewer [2.8] | ✅ | Used under 600dp (windowed mode). Swipe up on capsule → tab viewer; swipe sideways → next/previous tab. |
| Space switcher capsule, icons/dots, swipe pager [2.3] | ✅ | Swiping past the last Space opens New Space (cancel slides back). Drag a Space (hold on touch, press-and-move with a pointer) to reorder; colors fade between Spaces. Delete Space… in its menu, in the Studio (every tab) and in Settings > Spaces, after a confirmation. |
| Address field: two lines host/path, loading fill [2.3] | ✅ | |
| Now Playing widget [4.15] | ✅ | Play/pause, mute, jump to tab. |
| Tab status badges (playing/muted) | ✅ | Mute/Unmute Tab in the tab menu (hold or right-click), also for unloaded tabs. Audio visualizer ⏳. |
| Hover previews (tab/folder cards) | 🟡 | Tab hover cards with title, address and state (pointer only). Folder cards ⏳. |
| Getting Started interactive guide [4.17] | 🟡 | First run seeds starter pins and the Start Page shows a dismissible tips card. Interactive practice workspace ⏳. |

## Crest Studio / Appearance

| Feature | Status | Notes |
| --- | --- | --- |
| 13 color sets [3.2] | ✅ | Same colors; first set renamed "Harbor" (Crest's name is reserved). Plus "Material You": follows the device's dynamic colors and dark mode (Android 12+; menus and dialogs follow too). |
| Background/Accent wells, gradients up to 3, color wheel, texture [3.5] | 🟡 | HSV picker + swatches; texture/fade/angle sliders. Grain texture rendering ⏳ (value stored). |
| Text tone by contrast (APCA) [3.1] | ✅ | |
| Emoji and symbol icons | ✅ | Heraldic crest builder, templates ("houses"), sidebar patterns ⏳. |
| Device appearance settings [3.6] | 🟡 | Edge, width, border, corner radius, tab size, spacing, pin layout/stretch, selected tab style/opacity, accent outline, website colors for pins, dim unloaded, address style/fill, space icons, animate pages, follow accent, default zoom. Material blur, hover tint, glow, folder title tint ⏳. |

## Browsing features

| Feature | Status | Notes |
| --- | --- | --- |
| Command palette: top hit, intent, tabs, pinned & saved, history, actions, Spaces, suggestions [4.1] | ✅ | Inline completion, calculator, Ctrl/Shift/Alt+Enter routing. Provider shortcuts (`yt cats`, `w`, `gh`, `maps`, `claude`, … 28 providers). Provider chips/Tab completion, @ scopes, learning ⏳. |
| Peek (hold link; cross-site links from pins/saved) [4.4] | ✅ | Open in Space / other Space, link menu. |
| Link & image context menus incl. Open in Other Space [4.6] | ✅ | Desktop-style menu on right click / two-finger click anywhere: navigation row, link, image, selected text (copy, search, translate), editable fields (cut, paste, select all) and page actions. Pages that handle contextmenu keep their own menu. |
| Quick Window / link routing [4.5] | 🟡 | Host routes per Space + default Space for external links. Quick Window card ⏳. |
| Site Controls [4.11] | ✅ | Actions, blocking switch, Reader/Desktop/Block Element, zoom, permissions. QR code, translate ⏳. |
| Per-site permissions (camera, mic, location, pop-ups) | ✅ | Remembered per Space storage. |
| Reader [4.13] | ✅ | Mozilla Readability in a script-free view, font size/serif. |
| Find in page, zoom 50–300%, copy link/Markdown, share, print/PDF, web archive | ✅ | |
| Translation [4.13] | 🟡 | Interim: Translate Page via Google Translate's web proxy (Site Controls / palette). On-device engine (ML Kit or Bergamot) ⏳. |
| Developer tools [4.11, 5.3] | ✅ | On the tablet: Elements, Console, Network, Resources, Sources (Eruda, MIT, bundled) from Site Controls, the palette, right click > Inspect, F12, Ctrl+Shift+I / Ctrl+Alt+I, Ctrl+Alt+J (Console), Ctrl+Alt+C (Elements). Stays open across navigations in that tab. Full Chrome DevTools: Remote debugging (Settings > Advanced) from a computer's chrome://inspect. |
| Downloads list, uploads (camera/files) [4.14] | ✅ | System DownloadManager (resumable), blob/data URLs. |
| History list per Space [4.14] | ✅ | |
| Passwords / autofill [Settings 10] | ⏳ | Plan: Android Keystore-encrypted store + Firefox Sync logins engine. |
| Extensions | ➖ | WebView has no extension support. |
| Two engines (Chromium/WebKit) | ➖ | Android uses System WebView (Chromium). |

## Privacy and blocking

| Feature | Status | Notes |
| --- | --- | --- |
| Off / Balanced / Strict with adblock-rust [4.12] | ✅ | Network blocking (≈5µs/request), redirects, `$removeparam`, cosmetic hiding, procedural filters, generic class/id hiding, uBO scriptlets incl. trusted (YouTube) injected per navigation at document start. |
| Lists: EasyList, EasyPrivacy, uBO filters/privacy/badware/quick-fixes/unbreak, cookies, regional, your lists | 🟡 | Bundled + updated every 3 days; regional/annoyance lists toggleable. Custom list URLs ⏳. |
| My Filters, Block Element, Sites with blocking off | ✅ | |
| Tracking-parameter stripping (Super Copy for navigation) | ✅ | On navigation; copy-time cleaning ⏳. |

## Platform

| Feature | Status | Notes |
| --- | --- | --- |
| Multiple windows (Chrome-like) | ✅ | Separate tasks (NEW_TASK + MULTIPLE_TASK), up to 7 windows: each extra window uses one of 6 window activities with its own task affinity; windows share Spaces/tabs with their own selection; a tab shown elsewhere offers "Show Here". New Window: Ctrl+N, Space "…" menu, hold/right-click the + button or the compact Tabs button, page actions, launcher shortcut, system taskbar/window header (multi-instance property). All Windows (Chrome's Manage windows) switches between open windows and reopens recently closed ones (8, 14 days). A launch the system folds into the current task is retried from a separate task, then explained. |
| Trackpad: two-finger scroll, swipe back/forward, right click, hover, pinch | ✅ | Android 14+ classified swipes, Android 13 legacy touchpad, wheel tilt. |
| Keyboard shortcuts (Crest map, Meta+/ helper) | ✅ | |
| Fullscreen video, Picture in Picture | ✅ | |
| Password managers (autofill, passkeys) | ✅ | Through Android: the system autofill service (Bitwarden, …) fills page forms; passkeys via Credential Manager on behalf of the page origin. Settings → General → Passwords and passkeys. Built-in password storage ⏳. |
| Custom Tabs (links from apps in an in-app view) | ✅ | Compact toolbar in the app's colour (close, title/address, the app's action button and menu items, share, Open in Strata, Copy Link, Find, Reload, Desktop Site); bottom and side sheets with drag to expand/close; pop-ups stack inside; blocking, autofill and background playback as in the browser. |
| Pull to refresh | ✅ | Starts only when the page overscrolls at the top (Chromium's overscroll), like Chrome; Settings → Advanced → Pages. |
| Background audio with media notification | ✅ | Foreground media service, lock screen and headset play/pause. While media plays (and 30 s after, for the next video) WebView is told the window is visible and a switched-away tab waits in an invisible media holder, because Chromium pauses video in hidden pages; the page also sees itself as visible (Settings → Advanced → Play media in the background). Stops when the app's task is swiped away. |
| Sync with Zen Browser (Firefox Sync) | ✅ | Mozilla account sign-in (WebChannel, QR pairing), this device in Zen's synced tabs, Zen's tabs in Other Devices/palette, send-tab receive (polled), history two-way for one Space, Zen spaces/essentials/pinned/folders/splits and bookmarks import. Passwords read-only in module; no autofill yet. |
| GitHub Actions → signed releases for Obtainium | ✅ | |

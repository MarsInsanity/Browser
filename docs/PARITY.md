# Crest parity tracker

Status of every Crest capability in Strata. The detailed reference for each item is
[`crest-parity-spec.md`](crest-parity-spec.md) (section numbers in brackets).

Legend: ✅ done · 🟡 partial · ⏳ not started · ➖ not applicable on Android

## Spaces and structure

| Feature | Status | Notes |
| --- | --- | --- |
| Spaces with own cookies, storage, history, archive, tabs, settings [1.2] | ✅ | Each Space maps to an androidx.webkit `Profile` (needs a WebView with MULTI_PROFILE; older WebViews share storage and Settings warns). |
| Sub-Spaces sharing sign-ins/history/permissions [1.4] | 🟡 | `Space.storageId` shared (profile, history, site permissions, Downloads list); set in Studio → Privacy or when creating a Space. Group settings: the lock (set on any member, locks all) and history retention (the primary's value). A Space that leads Sub-Spaces can't join another group. Not yet: the primary's pins in its Sub-Spaces / Separate Pinned Tabs, blocking level and archive/download retention as group settings, keeping a group together in the picker with an outline, a confirmation on joining. |
| Private browsing (ephemeral, no history, purple look) [1.5] | ✅ | Glasses button / Ctrl+Shift+N. Site choices and download records stay in memory; Close Private Tabs (Space menu) and the next launch close the tabs and wipe them with the profile. Hidden from Recents screenshots. |
| Locked Spaces (biometrics/screen lock) [1.5] | 🟡 | "Space Locked" overlay with Unlock / Switch Space (`BrowserActivity.authenticate()`); locks again in the background; hidden from Recents; the whole Sub-Space group locks together. From other Spaces its pager page shows only its name, the palette skips its tabs, and its menu asks to unlock before Edit Space, Clear Other/All Tabs and Delete Space; Settings → Spaces can't edit or delete it until it's unlocked. Not yet: blurred/redacted sidebar, hiding its link routes in Settings → Links, unlocking from Settings (Privacy clears, site permissions). |
| Pins grid, saved tabs with home URL, divider, current tabs [2.3] | ✅ | Balanced rows, "/" away-from-home indicator (double-tap returns), unload (–) / delete: the row's 44 dp button is always shown on touch (on hover with a mouse or trackpad), and delete appears 600 ms after an unload so a double tap never deletes; Undo after Delete puts the tab back as it was (kind, home address, folder, place). Pins' menu always offers Reset Pinned Tab (pinned address, fresh history) and, when away, Replace Pinned URL with Current, as in Zen; Edit Pinned/Saved URL… types the address in (for links that redirect straight to a sign-in page). Ctrl+W on a pin resets it and stays on it. The Saved section's collapse is per window and not kept across restarts (spec: a synced Space setting) ⏳; the 12-pin limit ⏳. |
| Nested folders (saved and current) [1.7] | ✅ | Create, rename, color, nest, move between sections, archive contents. A folder of open tabs goes when its last tab is closed, cleared or archived (Undo brings it back). Folder icons (symbols) supported in model; picker UI pending. |
| Groups (current-section folders) | 🟡 | Current folders act as groups; "Convert to Group" wording/UI not separate. |
| Split View 2–4 pages, resizable, focus ring [4.7] | 🟡 | Wide: columns with drag dividers; unfocused cards stay usable (a press focuses the card and still reaches the page). Closing the focused card keeps the rest of the split; pinning a member or moving it to another Space takes it out; Move Left/Right in a member's tab menu; Undo after Clear restores splits. Compact: shows focused card (bubbles not yet). Not yet: dragging a split row or pulling a member out of it, member favicons in the sidebar header, the 240 dp minimum card width, the one-card placeholder. |
| Archive with reasons, restore, retention [1.9] | 🟡 | Close/clear/cleanup → Archive; restore (any row, however old); per-Space cleanup 12h/24h/7d/30d/Never; Clear Archive… asks first, and so does keeping history or archived tabs for less time. Reasons aren't stored (no Closed / Deleted / Automatically cleaned labels or filters) ⏳; archive retention is one device-wide setting (Settings → Tabs), not per Space ⏳; download-record retention ⏳. |
| Keep Loaded [4.8] | ✅ | Exempt from memory unloading. Divergence: it also keeps a tab from being auto-archived (the design archives it anyway); kept on purpose, `MaintenanceTest` asserts it. |
| Clear / Clear All with undo [4.8] | ✅ | Undo restores the tabs with their folders and splits. |
| Drag and drop reordering [4.10] | 🟡 | Long-press-drag (touch) or press-drag (mouse): reorder tabs and folders, move across the divider, file into folders, drop on a tab to make a folder, drop on the pins to pin. Drag a tab onto the page opens Split View. Pins reorder via Move Left/Right. Split rows can't be dragged (moving a whole split, pulling a member out) ⏳. Dragging onto the Space picker ⏳ (medium, about 120 lines: switcher segment bounds in root coordinates, a drag ghost drawn above the pager, `moveToSpace` on drop). |
| Multi-select batch actions | ✅ | Keyboard and mouse: Ctrl/Cmd-click toggles, Shift-click picks a range; right-click a picked tab for Split View (2–4), Pin, Move to Space, Close or Delete; Ctrl+W closes them, Esc clears. |

## Chrome and layout

| Feature | Status | Notes |
| --- | --- | --- |
| iPad layout: sidebar beside page card, border 0–10, corner 13 [2.2] | ✅ | Docked/floating, left or right edge, resizable 164–380dp, hover-edge reveal with a trackpad; on touch an edge handle (tap or inward swipe, excluded from the system back gesture) floats it until a tap outside, Back or picking a tab. A shown sidebar that can't dock (page under 320 dp) floats over the page until a tab is picked or a tap outside. |
| iPhone layout: page + bottom toolbar + tab viewer [2.8] | ✅ | Used under 600dp (windowed mode). Swipe up on capsule → tab viewer; swipe sideways → next/previous tab. |
| Space switcher capsule, icons/dots, swipe pager [2.3] | ✅ | Swiping past the last Space opens New Space (cancel slides back); an unnamed new Space is "Space N". Drag a Space (hold on touch, press-and-move with a pointer) to reorder; colors fade between Spaces. Delete Space… in its menu, in the Studio (every tab) and in Settings > Spaces, after a confirmation. Swiping or scrolling on the picker itself to change Space ⏳ (it only scrolls when crowded). |
| Address field: two lines host/path, loading fill [2.3] | ✅ | |
| Now Playing widget [4.15] | ✅ | Play/pause, mute, jump to tab. |
| Tab status badges (playing/muted) | ✅ | Mute/Unmute Tab in the tab menu (hold or right-click), also for unloaded tabs. Audio visualizer ⏳. |
| Hover previews (tab/folder cards) | 🟡 | Tab hover cards with title, address and state (pointer only). Placed for a left sidebar only: with the sidebar on the right the card opens over the row ⏳ (needs a pointer device to check). Folder cards ⏳. |
| Getting Started interactive guide [4.17] | 🟡 | First run seeds starter pins and the Start Page shows a dismissible tips card; Settings → Advanced → Show Getting Started Again brings it back. Interactive practice workspace ⏳. |
| First run: welcome pages and setup [6.1] | ⏳ | No Welcome / feature pages or Setup steps (Bring Tabs, Your Space, Spaces, Make It Home) yet. |

## Crest Studio / Appearance

| Feature | Status | Notes |
| --- | --- | --- |
| 13 color sets [3.2] | ✅ | Same colors; first set renamed "Harbor" (Crest's name is reserved). Plus "Material You": follows the device's dynamic colors and dark mode (Android 12+; menus and dialogs follow too). |
| Background/Accent wells, gradients up to 3, color wheel, texture [3.5] | 🟡 | HSV picker + swatches; texture/fade/angle sliders; the readability fade is drawn over the colors; Shuffle (always another color set) and Undo. Grain texture rendering ⏳ (value stored). |
| Text tone by contrast (APCA) [3.1] | ✅ | |
| Emoji and symbol icons | ✅ | Heraldic crest builder, templates ("houses"), sidebar patterns ⏳. |
| Device appearance settings [3.6] | 🟡 | Edge, width, border, corner radius, tab size, spacing, pin layout/stretch, selected tab style/opacity, accent outline, website colors for pins, dim unloaded, address style/fill, space icons, animate pages, follow accent, default zoom; Reset All (asks first, resets only this page). Material blur, hover tint, glow, folder title tint, live preview, per-row reset ⏳. |

## Browsing features

| Feature | Status | Notes |
| --- | --- | --- |
| Command palette: top hit, intent, tabs, pinned & saved, history, actions, Spaces, suggestions [4.1] | 🟡 | Inline completion (Esc or Delete rejects it, then Return runs the typed text), calculator, Ctrl/Shift/Alt+Enter routing, Ctrl+N/P move the selection, three resting actions. No keyword shortcuts ("yt cats", "ai …"): the owner asked for typed text to always search the chosen engine. Not yet: Alt+↑/↓ section jump, Shift+Delete to remove a row, recency/frecency ranking, match reasons, the Archived Tabs section, @ scopes, learning. |
| Peek (hold link; cross-site links from pins/saved) [4.4] | 🟡 | Open in Space / other Space, link menu (Open in New Tab, Open in Split View, Copy Link, Share…, Download Linked File). A cross-site link from a pinned or saved tab that opens a new window (`target=_blank`) becomes a tab instead of a Peek ⏳ (needs a device to check `onCreateWindow`). |
| Link & image context menus incl. Open in Other Space [4.6] | ✅ | Desktop-style menu on right click / two-finger click anywhere: navigation row, link, image, selected text (copy, search, translate), editable fields (cut, paste, select all) and page actions. Pages that handle contextmenu keep their own menu. |
| Quick Window / link routing [4.5] | 🟡 | Host routes per Space (the first match in sidebar order wins) + default Space for external links; an unrouted link opens as a new tab there. Quick Window card ⏳ (about 100 lines on top of Peek: an "Open in" choice, the card's title, archiving on dismiss). |
| Site Controls [4.11] | 🟡 | No section titles, even gaps; the four top actions show only their symbols, named by a tooltip (mouse rest or touch hold) and for accessibility (Crest #1669). Actions (incl. Translate Page), blocking switch ("This Space blocks nothing" when the Space's level is Off), Reader/Desktop/Block Element, zoom, permissions. A blocked pop-up puts a dot on Page Actions and an Allow row here. Pending-permission waiting item (on touch Crest now waits there with a warning mark on Page Actions instead of opening them, Crest 68793ba; Strata asks with a dialog over the page), Clear Cache, Copy Title, Show Blocked Elements, customizable top actions, QR code ⏳. |
| Per-site permissions (camera, mic, location, pop-ups) | ✅ | Remembered per Space storage. |
| Reader [4.13] | ✅ | Mozilla Readability in a script-free view, font size/serif. |
| Find in page, zoom 50–300%, copy link/Markdown, share, print/PDF, web archive | ✅ | Zoom is per site in each Space (Sub-Spaces share it, Private keeps it in memory); the site's open pages follow a change. |
| Translation [4.13] | 🟡 | Interim: Translate Page via Google Translate's web proxy (Site Controls / palette). On-device engine (ML Kit or Bergamot) ⏳. |
| Palette: Sites before search option, Return on what was typed (Crest #1399, #1413) | ⏳ | Option in Settings › Search not built yet. Return already acts on the rows built from the typed text. |
| Tidy: sort loose tabs into Groups by topic (Crest #1369) | ✅ | Settings › Tabs › Tidy (off by default); a Tidy button on the divider from six loose open tabs, and in the palette. On the device with a bundled static embedding model (potion-base-8M, MIT, int8) instead of Apple Intelligence: no keyphrases, titles/addresses/page descriptions are embedded and clustered. Folders it made take later tabs that fit; Undo in the notice. Never in private browsing. |
| Dark pages without a white flash (Crest #1310) | ⏳ | WebView's background is white until the page paints; keep a dark loading surface until first contentful paint. |
| Closing goes back only to loaded tabs, walking background tabs a page opened first (Crest #1458, #1446, #1442) | ⏳ | Strata goes to the opener or the next open tab, loaded or not. Changing which tab shows after a close is left for the owner to decide. |
| App icon drawn from picked colors (Crest #1459) | ⏳ | Strata offers Colorful and Material You icons; a custom-color icon would need runtime-drawn launcher icons (activity-alias icons are static). |
| Back on a link-opened tab's first page returns to its opener (Crest #1512) | ✅ | Toolbar Back (enabled there), the trackpad swipe and the mouse back button, as system Back already did. |
| Pages load behind a Space-tinted shimmer (Crest #1515) | ⏳ | Strata shows the progress line; the shimmer over a slow load is not built. |
| Copy URL button in the address field (Crest #1554) | ✅ | Settings › Appearance › Address field › Copy URL button (off by default): a button at the end of the sidebar's address field copies the address it shows (the focused Split View card's). The compact toolbar has none, as on Crest's phone layout. |
| The palette's rows follow tabs closed while it is open; a pick that can't open says "Couldn't open that" (Crest #1647) [4.1] | ✅ | A tab or Space closed in another window leaves the list at once; a pick of one gone in the same moment shows the notice in that window instead of doing nothing. |
| Closing a tab never shows one hidden in a collapsed folder (Crest #1621) [4.8] | ✅ | Strata's next-tab walk already follows the sidebar's visible rows. |
| New tabs from links follow "Open new tabs at" (Crest #1632) [4.8] | ⏳ | Strata puts a tab a page opens right below its opener, as Chrome does. Moving them to the top or bottom changes how link-heavy browsing reads, so it waits for the owner's call. |
| Notices when a link from another app routes to a locked Space (Crest 891aaae) [4.5] | ➖ | Strata opens a routed link in its locked Space after unlocking (the Space's route is the user's choice), and an unrouted one in the first unlocked Space. |
| A page kept ready behind the new-tab palette and Start Page (Crest #1777) [4.8] | ⏳ | A WebView made ahead for the shown Space's profile (and registered with the blocker) would let a new tab's first page skip WebView setup; it must be dropped in the background and on low memory. |
| Keys typed right after Ctrl+T reach the palette field (Crest #1761) [4.1] | ⏳ | Not checked on a device: the field takes focus when the palette appears; keys typed in that frame may be lost. |
| The selected tab waits at the edge of the sidebar while its row is scrolled away (Crest #1822, #1831) [2.3] | ✅ | Wide sidebar: a chip with the tab's icon and an arrow at the top or bottom of the list (its row, or the split holding it, less than half in view); a tap scrolls the row a third of the way in. Hidden while a row is dragged. A tab inside a collapsed folder has no row and no chip. |
| Ads a page adds while it loads are hidden at once (Crest #1838) [4.12] | ✅ | Procedural rules (`:has-text`, `:upward`, …) watch the page from document start instead of from DOMContentLoaded; passes are spaced by what the last one cost (at least 120 ms), with one more when the DOM is complete and when the page has loaded. Plain CSS rules already applied from document start. |
| The address field keeps the page on screen until the next one loads; a typed address shows at once (Crest #1849) [2.3] | 🟡 | The first half is how Strata already works (WebView reports a page when it commits; `syncFromPage` reads the committed entry). A typed address appears only once its page commits ⏳: showing it at once needs putting the old address back when the load never commits (a download, a 204, a link that opens another app, Stop), and WebView reports some of those with no callback. |
| Open tabs titled exactly what was typed come first in the palette (Crest #1720) [4.1] | ✅ | The top hit and the Tabs rows (from every Space) put exact titles first; the rest keep their order. |
| Closing the focused card of a Split View keeps the other card on screen; Combine clears the picked tabs (Crest #1724) [4.7] | ✅ | Already so: the card that takes its place (else the one before it) is shown, and Open in Split View clears the multiple selection. |
| A page opened from the palette takes the keyboard (Crest #1568) | ✅ | Return or a picked row hands keyboard focus to the page opened or switched to, so Space and Page Down scroll it and typing reaches it; a Peek page or a new window keeps its own. |
| Link routes for links clicked in pages ("Include internal links", Crest #1548) | ⏳ | Strata's routes apply to links other apps open. The per-route option to also route links clicked in pages and addresses typed in the palette is not built. |
| A Peek that had the keyboard hands it back when it closes (Crest #1590) | ✅ | Escape or Close gives the keyboard back to the page under the Peek (Space and Page Down scroll it again), and Open in a Space keeps it on the new tab; a Peek that never had it leaves the keyboard alone. |
| The address field follows an open Peek (Crest 0.12) | ⏳ | Crest's address field, lock, Copy URL button and Site Controls act on the Peek's page while it is open. Strata's Peek dims and covers the whole window, sidebar included, so this needs the sidebar to stay usable during a Peek first. |
| Developer tools [4.11, 5.3] | ✅ | On the tablet: Elements, Console, Network, Resources, Sources (Eruda, MIT, bundled) from Site Controls, the palette, right click > Inspect, F12, Ctrl+Shift+I / Ctrl+Alt+I, Ctrl+Alt+J (Console), Ctrl+Alt+C (Elements). Stays open across navigations in that tab. Full Chrome DevTools: Remote debugging (Settings > Advanced) from a computer's chrome://inspect. |
| Downloads list, uploads (camera/files) [4.14] | 🟡 | System DownloadManager (resumable), blob/data URLs. The list shows this Space's downloads (with its Sub-Spaces'); private browsing lists only its session's. All / In Progress / Finished / Needs Attention filters, Share and Save to Files ⏳. A download shows where it went: the file's card flies from the tap to the Archive button (the Tabs button in compact), which bumps and wears a badge, and opens on Downloads, until they've been seen; with the sidebar hidden a notice offers Show. |
| History list per Space [4.14] | 🟡 | Per storage (a Sub-Space group shares it); Clear History… asks first. All / Today / Past Week / Past Month filters ⏳. |
| Time-section headings: Today, Yesterday, weekday names, Last Week, weeks ago, months, the date beside each (Crest #1645, #1658) [1.10] | ✅ | History, Archive and Downloads (`TimeSections`). |
| Library: archived tabs, history and downloads on one timeline, rows or grid with file previews (Crest #1645, #1658, #1660) [4.14] | ⏳ | Strata keeps separate Archive / History / Downloads lists behind the Archive button. A unified timeline with All, a grid of file previews and the loading shimmer is its own project. |
| Download pile on the Library button (Crest #1658) [4.14] | ⏳ | Strata's Archive button bumps and wears a new-download badge (and the card flies to it). Finished files piling up on the button, the recent-downloads list on hover and the progress ring are not built; dragging files out needs a content URI drag. |
| Space manager: every Space as a card, drag to reorder, group or move tabs between Spaces (Crest #1645, #1661) [4.16] | ⏳ | Strata reorders Spaces in the switcher and Settings › Spaces and moves tabs by menu. A full-window board of Space cards is its own project. |
| Passwords / autofill [Settings 10] | ⏳ | Plan: Android Keystore-encrypted store + Firefox Sync logins engine. |
| Security checks (Cloudflare "Just a moment...", captchas) | ✅ | The page sees what Chrome on Android shows (window.chrome, client hints, untouched built-ins until the user interacts). A site that challenges the same tab again after a solve switches to WebView's own identity automatically; Site Controls > Identify as WebView / as Chrome on This Site. |
| Extensions | ➖ | WebView has no extension support. |
| Two engines (Chromium/WebKit) | ➖ | Android uses System WebView (Chromium). |

## Privacy and blocking

| Feature | Status | Notes |
| --- | --- | --- |
| Off / Balanced / Strict with adblock-rust [4.12] | ✅ | Network blocking (≈5µs/request), redirects, `$removeparam`, cosmetic hiding, procedural filters, generic class/id hiding, uBO scriptlets incl. trusted (YouTube) injected per navigation at document start. |
| Lists: EasyList, EasyPrivacy, uBO filters/privacy/badware/quick-fixes/unbreak, cookies, regional, your lists | 🟡 | Bundled + updated every 3 days; regional/annoyance lists toggleable. Custom list URLs ⏳. |
| My Filters, Block Element, Sites with blocking off | ✅ | Sites with blocking off lists each Space (or Sub-Space group) separately and refreshes after Turn On. |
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
| Settings app [5] | 🟡 | General, Tabs, Search, Appearance, Links, Spaces, Sync, Privacy, Ad Blocking, Advanced, About. Clears and resets ask first. Startup: Start on new tab. Not yet: archive and download-record retention per Space (archive retention is device-wide; download records are kept until cleared), search in Settings, a time range for Clear Browsing Data, the website data list, choosing the Default Space. |

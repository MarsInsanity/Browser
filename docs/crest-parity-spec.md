# Crest parity spec for the Android tablet browser

Source studied: read-only clone of Crest at `/home/user/crest-browser/crest`, HEAD `0cea7fc`
("Reveal pages on native first paint and reload reawakened tabs (#1404)"). Values below come from
the C# core (`CrestCore/src/CrestCore`), the shared Swift layer (`CrestShared`), the iPhone/iPad app
(`CrestMobile`), the Help Center (`HelpCenter/docs`) and the screenshots in `Documentation/Images`.
Where the marketing README and the code disagree, **the code wins** and the difference is noted.

Conventions:

- Points (pt) in Crest map 1:1 to dp in Compose. Font sizes in pt map to sp.
- "Regular" = window width >= 600 dp (iPad layout, sidebar beside page). "Compact" = < 600 dp
  (iPhone layout, full-screen tab viewer, page presented over it, bottom address bar).
  Source: `MobileBrowserPresentation.regularMinimumWidth = 600`.
- RGB components in Crest are 0–1 doubles; hex here is `round(c*255)`.
- "Touch" metrics are the iOS profile (`supportsTouch`); "pointer" metrics are the Mac profile and are
  listed only where an Android tablet with a trackpad/mouse might want them.
- Mac-only items are flagged **[Mac]** and kept short.

---

## 0. Licensing and brand caveats (read first)

- Code is MPL-2.0 (file-level copyleft). Porting a source file (even translated) means that file
  stays MPL-2.0 with its notice. Reimplementing behavior from this spec does not.
- `TRADEMARKS.md`: "Crest", its app icon, logo, the tagline "Your internet, under your colors" and
  "the distinct Crest visual identity" are reserved marks. A fork must use its own name, icon, logo,
  bundle id, sync container and site. Parity of *features and layout metrics* is fine; ship your own
  product name, mark, and app icons, and do not reuse the Crest house icons/mark artwork.
- Display font **Allo** (by Josh Puckett, built from Inter) is SIL OFL 1.1
  (`CrestShared/Resources/Fonts/AlloVariable.ttf`) and may be bundled; Inter is an acceptable fallback.
- Heraldic charge artwork (dragon, direwolf, lion, ...) is from game-icons.net under CC BY 3.0
  (`CrestShared/Resources/HeraldicArtworkCredits.txt`) — attribution required if reused.

---

## 1. Data model

The core owns all browsing state; UIs only render read models and send intents. Recommended for
Android: keep the same split (a pure Kotlin domain module, or compile `CrestCore` with .NET NativeAOT
for `linux-bionic-arm64` and call the existing C ABI in `CrestContracts/include/crest_core.h` via JNI).

### 1.1 Session

`SessionState(Spaces, DefaultSpaceId?, DisposableSeedMarker?, SpaceDeletions, AppPreferences?)`

| Field | Meaning |
|---|---|
| `Spaces` | Ordered list; order = Space picker order and Ctrl-1…9 numbering (Sub-Spaces counted, kept right after their primary). |
| `DefaultSpaceId` | Space a launch / "Start on new tab" opens. |
| `DisposableSeedMarker` | Marks the throwaway first-install seed so an import can replace it. |
| `SpaceDeletions` | `SpaceDeletionState(Id, SpaceId, ProfileId, ErasedProfileIds?, SuccessorId?)` — deletions in progress (profile data erased asynchronously). |
| `AppPreferences` | Device-wide behavior prefs (§1.12). |

Window state (selected Space/tab per window) is **not** part of the session.

### 1.2 Space

`SpaceState(Id, OwnProfileId, Settings, Folders, Tabs, SplitGroups, ArchivedTabs, History, Membership?)`

- `OwnProfileId` never changes; `ProfileId` (derived) = the profile the Space actually browses with
  (its own, or its group primary's when it is a Sub-Space).
- A **profile** = isolated cookie jar / storage / cache / permissions / passwords. On Android:
  one WebView profile per profile id (`androidx.webkit` `ProfileStore`, WebView ≥ 110 multi-profile).

`SpaceSettings(Name, Symbol, Accent, Branding?, BrowsingPreferences, CredentialPreferences, AccessPolicy,
IsSavedTabsExpanded, SavedTabsExpansionModifiedAt?, CredentialsEnabledModifiedAt?, AccessPolicyModifiedAt?,
SeparatesPinnedTabs=false, SeparatesPinnedTabsModifiedAt?, ProtectionModifiedAt?)`

| Field | Values / notes |
|---|---|
| `Name` | Max 200 chars on import. Default "Space N", first install "Personal", private "Private"/"Private N". |
| `Symbol` | SF Symbol name (or emoji) for the simple icon. Defaults: ordinary `square.grid.2x2.fill`, first install `person.fill`, private `eyeglasses`, practice `leaf.fill`. |
| `Accent` | `SpaceAccent`: `indigo` (Crest house), `orange` (Sun), `teal` (Meadow), `rose` (Lion). New Spaces take the next accent in turn and wear its house look. |
| `Branding` | `SpaceBranding` (§3.1); null = legacy look from accent. |
| `AccessPolicy` | `Open` or `DeviceOwnerAuthentication` (lock). |
| `IsSavedTabsExpanded` | Toggled by tapping the Space header; collapses the Saved section. |
| `SeparatesPinnedTabs` | Group-wide: each Sub-Space shows its own pins instead of the primary's. |

`BrowsingPreferences(SelectedBuiltInEngine?, SelectedCustomEngineId?, CustomSearchProviders,
SearchSuggestionsEnabled, FollowsDefaultSearch, FollowsDefaultSuggestions, CurrentTabCleanup,
ContentBlocking, DataRetention)`

`CredentialPreferences(IsEnabled, SyncsCrestPasswordsWithICloud, AlsoOffersSaveToSystemPasswords,
NeverSavedSites[≤1000])`

`DataRetentionPreferences(History, Archive, Downloads)` each a `DataRetention`.

`SpaceMembership(PrimaryId?, SharedProfileId?, ModifiedAt)` — null for a Space that never joined a group.

### 1.3 Limits

| Limit | Value |
|---|---|
| Spaces per session | 64 |
| Tabs per Space | 5000 |
| Pinned tabs per Space | 12 (overflow goes to Saved) |
| Folders per Space | 500 |
| Folder nesting depth | 16 (counting the folder) |
| Folder title length | 500 |
| Tab title length | 4096 |
| Split group members | min 2, max 4 |
| History entries per Space | 5000 |
| Link routes | 64; pattern ≤ 2048 chars |
| Custom filter lists | 30; My Filters ≤ 512 KB; any list ≤ 15 MB / 300,000 rules |
| Space branding colors | 3 slots (Background, Accent, Pattern), each a gradient of up to 3 colors (first + 2) |
| Monogram | 2 characters |

### 1.4 Sub-Space groups

A primary Space plus Sub-Spaces that browse with the primary's profile. Groups sit contiguously:
primary first. A Space that leads Sub-Spaces cannot join another group; private Spaces cannot have
Sub-Spaces.

| Shared by the whole group | Per Space |
|---|---|
| Sign-ins, cookies, caches, site data (one profile) | Current, saved and archived tabs |
| History (primary records it; members' pre-join history merged newest-first) | Folders and Split View groups |
| Crest Passwords + password settings (`GroupSetting.CrestPasswords`) | Name, crest, colors, sidebar look |
| Site permissions | Browsing settings: search engine, suggestions, current-tab cleanup, download folder/ask |
| Content-blocking choice + History/Archive/Download retention (`GroupSetting.Protection`) | — |
| Lock (`GroupSetting.Lock`; a lock set anywhere wins a tie) | — |
| Pinned tabs: members show the **primary's pins** (one pin = same page in each) unless `SeparatesPinnedTabs` (`GroupSetting.PinnedTabs`) | Own pins when separated |
| Extensions [Mac], coding-agent access [Mac] | — |

Group setting merge: each member keeps a copy with a timestamp; edit changes all; on sync conflict
latest wins; ties keep the "guarded" side (locked) or follow the primary.

Operations: New Sub-Space (copies look + settings, starts with one Start Page tab), Make Sub-Space of…
(confirm; own site data kept unused and restored if separated), Separate from "Primary"… (history
recorded in group stays with group), delete Sub-Space (deletes its tabs only), delete primary (choose
successor "Keeps the Group" or "Delete 'Primary' and Its Sub-Spaces…"; must unlock first).
Settings pages of shared settings end with "Shared by {Primary}'s Sub-Spaces." The Space picker draws
an outline around each group.

### 1.5 Private browsing vs. locked ("Private") Spaces

Two distinct concepts:

1. **Private browsing** (`WorkspaceKind.Private`): an ephemeral workspace. iPhone/iPad toggle it per
   window (glasses button / ⇧⌘N "Private Browsing" / "Leave Private Browsing"). Its Spaces use
   non-persistent storage, write no history, never sync, never save or fill Crest Passwords, cannot
   lock, search with DuckDuckGo by default, never clean up tabs (`CurrentTabCleanup.Never`), and wear
   one purple `#944CC2` with a key symbol. Start Page shows "Private Browsing — Crest does not save this
   session or use Crest Passwords. Website data stays in memory only." Space menu gains
   "Close Private Tabs"; Passwords entry reads "Passwords Off in Private Browsing".
2. **Locked Space** (`AccessPolicy = DeviceOwnerAuthentication`, accessibility label "Private Space"):
   a persistent Space that requires Face ID/passcode ("Require Face ID or passcode"); footnote
   "Locks again when Crest goes to the background." While locked its sidebar content is blurred
   (radius 12) + redacted + non-interactive, overlaid with "Space Locked / Unlock to view your tabs."
   and buttons "Unlock {Space}" ("Authenticating…") and "Switch Space". Locking any member locks the
   whole group. Link routes targeting a locked Space are hidden in Settings until unlocked.

Other workspace kinds: `Persistent` (normal, saved + synced), `Borrowed` (shows another workspace's
Space, keeps nothing), `Practice` (Getting Started sandbox, keeps nothing).

### 1.6 Tabs

`TabState(Id, Title, Url?, NativeContent?, SavedUrl?, Symbol, FaviconUrl?, IconAccent?, StoredIconMode?,
Placement, FolderId?, SplitGroupId?, LastActivatedAt, PositionModifiedAt?, CustomTitle?, TitleModifiedAt?,
KeepsPageLoaded, SavedTitle?, SavedFaviconUrl?, SavedIconAccent?)`

| Field | Notes |
|---|---|
| `Url` / `NativeContent` | Web page has `Url`; a native view (Settings, Getting Started) has `NativeContent(Kind, ResourceId?)`; a **Start Page** tab has neither. |
| `SavedUrl` | **Home URL** of a pinned/saved tab. `SavedTitle/SavedFaviconUrl/SavedIconAccent` remember how the home page looked so returning restores them. |
| `Symbol` + `StoredIconMode` | Icon source: `automatic` (live favicon), `pulled` (favicon pulled once and kept), `emoji` (symbol slot stores the emoji with a prefix). |
| `IconAccent` | `TabIconAccent(R,G,B)` — dominant favicon color, used for pin tint ("Website colors for pins"). |
| `CustomTitle` | Rename; otherwise page title. |
| `LastActivatedAt` | Drives cleanup, recent-tab ranking, Ctrl-Tab. |
| `KeepsPageLoaded` | **Keep Loaded**: protects the live page from ordinary unloading (still yields to real memory pressure). It does **not** exempt the tab from auto-archive. Menu: "Keep Loaded" / "Stop Keeping Loaded" (lock / lock.open). |

`TabPlacement` (sections in sidebar order):

| Placement | Title | Symbol | Durable | Folders | Splits | Collapsible | Capacity | Close policy | Palette row |
|---|---|---|---|---|---|---|---|---|---|
| `pinned` | Pinned | `pin.fill` | yes | no | no | no | 12 (grid) | `PinnedTabClose` | PinnedTab |
| `saved` | Saved | `bookmark.fill` | yes | yes | yes | yes (via Space header) | none | `SavedTabClose` | SavedTab |
| `current` | Open | `rectangle.stack.fill` | no | yes | yes | no | none | archive | Tab |

Fallback selection when the shown tab disappears: an open tab, then pinned, then saved.

`TabSurface`: `startPage`, `nativeView`, `webPage`. `NativeView`: `settings` (gear), `getting-started`;
a Space keeps at most one tab per native view.

**Dismissal rules** (`TabDismissalAction`, first match wins):

1. Durable (pinned/saved) → **unload page**, keep tab (optionally return to `SavedUrl` per close policy).
2. Start Page that is the Space's only tab → close the **window**.
3. Otherwise → **close tab = move to Archive** (reason `closed`).

Saved/pinned "Delete Tab" (destructive) archives with reason `deleted` (authorizes sync deletion).
After unloading a saved tab, its row's trailing control becomes delete (unless
"Keep saved tabs after unloading" is on — default on); delete appears only after a 600 ms hold-off so a
double tap on unload never deletes.

### 1.7 Folders and groups

`FolderState(Id, Location, Title, Symbol?="folder", Color?, ParentId?, IsCollapsed, CollapseModifiedAt?,
OrderAnchorTabId?, IsGroup=false, MadeByTidy=false)`

- Folders live in **Saved** or **Current** (child shares parent's location), nest to depth 16.
- A **group** (`IsGroup`) is a single-level folder of open tabs: no nesting, name only (no folder
  artwork), Ungroup instead of Delete, goes away when its last tab leaves. Extension/tab-group colors map
  to `TabGroupColor` (§3.4).
- Folders of open tabs disappear when emptied; saved folders stay empty.
- Moving a folder (drag between sections or "Move to Saved Tabs") carries name, color, hierarchy, contents.
- Default folder color "Slate" `#6E7A8A`.

### 1.8 Split View groups

`SplitGroupState(Id, CustomTitle?, TitleModifiedAt?, CustomIconSymbol?, IconModifiedAt?, Tint?,
TintModifiedAt?, IsCollapsed, CollapseModifiedAt?)` — membership lives on each tab's `SplitGroupId`;
card order = tab order. 2–4 members; a run shorter than 2 shows as plain tabs (membership kept for
staggered sync). Allowed in Saved and Current sections only.

### 1.9 Archive

`ArchivedTabState(Tab, ArchivedAt, Reason)`

| Reason | Filter group | Title shown | Symbol | Tone |
|---|---|---|---|---|
| `autoCleanup` | Automatically Cleaned | Automatically cleaned | `archivebox.fill` | info |
| `closed` | Closed | Closed | `xmark.circle.fill` | quiet |
| `deleted` | Closed | Deleted | `trash.fill` | danger |
| `deletedOnAnotherDevice` | Synced from Another Device | Deleted on another device | `trash.fill` | danger |
| `quickWindow` | Quick Windows | Quick Window | `timer` | quiet |
| `synced` | Synced from Another Device | Synced from another device | `icloud.and.arrow.down.fill` | info |

Archive filter menu order: All, Closed, Automatically Cleaned, Synced from Another Device, Quick Windows.

What goes to Archive: closed open tabs, Clear Other/All Tabs, auto-cleanup, deleted pinned/saved tabs,
expired/dismissed Quick Windows. Restoring puts the tab in **Current**, top of the section, out of any
folder/split, `LastActivatedAt = now`. Reopen Last Closed Tab = ⇧⌘T. Clear can be undone (window Undo,
notice "Tabs Cleared"); undo restores tabs to their former folders/splits/positions.

**Current-tab cleanup** (`CurrentTabCleanup`, per Space, default **After 12 Hours**):

| Option | Lifetime |
|---|---|
| After 12 Hours | 12 h |
| After 24 Hours | 24 h |
| After 7 Days | 7 d |
| After 30 Days | 30 d |
| Never | — |

Rule: archive every **current** tab that is not a Start Page, not the shown tab, not shown in another
window, with `now - LastActivatedAt > lifetime`. Splits aren't dissolved by maintenance. "Archive Now"
runs it immediately. Private Spaces: Never.

**Retention** (`DataRetention`, per Space/group, separately for History, Archived Tabs, Download Records;
default **Forever** for all):

| Option | Lifetime |
|---|---|
| 1 Day | 1 d |
| 1 Week | 7 d |
| 30 Days | 30 d |
| 90 Days | 90 d |
| 1 Year | 365 d |
| Forever | — |

Retention runs at launch, after sync, and every 15 minutes while active. Shortening a duration asks for
confirmation (it can delete synced records). Removing a download record never deletes the file.

**Quick Window auto-archive** (`QuickWindowArchivePolicy`, device-wide, default **After 6 Hours**):
After 1 Hour / After 6 Hours / After 12 Hours / After 24 Hours / Never (inactivity-based).

### 1.10 History

`HistoryEntryState(Id, Url, Title, FirstVisitedAt, LastVisitedAt, VisitCount)`; ≤ 5000 per Space; group
history = union of members, newest first. Never written in private browsing. History list filters:
All, Today, Past Week, Past Month; grouped by time sections; search field "Search History…";
"Clear History" (confirmation dialog; in a group it says it clears for all members).

**Time sections** (`UtilityTimeSection`, shared by History, Archive, Downloads and the Library): Today,
Yesterday, each earlier day of the past week by its weekday's name ("Thursday"), Last Week (7–13 days),
"{n} weeks ago" (2–5 weeks), then calendar months ("October"). Days count by the local calendar; a time
ahead of the clock is Today. Each running head sets a caption beside it in small caps: the day ("Dec 3"),
the day its week began, or the month's year. The head is its own row, inset in line with the rows' icons,
with a day's room above it.

### 1.11 Space templates (defaults for new Spaces)

| Template | Name | Symbol | Look | Search | Suggestions | Cleanup | Blocking | Retention | Passwords | Starting tabs |
|---|---|---|---|---|---|---|---|---|---|---|
| Ordinary | "Space N" | `square.grid.2x2.fill` | next accent's house (Crest→Sun→Meadow→Lion) | follows device default (Google) | follows default (off) | After 12 Hours | Balanced | Forever ×3 | on, sync on | 1 Start Page |
| First install | "Personal" | `person.fill` | Crest house | same | same | After 12 Hours | Balanced | Forever | on | 1 Start Page |
| Private | "Private"/"Private N" | `eyeglasses` | purple `#944CC2`, key | follows private default (DuckDuckGo) | off | Never | Balanced | Forever | off | 1 Start Page |
| Practice | "Practice" | `leaf.fill` | Crest house | — | — | — | — | — | off | 5 practice tabs (§4.17) |

### 1.12 Device-wide preferences (never synced)

`AppPreferences` defaults:

| Field | Default | UI |
|---|---|---|
| `Startup` | `ShowStartPage` (options: Show Start Page / Open Last Active Tab / Open a New Tab) | iOS: toggle "Start on new tab" (= `NewTab`) |
| `OffersTranslation` | true | Offer to translate pages |
| `AutomaticallyTranslates` | false | Translate automatically |
| `ChecksSpelling` | false | [Mac] |
| `AutomaticallyEntersPictureInPicture` | true | [Mac] |
| `PinnedTabClose` / `SavedTabClose` | `ResumeLastLocation` (other: `ReturnToSavedURL`) | Pinned/Saved tabs after closing |
| `SavedTabFaviconReturnsToSavedUrl` | false | [Mac] click favicon returns home |
| `UnloadedSavedTabsStay` | true | Keep saved tabs after unloading |
| `SplitFocusFollowsMouse` | false | [Mac] |
| `AutomaticallyShowsDeveloperToolbar` | true | [Mac] |
| `ShowsRecentTabs` | true | [Mac] Ctrl-Tab previews |
| `NewTabPosition` | `Top` (just under the New Tab row; other: `Bottom`) | Open new tabs at |
| `NewTabsJoinFolder` | false | Open new tabs in the current folder |
| `ConfirmsQuit` | false | [Mac] |
| `Palette` | `PalettePreferences.Default` (§4.1) | Search settings |
| `FloatsVideoOnAppSwitch` / `OnDesktopSwitch` | false / false | [Mac] PiP |
| `RedocksVideoOnFocus` | true | [Mac] PiP |
| `OffersTabTidying` | false | Offer Tidy for open tabs |

`LinkPreferences` defaults: `Destination = QuickWindow` (others: Most Recent Space, Chosen Space),
`DestinationSpaceId = null`, `FocusesNewTabs = false`, `FollowsMovedTabs = true`,
`OpensPeekAutomatically = true`, `PeekModifier = Option` (Option/Command/Shift), `DragsLinksToPeek = true`
[Mac], `DimsPageBehindPeek = true` [Mac], `ArchivePolicy = After6Hours`, `RemembersSpaceBySite = true`,
`CleansCopiedLinks = true` ("Super Copy"), `Routes = []`, `RememberedSites = []`.

`LinkRoute(Id, IsEnabled, Match = contains|exact ("Contains"/"Is Exactly"), Pattern, DestinationSpaceId)`.

Content blocking level, custom lists, My Filters, sites-with-blocking-off and Site Controls top actions
are device-store preferences too (§4.12, §4.11).

### 1.13 Sync (Apple: CloudKit)

Synced: Spaces (settings, branding, membership), tabs, folders, split groups, archive, history,
supported preferences. Not synced: password values (separate per-Space iCloud Keychain switch), private
browsing, Quick Window/Peek state, device appearance, search providers, ad-blocking settings, palette
learning. Conflict on first sync pauses with "Choose which copy to keep" → "Use This Device" /
"Use iCloud" (confirmation "Replace iCloud with This Device" / "Replace This Device with iCloud").
Per-field timestamps (`*ModifiedAt`) merge independently; deletions need explicit-deletion evidence.

---

## 2. Layout and design

### 2.1 Design tokens

**Spacing** (`CrestSpacing`): xxs 2, xs 4, s 8, m 12, l 16, xl 20, xxl 24, section 32.

**Radii** (`CrestRadius`): compact 8, control 12, card 16, panel 24. Page card 13 (no window corner to
follow). Address field and sidebar layers: computed (§2.5).

**Layout** (`CrestLayout`): hairline 1, focus ring 3, glass icon button diameter 44, pinned accent
border 2, pointer hit target 28, touch hit target 44, sidebar row height **44 touch / 40 pointer**,
button height 44 (large 54) touch / 34 (50) pointer.

**Opacity roles** (`CrestOpacity`, applied to `primary`/ink unless stated):

| Role | Value | Role | Value |
|---|---|---|---|
| hover | 0.08 | selection wash | 0.13 |
| selectedBorder | 0.10 | selectedTabPaper (white sheet) | 0.80 |
| selectedPinTint | 0.30 | darkSelectionLift (white) | 0.10 |
| darkSelectionBorder (white) | 0.18 | chromeSurface | 0.055 |
| border | 0.12 | windowOutline | 0.14 |
| scrim | 0.28 | dropSlot | 0.035 |
| dropIndicator (paper) | 0.72 | progressTrack | 0.25 |
| disabledGlyph | 0.5 | disabledControl | 0.42 |
| unfocusedChrome | 0.5 | statusSurface | 0.35 |
| prominentStatusSurface | 0.6 | statusFill | 0.18 |
| paperShadow | 0.16 | interactionSelectionShadow | 0.08 |

**Elevation** (`CrestElevation`, color black unless noted; opacity / blur radius / x,y):

| Role | Values |
|---|---|
| control | ink `#172238` 0.18 / 2 / 0,1 |
| lifted | 0.25 / 4 / 0,2 |
| handle | 0.30 / 3 / 0,1 ; held 0.40 / 6 / 0,3 |
| card (sidebar widget) | 0.16 / 8 / 0,3 |
| panel (flyouts, bars, notices) | 0.16 / 14 / 0,6 |
| dragged | 0.22 / 10 / 0,5 |
| page (page card) | 0.11 / 7 / 0,2 |
| floatingPage (Peek) | 0.32 / 24 / 0,12 |
| floatingSidebar | 0.30 / 28 / 8,8 |
| window (setup preview) | ink 0.42 / 30 / 0,18 |

**Typography** (`CrestTypography`): display face Allo (rounded, heavy) for titles/buttons/caps labels;
system sans (use Roboto/Inter) for body. Caps label Allo 12 heavy with tracking; section heading Allo
headline heavy; page title Allo 24; section title Allo 17; touch control glyph 17 medium; compact control
glyph 13 semibold; supporting body 14; label 13 semibold; note 12; lead 20 medium. Sidebar body text:
**17 touch / 13 pointer**, captions 12 / 10. All scale with system font size.

**Brand palette** (Crest-authored chrome only; Spaces are user-colored):

| Name | Hex | Name | Hex |
|---|---|---|---|
| ink | `#172238` | crest blue (actions) | `#2B6CC4` |
| slate | `#2B3A5C` | butter | `#F2C14E` |
| charcoal | `#28251F` | coral | `#E9604B` |
| cinder | `#181612` | sky | `#62A9D8` |
| cream | `#FBF5E6` | sage | `#8DBF9A` |
| paper | `#FFFDF7` | gold (caps labels) | `#8A6A22` |
| parchment | `#F6EEDB` | hairline | `#EADFC6` |

Semantic roles light / dark: accent `#2B6CC4` / `#4F8EE0`; accent text `#225CAC` / `#7AAAEB`; primary
action fill `#2B6CC4` both; canvas cream / cinder; surface & flyout paper / charcoal; text ink / paper;
caps label gold / butter; line hairline 100% / paper 22%. Status: danger `#B23225`/`#EE6A5C`, warning
`#8A5A08`/`#ECBE5C`, success `#2F7042`/`#86C48E`; warning/danger fills at 18%.

**Motion** (`CrestMotion`; every animation is dropped or replaced by a 0.15 s fade under Reduce Motion —
on Android honor `ANIMATOR_DURATION_SCALE` / "Remove animations"):

| Role | Duration (s) | Curve |
|---|---|---|
| press feedback | 0.10 | easeOut |
| hover / surface | 0.10 | easeInOut |
| collection insert/remove/reorder | 0.17 | snappy |
| disclosure (folder/section expand) | 0.16 | snappy |
| navigation / selection of destination | 0.20 | snappy |
| chrome show/hide | 0.20 | smooth |
| sidebar dock↔float morph | 0.21 | smooth (dock approach 0.16, attach 0.12, retreat 0.22) |
| floating pane / toolbar | 0.18 | smooth / snappy |
| dismissal | 0.14 | easeOut |
| loading progress fill | 0.18 | smooth |
| Space swipe settle | 0.28 | snappy, no bounce |
| address swap on Space change | out 0.10 easeIn; in 0.28 spring bounce 0.25, delayed 0.07 |
| reload→stop symbol delay | 200 ms before showing stop |
| Peek entrance | 0.20 spring bounce 0.2 (user setting default 240 ms) |
| Peek dismissal | 0.16 snappy |
| Peek ↔ link menu | 0.26 smooth |
| content reveal (first paint) | 0.12 easeOut |
| color pop (color well) | 0.30 spring bounce 0.3 |
| style change (icons↔dots, etc.) | 0.25 easeInOut |
| utility fan reveal | 0.30 smooth, extra bounce 0.05 |
| long-press recognition | 0.5 s |
| entrance scale | starts at 0.8, grows while fading in |
| boundary shake (swipe past last tab) | 0.30, reach 10 pt |

### 2.2 Window classes and page frame

| Class | Width | Sidebar | Page | Settings | Lists (Archive/History/Downloads) | Peek arrangement |
|---|---|---|---|---|---|---|
| Regular (iPad) | >= 600 dp | docked beside page (or floating when hidden) | rounded card | opens as a browser tab (native view) | inline in sidebar (utility fan switcher) | canvas (floating card) |
| Compact (iPhone) | < 600 dp | full-screen **tab viewer**; optional floating sidebar | full screen, borderless | sheet | sheets | sheet (fills safe area) |

Regular window fit: page keeps >= 320 dp (`minimumDetailWidth`); if docking the sidebar would leave
less, the sidebar floats over the page instead. Sidebar width: default **240 dp** on iPad
(`defaultRegularSidebarWidth`, persisted under `crest.sidebar.width.ipad`), clamped to
**164–380 dp** (`BrowserChromeLayout`; Mac ideal 289). Resize handle: 16 dp hit width, overlaps page by 8,
indicator 2×46 dp at 28% when active, accessibility step 20 dp.

Page frame (`BrowserChromeAppearance`): window border width default **8 dp**, range 0–10 dp; **0 =
Borderless** (page runs to window edges, corner 0). Framed page insets: top 8, bottom 8, the edge away
from the sidebar 8, the edge touching a docked sidebar 0. Page corner radius 13 dp (concentric
`windowCorner - border` on Mac). Page card shadow = `page` elevation. A 1.5 dp brand seam scales with
border width. The area around the card is the Space's sidebar background (the whole window wears the
Space color). Compact docked page is always borderless. Sidebar may be on the left (default) or right.

### 2.3 Regular (iPad) sidebar anatomy, top to bottom

Screenshot reference: `Documentation/Images/devices.png` (left device).

1. **Navigation strip** (touch metrics): height 48, leading/trailing insets 14, control 44×44, spacing 2,
   glyph 17 medium. Order: **Back** (chevron.left; long-press = history menu) · **Forward** ·
   **Reload/Stop** (arrow.clockwise / xmark; reload menu control 28 wide; on local dev URLs long-press
   offers "Reload (Ignore Cache)" and "Clear Cookies and Reload") · **Page Actions** (`ellipsis.circle`,
   opens Site Controls; wears a warning dot 7 dp when a pop-up was blocked and a numeric badge for new
   downloads).
2. **Address field** (horizontal inset 8, bottom gap 4): height 44 (grows with content), padding 12,
   content spacing 8, corner = layer radius (default 14). Leading glyph `lock.fill` (secure) or
   `magnifyingglass`; address shown per "Address" setting — default **two lines: host over path**
   (`northstar.studio` / `/monday`), or one line, or site only. Editing ring: 1 dp Crest-blue at 70%
   (or Space accent if "Accent outline while editing"). Clear button (xmark.circle.fill, 15 medium) while
   editing. **Loading fill**: Space accent at 55% opacity sweeping left→right with progress (min 4%).
   Background: device material + accent at `fill × 0.4`; border accent at `border` intensity.
   Tap → command palette grows out of the field (matched-geometry morph, card 26 radius).
   The field keeps naming the page on screen until the next page loads; an address the user typed
   shows at once (#1849).
3. **Space switcher** (touch "scrolling segments"): capsule track 48 high, padding 3, segments fill the
   width, min segment 52 wide (smallest 44×42), overflow arrows 44 wide, crest icon 30 dp (lock badge 7),
   inset 12 horizontally, 6 from chrome above. Tones over a dark sidebar: well black 22%, group outline
   white 9%, selector white 22%; over a light sidebar: well 7%, group 40%, selector 85%. "Dots" display:
   7 dp dots (ring 1.5) at opacity 1 (shown) / 0.45 (same group) / 0.18 (others), segment 26 wide.
   Fit-to-strip auto-scales icons 30–100% in 5% steps before scrolling. Swipe/scroll on it or on the
   pager to change Space; long-press a Space for Move Left / Move Right; drag to reorder.
4. **Space pager** — horizontally paged per Space (pages slide when switching unless "Animate pages
   when switching Spaces" off → fade). Each page:
   - **Pinned grid**: padding 8 horizontal, 10 vertical. Tiles 47 dp tall (×tab size, min 44 touch),
     min width 44 touch (36 base × scale), gap 8 × scale × spacing (min 2). Columns: automatic = balanced
     rows with max `round(4 / tabScale)` (≤6) columns → e.g. 5 pins = 3+2; "One per row" = 1 column;
     "Stretch pins to fill the row" lets a short last row share full width. Tile shows the favicon on a
     plate; resting on device material; selected = white paper over the site color + 30% site tint +
     2 dp accent border. Pins shared by a Sub-Space group stay still while paging between members.
   - **Space header** (row height = tab row height): leading 8 / trailing 4 padding, outer inset 8,
     hover surface radius 8. Content: crest icon 22 dp (swaps to a disclosure chevron 10 pt on hover/
     collapse), Space name `callout` semibold, `lock.fill` if locked, spacer, **"…" Space actions** (44 hit,
     glyph 17). Tapping the name **collapses/expands the Saved section**. Actions menu: New Tab, New Window,
     New Folder, Collapse All Folders, Tidy Open Tabs (if enabled), Show History, Passwords, Close Private
     Tabs (private only), Settings, Clear Other Tabs, Clear All Tabs.
   - **Scrolling tab list**: Saved section (rows + saved folders + saved splits) → **divider** with
     trailing **Clear** button (and Tidy) → **"+ New Tab" row** → Current section (rows, folders, groups,
     splits). Divider: inset 16 horizontal, 22 vertical (touch); Clear target 44 dp, gap 8. Section end
     bands 28 dp (drop targets).
     **Selected tab at the edge** [Mac, #1822, #1831]: while the selected tab's row (or the split
     holding it) is scrolled out of view, the selection waits at that edge of the list as a chip with
     the tab's icon and an up/down arrow; clicking it scrolls the row back (inside folders and splits
     too). It replaces the arrow that showed more tabs. The Mac highlight also glides between rows and
     into pins (#1834); that motion is Mac-only.
     Next Tab / Previous Tab scroll the list to keep the selected tab in view (0.13, Mac and desktop).
     The highlight's glide between tabs can be turned off: Appearance > "Animate the highlight when
     switching tabs" (0.13).
5. **Sidebar widgets** (above bottom chrome): Now Playing card (§4.15); vertical page control when
   several widgets.
6. **Bottom chrome** (height 60; bottom inset 8 when docked, 6 when floating): two Liquid-Glass
   capsules — leading **[Sidebar toggle][+ New Tab]**, trailing **[Private Browsing (glasses, tinted
   with accent when on)][Archive (inline: also the switcher for Archive/History/Downloads; wears the
   new-download badge)][Settings (gear)]**. Buttons 44 dp ideal, narrow to 32 dp; capsule padding 4; if
   too narrow everything merges into one capsule. Toggle title: "Hide Sidebar" / "Dock Sidebar" /
   "Undock Sidebar", icon `sidebar.left`/`sidebar.right`.

Hidden sidebar (regular): page fills window; sidebar reappears as a **floating card** over the page
(shadow `floatingSidebar`), via the toggle, ⌘S, or an edge swipe from the sidebar's edge. Selecting a tab
in a floating sidebar over a narrow window dismisses it. A sidebar being hidden after a Space shortcut
stays out 1.2 s.

### 2.4 Shared sidebar layer geometry

- Every top-level layer (address field, pinned tiles, rows' selection/hover, folders, splits, New Tab
  hover, drag previews) sits **8 dp** (`layerInset`) from the sidebar's left/right edges.
- Containers (folders, splits) pad their contents **4 dp** on all sides; each nesting level indents 4;
  folder child content indent 16; folder header spacing 7; containers keep 2 dp above/below.
- Top section gap (address → pins) 8 × spacing factor (min 2); pins → header 6 × factor (min 2).
- Sub-Space rows indent 28 in any list of Spaces.
- Row separation: 2 × spacing factor; with "Color borders: All tabs" never < 2.

### 2.5 Tab shape, size and corner rules

- **Corner radius setting** (device): default **10**, max 40. Presets: **Square 0, Soft 6, Round 10,
  Capsule 40** (preset matches within ±0.5).
- **Layer corner** at nesting depth d (0 = top level):
  `capsule = rowHeight/2`; `outer = min(r + min(r, 4), capsule)`;
  `corner(d) = max(min(r, capsule), outer − 4·d)`. With defaults on touch (row 44): top-level 14,
  inside one folder 10, deeper 10. Capsule preset → every row a pill (22).
- **Tab size** (`tabScale`): default 1.0, range **0.6–1.4 step 0.1**; slider labels 0.6 Thin, 0.8
  Compact, 1.0 Default, 1.2 Comfortable, 1.4 Large. Row height = `max(44, 44 × scale)` on touch (so touch
  rows never shrink below 44; pointer: `max(24, 40 × scale)`); text/icons scale half as much
  (`1 + (scale−1)/2`). Pins: height `max(44, 47 × scale)` touch.
- With accessibility text sizes a touch row grows to >= 56.
- **Spacing**: None 0 / Tight 0.5 / **Default 1** / Relaxed 1.5 (multiplies gaps, not row height).

### 2.6 Tab row anatomy (touch)

- Leading inset 12, content spacing 4, favicon slot 20 wide (favicon 18 dp, corner 20% of size, min 2;
  SF symbol fallback 17 medium; emoji at 82% of size), title 17 regular, trailing control 44×44 (glyph 14
  medium) always visible on touch, close glyph at 65% opacity unless selected. Trailing control:
  **× close** for current tabs, **– unload** for pinned/saved, then **trash delete** once unloaded.
- Saved tab away from its home URL shows a 14-dp wide "/" indicator (rounded 13 medium, tertiary) before
  the title; **double-tap it** to "Return to Saved URL".
- Selected row: sheet of white paper `#FFFDF7` at 80% (range 50–100%) with ink text (style "White"), or
  device material (style "Material", dark glass lifted by white 10% + 18% white border). Border clear
  unless "Accent outline on selected tabs" or "Color borders: All tabs" (then Space accent, 1 dp).
- Hover (pointer): primary 8% mixed toward accent by "Hover tint".
- Unloaded tab (no live page) when "Dim unloaded tabs": saturation 0.3, opacity 0.5.
- Status badge on favicon corner (13 dp, mark 7, hit 18) or replacing the icon: playing, muted,
  sharing; optional audio visualizer (24 bars, 12–60% height) across the row.
- Drag lift scale 1.04; dragged source fades to 42%; insertion indicator 2 dp.

### 2.7 Folder header and split rows

- Folder header (touch): icon column 20 (glyph 17 medium; animated 3-D folder artwork in folder color —
  front face +12% white highlight, ±30° door tilt on open), title, tab count (default shown), trailing
  inset 18, "…" actions. "Icon Only Folders" shows the custom icon without artwork. "Tint Folder Title"
  draws a semibold title in the folder color darkened 32% (light) / mixed 27% toward white (dark).
  Folder container surface: folder color at the Space's "Folder colors" intensity, optional color border.
- Split group in sidebar: one container (padding 4) with a header showing up to 3 member favicons (glyph
  20 touch) and member rows stacked with 2 dp spacing; drag the header to move the whole split, a row to
  pull one tab out.

### 2.8 Compact (iPhone) layout

Screenshot references: `devices.png` (right), `spaces.png`.

**Tab viewer** (the sidebar as a full screen, Space banner background edge-to-edge):
1. Space switcher capsule at top (as §2.3 item 3).
2. Space pager (pinned grid, Space header, tab list) — same components as iPad.
3. Bottom chrome: trailing capsule [Private][Archive][Downloads][Settings] (in compact the lists open as
   **sheets**, so Downloads gets its own button). Code also places a leading [+ New Tab] capsule when the
   Space's actions are shown; the `spaces.png` render shows only the trailing capsule, with "+ New Tab" as
   the list row. The navigation strip and address field are not shown in the tab viewer.

**Page view** (page presented over the tab viewer with a zoom transition from the tapped row; page is
full-screen, edge-to-edge, borderless):
- **Bottom toolbar** (height 56; padding 10 horizontal / 6 vertical; spacing 8; symbols 16 semibold), in
  order: **[Back/Forward]** glass group (`MobilePageHistoryControls`; screenshot shows Back only when
  Forward is unavailable) · **Address capsule** (flexible) · **[Tabs]** glass button
  (`square.on.square`, opens tab viewer).
- **Address capsule**: min height 48, capsule shape, horizontal padding 14, item spacing 8, Liquid Glass
  interactive. Contents: **Page Actions "…"** (30×36, opens Site Controls sheet) · **Translate** button
  (44 wide, springs in when a page offers translation; tap = options, long-press = translate now) ·
  **address text** (host; per "Address" setting) · optional **Save Password** key (28×36) · **Reload/Stop**
  (30×36 + menu 22×36). While editing: leading lock/magnifier (20 wide), clear (28×36). Loading fill =
  accent tint 55% sweeping with progress. Long-press on the address = New Tab.
- Tap the address → **command palette rises from the bar** (its card morphs from the capsule; best
  match sits just above the field). Start Page tabs show the palette inline instead.
- Split View: favicon "bubbles" either side of the capsule stand for neighbor cards (§4.7).
- "Hide Toolbar" (Site Controls action) collapses the toolbar to a **domain chip** (36 dp tall, padding 14,
  44 hit) that restores it.
- Find bar floats above the toolbar (gap 14, side padding 10).

**Gestures (compact)**: vertical swipe on the address capsule moves between page and tab viewer
(threshold 64 dp, vertical dominance 1.2); horizontal swipe on the bar steps through the Space's tabs
(recognition 12 dp, horizontal dominance 1.35, commit at 50% travel; past the last tab the bar shakes;
in a split it steps card by card first); edge swipe on the page = back/forward (edge band 24 dp, commit
96 dp or 800 dp/s, follow ratio 0.6); swipe the Space picker to change Space; touch-and-hold rows for
menus; touch-and-hold a link for Peek.

**Optional floating sidebar** ("Allow floating sidebar", default off): instead of the full-screen tab
viewer, a narrow window can float the sidebar over the page (swipe from the sidebar's edge).

**Start Page** (empty tab): background = Space banner (compact) or clear (regular); content max width
620 (compact) / 820 (regular), padding 24 / 40, spacing 22 / 28, app mark 48 dp, embedded command palette
field, private notice when private. Scrolls under the keyboard on compact; tap outside dismisses keyboard.

### 2.9 Command palette layout

Card max width 720, corner 26, card padding 24, scrim black 18%; search field min height 68; result area
max height 390 (min 82 in overlay); rows 54 dp, spacing 6, section header 17 (gap 6), section spacing 16,
outer padding 28, content padding 14; row icon container 34 (favicon 20, symbol 16, intent symbol 18,
icon plate 8% fill); selected row: accent wash 22% + 45% border (or paper sheet unless "Space accent in
command palette"); resting row 4.5%; keyboard shortcut chips 20 high, padding 6, radius 5, 7% fill;
provider chip row 44 (chip icon 14 on 20 plate). Field ↔ palette morph content scale 0.97.
Regular: overlay card centered over the window (top margin 10). Compact: rises from the address bar.

### 2.10 Site Controls layout

| Metric | Popover (wide iPad) | Sheet (iPhone, narrow iPad) |
|---|---|---|
| width | 320 | screen |
| padding / section spacing | 12 / 6 | 14 / 12 |
| header favicon | 28 | 40 |
| top action tiles (4) height / glyph | 46 / 16 | 66 / 21 |
| toggle tiles height / columns | 34 / 2 | 92 / 3 (symbol over title) |
| ads & trackers card height | 34 | 56 |
| value row height | 32 | 48 |
| fonts | 13 row / 11 detail | body / footnote |
| presentation | popover under the control, keeps root height | sheet, detents medium + large, drag indicator |

### 2.11 Other component metrics

- Peek link menu (iPhone): width 250, rows 44, padding 16, bottom inset 20.
- Drag previews: row 220×40, pinned 52×52, page card 240×160.
- Icon picker popover content width 284, cells 44, 4 visible rows; emoji variant grid 3 columns.
- Folder color picker: 246 wide, 6 columns of 28 dp swatches (20 dp circles), custom color picker below.
- Space palette presets grid: adaptive 64 dp columns, gap 6, swatch 24 tall radius 6, accent dot 10 at
  inset 7, caption2 title.
- Find bar: regular max width 440, padding 12, top 12.
- Settings app-icon grid: adaptive 78 dp, icons 58 dp.

---

## 3. Crest Studio and Appearance

### 3.1 Space look model

`SpaceBranding(Colors, BannerPattern, BannerStrength, ReadabilityFade, KeepsControlsReadable, ThemeMode,
GradientAngle, TextureStrength, IconStyle, SymbolColor?, Crest, RenderingVersion, FolderColorIntensity,
TextColorMode, HasCustomAppearance?, GradientKind?, SymbolGradient?, ColorGradients?)`

| Field | Meaning / range |
|---|---|
| `Colors` | Palette slots: **0 Background** ("The sidebar behind your tabs"), **1 Accent** ("Selected tabs, pins, the address field and the Space picker"), **2 Pattern** ("The pattern's last band and the gradient's end"). |
| `ColorGradients` | Per slot, extra colors the slot's first color runs into (`BrandGradient(Colors, Kind?, Angle)`), up to 2 extra. |
| `ThemeMode` | `Banner` (solid/pattern sidebar) or `Gradient` (all colors as one gradient; kinds Linear/Radial/Angular, `GradientAngle`). |
| `BannerPattern` | Solid, Split, Bands, Diagonal, Chevron, Quartered, Stripes, Checkered, Lozenges. |
| `BannerStrength` | 0–1 "Intensity": opacity of the colors over the window background (houses 1.0). |
| `ReadabilityFade` | 0–1: black (light text) or white (dark text) overlay at `min(fade × 0.55 [+0.1 if high contrast], 0.7)`; houses 0.45. |
| `TextureStrength` | 0–1 film grain; grain at full = 38% opacity, tile 512 pt, 1 speck / 24 pt². |
| `FolderColorIntensity` | 0–1, how strongly folders show their color (houses 0). |
| `TextColorMode` | Automatic (APCA, below), Light, Dark, System (follow device). |
| `IconStyle` | `SimpleSymbol` (SF Symbol/emoji in `SymbolColor`) or `LayeredCrest` (heraldic crest). |
| `Crest` | `SpaceCrest` (backplate shape, field division, ordinary/band, trim/border, charge/emblem, 6 color indices, finish Flat/Sheen/Embossed, depth None/Soft/Lifted/Figure, scales). |

**How the look is drawn** (sidebar and whole-window background):
`windowBackground` → Space colors (solid Background fill or pattern/gradient) at `BannerStrength`
(≥ 0.85 when Reduce Transparency) → readability fade overlay → grain at `TextureStrength × 0.38`.

**Text tone (contrast rule)**: unless overridden, compute APCA lightness contrast of white and of black
text against every *painted* color (solid sidebar: the Background slot and its gradient; pattern: all
slots; gradient theme: all colors), each rendered as
`(c·strength + window·(1−strength))·(1−o) + toward·o` with `o = min(fade × 0.55, 0.7)`, window gray 0.12
(dark) / 0.93 (light), `toward` = 0 under light text, 1 under dark. Pick the tone whose *weakest*
contrast is higher (ties → light). The **Accent never affects** sidebar text. The sidebar then renders
its subtree in that color scheme (light text = dark scheme).

**Dark-mode dimming** [Mac setting "Dim Space colors in dark"]: each color moves toward a charcoal tint of
its hue (brightness 0.08–0.12, 80% saturation); fade eases out; tone recomputed.

**Where the Accent goes**: selected-pin border (2 dp) and paper tint, selected-tab outline (optional),
colored borders, pin fill/glow, hover tint, address field fill/border/editing ring/loading fill, Space
picker, private-browsing button tint, download badge, command palette selection (optional). Device
setting **"Follow Space accent"** (default on) — off lets the user pick one custom color applied to tabs,
pins and address field on every Space.

**Pins' color**: with "Website colors for pins" (default on) a pin's accent is its favicon's dominant
color (`IconAccent`); otherwise the Space accent. A pin icon gets a contrasting plate if its colors fall
below lightness contrast 1.5 or perceptual distance 0.15 from its tile.

**Device material** (layers above the sidebar base: pins, selected tab on Material style, folders,
splits, address field, widgets): Ultra Thin / Thin / **Regular** / Thick / Ultra Thick; "Material
color" (surface tone) **Automatic** (follows Space tone) / Light / Dark / System. Android: translucent
surfaces (`RenderEffect` blur on API 31+, else solid surface at ~85%).

### 3.2 The thirteen color sets ("Presets")

`BrowserSpacePalette.all` — one tap sets Background + Accent (+ texture), keeps the Space's crest (which
re-colors to the Space colors). Background runs top→bottom (90°) unless noted.

| # | Name | Background (gradient) | Accent | Angle | Texture |
|---|---|---|---|---|---|
| 1 | Crest | `#172238` → `#2E4B68` → `#5A9BC8` | `#F2C14E` | 75° | 0 |
| 2 | Blossom | `#FED0DC` → `#FFD8C6` | `#C76174` | 90° | 0 |
| 3 | Lagoon | `#C0EDDF` → `#BAE7F5` | `#0089A0` | 90° | 0 |
| 4 | Lilac | `#DFD4F8` → `#CCDFFF` | `#8168BE` | 90° | 0 |
| 5 | Linen | `#F6E5CF` → `#FDDDCF` | `#BF6E3E` | 90° | 0.5 |
| 6 | Sunset | `#F6886C` → `#F3AE58` | `#FFF7EB` | 90° | 0.2 |
| 7 | Ocean | `#359BD9` → `#36BABA` | `#DFFCFD` | 90° | 0 |
| 8 | Orchid | `#A563D1` → `#DF6AA6` | `#FFF0FD` | 90° | 0 |
| 9 | Citrus | `#B4DB68` → `#EDDA63` | `#34622A` | 90° | 0 |
| 10 | Midnight | `#17274B` → `#362B60` | `#B4D5F8` | 90° | 0.2 |
| 11 | Forest | `#0A3723` → `#004442` | `#B9DDB1` | 90° | 0.25 |
| 12 | Ember | `#52151A` → `#6F1B0D` | `#F3C898` | 90° | 0.35 |
| 13 | Plum | `#411A3E` → `#3F2B5F` | `#EBCCE8` | 90° | 0 |

Families: Crest's own, light pastels (2–5), clear brights (6–9), deep tones (10–13). Picker: grid of
cards, each a mini sidebar swatch in the Background with an Accent dot. Applying sets
`HasCustomAppearance = true` and switches the crest to follow Space colors.

### 3.3 Templates ("houses") and scheme

A template sets icon + colors together ("A template sets the icon and colors together."). Gallery groups:
**Simple** (bold rounded figure on a soft shape) and **Heraldic** (full arms), plus the modern scheme.
All houses: Banner mode, Solid pattern, strength 1, readability fade 0.45, keeps controls readable,
text Automatic, folder intensity 0; Background/Accent run at 90° unless noted. Crest artwork layers:
field = Pattern color, figure/border/band = Accent, second field + edge = Background.

| House | Style | Background | Accent | Pattern | Crest (shape · figure · trim) | Texture | App icon |
|---|---|---|---|---|---|---|---|
| Crest | Simple | `#172238`→`#2E4B68`→`#5A9BC8` @75° | `#F2C14E` | `#E9604B` | Soft Shield · Bright Star | 0 | default |
| Moon | Simple | `#1E2945`→`#2F4E7E` | `#FBF5E6` | `#5A9BC8` | Round · Moon | 0 | default |
| Summit | Simple | `#FBF5E6`→`#F6E0A0` | `#172238` | `#F2C14E` | Soft Hexagon · Chevrons | 0 | default |
| Lens | Simple | `#EEF5EA`→`#CBE2CF` | `#172238` | `#8DBF9A` | Ribbon · Lens | 0 | default |
| Spark | Simple | `#2A1E3A`→`#59304F` | `#F2C14E` | `#E9604B` | Round · Spark | 0 | default |
| Grove | Simple | `#1E2B22`→`#3E5C43` | `#FBF5E6` | `#8DBF9A` | Soft Shield · Sprout | 0 | default |
| Winter | Heraldic | `#32424F` | `#B9DEEE` | `#4D5D6B` | French Shield · Direwolf · Line | 0 | CrestWinter |
| Lion | Heraldic | `#6E1724`→`#4E0E2E` | `#EBC669`→`#E09A46` @45° | `#8F363E` | Shield · Lion · Double Line, Sheen, Lifted | 0 | CrestLion |
| Storm | Heraldic | `#1F2E47`→`#214D62` | `#DEB866` | `#384863` | Hexagon · Stag · Double Line | 0.35 | CrestStorm |
| Dragon | Heraldic | `#37120D`→`#6C0B04`→`#A63C00` | `#FBD26B` | `#532B25` | Shield · Dragon · Line, Lifted | 0.4 | CrestDragon |
| Meadow | Heraldic | `#1E5B34`→`#457740` | `#F6C79A` | `#3D784F` | Round · Rose · Laurel | 0.2 | CrestMeadow |
| Iron | Heraldic | `#1A2024`→`#1D3538` | `#E1B85C`→`#69AF97` @45° | `#32393E` | Octagon · Kraken · Beaded, Embossed | 0.5 | CrestIron |
| River | Heraldic | `#005494`→`#00829C` | `#DBEBF3` | `#2672B7` | Banner · Fish · Line, 6 bars | 0 | CrestRiver |
| Sun | Heraldic | `#A73A1B`→`#C06420`→`#CA883E` @160° | `#F9D46B` | `#C9593B` | Round · Sun · Sunburst | 0.45 | CrestSun |
| Vigil | Heraldic | `#17181B` | `#E4DDD0` | `#2F3034` | Seal · Raven · Double Ring | 0.3 | CrestVigil |
| Neutral (scheme) | Modern | `#565656` diagonal at 0.15 strength over window bg (≈#333 dark / #E5E5E5 light), no fade | symbol `#969696` | — | no crest, simple symbol | 1.0 | — |

The README's "thirteen color sets" are §3.2 (verified in `studio.png`); the 15 houses + Neutral are the
icon/template gallery.

### 3.4 Other color tables

**Tinctures offered in color wells** (`Tincture`, named): Ink `#14263B`, Indigo `#4A4094`, Ocean
`#386BA3`, Sky `#59A8D6`, Teal `#1F7D85`, Sage `#638F6B`, Gold `#E0AB40`, Ember `#D94533`, Rose `#B8406B`,
Sand `#D1B88F` (plus the house tinctures listed in §3.3).

**Folder colors** (`BrowserFolderColorPalette`, 11 + Custom): Slate `#6E7A8A` (default), Ink `#14263B`,
Indigo `#4A4094`, Ocean `#386BA3`, Sky `#59A8D6`, Teal `#1F7D85`, Sage `#638F6B`, Gold `#E0AB40`, Ember
`#D94533`, Rose `#B8406B`, Sand `#D1B88F`.

**Tab-group colors** (Chrome extension API mapping): grey `#8F8F94`, blue `#0A85FF`, red `#FF453B`,
yellow `#FFD60A`, green `#30D159`, pink `#FF385E`, purple `#BF59F2`, cyan `#63D1FF`, orange `#E86E3B`.

**Settings destination tiles** use brand colors in rotation (crest blue, sky, butter, coral, sage).

### 3.5 Crest Studio (Space → Appearance page)

Layout (see `studio.png`): header (crest + name + "…" menu with Reset Appearance, Artwork Credits) →
group crests row with "+" (add Sub-Space) → tabs **Appearance | Browsing | Privacy | Passwords** →
**stage**: large crest on the Space's own background with **Shuffle** / **Undo** buttons and the color
wells → sections:

1. **Templates** — house gallery (Simple, Heraldic) + Neutral. Footer "A template sets the icon and
   colors together."
2. **Colors** — two wells **Background** and **Accent** (each one color or a gradient of up to 3; color
   wheel with brightness and texture; tap a well for templates' tinctures or custom) + **Presets** grid
   (the 13 sets).
3. **Icon** — segmented **Crest | Symbol | Emoji**. Crest: house crests ("SIMPLE", "HERALDIC" caps
   labels). Symbol: searchable SF Symbols catalog. Emoji: emoji picker ("Choose an emoji"). Monogram
   (1–2 letters, Serif/Sans) is a crest emblem option.
4. **More Customization ›** (pushes a page with a back chevron "Appearance"):
   - **Sidebar**: pattern choices (56×48 previews, radius 8) for the 9 patterns + Gradient; sliders
     **Intensity**, **Readability fade**, **Folder colors**, **Texture** (None→Full); **Text** segmented
     Automatic / Light / Dark / System.
   - **Crest** (only for crest icons) steps: Shape (15 backplates), Field (11 divisions: Plain, Vertical,
     Horizontal, Diagonal, Chevron, Quartered, Crossed, Wedges, Bars, Stripes, Checks), Band (13
     ordinaries), Emblem (heraldic figures or Icon), Border (9 trims), Finish (Flat, Shadow, Sheen,
     Embossed). Crest part colors: Field, Second field, Band, Emblem, Border, Edge ("Use Space Colors").
     On iPhone the steps are a list showing each choice; tap to open.

Shuffle suggests a new crest in the templates' colors; Undo steps back through edits. Changes animate by
blending looks (colors mix; non-mixable parts switch at 50%).

### 3.6 Device Appearance settings (Settings → Appearance)

Live preview at top (sidebar + page sample). "On page" rows are shown directly; the rest wait under
**More Customization**. Each changed row has its own reset; "Reset All" at the bottom.

| Group | Setting | Options (default **bold**) | Page? |
|---|---|---|---|
| Space icons | Space icons | **Icons**, Dots | page |
| Space icons | Fit Space icons to sidebar | **on** | more |
| Space icons | Space icon size | 30–150%, step 5, **100%** | more |
| Window | Window border | 0–10 pt, **8**; 0 reads "Borderless" | more |
| Window | Material | Ultra Thin, Thin, **Regular**, Thick, Ultra Thick | more |
| Window | Material color | **Automatic**, Light, Dark, System | more |
| Window | Sidebar on right | **off** | page |
| Window | Follow Space accent | **on** (off → custom color picker) | page |
| Window | Animate pages when switching Spaces | **on** | page |
| Page | Default page zoom | 50, 67, 80, 90, **100**, 110, 125, 150, 175, 200, 250, 300 % | page |
| Tabs and pins | Corner radius | Square 0, Soft 6, **Round 10**, Capsule 40 (+ fine slider) | page |
| Tabs and pins | Tab size | 0.6–1.4 step 0.1, **1.0** | page |
| Tabs and pins | Spacing | None, Tight, **Default**, Relaxed | page |
| Tabs and pins | Pin layout | **Balanced rows**, One per row | page |
| Tabs and pins | Stretch pins to fill the row | **off** | more |
| Tabs and pins | Color borders | **Selected**, Pins, All tabs | more |
| Tabs and pins | Accent outline on selected tabs | **off** | more |
| Tabs and pins | Selected tab | **White**, Material | more |
| Tabs and pins | Selected tab opacity | 50–100%, **80%** ("Opaque" at 100) | more |
| Tabs and pins | Tint selected pins | **on** | more |
| Tabs and pins | Website colors for pins | **on** | page |
| Tabs and pins | Dim unloaded tabs | **on** | page |
| Tabs and pins | Pinned fill | 0–100%, **0** (None→Strong) | more |
| Tabs and pins | Selected tab glow | 0–100%, **0** | more |
| Tabs and pins | Hover tint | 0–100%, **0** (Neutral→Accent) | more |
| Tab status | Status | **Badge**, Replace Icon | page |
| Tab status | Audio visualizer | **on** | more |
| Address field | Color fill | 0–100%, **0** | more |
| Address field | Border | 0–100%, **0** | more |
| Address field | Address | **Two lines**, One line, Site only | page |
| Address field | Accent outline while editing | **off** | more |
| Address field | Animate into command palette | **on** | more |
| Address field | Space accent in command palette | **off** | page |
| Address field | Super Copy (clean copied links) | **on** | page |
| Address field | Copy URL button (sidebar, top bar and Split View cards; not on phones) | off | page |
| Folders | Icon Only Folders | **off** | page |
| Folders | Tint Folder Title | **off** | more |
| Folders | Always show folder highlights | **off** | more |
| Folders | Show folder tab counts | **on** | page |
| Folders | Show folder color borders | **on** | more |
| Groups | Tint Group Name / Always show highlights / Show tab counts / Show color borders | all **off** | counts page, rest more |
| Hover previews | Tabs / Folders | **on / on** (pointer only) | page |
| App icon | App icon palette | **Crest** + 9 heraldic house icons | page |

Mac-only Appearance rows: appearance mode (System/Light/Dark), Dim Space colors in dark, address bar
placement (Sidebar/Top), window transparency, sidebar reveal width/delay (200 ms)/slide (160 ms),
full-screen sidebar reveal, Peek size, Peek open length (240 ms).

---

## 4. Behaviors

### 4.1 Command palette (search field)

Opens from: address field tap / ⌘L ("Open Location"), New Tab (regular: overlay in `newTab` mode; Start
Page: its own inline field), page palette on iPhone rising from the bar.
Opening a destination (Return or a picked row) gives keyboard focus to the page it opens or switches to;
Escape returns focus to the control that opened the palette. A pick that can't be opened (the core
refuses it, or the palette no longer speaks for what its window shows) shows "Couldn't open that" in the
notice capsule of the palette's own window and is logged without what was typed (#1647); rows from an
earlier answer and picks made mid-composition stay silent. The Start Page's field loads its pick in that
Start Page when it is in the field's own window and Space (#1642), and the tab takes the address at once
so the page shows loading straight away (#1675). While the palette is open with nothing typed, Recent Tabs
follow tabs closed, opened or renamed elsewhere; the highlighted row stays on its tab, or moves to the row
now in its place (#1723). Keys typed right after ⌘T / New Tab are held and handed to the field in order, a
waiting Return survives row refreshes, and a pick for a gone tab or Space, or a locked Space, says it
couldn't open (#1761).

**Rows, in order** (default layout **Sections**; alternative **Blended** = one list of up to 12):

1. **Top Hit** (if a result clearly fits; "Top Hit" toggle on) — first rule that matches:
   calculation → the address the field is completing (as its open tab if one shows it) → the row picked
   ≥ 2 times for exactly this text → (if "Sites before search") strongest place named → a strongly used
   tab/page whose title/address starts with the text (needs ≥ 2 letters; a non-address word needs a tab
   and ≥ 3 letters).
2. **Intent row** — "open {address}" or "search {engine} for …" (Return target if no Top Hit; always
   follows a Top Hit). Up to 2 intent rows (paste-and-go, scope entry).
3. Sections (default order, enabled, limit while typing / before typing / in a scope):

| Section (source) | Default | Typed limit | Resting limit | Scoped |
|---|---|---|---|---|
| Recent Tabs | on | — | 5 | — |
| Tabs (Open Tabs) | on | 8 | — | 30 |
| Pinned & Saved (incl. folders: "Open First Tab") | on | 5 | — | 30 |
| History | on | 6 | — | 30 |
| Actions (commands + Settings pages) | on | 3 | 3 | 30 |
| Spaces | on | 2 | — | 30 |
| Archived Tabs | **off** | 3 | — | — |
| Search Suggestions (always last) | on | 3 | — | — |

Before typing: **Recent Tabs** then **Actions** (resting actions in priority order: New Window, Reopen
Last Closed Tab, Show History, Show Downloads, Show or Hide Sidebar — the first 3 the platform can run;
on iPhone/iPad New Window is not a palette command, so Reopen Last Closed Tab, Show History, Show
Downloads). With Recent Tabs first, Return goes back to the
previous tab. Limits user-selectable 1–10, 15, 20; sections reorderable ("Reset Order").

Ranking signals: tab recency (200 pts within the hour, fading to 0 over a day), frecency (60 per
doubling, max 300), open tab (if "Prefer open tabs"), pinned/saved, text match quality, learned choice.
Open tabs titled exactly what was typed come first among the open tabs, so tabs that only start with
the text can't fill the rows ahead of them (#1720).
An open page appears once (as its tab). Optional **match reasons** under rows: "Completes what you typed",
"You chose this before", "Often visited", "Recently used", "Already open", "Pinned or saved", "Matches the
title", "Matches the address".

**Inline completion**: gray completion of host (no `www.`), path segment after `/`. Tab/→/End accept;
Esc/Delete reject (Return then runs typed text).

**Providers**: type a shortcut (e.g. `g`, `ddg`, `yt`, `w`, `claude`) + Tab ("Tab to search providers",
on) → provider chip with icon/color beside the field; matching providers appear as chips while typing
the first word; `$yt` + space also works ("Space to search providers": Off / **After $ and a shortcut** /
After a shortcut). Esc, Delete in empty field, or chip × leaves and keeps the text. Suggestions then come
from that provider only.

**Scopes** ("@ Filters", on): `@tabs`, `@saved`, `@history`, `@actions`, `@spaces` + Space/Tab.

**Commands by name** (incl. initials, "tsv" = Toggle Split View) and **Settings pages** ("Settings
Pages", on). **Calculator** (on): `24 * 7` shows the answer; Return copies it. **Paste and Go** (off;
Mac).

Keyboard: ↑/↓ or Ctrl-N/P move; ⌥↑/⌥↓ jump sections; Tab/⇧Tab; Return runs; ⌘Return background tab,
⇧⌘Return new tab, ⇧Return Split View, ⌥Return Quick Window (row previews where it will open); ⇧Delete
removes a history row / forgets a learned row; Esc leaves provider/scope → rejects completion → closes.

Learning: per Space (or Sub-Space group), on device, never synced, never in private; cleared with the
Space's history or "Clear Learned Choices". Search suggestions never fetched in private windows.

### 4.2 Search providers (built-ins)

Default search **Google**; private windows **DuckDuckGo**. Shortcuts in brackets; ✓ = on by default.

| Kind | Providers |
|---|---|
| Engines | Google [g, google] ✓ (options: Hide AI Overviews, SafeSearch, exact words), DuckDuckGo [ddg, dg, duck] ✓, Bing [b] ✓, Ecosia [ecosia, eco] ✓, Brave Search [brave] ✓, Startpage [sp] ✓, Kagi [kagi], Yahoo [y], Qwant [qw] |
| AI assistants | ChatGPT [chatgpt, gpt] ✓ (model, web search, temporary chat), Claude [claude] ✓ (`https://claude.ai/new?q=%s`), Perplexity [perplexity, pplx] ✓, Google AI Mode [aimode, gai] ✓, Grok, Le Chat [mistral, lechat], Duck.ai [duckai, ai], Copilot Search, Kagi Assistant |
| Websites | YouTube [yt] ✓, Wikipedia [w, wiki] ✓, GitHub [gh] ✓, Reddit [r] ✓, X [x, twitter] ✓, Stack Overflow [so] ✓, MDN ✓, Amazon [a] ✓ (store option), IMDb ✓, Spotify ✓, Figma Community [figma] ✓, Google Maps [gm, maps] ✓, Apple Maps [amaps] ✓, Google Images [gi, images] ✓, Google Translate [gt] ✓, Wolfram\|Alpha [wa] ✓, Hacker News [hn], npm, Apple Developer [adev] |

Custom providers: name, shortcuts, search URL (`%s`), optional suggestions URL, color, kind. "Restore
Defaults…" resets built-ins only. Providers are device-local.

### 4.3 Commands and iPad keyboard shortcuts

Commands available on iPhone/iPad (palette + hardware-keyboard menu). Mobile defaults equal Mac except
noted (Archive Tab ⌘E on mobile vs ⇧⌘E on Mac; New Quick Window ⌥⌘N on mobile).

| Menu | Command | Default keys |
|---|---|---|
| File | New Window | ⌘N |
| File | New Tab | ⌘T |
| File | Private Browsing / Leave Private Browsing | ⇧⌘N |
| File | Close Tab | ⌘W |
| Navigate | Open Location (palette) | ⌘L |
| Navigate | Back / Forward | ⌘[ / ⌘] (aliases ⌘← / ⌘→) |
| Navigate | Reload Page / Stop Loading / Reload from Origin | ⌘R / ⌘. / ⇧⌘R |
| Tabs | Pin or Unpin Tab | ⌘D |
| Tabs | Save or Unsave Tab | — |
| Tabs | Duplicate Tab | — |
| Tabs | Reopen Closed Tab | ⇧⌘T |
| Tabs | Clear Other Tabs | ⇧⌘K |
| Tabs | Clear All Tabs | ⌥⇧⌘K |
| Tabs | Archive Tab | ⌘E |
| Tabs | Previous Tab / Next Tab | ⌥⌘↑ / ⌥⌘↓ |
| Tabs | Most Recent Tab / Backward | ⌃Tab / ⌃⇧Tab |
| Tabs | Split With Next Tab | — |
| Tabs | Focus Next / Previous Split Card | ⌃⌘→ / ⌃⌘← |
| Tabs | Move Split Card Left / Right | ⇧⌘← / ⇧⌘→ |
| Tabs | Remove Tab From Split | — |
| Tabs | Separate All Tabs | ⌥⌘U |
| Tabs | Select Tab 1–9 | ⌘1 … ⌘9 |
| Spaces | Previous Space / Next Space | ⌥⌘← / ⌥⌘→ |
| Spaces | Select Space 1–9 | ⌃1 … ⌃9 |
| Page | Show/Hide Reader | — |
| Page | Toggle Content Blocking | — |
| Page | Block Element / Show Blocked Elements | — |
| Page | Find in Page | ⌘F |
| Page | Zoom In / Zoom Out / Actual Size | ⌘+ / ⌘− / ⌘0 |
| Page | Copy Page Link / as Markdown / Copy Page Title | ⇧⌘C / ⌥⇧⌘C / — |
| Page | Open Page in Private Browsing | — |
| Page | Print | ⌘P |
| Page | Clear Cookies / Clear Cache for This Site | — |
| View | Show Translation Toolbar | ⇧⌘L |
| View | Show or Hide Sidebar | ⌘S |
| View | Collapse All Folders | — |
| View | Show History / Show Archive / Show Downloads | ⌘Y / — / ⇧⌘J |

Android mapping suggestion: ⌘ → Ctrl, ⌥ → Alt, ⇧ → Shift. Collisions to resolve because ⌃ and ⌘ both
become Ctrl: ⌃Tab stays Ctrl-Tab; Select Space ⌃1…9 → Alt-1…9 (Select Tab ⌘1…9 → Ctrl-1…9); Focus
Split Card ⌃⌘←/→ → Ctrl-Alt-Shift-←/→ (Ctrl-Alt-←/→ is taken by Previous/Next Space). Publish via
`onProvideKeyboardShortcuts` so Meta+/ shows them. Return to Saved URL has no default and is palette-only. Peek context keys: ⌘W closes Peek, ⌘O opens it as a tab; Esc dismisses transient panels.
Mac-only: rebinding, Prefer Crest / Use Both / Prefer Website conflict policy, ⌥⌘N blank window, ⌘G
find next, ⇧⌘2 capture, ⌥⌘I inspector, ⇧⌘I developer toolbar, ⌘E next extension.

### 4.4 Peek

Transient page in the source tab's Space profile (signed-in session + passwords), attached to its
source tab (survives tab/Space switches; return to the source tab to continue).

- **Open**: touch-and-hold a link → Peek starts growing out of the link after **90 ms** and commits when
  the hold is recognized (~0.5 s); releasing early cancels. Automatic: a cross-site link from a pinned or
  saved tab opens in Peek ("Open cross-site links from pinned and saved tabs in Peek", on). With a
  keyboard/pointer: modifier-click (Option by default; Command or Shift selectable; ⌘-click opens a new
  tab, or ⌥-click when ⌘ is the Peek modifier).
- **iPad (canvas)**: card width `clamp(0.76·W, 600, 1180)`, height `clamp(0.78·H, 430, 820)`, insets ≥ 28,
  corner 15, border 18%, `floatingPage` shadow; scrim visible and tappable to close; control bar trailing
  below the card.
- **iPhone (sheet)**: card fills the safe area minus ≥ 14 horizontal / 10 vertical, corner 24; control bar
  centered beneath (≤ 422 wide, spacing 8, padding 10).
- **Control bar** (separate glass pieces): **× Close** · **Open in {Space}** (primary; menu chevron to
  pick another Space; promotes to a tab there) · **…** link menu: Open in New Tab, Copy Link, Share…,
  Download Linked File.
- In Split View, Peek and promotion follow the focused card.
- While a Peek is open, the address field shows the Peek's address, and its lock, Copy URL button and
  Site Controls act on the Peek's page; closing or promoting the Peek gives them back to the tab.
- Closing a Peek shows the page under it again first; that page takes the keyboard only if the Peek
  had it. A Peek opened as a tab keeps the keyboard it had.
- Mac-only: drag a link out into a live Peek, dim page behind Peek, Peek size, Test Peek.

### 4.5 Quick Window and link routing

- **Links from other apps** (when the app is the default browser): routes are evaluated top→bottom
  first ("Routes apply to links from other apps. The first matching route wins."); a route = pattern +
  Contains / Is Exactly + destination Space (enable/disable, reorder). No match → device default:
  **Quick Window** (default), **Most Recent Space**, or **Chosen Space** (with Space picker).
- **Quick Window** on mobile reuses the Peek overlay card titled "Quick Window": a transient page using
  the configured Space's cookies/passwords; "Open in {Space}" keeps it as a tab; dismissing or
  inactivity past the auto-archive time files it in Archive (reason Quick Window, `timer` symbol).
  "Remember the chosen Space for each site" (on) reuses the last Space per domain.
- Routes for a locked Space are hidden until unlocked ("Unlock these Spaces to see the routes that open in
  them."). A locked destination is substituted for (link opens elsewhere) rather than leaking. On iPhone
  and iPad the notice capsule says so: "This link's Space is locked, so it opened here", or "Couldn't
  open this link because every Space is locked" (nothing is unlocked for the link).
- **Include internal links** (per route, off): an opted-in route also takes links clicked in pages
  (verified clicks only) and addresses opened from the palette to its Space, if that Space is unlocked.
  Peek, Split View and Quick Window openings win over it.
- On iPhone/iPad a page's `window.open` pop-up opens as a tab (Mac uses a Quick Window).
- New tabs from links (`target=_blank`): open in background unless "Switch to tabs opened from links"
  (off); Shift inverts.

### 4.6 Link and image context menus

- Touch-and-hold a link = Peek (§4.4). If the platform context menu appears instead (pointer secondary
  click), Crest prepends an inline section: **Open in Current Space** (with the Space's icon) and
  **Open in Other Space ▸** (each Space with its icon), followed by the system's suggested items (Open,
  Copy Link, Share, …). Committing the menu's preview opens the link in the current Space.
- Touch-and-hold an image: system image actions (Save to Photos/Files, Copy, Share).
- "Open Link in Split View" opens the link as a new tab beside the presenting card (Mac menu; on mobile
  via modifier routing / palette ⇧Return).
- Android: `WebView.HitTestResult` (SRC_ANCHOR / IMAGE / SRC_IMAGE_ANCHOR) on long-press, then custom
  Peek or a Compose dropdown with: Open in Current Space, Open in Other Space ▸, Open in New Tab,
  Open in Split View, Peek, Copy Link, Share, Download Linked File; images: Save Image, Copy Image,
  Share Image, Open Image in New Tab.

### 4.7 Split View

- Create: drag a sidebar tab onto the page; tab menu "Split with Current Tab"; "Split With Next Tab";
  link "Open Link in Split View"; a one-card placeholder lets you add the next tab.
- Focused card owns the address field, back/forward, reload, find, Reader, page tools, Peek. Focus by tap
  (focus ring 2 dp at 90% opacity) or ⌃⌘←/→; unfocused card chrome at 50%.
- **iPad**: columns with 8 dp gaps (= page inset), min card width 240 (narrow windows clip, never
  dissolve), drag dividers to resize (hit 16 dp, indicator 2×46), widths remembered per window; reorder
  ⇧⌘←/→ or drag; across a foldable's hinge pages take a side each.
- **iPhone**: the group stays whole but one card fills the screen; favicon bubbles left/right of the
  address capsule represent the next card each way (further cards stack behind, max visible depth
  limited); swiping the bar moves card by card, then continues to the Space's next tab; bubbles merge
  into the bar as you arrive.
- Sidebar: split shows as one container (§2.7). Remove Tab From Split (focused), Separate All Tabs
  (⌥⌘U); closing the focused card closes that tab, the rest survive. Tab menu in a split: Move Left /
  Move Right (dimmed at ends), Remove from Split.

### 4.8 New tab, closing, Clear

- New Tab inserts a Start Page tab at the **top** of Current (just under "+ New Tab") by default, or
  bottom; optionally inside the current folder. iPad: opens the overlay palette (or focuses the Start Page
  field). iPhone: presents the page with the address field focused.
- Closing a current tab (× / ⌘W / Close Tab) archives it; pinned/saved tabs unload (–) and per close
  policy resume last location or return home; Archive Tab (⌘E) archives explicitly. The tab shown next
  is never one hidden in a collapsed folder or a collapsed Saved section (#1621); explicit return
  targets (the opener) and split cards keep their rule.
- New tabs a page opens (Cmd/Ctrl-click, middle-click, `target=_blank`) go where **Open new tabs at**
  says, keeping the Space, the selection and the opener Back returns to (#1632).
- While the new-tab palette or a Start Page with no page behind it shows, a page is built ahead for the
  shown Space's profile, so the next page opened there skips the engine's process launch (#1777); it is
  let go in the background, on low memory and when the profile's data is erased. A Start Page pick starts
  its load before the window lays out the page that replaces it (#1776).
- **Clear** (divider button / ⇧⌘K / "Clear Other Tabs"): archives every current tab except the shown one
  and its split partners; **Clear All Tabs** (⌥⇧⌘K, Space "…" menu) archives all current tabs. Pinned and
  saved stay. Undoable.
- **Tidy** (optional, off): with ≥ 6 loose open web tabs, an on-device model sorts them into Groups by
  topic (≤ 200 tabs); "Tidy Open Tabs" appears on the divider and in the Space menu. Requires Apple
  Intelligence + a 30 MB word list.

### 4.9 Context menus for sidebar items (touch-and-hold)

**Tab** (current/saved; order): [Edit Tab ▸ (saved/pinned: Replace with Current URL, Return to Saved URL,
— , Pull New Icon, Clear Icon, Change Icon…)] · Copy Link URL · Rename Tab… · Pin Tab / Unpin Tab ·
Save Tab / Unsave Tab · Add to Group ▸ (New Group, groups) · Add to Current Tabs Folder ▸ (New Folder,
folders) · Save in Folder ▸ (Saved Tabs, folders) · Move to Current Tabs · Move to Space ▸ · Split with
Current Tab / (in split) Move Left, Move Right, Remove from Split · — · Keep Loaded / Stop Keeping
Loaded · Unload Tab (current, loaded) or Close Tab (durable, loaded) · Duplicate Tab · Close Tab (current)
/ **Delete Tab** (durable, destructive). Plus selection actions (multi-select: select, add to selection,
batch menu for selected tabs/folders/splits).

**Pinned tile**: same core set (Unpin Tab, Edit Tab, Copy Link, Move to Space, Keep Loaded, Close/Delete).

**Folder**: New Nested Folder · Rename Folder · Folder Icon… (SF Symbols search or emoji) · Folder Color…
· Convert to Group · Move to Saved Tabs (current folders) · Archive Tabs · Move to Folder ▸ · Move to
Space ▸ · Delete Folder (asks first). **Group**: Rename Group · Group Color… · Convert to Folder · Move
to Saved Tabs as Folder · Ungroup.

**Space (picker / Settings → Spaces)**: Move Left/Right (picker); Settings: Rename, Edit Crest…, Move
Up/Down, New Sub-Space, Make Sub-Space of ▸, Separate from "Primary"…, Lock Space, Delete / Delete
"Primary" and Its Sub-Spaces…. At least one Space must remain.

### 4.10 Drag and drop (sidebar)

- Reorder rows/folders/pins by long-press-drag; insertion indicator; folder top/bottom edge = place
  beside, middle band (50%) = file inside; between empty folders supported.
- Drag a tab onto another **current** tab → creates a folder; into a Saved folder → saves it; into a
  Current folder → groups it. Since #1980 (Mac and iPhone/iPad) a held tab shows three choices on the
  tab it's over: its left or right side makes a split with the tab on that side, its middle a folder.
  Saved tabs offer the same.
- Drag a whole folder between Saved and Current to move it with contents.
- Drag a tab onto the page → join/create Split View; onto a Space in the picker → move to that Space
  (loads under destination profile; refusal reasons shown under the picker with `nosign`).
- Drag a split header to move the split; a member row pulls one tab out.
- Multi-selection drags carry all selected items (folders carry nested contents).

### 4.11 Site Controls and per-site permissions

Opened from the Page Actions "…" (iPhone: sheet, half then full height; iPad wide: popover). On the Mac
it opens automatically when a site requests a permission and closes after answering unless the user
opened it. On iPhone and iPad the request waits at the top of page actions without opening them, and the
page actions button wears the warning mark until they are opened and the request answered; closing them
over the request dismisses it. On Windows/Linux a panel too tall for the room below its button shrinks
to that room and scrolls, staying on its top edge, and its arrow points at the button with the sidebar on
either side.

Root, top to bottom, with no section titles and one even gap between every card and tile (#1669, #1677):
1. **Header**: favicon, site host/title, connection security.
2. **Top actions**: 1–4 tiles the user picks (drag to edit); default **Copy Link, Share, Pin Tab, Find in
   Page**. A tile shows only its symbol (touch: 56 pt tall, 22 pt glyph; Mac 44/18); its name and keys
   are its help tip and its accessibility label. A tile whose state is on wears the accent.
3. **Waiting item** (pending permission request / blocked pop-up: Allow / Block).
4. [Mac] Extensions.
5. **Ads and trackers**: one wide toggle tile (shield, "Blocked on {host}" / "Allowed on {host}", the
   switch toggles blocking for the site and reloads) with a chevron for the Ads and Trackers page (level,
   kinds blocked: Ads, Trackers, Scams, Cookie notices, Annoyances, "Hidden by you"). [Mac] Every
   extension acting on the page in a grid, four to a row, reordered by dragging (order kept).
6. **Toggles** (3-column tiles on phone): **Reader** (On/Off), **Translate** (target language / Off /
   "Off while Reader is on"), **Desktop Site** (mobile).
7. **Zoom** row: − / percentage (tap = Actual Size) / +.
8. Rows: **Permissions** (summary), **Site Settings**, **Site Data**, **Downloads** (summary), **More
   Actions** (count). [Mac] Opens in (engine).

All actions (`SiteControlAction`; groups Copy, Share and Export, Tab, Page, Browser, Privacy, Developer):
Copy Link, Copy Link as Markdown, Copy Title, Show QR Code, Share…, Print…, Export as PDF…, Save Web
Archive…, Add to Home Screen (mobile), Pin/Unpin Tab, Save/Unsave Tab, Duplicate Tab, Open in Private
Window, Archive Tab, Find in Page, Reload Page, Hide Toolbar (mobile), Show/Hide Translation Controls,
Downloads, Show History, Block Element, Show Blocked Elements, Clear Cookies, Clear Cache. [Mac/desktop
only]: Capture Page, Split With Next Tab, Reload (Ignore Cache), Open Page in Other Engine, developer
tools.

**Permissions** (`SitePermission`, remembered per Space/group): Camera, Microphone, Camera & Microphone,
Location, Notifications, Automatic Pop-ups (blocked by default; "Default (Block)"), Automatic Downloads
(first one goes through, then asks; "Default (Ask after First)"), External Apps. Mac-only: Screen
Sharing, Automatic Picture in Picture. Decisions: Ask, Allow/Deny for session, Allow/Deny persistently.
External Apps (#1954): a site set to Block stays blocked even for apps the user let it open before
(Block beats every per-app allow), and Site Controls names the apps the site may open without asking or
may never open. Chromium pages ask before opening another app.
Request copy: "Wants to use your camera" / "Use your camera?" etc. Blocked pop-up shows a warning dot on
Page Actions and a waiting item with Allow (then retry).

**Site Data**: Clear Cookies (all site storage incl. subdomains, signs out, reloads, notice "Cookies
Cleared"), Clear Cache ("Cache Cleared"). Private: only in-memory data.

### 4.12 Content blocking

Device-wide (every Space alike since the level moved off Spaces). Engine: Brave's adblock-rust; lists
downloaded from maintainers (never bundled), https only, checked at launch, hourly, on change; expiry
from `Expires` clamped 12 h–7 d ±10% jitter. Baseline built-in host rules apply until lists arrive.

| Level | Summary | Lists on |
|---|---|---|
| Off | "Crest doesn't block ads or trackers." | none |
| **Balanced** (default*) | "Blocks ads and trackers while keeping sites working." | all `isDefault` lists + regional list for the user's language |
| Strict | "Also hides cookie notices and other annoyances. A few sites may not work." | Balanced + `isStrict` lists |

\*A device that never chose starts Off only if every persistent Space previously had blocking off.
Choosing a level resets per-list overrides; toggling a single list shows "Balanced, customized" with a
reset. "Update Now" refetches everything.

| List | Group | On at | URL |
|---|---|---|---|
| EasyList | Ads and Trackers | Balanced+ | `https://easylist.to/easylist/easylist.txt` |
| EasyPrivacy | Ads and Trackers | Balanced+ | `https://easylist.to/easylist/easyprivacy.txt` |
| uBlock filters | Ads and Trackers | Balanced+ | `https://ublockorigin.github.io/uAssets/filters/filters.min.txt` |
| uBlock filters – Privacy | Ads and Trackers | Balanced+ | `…/uAssets/filters/privacy.min.txt` |
| uBlock filters – Badware risks | Ads and Trackers | Balanced+ | `…/uAssets/filters/badware.min.txt` |
| uBlock filters – Quick fixes | Ads and Trackers | Balanced+ | `…/uAssets/filters/quick-fixes.min.txt` |
| uBlock filters – Unbreak | Ads and Trackers | Balanced+ | `…/uAssets/filters/unbreak.min.txt` |
| AdGuard Base | Ads and Trackers | Strict | `https://filters.adtidy.org/extension/ublock/filters/2_without_easylist.txt` |
| EasyList Germany | Regional (de) | Balanced+ for de | `https://easylist.to/easylistgermany/easylistgermany.txt` |
| Liste FR | Regional (fr) | lang | `https://easylist-downloads.adblockplus.org/liste_fr.txt` |
| EasyList Italy | Regional (it) | lang | `https://easylist-downloads.adblockplus.org/easylistitaly.txt` |
| EasyList Dutch | Regional (nl) | lang | `https://easylist-downloads.adblockplus.org/easylistdutch.txt` |
| EasyList Spanish | Regional (es) | lang | `https://easylist-downloads.adblockplus.org/easylistspanish.txt` |
| EasyList Polish | Regional (pl) | lang | `https://easylist-downloads.adblockplus.org/easylistpolish.txt` |
| EasyList China | Regional (zh) | lang | `https://easylist-downloads.adblockplus.org/easylistchina.txt` |
| AdGuard Japanese | Regional (ja) | lang | `https://filters.adtidy.org/extension/ublock/filters/7.txt` |
| AdGuard Russian | Regional (ru, uk, be) | lang | `https://filters.adtidy.org/extension/ublock/filters/1.txt` |
| AdGuard Turkish | Regional (tr) | lang | `https://filters.adtidy.org/extension/ublock/filters/13.txt` |
| EasyList Cookie List | Annoyances | Strict | `https://secure.fanboy.co.nz/fanboy-cookiemonster_ubo.txt` |
| AdGuard Annoyances | Annoyances | Strict | `https://filters.adtidy.org/extension/ublock/filters/14.txt` |

Scriptlet/redirect resources: uBlock Origin resources converted and published as a release asset
(`ublock-resources.json`). `!#if` blocks resolved per platform (`env_mobile` on phones/tablets).
Cosmetic filtering via an injected bridge (hide rules, procedural filters `:has-text()`, `:upward()`,
`:matches-css()`, `:remove()`, `:style()`, collapse blocked frames/images, empty-slot sweep). The filter
watches the page from the moment it knows the page blocks, so ads a page adds while it loads are hidden
as they appear (#1838): until the page settles the observer only notes that something changed, looks
at the whole document are spaced by what the last one cost, and a last look runs when the page settles
and after each in-page navigation.

**Storage failures** (#1975): a downloaded list the device can't save counts as a failed download: the
copy it had stays in force and the list is tried again later. Compiled rules that don't read are
converted again; saving the lists' state is best effort and never stops the app.

**Your Lists**: subscribe by URL (title from `! Title:`), toggle, remove (≤ 30). **My Filters**: editor,
"One rule per line, as filter lists write them. Block Element adds its rules here." Save/Revert.
**Sites with Blocking Off**: per-site off from the page ("Turn Off Blocking on {site}") applies in every
Space; from a private window only until quit. "Turn On Blocking" restores.

**Block Element flow**: Page Actions/palette → "Block Element" → page enters picker mode; tap an element
→ bottom flyout bar shows the selector on its own row + controls **Choose the Element Around It**
(widen), **Choose the Element Inside** (narrow), **Cancel**, **Block** → rule `site##selector` appended to
My Filters, applied immediately. "Show Blocked Elements" restores that site's hidden elements.

Android implementation: `WebViewClient.shouldInterceptRequest` → adblock-rust (JNI) `check` with page
URL as source (top-level document never blocked; return empty `WebResourceResponse` / redirect resource);
cosmetic + scriptlets via `WebViewCompat.addDocumentStartJavaScript` (androidx.webkit DOCUMENT_START_SCRIPT).

### 4.13 Page tools

- **Reader**: toggle tile / command; Android: inject Mozilla Readability.js and render a native reader
  surface (Crest uses WebKit's reader on iOS).
- **Find in Page**: ⌘F, find bar (iPad top, max 440; iPhone above toolbar); show "x of y"
  (`WebView.findAllAsync` + `FindListener`), next/previous.
- **Zoom**: per site (HTTP(S) host) in each browsing profile, so a Space's storage (Sub-Spaces share it;
  Private keeps it in memory): every page of the site opens at it and its open pages follow a change;
  zooming back to the default or Actual Size forgets it; a page without a host keeps its zoom while it
  shows (Crest #1367). Steps 50–300% (§3.6 list), default zoom setting; Android: `WebSettings.textZoom` is
  text-only — Strata zooms in through the viewport meta tag and out with CSS `zoom`.
- **Closing the shown tab** returns to the tab the window showed before; with none, the tab beside it in
  the sidebar (its Split View partner, else the next row below, else the nearest above; never wrapping,
  never inside a collapsed folder or section). Opening links in background tabs and closing them walks
  back through them (Crest #1415, #1388).
- **Back returns to the opener** (Crest #1512): on the first page of a tab another tab opened, toolbar Back,
  the trackpad swipe and the mouse back button return to the opener (as system Back), not only history.
- **Loading shimmer** (Crest #1515): a page that takes over 180 ms shows a quiet Space-tinted shimmer over the
  page area instead of a spinner and "Opening <host>…"; it dissolves at first paint and leaves only the
  progress line and Stop after 5 s (a steady canvas with Reduce Motion).
- **Going back after a close only shows loaded tabs** (Crest #1458, #1446, #1442): the window walks the
  tabs it showed, newest first, passing over any that is gone or would have to load its page, and shows
  no tab when none is left. Tabs a page opened in the background (and haven't been shown) come first, also
  when a pinned or saved page is put away; an unloaded one is passed over. A closed Split View card turns to
  another loaded card of its split.
- **Palette, Sites before search** (Settings › Search › Typing, off by default): one typed word leads with
  the strongest place it names (an open, pinned or saved tab, or a page from history whose title, site or
  tab name starts with it), the search after it (Crest #1399). Return, Tab or Down pressed before the
  answer to the latest keystroke arrives act on what was typed, never on an earlier keystroke's rows
  (Crest #1413).
- **Tidy** (Settings › Tabs › Tidy, off by default): with six or more loose open tabs a Tidy button on the
  divider sorts them into Groups named by topic, on the device (Crest #1369, Apple Intelligence).
- **Dark pages without a white flash**: the page's loading screen stays up until the document's first
  contentful paint (at most 1.5 s after commit) and the page fades in; dark backgrounds use a warm
  near-black canvas and charcoal surfaces (Crest #1310).
- **Copy Page Link** (⇧⌘C) and **Copy as Markdown** (⌥⇧⌘C): `[Title](URL)`, falling back to host when the
  title is blank; escape `\ [ ]` in label and `( )` in URL. Every address leaving the app goes through
  **Super Copy** (on): unwrap redirect wrappers and strip tracking parameters (core `$removeparam`
  rules + maintained list).
- **Copy Title**, **Show QR Code** (page in Site Controls with "Copy Link").
- **Share…** (system sheet), **Print…**, **Export as PDF…**, **Save Web Archive…** (Android: `.mht`).
- **Translate**: on-device; address-bar translate button (tap = options: Detect Language/source, target,
  Translate, Show Original; long-press = translate now); "Offer to translate pages" (on), "Translate
  automatically" (off; uses preferred language + downloaded languages; Show Original keeps page
  untranslated until navigation).
- **Desktop Site** toggle (user agent switch).
- **Add to Home Screen** (mobile), **Hide Toolbar** (iPhone).
- Reload menu on local dev URLs: Reload (Ignore Cache), Clear Cookies and Reload.

### 4.14 Archive, History, Downloads lists ("utilities")

Shown inline in the sidebar on iPad (the Archive button becomes a switcher fan for Archive / History /
Downloads with a search toolbar morphing from the address field) and as sheets on iPhone.

| List | Search prompt | Empty title / description | Filters |
|---|---|---|---|
| Archive | "Search Archive…" | "No Archived Tabs" / "Closed and automatically cleaned tabs from this Space appear here." | All, Closed, Automatically Cleaned, Synced from Another Device, Quick Windows |
| History | "Search History…" | "No History" / "Completed visits from this Space appear here and remain separate from every other Space." | All, Today, Past Week, Past Month |
| Downloads | "Search Downloads…" | "No Downloads" / "Downloads from this Space appear here." | All, In Progress, Finished, Needs Attention |

No-results copy: "No archived tabs in this Space match "{query}"." (same pattern for history/downloads).
Rows grouped by time sections (§1.10). Downloads: progress, destination, failures, blocked automatic downloads,
risk confirmation for unsafe files; actions Open / Quick Look / Share… / Save to Files… (Android: open
with intent, share, save via SAF); new-download badge on Archive/Page Actions buttons; per-Space download
folder + "Ask where to save each download"; "Removing download records doesn't delete the files."
Uploads: Photos, camera, Files (Android: `onShowFileChooser`).

**Library** (Crest 0.12+, #1645, #1658, #1660, #1661): one place for a Space's archived tabs, history and
downloads on one timeline (views All, History, Archive, Downloads), in rows or in a grid that previews
each file (the choice is device-wide), under the time sections of §1.10 with the date beside each row.
It opens in place of the Space's tabs from the Library button in the Space switcher's outer corner. On
iPad (and the open Duo) the Library button turns the sidebar into the Library (Settings at the top, a row
for All / History / Archive / Downloads, one timeline below); on iPhone it is a sheet, and one Library
button replaces the separate Archive and Downloads buttons; holding it lists the views (#1659).
New finished downloads pile up on that button in place of its icon (a click opens the top file; resting
on it lists recent downloads above it); its badge counts what the pile doesn't show and is ringed with
progress while files transfer. Files lift out of the pile, the list and the Library to be dropped
anywhere. Switching views keeps the old rows until a loading delay passes, then shows the loading
shimmer down the list (a spinner under Reduce Motion / Reduce Transparency).

### 4.15 Media and tab status

- **Now Playing** sidebar widget (card elevation) for eligible active media (MediaSession): owner tab
  favicon (tap = show that tab, unlocking its Space if needed), previous / play-pause / next, mute/volume,
  hide ("Hide Now Playing"). Toggle in Settings → Tabs → Sidebar widgets.
- Tab status: playing / muted / sharing as a favicon badge (or replacing the icon), with optional audio
  visualizer; status actions Mute/Unmute, Go to sharing tab, Stop Sharing.
- [Mac] Picture in Picture with automatic PiP and styling options.

### 4.16 Space locking, switching, isolation

- Switch Spaces: tap picker, swipe picker/pager, ⌥⌘←/→, ⌃1–9. Switching changes the whole context
  (visible tabs, palette results, credentials, permissions, process pool). Address field contents
  pop out/in (§2.1 motion) and pages slide. Choosing a Space slides at once; choices made during a slide
  keep sliding, and the window's colours, address field and sidebar controls change with the slide.
- **Space manager** (#1645, #1661): a full-window place laying every Space out as a card, opened from the
  Library, from Settings' Spaces row or with ⌥⌘S. Its bar holds the pace of the card slide and crossfade,
  New Space and Done. Dragging a card reorders Spaces, joins a group or pulls a Sub-Space out (asking
  first); tabs, pins and folders drag between cards with the sidebar's own drag, keeping their order.
  Each card's foot: trash, a gear for the Space's settings, and the Settings Space menu.
- Move a tab to another Space: menu or drag onto picker; it loads in the destination profile (no cookies
  move). "Follow tabs moved to another Space" (on) makes the window follow.
- Lock behavior: §1.5. Relock when app goes to background. Locked Spaces show only their name to other
  surfaces; their hostnames are not fetched (favicon tasks suppressed).
- Delete Space confirmation lists what is removed (tabs, pins, folders, Archive, history, passwords,
  cookies, storage, permissions, download records).

### 4.17 Getting Started

Interactive guide in a native tab (Mac: chapters "Tabs & folders" and "Split View"; touch: tabs chapter)
over an isolated **Practice** workspace whose sidebar is real. Practice tabs: Calendar
(`calendar.google.com`, pinned), Wikipedia (`wikipedia.org`, saved), Gmail (`mail.google.com`, open),
A weekend away (`alltrails.com`, open), Packing list (`todoist.com`, open). Lessons (touch copy):

1. **Pin everyday apps** — "Touch and hold Gmail, then choose Pin Tab. Pinned tabs stay at the top for
   your everyday apps."
2. **Save a tab** — "Saved tabs stay above the line until you delete them. The minus button unloads a
   saved tab while keeping it in your sidebar."
3. **Organize with folders** — "Folders hold tabs and other folders. Add Weekends, then nest Ideas inside
   it. Folders also work below the line with open tabs."
4. **Clear open tabs** — "Tabs below the line close automatically on your Space's cleanup schedule. Clear
   archives all but the tab you're on, and Clear All Tabs in the Space's ••• menu archives every one.
   Pinned and saved tabs stay."

Each lesson offers practice action buttons; completing setup opens Getting Started in the first Space;
Settings → Advanced → "Rerun onboarding".

### 4.18 Gestures summary (regular/iPad)

Drag split dividers; drag sidebar tabs onto the page for Split View; drag to reorder/move; swipe or scroll
over the Space picker to change Spaces; swipe from the sidebar's edge to reveal a hidden sidebar;
two-finger/edge back-forward in web content; touch-and-hold everything for menus; pointer hover reveals
previews (tab and folder hover cards) when a trackpad is attached.

---

## 5. Settings (iPhone/iPad tree)

Regular windows open Settings as a browser tab with a destination list + detail (split view); compact as
a dismissible sheet (stack). Settings search matches titles + hidden terms. Order and tiles:

1. **General** (gear, crest blue) — "Browsing and startup"
   - Default Browser section (status + button to system settings).
   - Startup: **Start on new tab** (off) · **Default Space** (picker).
   - Sidebar: **Allow floating sidebar** (off).
   - Translation: **Offer to translate pages** (on) · **Translate automatically** (off) · "Translate
     automatically from" per-language rules (source → target, "Download both languages to translate") ·
     Download Languages… · Open Translate….
2. **Tabs** (sky) — "New, pinned and saved tabs"
   - New tabs: **Switch to tabs opened from links** (off; "Hold Shift as you open a link to do the
     opposite.") · **Follow tabs moved to another Space** (on) · **Open new tabs at** Top/Bottom (Top) ·
     **Open new tabs in the current folder** (off).
   - Pinned and saved tabs: **Pinned tabs after closing** Resume last location / Return to saved URL
     (Resume) · **Saved tabs after closing** (Resume) · **Keep saved tabs after unloading** (on).
   - Tidy: **Offer Tidy for open tabs** (off).
   - Sidebar widgets: **Now Playing** (on).
3. **Search** (butter) — "Search engine, command palette and site searches"
   - Search: **Default search** (Google) · **Private windows** (DuckDuckGo) · **Search suggestions** (off;
     "Search suggestions send what you type to the search engine.") · **Tab to search providers** (on) ·
     **Space to search providers** Off / After $ and a shortcut / After a shortcut (After $…).
   - Results: **Layout** Sections/Blended (Sections) · **Top Hit** (on) · **Prefer open tabs** (on) ·
     **Show match reasons** (off) · **Sites before search** (off; "Type a space after a word to search
     it.").
   - Sections: per-section toggle + "Results shown: Up to N" + drag order + Reset Order ("Drag to change
     the order.").
   - Also show: **Settings Pages** (on) · **@ Filters** (on) · **Calculator** (on).
   - Typing: **Complete addresses inline** (on) · **Learn from my choices** (on) · Clear Learned
     Choices… ("Learned choices stay on this device.").
   - Search Engines / AI Assistants / Websites lists (toggle, shortcuts, options) · Add Provider… ·
     Restore Defaults….
4. **Appearance** (coral) — "Window, tabs, zoom and motion": §3.6 table, App icon, More Customization,
   Reset All.
5. **Links** (sage) — "Quick Window and Peek"
   - Links from other apps: **Open in** Quick Window / Most Recent Space / Chosen Space (Quick Window) +
     Space picker when Chosen.
   - Quick Window: **Auto-archive** After 1/6/12/24 Hours / Never (6 h) · **Remember the chosen Space for
     each site** (on).
   - Peek: **Open cross-site links from pinned and saved tabs in Peek** (on) · **Open Peek with** Option
     (⌥) / Command (⌘) / Shift (⇧) (Option).
   - Routing: route list ("No routes yet."), New Route (pattern, Contains / Is Exactly, Space).
6. **Spaces** (crest blue) — "Profiles and appearance": Space picker (with Sub-Spaces indented 28, order
   controls, + add, touch-and-hold menu) → editor sections:
   - Appearance: Crest Studio (§3.5).
   - Browsing: **Search with** (Default (Google) or a provider) · **Search suggestions** (Default / On /
     Off) · **Archive current tabs** (After 12 Hours…Never; After 12 Hours) · **Archive Now** · Separate
     Pinned Tabs (groups) · Keeps the Group (primary deletion).
   - Downloads: **Ask where to save each download** · **Download location** (Choose Folder…).
   - Lock: **Require Face ID or passcode** (off).
   - Delete Space.
7. **Sync** (sky) — "iCloud setup and status": **Sync with iCloud**, status, pending records, Sync Now,
   Pull from iCloud…, conflict choice.
8. **Privacy & Permissions** (coral) — "Site access and data", Space picker, then:
   - Keep: **History**, **Archived Tabs**, **Download Records** — 1 Day / 1 Week / 30 Days / 90 Days /
     1 Year / Forever (Forever) (confirm when shortening).
   - Site permissions: list per site with Allow / Block / Remove; Reset All… ("Makes every site ask again
     in this Space"); empty "No saved permissions".
   - Website data: per-site rows with Remove; Remove All… ("You'll be signed out of every site in this
     Space."); empty "No website data".
   - Clear browsing data: **Time range** Last Hour / Last 24 Hours / Last 7 Days / Last 4 Weeks / All Time;
     History, Cookies and Site Data, Cached Images and Files; Clear… ("{range}: {items}. Other Spaces
     aren't affected.").
9. **Ad Blocking** (sage) — "Filter lists, your rules and sites": **Blocking** Off/Balanced/Strict
   (Balanced) · lists by group with toggles · Updated {time} + Update Now ("Couldn't update") · Your
   Lists (Filter list address, Add List) · My Filters · Sites with Blocking Off ("Ad blocking settings
   stay on this device.").
10. **Autofill** (butter) — "Passwords, codes, addresses and cards": Space menu · **Use Crest Passwords**
    (on) · **Sync with iCloud Keychain** (on) · saved passwords (authenticate to reveal) · Import
    Passwords… / Export Passwords… · one-time codes.
11. **Advanced** (coral) — "Import, export, and runtime": Import & Export (Crest archive, bookmark HTML,
    history, open tabs; Export Browser Data… — excludes passwords, cookies, storage, permissions,
    downloads, favicons, extensions) · Rerun onboarding · diagnostics.
12. **About** (sky) — "Version, updates, and support": "Version {v} ({build})", community and support
    links ("Reddit is public. Leave out private details.").

Mac-only destinations: Engines, Shortcuts, Extensions, Feature Flags, Agents.

---

## 6. Onboarding, empty states, copy

### 6.1 First run (touch)

1. **Welcome / feature pages** (paged, progress indicator, "Continue", "Back"):
   - "Everything in its Space" — "Each Space is its own browser, with a sidebar that always reflects
     where you are." (hint "Swipe between Spaces").
   - "A place for every tab" — "Crest keeps important sites ready without turning every visit into
     permanent clutter." Rows: **Pinned** "Your essentials, always at the top." · **Saved** "Ready for
     later without staying open." · **Open** "What you are actively using now."
   - "Yours on every device" — "Crest syncs privately with iCloud while keeping every Space isolated."
     Rows: **Private by design** "History, passwords, and site data never leak between Spaces." ·
     **Import on macOS** "Review imports on your Mac, then let iCloud bring the result to mobile."
   - Primary buttons: "Review Features", "Set Up Spaces", "Start Browsing".
2. **Setup** (live window preview; iPad: steps beside a live window, iPhone: step list then preview):
   steps **Bring Tabs** (sky) → **Your Space** (coral) → **Spaces** (sage) → **Make It Home** (butter).
   - Bring Tabs: "Bring tabs in with Crest on your Mac" / "A Mac can read the browsers installed on it…"
     (Android: offer import of Chrome bookmarks HTML / open tabs instead).
   - Your Space: name, Templates, Colors (wells + 13 presets), Icon.
   - Spaces: add Spaces (from templates) and Sub-Spaces ("A Sub-Space shares its Space's sign-ins and
     history, with tabs and a look of its own.").
   - Make It Home: default browser, **Search with**, **Ad Blocking** level.
   - Ends by opening Getting Started in the first Space ("Unlock your first Space to open Getting
     Started." if locked).

### 6.2 Empty states and notices (reuse)

- Start Page; private notice (§1.5).
- Archive / History / Downloads empty & no-results (§4.14).
- "Space Locked — Unlock to view your tabs." / "Unlock {Space}" / "Switch Space".
- "Tabs Cleared" (with Undo), "Cookies Cleared", "Cache Cleared", "Couldn't change app icon".
- Divider "Clear"; Space menu "Clear Other Tabs" / "Clear All Tabs".
- Saved-location indicator help: "Away from saved location — double-click to return".
- Site Controls: "Ads and trackers", "This Space blocks nothing", "Blocked on {host}" / "Allowed on {host}",
  "Hidden by you".
- Settings footnotes: "Locks again when Crest goes to the background.", "Removing download records
  doesn't delete the files.", "Learned choices stay on this device.", "Routes apply to links from other
  apps. The first matching route wins.", "A template sets the icon and colors together."
- Utility section titles: Archive, History, Downloads; Space actions "Space Actions".

(Use your own product name in place of "Crest" in all copy.)

---

## 7. Apple-only technology → Android equivalents

| Crest feature / tech | Apple dependency | Android equivalent |
|---|---|---|
| Page engine | WKWebView (WebKit) | Android System WebView (`androidx.webkit` for profiles, document-start scripts, `WebMessageListener`) |
| Per-Space isolated storage | `WKWebsiteDataStore(forIdentifier:)` | WebView multi-profile (`ProfileStore.getOrCreateProfile`, WebView ≥ 110); private = in-memory profile or incognito-like profile deleted on close |
| Content blocking | `WKContentRuleList` (compiled, ≤ 70k rules per list) + cosmetic bridge | `shouldInterceptRequest` + adblock-rust via JNI (no rule cap); cosmetic/scriptlets via document-start JS |
| Sync | CloudKit + iCloud Keychain | Your own backend, Firebase, or Google Drive appData + Credential Manager / Block Store; keep the same record/merge model |
| Crest Passwords | Keychain, `ASAuthorization`, AutoFill extension | Android Keystore-encrypted DB, Autofill Framework service / Credential Manager (passkeys) |
| Lock with Face ID / passcode | LocalAuthentication | `BiometricPrompt` with `DEVICE_CREDENTIAL` fallback; relock on `ON_STOP` |
| Translation | Apple Translation framework (on-device) | ML Kit Translate (on-device models) + language ID; DOM text replacement script |
| Reader | WebKit reader | Readability.js + native reader view |
| Tidy (topic grouping) | Apple Intelligence / Foundation Models + word vectors | ML Kit / on-device Gemini Nano (AICore) or TF-Lite embeddings; optional feature |
| Liquid Glass capsules, materials | `glassEffect`, SwiftUI `Material` | Translucent surfaces + `RenderEffect.createBlurEffect` (API 31+) or Haze library; solid fallback |
| SF Symbols (UI + Space/folder icon catalog) | SF Symbols | Material Symbols (variable font) with a mapped catalog; emoji via `EmojiCompat` |
| Link Peek preview, context menus | `UIContextMenuInteraction`, WK previews | Long-press via `HitTestResult` + Compose popup/Peek overlay |
| Share sheet | `UIActivityViewController` | `Intent.createChooser(ACTION_SEND)` |
| Print / PDF | `UIPrintInteractionController`, `createPDF` | `PrintManager` + `WebView.createPrintDocumentAdapter`; PDF via print-to-file adapter |
| Web archive | `.webarchive` | `WebView.saveWebArchive` (`.mht`) |
| Downloads / Files / Quick Look | `WKDownload`, Files app, QuickLook | `DownloadListener` + `DownloadManager` or OkHttp, Storage Access Framework, `ACTION_VIEW` intent |
| Uploads (Photos/camera/Files) | `UIDocumentPicker`, PHPicker | `WebChromeClient.onShowFileChooser` + Photo Picker / camera intents |
| Add to Home Screen | Home Screen web clip | `ShortcutManagerCompat.requestPinShortcut` |
| Alternate app icons | `setAlternateIconName` | `activity-alias` enable/disable (restart caveat) |
| Default browser | iOS default browser entitlement | `RoleManager.ROLE_BROWSER` + VIEW intent filters |
| Hardware keyboard menus | `UIKeyCommand` / SwiftUI `Commands` | `onKeyShortcut`, `onProvideKeyboardShortcuts` (Meta+/ helper) |
| Now Playing | MediaSession in WebKit | WebView media + `MediaSessionCompat` / notification controls |
| Multi-window, Stage Manager | UIScene | Android multi-window / desktop windowing; per-window selection state |
| Dynamic Type, Reduce Motion, Reduce Transparency | UIKit traits | `fontScale`, `ANIMATOR_DURATION_SCALE`, high-contrast text; provide app-level "reduce transparency" |
| Haptics on long press | UIKit feedback | `HapticFeedbackConstants.LONG_PRESS` |
| Safe areas, foldable fold | iOS safe area, iPhone Duo hinge | `WindowInsets`, Jetpack WindowManager `FoldingFeature` |
| Display font Allo / SF Pro | bundled OFL + system | bundle Allo (OFL) or Inter; Roboto/Inter for body |
| Portable core | C# NativeAOT for Apple | NativeAOT `linux-bionic-arm64` + JNI over `crest_core.h`, or a Kotlin port of the domain rules |

---

## 8. Mac-only features (brief, out of scope unless desired)

Chromium engine + per-site engine rules, Chrome Web Store extensions (per Space), shared multi-windows
and disposable Blank Windows, Quick Window as a separate floating window (global ⌥⇧⌘N), sign-in pop-ups
as Quick Windows, drag-link-to-Peek, Peek dimming/size, rebindable shortcuts with page-conflict policy,
Ctrl-Tab recent-tab switcher previews, middle-click close/unload, developer toolbar/viewport preview/
capture/DevTools, Picture in Picture styling, coding agents (MCP server), browser import review, Sparkle
updates, address bar placement "Top", appearance mode and dark-dimming, hover-to-reveal hidden sidebar.

---

## 9. Feature ranking (centrality to the Crest experience)

1. Spaces as isolated profiles with per-Space look (switching changes the whole context).
2. Vertical sidebar structure: Pinned grid → Saved (with home URLs) → divider → Current tabs.
3. Crest Studio Space identity (13 color sets, templates/crests, Background/Accent theming of the window).
4. Archive-first tab lifecycle: closing/clearing/auto-cleanup to a recoverable Archive with retention.
5. Command palette (one field for URLs, search, tabs, history, commands, providers).
6. Nested folders and groups in Saved and Current.
7. iPad layout: sidebar beside a framed page card; iPhone tab viewer + bottom address capsule.
8. Split View (2–4 pages; columns on iPad, cards/bubbles on iPhone).
9. Peek for links (hold to preview, promote to tab in any Space).
10. Built-in content blocking (Off/Balanced/Strict, Block Element).
11. Sub-Spaces sharing sign-ins with separate tabs/looks.
12. Site Controls per page (permissions, blocking switch, page toggles, top actions).
13. Device Appearance customization (tab shape/size, borderless, sidebar side, pin layout, colors).
14. Private browsing + lockable Spaces.
15. Keep Loaded / unload / saved-URL return mechanics.

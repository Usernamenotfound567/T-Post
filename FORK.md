# This fork — T-Post

## Lineage

```
daomah/bony (upstream, MIT, package social.bony — approximate)
  └─ T-Bone / T-bone (MIT, package social.tbone)
       └─ T-Bone fork v0.5.3 (MIT, package social.tbone.fork)
            └─ T-Bone XDC v0.1.0 (MIT, package social.tbone.xdc)
                 └─ THIS FORK — "T-Post" (MIT, package social.tpost)  ← you are here
```

- **Base this fork started from:** the `T-Bone-XDC-` repository
  (`social.tbone.xdc` v0.1.0, commit `bdbcd32`). Its git history is preserved in
  this repository, so `git log` walks back through T-Bone XDC.
- **Feature source:** upstream T-Bone
  (`https://github.com/toddsmith456/T-Bone-`, v0.5.3+, commit `e878e22`). The
  re-introduced code is a **direct copy** of that tree, not a re-implementation.
- **License:** MIT, unchanged. See `LICENSE`. Fully open source, forever.
- **App label:** "T-Post" (`app/src/main/res/values/strings.xml`).

## What T-Post is

T-Post is T-Bone XDC with the webxdc feature taken out at every layer and the
privacy + Blossom + composer features that the XDC fork had stripped put back in
from upstream T-Bone.

### Re-introduced from upstream T-Bone

| Feature | Where it lives |
|---|---|
| **Media upload + gallery** — what the composer became: `BlossomLibrary` (prepare → upload → record → copy link), the MEDIA tab's file-manager gallery, the `+` upload panel and the per-file copy/delete menu | `media/BlossomLibrary.kt`, `media/{FileKinds,MediaSort,MediaFormat,UploadKind}.kt`, `ui/media/gallery/*`, `db/BlossomBlob*.kt`, `docs/MEDIA.md` |
| **Blossom server mechanism** — pooled uploader, BUD-01 auth, per-server enable/default, custom servers, compression toggles, published-list (kind 10063) sync, settings screen | `media/blossom/`, `ui/settings/BlossomSettingsScreen.kt`, `lists/{PublishedRelayLists,RelayListFetcher}.kt`, `docs/BLOSSOM.md` |
| **Beaver Mode** — auto uploads follow the account's published Blossom server list (kind 10063), re-read from the relays per upload; local list as fallback | `BlossomServerPool.resolveUploadCandidates` (`shared-core`), `media/blossom/BlossomUploader.kt`, `ui/settings/BlossomSettingsScreen.kt` |
| **Relay management** — add / remove / sync (NIP-65) / import / export the active account's relays; T-Post-only cut of upstream's screen without the Global-feed section | `ui/settings/{RelayManagementScreen,RelayManagementViewModel}.kt`, `lists/{RelayFileFormat,RelayListFetcher,PublishedRelayLists}.kt` |
| **App lock** — PIN, scrambled keypad, auto-lock timeout that survives process death, lock gate drawn instead of the app | `security/AppLockManager.kt`, `security/BackgroundPinTimeout.kt`, `ui/lock/*` |
| **Duress PIN** — wipes DB + DataStore + files + Keystore and restarts into onboarding | `security/DataWiper.kt`, `ui/lock/PinLockScreen.kt` |
| **Screenshot blocker** — app-wide `FLAG_SECURE` | `MainActivity` + `settings.screenshotBlockEnabled` |
| **Screen time** — daily budget, parental PIN, 30-minute grace | `security/ScreenTimeManager.kt`, `ui/lock/ScreenTimeLockScreen.kt`, `ui/settings/ScreenTimeSettingsScreen.kt` |
| **Content filters** — blocked authors, NSFW hiding, hidden/bleeped words, parental gate | `settings/ContentFilter*.kt`, `ui/settings/ContentFiltersScreen.kt` |
| **Stealth Notepad front** — launcher alias disguise plus a full decoy notepad vault (notes, checklists, folders) and the secret tap sequence to get back | `stealth/StealthManager.kt`, `ui/decoy/*`, `notes/{NotesCrypto,NotesRepository,DecoyNotesRepository,DecoyNotesViewModel,ChecklistData}.kt`, manifest `<activity-alias>` entries |
| **Tor / Orbot routing + kill-switch, external-link gate** | `settings/` (`torEnabled`, `torKillSwitch`, `confirmExternalLinks`), `MainActivity` |

### Removed after the first port — the note composer

T-Post 0.2.0 shipped the upstream composer whole. 0.3.0 deleted it, because
T-Post never publishes a note; the only thing it needed from that screen was the
Blossom upload. Specifically gone from the T-Post tree:

| Removed in 0.3.0 | What it was |
|---|---|
| `ui/compose/*` (4 files) | `ComposeScreen`, `ComposeViewModel`, `MentionTransformation`, `ComposeExitGate` |
| `ui/feed/*` (3 files) | `NoteContent`, `NoteBodyText`, `QuotePreview` — note rendering |
| `ui/media/InlineAudioPlayer.kt`, `ui/media/InlineVideoPolicy.kt` | Inline note media players |
| `BottomTab.WRITE`, `ROUTE_WRITE` | The tab itself, replaced by `MEDIA` / `ROUTE_MEDIA` |
| NIP-88 polls, drafts, content warnings, mentions, quote/reply/quote-folder | Composer-only features |

`ui/media/{ImageViewer,VideoViewer}.kt` were **kept** and are now used by the
gallery as the full-screen previews. Everything else in the upload chain —
`BlossomAuth`, `BlossomClient`, `BlossomUploader`, `BlossomServerPool`,
`MediaProcessor` — is upstream T-Bone code, unchanged apart from the caller.

### Removed vs T-Bone XDC — webxdc, everywhere

Deleted from the app **and the source tree**:

| Removed | What it was |
|---|---|
| `webxdc/*` (9 files) | `WebxdcBridge`, `WebxdcShim`, `XdcArchive`, `XdcHtml`, `XdcModels`, `XdcNipDc`, `XdcRepository`, `XdcUpdateStore`, `XdcWebViewClient` |
| `ui/toolbox/webxdc/*` (6 files) | `XdcScreen`, `XdcPlayerScreen`, `XdcPlayerViewModel`, `XdcViewModel`, `XdcAddToolDialog`, `XdcToolIcons` |
| `app/src/test/.../webxdc/*` (7 files) | The `.xdc` archive/harness/NIP-DC unit tests |
| `docs/WEBXDC.md` | The webxdc tool documentation |
| `nostr/EventKind.kt` | `WEBXDC_UPDATE` (4932), `WEBXDC_REALTIME` (20932) kinds |
| `settings/AppSettings.kt` | `xdcCustomTools` / `setXdcCustomTools` preference + codec |
| `res/xml/file_paths.xml` | `webxdc_share` FileProvider path |
| `util/CacheCleaner.kt` | `webxdc_share` cache pruning |
| `build.gradle.kts` | `xdcFixtures` / `xdcHarnessOut` test flags |
| Bottom bar | `BottomTab.WEBXDC` — replaced by the tab that became `BottomTab.MEDIA` |
| Nav graph | `webxdc` and `webxdc_player/{appId}` routes |

`scripts/no-webxdc-check.sh` fails the build if any of that comes back.

### Renamed

- `applicationId`: `social.tbone.xdc` → **`social.tpost`** (installs alongside
  T-Bone, the T-Bone fork and T-Bone XDC).
- App label: "T-Bone XDC" → **"T-Post"**; beta label "T-Post Beta".
- Stealth launcher alias: `.LauncherTBone` → **`.LauncherTPost`**.
- Bottom navigation: was `WEBXDC | SETTINGS`, now **`MEDIA | SETTINGS`**.
- Launcher icon: new T-post-fence artwork (below), generated by
  `scripts/make-icon.py` from one SVG.

## Structural notes

- `namespace` (generated code) stays `social.tbone` — avoids touching 200+
  files; install identity comes from `applicationId`.
- Kotlin packages stay `social.tbone.*` (kept files are verbatim copies from
  upstream; the only edits are the ones listed above).
- FileProvider authority `${applicationId}.fileprovider` resolves to
  `social.tpost.fileprovider` — no conflict with any sibling install.
- The MEDIA tab is the **root destination**, so the album starts on the
  gallery; the upload panel is an overlay (`+`), not a route.

## The icon

The icon is the bottom of a T-post — shaft out of the top of frame, spade
plate at the foot, two barbed wire strands meeting the steel from both sides —
drawn the way the original T-Bone mark is drawn: **white line art on pure
black**, one stroke weight, round caps, no fills and no gradients.

One source of truth (`scripts/make-icon.py`) renders the adaptive vector layers
(`ic_launcher_background.xml` solid black + `ic_launcher_foreground.xml`
strokes), every legacy mipmap, and the 1024 px artwork in `docs/icon/`.

## Adding features ("whenever I want")

1. Branch from `main`, code, run `./scripts/privacy-check.sh` and
   `./scripts/no-webxdc-check.sh`.
2. Open a PR (CI runs both gates) or commit straight to `main`.
3. Release with `./scripts/make-release.sh <version>` → tag → push.
   Details: `CONTRIBUTING.md`, `docs/RELEASE.md`.

## If upstream T-Bone publishes changes

1. Fetch `https://github.com/toddsmith456/T-Bone-`.
2. Diff `app/src/main/kotlin/social/tbone` against this tree; most files are
   still verbatim, so upstream fixes apply directly.
3. Keep T-Post-only files: `ui/BonyNavHost.kt`, `ui/components/BonyBottomBar.kt`,
   `ui/settings/SettingsScreen.kt`, `ui/settings/SettingsViewModel.kt`,
   `ui/media/gallery/`, `media/{BlossomLibrary,FileKinds,MediaSort,MediaFormat,
   UploadKind}.kt`, `MainActivity.kt`, `BonyApp.kt`,
   `scripts/make-icon.py`, the icon resources, `FORK.md`, and this docs set.
4. Never re-import `webxdc/`, `ui/toolbox/webxdc/` or NIP-DC kinds — the
   no-webxdc gate will reject it.

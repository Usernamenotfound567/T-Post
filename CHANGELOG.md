# Changelog

All notable changes to T-Post are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/);
versions follow [Semantic Versioning](https://semver.org/).

## [0.9.0] — 2026-12-24

### Added
- **Meme Machine** (Android and Desktop): a per-day-posted image tool that
  spreads exactly N posts evenly across a chosen daily window (e.g. Fri
  7:00–19:00 with 4 posts), posting pictures from a user-managed queue via the
  active account as kind-1 notes with `imeta` attachments. Off-window days
  post nothing; when the queue empties the machine stops posting and notifies
  the user once.
- **Bridged pinned comments**: an author's pinned comment from a bridged post
  is bridged as a NIP-10 reply under the post (root = the bridged note).
  Enabled by default per bridge; can be toggled in the bridge list and is
  carried through bridge backup export/import.
- The desktop bridge now shows a **Pinned comments: ON/OFF** toggle (same as
  the Android "Bridge pinned comments" switch) plus a new **Skip posts with
  videos** checkbox (and per-bridge toggle) in the add-bridge dialog.

### Changed
- Bridge scheduling is now **staggered**: adding or re-syncing a bridge
  re-balances the whole enabled set so each bridge lands on its own minute
  mark of the hour and they no longer pile up in the same short period.

### Fixed
- **Bridged posts with videos were published as photos**: the parser no longer
  mistakes a video post's poster frame for an image, and the merge now lets
  the desktop SSR video win over the plugin's image/poster-frame view.
- **Wrong-post pinned comments**: the same-story matcher no longer conflates
  distinct posts via profile-root permalinks (or via identical empty
  captions), and comment extraction now skips nested/shared-story subtrees so
  a shared story's comments are never bridged under the hosting post.
- **Pinning comments too often missed**: bridges now prefer the pinned
  comment carried in the fresh timeline payload, then fall back to a capped
  permalink re-fetch (max 6 per sync), and a follow-up pass re-checks recent
  posts for a pinned comment that appeared after the first sync.
- Desktop bridge export/import now round-trips `bridgePinnedComments` and the
  per-post pinned-comment fingerprint/event-id.

## [0.8.19] — 2026-12-23

### Added
- **Video upload quality (High/Mid/Low)** on Android and Desktop: a picker
  runs a two-pass 720p H.264/AAC transcode (metadata and chapters stripped,
  faststart) via the ffmpeg already bundled for the Linked Media Downloader.
  The chosen binary is checked for `libx264` support before use; any failure
  (no suitable ffmpeg, encoder error, timeout) falls back to uploading the
  original file unchanged. (PR #5 by Usernamenotfound567.)
- The Linked Media Downloader now runs every downloaded video through the
  same two-pass transcode before upload, and its default quality tier moves
  from "Best (720p max)" to "Mid".
- Desktop activity log (downloads, uploads, transcode/ffmpeg runs) written to
  `<data dir>/tpost.log` for diagnosing problems without a terminal attached.
- Sent Outbox posts keep their local media and stay readable until manually
  deleted, instead of having their attachments removed right after sending.
  (PR #6 by Usernamenotfound567.)

### Security
- The new Desktop activity log can contain download URLs and upload file
  paths, so it is AES-256-GCM encrypted at rest with its own per-install key
  (`<data dir>/log.key`), independent of the key-vault passphrase, instead of
  being written in plain text.

## [0.8.18] — 2026-12-22

### Added
- HEIC/HEIF image uploads on Android and Desktop. The image is uploaded in
  its original format — no JPEG re-encode — with all metadata (EXIF, XMP,
  Apple's `sefd` capture-time box, C2PA/JUMBF manifests, and anything else
  carried as a HEIC metadata item) removed by a pure-Kotlin ISO-BMFF
  stripper before the bytes leave the device. Stripping uses an allow-list
  of known image item types: an item type the stripper has never heard of
  is removed, not kept. If a file can't be verified clean, the upload is
  blocked instead of sending the original bytes. (PR #4 by
  Usernamenotfound567.)
- Blossom uploads keep a HEIC/HEIF file labelled as such even when a server
  mislabels the blob URL (`.mp4`, from sniffing the shared ISO-BMFF
  container with video).

### Security
- The HEIC stripper fails the upload — rather than silently passing the box
  through — if a file carries metadata outside the standard item model
  (e.g. a vendor or location box placed directly under the container's
  `meta` structure instead of as a declared item). The stripped output is
  also re-parsed and re-checked before upload to catch any case where the
  rewrite itself left something behind.

## [0.8.17] — 2026-12-20

Android-only feature release.

### Added
- Android: Blossom uploads show live progress in the MEDIA tab upload pill —
  percent complete and the average transfer speed, next to the existing
  "n / total" batch counter. When an upload fails over to the next server
  the percentage holds and then continues instead of starting over, matching
  the Desktop behaviour from 0.8.16. (PR #2 by Usernamenotfound567, porting
  PR #1.)

### Fixed
- Android: in a multi-file upload batch, the percent and speed now reset
  for each new file instead of briefly showing the previous file's 100%
  while the next file's first progress report is on its way.

## [0.8.16] — 2026-12-16

Desktop-only release: the Linux `.deb` and `.rpm` packages. The Android app
and the Alpine Linux package are unchanged and stay on 0.8.15.

### Added
- Desktop: Blossom uploads show live progress in the status banner — percent
  complete and the average transfer speed. When an upload fails over to the
  next server the percentage holds and then continues instead of starting
  over. (PR #1 by Usernamenotfound567.)
- Desktop: the Settings tab groups its options into collapsible sections,
  each with a one-line summary; the active account, the default Blossom
  server and the Tor requirement are dropdown selectors. (PR #1.)

### Fixed
- Desktop: the new settings dropdowns could not be opened by clicking them.
  A read-only text field consumes the click itself; an invisible layer above
  the field now receives it.

### Changed
- New `Desktop Release` workflow: pushing a `desktop-v<version>` tag builds
  and publishes the desktop packages only, without starting the Android,
  Alpine or Zapstore release pipeline.

## [0.8.15] — 2026-12-13

### Added
- **Relay management** (ported from upstream T-Bone, cut down to what T-Post
  uses relays for): Settings → POSTING → relays. Add, remove, sync from the
  published NIP-65 list (kind 10002), import and export the active account's
  relays. T-Post has no feed, so relays are only publish targets — scheduled
  notes, Dead Man's Switch notes, outbox posts and social bridges — and the
  place its own published lists are read from. An account with no relays of its
  own keeps publishing to the built-in relays, as before.
- **Beaver Mode** (from upstream T-Bone) in Settings → Blossom. An upload
  without a picked server goes to the account's published Blossom server list
  (BUD-03, kind 10063), re-read from the relays for every upload; if that list
  cannot be read, the local server list is used. The upload screens also offer
  the published servers, and a picked server is the only one tried — upstream's
  rules, unchanged.
- Bridged accounts now say **"Bridged from <platform> by T-Post"**. The mirrored
  Nostr profile's bio starts with the line, and every bridged note, article and
  pinned-comment reply carries a NIP-48 `proxy` tag pointing at its source
  object. Bridges created by earlier versions are updated in place: their
  profile is re-published on the next app start or sync.
- **Restore defaults** in Settings → Blossom re-adds the built-in servers
  without touching custom ones.

### Fixed
- Any Blossom server can be removed, including the built-in defaults. Removing
  the last one used to refill the pool with all eighteen defaults on the next
  start; an empty pool now stays empty and an upload says why it cannot run.
- Removing several Blossom servers in quick succession could put an earlier one
  back: each edit started from a stale in-memory copy of the pool. Edits are now
  computed from the stored set.
- Gallery thumbnails no longer spin forever on videos. Thumbnail generation ran
  on the main thread, where Android forbids network access, so every thumbnail
  failed before it started (images hid that behind the full-size fallback) and
  a failed video tile kept drawing its spinner. Generation now runs on a
  background thread with real timeouts, at most three thumbnails at a time; a
  failed tile shows the file glyph and is retried later. Video thumbnails fetch
  only the first 3 MB of a file unless the whole file is needed for the frame.
- Bridged accounts no longer all publish at once. Each bridge gets a stable
  time slot of its own, so bridges created together — or all overdue after a
  reboot — wake up one after another, and bridged posts from this device are
  kept at least three seconds apart however many bridges are syncing.

### Changed
- Database schema v25: `fb_bridges.attributionVersion` records which bridges
  still need their profile re-published with the attribution line.

## [0.8.14] — 2026-12-02

### Added
- Desktop & Alpine Linux parity (`shared-core`, Compose Desktop GUI, Alpine Web API/UI): file-explorer Media folders (create, rename, delete, move, copy with per-folder deduplication), Outbox post queue with attachment support & automatic retry, Harbor Social Bridge `<server>|<64-hex>` auto-detection, and `BridgeTimestampMode` (`Bridged` / `Matched`) toggle + encrypted `.tpost-bridge` backup/restore support.
- Unified Linux & Android release pipeline (`.github/workflows/build-release.yml`) now publishes `x86_64` / `arm64` `.deb` and `.rpm` Desktop packages alongside the pure-musl Alpine `.apk` and signed Android `arm64-v8a` release APK with combined `SHA256SUMS.txt`.

### Fixed
- Desktop JAR now embeds `Implementation-Version` in its manifest so `T-Post Desktop` reports the live release version instead of falling back to `0.8.0`.
- Restyled Desktop GUI and Alpine Web UI to the canonical Bony dark palette (`#0A0A0A` / `#7FDE6B`) and updated `nfpm-desktop.yaml`, `social.tpost.metainfo.xml`, and `APKBUILD` metadata (removing stale Mastodon references and updating Alpine `depends` to `cmd:java ca-certificates`).

## [0.8.13] — 2026-12-02

### Added
- File-explorer style Media folders: visible clickable folder tiles/rows positioned above files (both grid and list view), navigating into a dedicated folder view (`← <folder>` top bar + back navigation), with `Create folder` actions in the top bar, upload panel, and empty library state plus per-folder Blossom URL deduplication.

### Fixed
- Restyled Outbox screens (`OutboxScreen`, `OutboxComposerScreen`, and the `ToolsScreen` entry) to use `BonyColors` / `BonyType` / `appBorder` styling instead of default Material 3 container purple.
- Restored `toddsmith456/T-Post` release/Zapstore pins (`7b6945b7...`), set explicit `android-34` / `build-tools;34.0.0` SDK packages in CI/release workflows, and ensured executable permissions (`100755`) on `gradlew` and repo scripts.

## [0.8.12] — 2026-12-01

### Fixed
- Outbox now auto-sends when network returns: `ConnectivityChangeReceiver` re-enqueues pending work immediately on `CONNECTIVITY_CHANGE`, `BootCompletedReceiver` recovers after reboot, and `needsRetry` is set when the vault is locked so WorkManager retries instead of abandoning the queue.

### Changed
- Release builds ship only the `arm64-v8a` APK (no universal APK) — see `build-release.yml`.

## [0.8.10] — 2026-11-29

### Fixed
- Match `EXPECTED_CERT_SHA256` directly in `apksigner` output.

## [0.8.9] — 2026-11-29

### Fixed
- Fallback to any built release APK in `app/build/outputs/apk/direct/release/` when copying `arm64-v8a` artifact.

## [0.8.8] — 2026-11-29

### Changed
- GitHub Release workflow now builds and uploads only `T-Post-<version>-direct-arm64-v8a-release.apk` + `SHA256SUMS.txt`.

## [0.8.7] — 2026-11-29

### Fixed
- Skip `lintVital` in `build-release.yml` (`SKIP_LINT: '1'`) to prevent release-only lint/OOM failures during APK matrix assembly.

## [0.8.6] — 2026-11-29

### Fixed
- Fix Kotlin compilation errors in Outbox (`OutboxWorker` `JsonArray` tags, `OutboxViewModel` `activeAccount.first()`, `ToolsScreen` `ToolRow`).
- Restore executable permissions (`100755`) on `scripts/*.sh` and `packaging/bin/*.sh` for Linux/Alpine CI builds.

## [0.8.5] — 2026-11-21

### Added — Outbox (Send When Connected)
- New **Outbox** tool for queuing posts and media when offline or on poor connections, automatically uploading to Blossom first and publishing to Nostr once validated internet is available (`WorkManager` + short-lived `dataSync` foreground service).
- Per-attachment Blossom upload state in Room (`outbox_posts`, `outbox_attachments`) for resumable retries.
- User controls for **Wi-Fi / Unmetered only**, **Expiration** (`Never`, `24h`, `7 days`), **Notify when sent**, **Send Now**, and **Waiting for unlock** notifications when the vault is locked.

## [0.8.4] — 2026-11-21

Social Bridges release, Android-only. Mastodon / Fediverse is gone, Substack and
MySpace arrive (Substack as NIP-23 long-form articles, not notes), the F-Droid
build flavour is scrapped, and this release intentionally ships **Android APKs
only** — no Linux packages.

### Removed — Mastodon / Fediverse as a bridging option

The `MASTODON` platform is gone: `MastodonBridgeParser` is deleted, along with its
branches in `SocialBridgeFetcher` and `SocialBridgeUrlNormalizer`. Fediverse
handles (`@user@instance.tld`, `https://instance.tld/@user`) are no longer
auto-detected, so pasting one no longer creates a bridge that looks alive and never
syncs.

Rows created by older versions still carry `platform = 'MASTODON'`, and those are
handled explicitly rather than being silently re-labelled as Facebook:

- `BridgePlatform.RETIRED_IDS` / `isRetired()` / `fromIdOrNull()` /
  `displayNameForId()`;
- `syncBridge()` returns a specific error and stores it as the bridge's
  `lastError` instead of scraping a Fediverse URL through the Facebook parser;
- the alarm scheduler skips retired bridges, so nothing keeps waking the phone for
  a bridge that can only fail;
- the bridges list labels them "Mastodon (retired)" with a note to delete and
  recreate, and the platform filter no longer counts them as Facebook;
- the desktop engine refuses them the same way.

### Added — Substack, published as NIP-23 long-form articles

`SUBSTACK` bridges a publication (`newsletter.substack.com`, `substack.com/@handle`,
or a custom domain pasted with its scheme) and publishes each essay as a
**`kind 30023`** article instead of a `kind 1` note. A note would lose the title,
flatten the headings, and in most clients truncate everything after a few
paragraphs — for an essay that is not a mirror, it is a shredder.

- `SubstackBridgeParser` reads the publication RSS (`/feed`, full `content:encoded`)
  and falls back to the archive JSON API (`/api/v1/archive?sort=new&limit=20`) when
  the feed is disabled or paywalled. Both failure messages are reported, because
  the fixes differ.
- `SubstackBridgeParser.htmlToMarkdown()` keeps headings, emphasis, lists, quotes,
  code and links, rewrites truncated link text to the real URL, and strips scripts,
  styles and Substack's subscribe/paywall widgets so a mirrored article reads like
  the article.
- `FacebookBridgeNoteBuilder.buildLongFormNote()` emits `kind 30023` with `d`,
  `title`, `summary`, `published_at`, `t` hashtags and the usual NIP-92 `imeta`
  media tags. The `d` tag is the source slug, so re-syncing an article replaces the
  event instead of duplicating it.
- Paywalled posts mirror only the public preview — never the paid full text.
- Routing is decided from the payload as well as the platform, so a restored backup
  or a future long-form source lands in the right builder without new branches.

### Added — MySpace

`MYSPACE` bridges a public profile (`myspace.com/tom`, `tom`, `@tom`) by reading the
server-rendered page and its hydration JSON, with Open Graph as the identity
fallback. MySpace serves most timelines only to signed-in sessions, so a profile
that yields an identity but no posts is rejected with an explanation rather than
being mirrored as an empty account forever.

### Removed — the F-Droid build flavour

The `fdroid` product flavour, its manifest overlay (`app/src/fdroid/`) and the
F-Droid submission metadata (`metadata/social.tpost.yml`) are deleted, and the CI
workflows, matrix script and release manifest no longer reference them. One
`direct` flavour remains, so task names, output paths and the release manifest keep
working unchanged. Zapstore publishes this same APK — it has no objection to
`REQUEST_INSTALL_PACKAGES`, which was the only reason the second flavour existed.

### Verified — the 720p ceiling on linked-video downloads

Downloading a video from a pasted link is capped at **720p**, and that was already
true of the shared command builder; this release re-verifies it end to end rather
than adding a second, competing limit:

- `LinkedVideoQuality.MAX_SUPPORTED_HEIGHT = 720`, and `BEST` *is* 720p;
- the UI picker only offers heights ≤ 720 (`availableHeights`), and the "exact
  stream" list filters taller streams out entirely;
- `LinkedMediaCommandBuilder` clamps the `-f` selector and drops any explicit
  format above the cap, so a stale saved preference or a crafted request cannot
  widen it;
- the desktop and Alpine paths go through the same builder, so they inherit it;
- bridged-account video stays smaller still (`LinkedVideoQuality.BRIDGE` = 360p).

Covered by `LinkedMediaDownloaderTest` (`buildVideoFormatSelector_neverExceedsTheCapEvenWithRemovedQuality`,
`buildCliArgs_dropsExplicitStreamAbove720p`, `availableHeights_hidesStreamsAboveTheCap`).

### Added — Zapstore packaging, ready for the owner to sign

`zapstore.yaml` is correct for zsp v2 and carries `repository` as the repository's
NIP-34 naddr, so the app page shows a real source instead of none.
`scripts/publish-zapstore.sh` verifies the APK (package, `versionName`, per-ABI
`versionCode`, release certificate, owner pubkey) and publishes in one command.

The listing itself is **not** published: an attempt signed by the build host's key
was retracted in full — application, release, asset and NIP-C1 claim — because the
T-Post profile has to be the one signing. See
`docs/reviews/2026-11-21-zapstore-publishing.md`.

## [0.8.3] — 2026-11-21

Packaging release. Fixes a report that `tpost-0.7.5-1.x86_64` could not be
installed at all, and adds the mitigations from
`docs/reviews/2026-11-21-java-runtime-dependency-and-java2shell.md`.
This is the first release since 0.8.0 that publishes the **whole matrix**:
Android, Debian/Ubuntu, Fedora/RHEL and Alpine.

### Fixed — the `.rpm` was uninstallable on a large share of RPM distributions

`packaging/nfpm-desktop.yaml` declared the Java dependency as

```yaml
- java-21-openjdk | java-17-openjdk | jre-headless
```

`|` is **Debian** syntax. RPM has no such operator, so the string degraded into a
hard requirement on the first token and the package refused to install wherever a
package literally named `java-21-openjdk` is absent — openSUSE Leap 15.5, Fedora 44
(which ships only `java-25-openjdk`/`java-latest-openjdk`), and minimal
`jre-headless` installs. The symptom was zypper's
`nothing provides java-21-openjdk needed by tpost-0.7.5-1.x86_64`.

- The RPM now uses a **rich dependency** (rpm ≥ 4.13, i.e. every EL8+/Fedora/openSUSE
  Leap 15+): `(java-21-openjdk or java-17-openjdk or java-25-openjdk or java-latest-openjdk)`.
  All modules target JVM 17 bytecode, so 17 is genuinely sufficient.
- The dependency is on the **full** runtime, not `*-headless`: Compose Desktop needs
  `libawt_xawt.so`, so a headless-only requirement installs cleanly and then dies
  with `HeadlessException`. The Alpine daemon, which really is headless, keeps its
  own policy.
- The Alpine package no longer hard-codes `openjdk21-jre-headless`; it depends on
  **`cmd:java`**, apk's virtual provider for any package that installs `/usr/bin/java`.
- The `.deb` alternative list gained `openjdk-25-jre` and `default-jre` stays first.

### Fixed — launchers now fail with a fix, not a stack trace

`packaging/bin/tpost-desktop.sh` and `tpost-alpine.sh` used to `exec java` and hope.
They now parse the JVM's major version and, when it is missing or older than 17,
print the exact `dnf`/`zypper`/`apt`/`apk` command and exit 1. A Java 8 or 11
runtime produces a three-line hint instead of `UnsupportedClassVersionError`.

### Mitigated — Java2Shell (CVE-2026-114938)

A heap out-of-bounds write in HotSpot's AVX-512 Base64 decoder (OpenJDK 17.0.6+,
21, 25, 27; fixed in 17.0.21.1 / 21.0.13.1 / 25.0.5.1 / 27.0.1.1). It needs an
x86-64 CPU with `avx512vbmi` and attacker-controlled Base64 reaching
`java.util.Base64.Decoder`.

- **Android is not affected** (ART, not HotSpot).
- **Desktop is not remotely reachable in the current feature set**: the only
  remote-input decode site is NIP-44, and the desktop GUI has no DM inbox yet. The
  live paths need the user to open a hostile backup or vault file.
- **The Alpine daemon is the closer analogue** — a loopback HTTP server that decodes
  attacker-influenced Base64 behind a bearer token.
- Both launchers now pass **`-XX:-UseBASE64Intrinsics`**, which disables the
  vulnerable intrinsic. It is removable per-launch with
  `TPOST_NO_BASE64_WORKAROUND=1`, and should be dropped once the packaged JVM is
  known to be at or above the fixed builds. Patching the JVM remains the real fix.

### Added — `scripts/verify-package-deps.sh`

A release gate that inspects the **built** `.deb`/`.rpm`/`.apk` metadata and fails
on: a `|` in an RPM relation, a package with no Java relation, and a launcher
without the version gate or the Base64 stopgap. It also exercises the launcher
against a fake Java 11 to prove the error path works. The 0.7.5 bug would have been
caught by this script.

### Release scope

Full matrix: 4 `direct` APKs, 4 `fdroid` APKs, `amd64`/`arm64` `.deb`, `x86_64`/
`aarch64` `.rpm`, `x86_64`/`aarch64` Alpine packages, and `SHA256SUMS.txt`.

## [0.8.2] — 2026-11-21

Security bundle. Everything here is from the audit in
`docs/reviews/2026-11-21-bug-audit.md`; no product behaviour changed except the
two explicitly noted items.

### Fixed — P0: Desktop & Alpine encrypted every key with a passphrase published in this repository

`DesktopTPostEngine` handed the key vault a hardcoded default:

```kotlin
(System.getenv("TPOST_VAULT_PASSPHRASE") ?: "tpost-desktop-local").toCharArray()
```

`DesktopKeyVault` is sound (PBKDF2-HMAC-SHA256, 120 000 iterations, AES-256-GCM,
fresh salt + IV per write, atomic replace, `0600`), but the key was a literal in a
public repo — so `vault.enc` was, in practice, plaintext to anyone who could read
the file.

- New `DesktopVaultPassphrase` resolves the passphrase in a documented order:
  1. `TPOST_VAULT_PASSPHRASE` if set (best: secret lives outside the data dir),
  2. otherwise a **per-install random 32-byte key** at `<dataDir>/vault.key`, written
     `0600` with `CREATE_NEW` semantics so two racing processes cannot diverge,
  3. otherwise refuse to start.
- `DesktopKeyVault.migrateIfNeeded()` opens a vault written by <= 0.8.1 **once**
  with the legacy literal and re-encrypts it with the real key material on first
  launch. If neither passphrase works the engine now **fails closed** instead of
  continuing, because a later write would have replaced the user's keys with an
  empty vault.
- The Alpine server had the same defect (`"tpost-alpine-local"`) and now uses the
  same provider.

**Residual risk, stated plainly:** the machine-key fallback keeps key and
ciphertext in the same directory, so it does not protect against an attacker who
gets the whole directory. It removes the "secret is in the public source" defect.
Operators who want real protection set `TPOST_VAULT_PASSPHRASE`.

### Fixed — P2: Alpine web server authentication

- **Bearer token only.** The `?token=` query-string path is gone; tokens in a
  query string end up in browser history, `Referer` headers and access logs. The
  UI token now travels in the URL **fragment** (`#token=…`), which browsers never
  send to the server, and the page reads it from `location.hash`.
- **Constant-time comparison** (`MessageDigest.isEqual`) instead of `String ==`,
  on the only gate in front of `/api/keys/*` and `/api/security/duress-wipe`.
- The HTML shell is served unauthenticated (it contains no data) so the fragment
  token can be used at all; every `/api/*` endpoint still requires the bearer.

### Fixed — P2: `/api/media/upload` had no size limit

An unbounded `input.copyTo(file)` could fill the volume that `vault.enc` and
`state.json` live on. Uploads are now capped at 2 GiB, checked against
`Content-Length` up front, against `usableSpace` before writing, and enforced
during the copy loop; oversized bodies get `413`, a full disk gets `507`.

### Fixed — P3: legacy PIN comparison is constant-time

`PinHasher.verify` compared pre-`v1` SHA-256 hashes with `==`; it now uses the
same constant-time comparison as the `v1` path.

### Tests

- `DesktopVaultSecurityTest` (new, 6 cases): the public literal is no longer a
  default; `vault.key` is 64 hex chars, stable across calls, and not
  group/world-readable; two installs get different keys; a vault written with the
  legacy literal is re-encrypted exactly once and the legacy literal stops
  working; an unreadable vault **throws** instead of starting empty.
- `AlpineServerTest.authIsBearerOnlyAndTokenIsNotServedInThePage` (new): a
  query-string token is `401`, a wrong bearer is `401`, the destructive
  `/api/security/duress-wipe` is unreachable over a query string, and the served
  HTML reads the token from `location.hash` instead of embedding it.
- `:shared-core:jvmTest` 89/89, `:desktopApp:test` 1/1, `:alpineApp:test` 2/2.

### Fixed — packaging: the `.rpm` could not be built at all

`packaging/nfpm-desktop.yaml` declared an RPM dependency as
`java-21-openjdk | java-17-openjdk | jre-headless`. `|` is Debian syntax; nFPM
rejects it as a malformed relation, so `nfpm package -p rpm` aborted. RPM rich
dependencies are the equivalent and now build.

### Release scope

This release publishes **Android `direct` arm64-v8a and armeabi-v7a only**. The
`x86`/`x86_64` APKs, the F-Droid flavour, and the `.deb`/`.rpm`/Alpine packages
are built from the same commit but are **not** attached to the NIP-82 release
until the remaining build matrix is verified.

## [0.8.1] — 2026-11-21

### Fixed — Bridged Accounts Published Videos as Pictures

- **Bridged videos are now real videos.** Facebook, Bluesky, Mastodon and Telegram
  bridges uploaded only a video's **poster frame**, so every bridged clip arrived
  on Nostr as a still image. The parsers now carry the playable media
  (`BridgeVideoAttachment`), the bridge downloads it, compresses it and uploads it
  as `video/mp4` with a proper NIP-92 `imeta` tag carrying `m video/mp4`,
  `dim`, `duration` and the poster frame as `image` — so clients render a player.
  - Mastodon: `video` attachments were dropped entirely and `gifv` was flattened
    to its poster; both are now bridged as video.
  - Bluesky: `app.bsky.embed.video#view` contributed only its `thumbnail`; the
    post permalink is now resolved through yt-dlp instead.
  - Telegram: `<video src>` / `<video>` poster / duration badge are parsed.
  - Facebook: stories carrying a `Video` node, a native playback URL or a
    `/videos/` permalink are bridged as video; a video's poster never lands in
    the post's photo album any more.

- **Bridged videos have a hard 50 MB ceiling after compression.** New
  `VideoUploadPolicy.PROFILE_BRIDGE` (360p, 50 MB, `hardByteCap`) encodes with a
  bitrate derived from the byte budget, retries on a lower bitrate ladder when the
  first pass overshoots, and never upload bytes above the cap. Because bridge
  syncs run unattended, a video that cannot fit is skipped instead of failing the
  whole post — the text still publishes.

- **Bridged videos are downloaded at 360p in the first place**, so the file is
  already small before any compression runs (`LinkedMediaDownloadRequest.forBridge`).

### Changed — 720p Is Now the Download Ceiling Everywhere

- **Removed the 1080p / 1440p / 2160p (4K) options** from the linked-media
  downloader. `LinkedVideoQuality` now offers `Best (720p max)`, `720p`, `480p`
  and `360p`, and `MAX_SUPPORTED_HEIGHT = 720` is enforced in three places: the
  quality picker, `LinkedMediaInfo.availableHeights`, the exact-stream picker, and
  `LinkedMediaCommandBuilder` (which discards an explicitly-picked stream above
  720p and falls back to the capped auto selector).
- Saved preferences that still hold a removed id (`"1080p"`, `"2160p"`, …)
  degrade to `720p` instead of failing.
- yt-dlp now also gets `-S res:<cap>,+size`, so at a given height the smallest
  stream wins.

### Tests

- `VideoUploadPolicyTest` (new): bridge profile shape, 50 MB ceiling, bitrate
  sizing across 60 s / 10 min / 4 h clips, unknown-duration fallback.
- `LinkedMediaDownloaderTest`: 720p cap, legacy id degradation, explicit-stream
  rejection above the cap, `availableHeights` filtering, bridge 360p preset.
- `FacebookBridgeNoteBuilderTest`: a video is published as `m video/mp4` with one
  `imeta` tag, poster attached as `image`, duration formatting, and image media
  never gaining video fields.

## [0.8.0] — 2026-11-22

### Added — DBase-Style Linked Media Downloader → Instant Blossom Upload

- **Fitted directly inside the `MEDIA` tab** (`+` Add button → **Download linked media** on Android; dedicated **Download Linked Media → Blossom** section inside `MEDIA` on Linux Desktop & Alpine Web UI):
  - Powered by bundled **`yt-dlp` + `FFmpeg`** (`youtubedl-android` 0.18.1, GPL-3.0) on Android and local `yt-dlp`/`ffmpeg` (+ direct HTTP media fallback) on Linux Desktop and Alpine Linux — supporting all **1,750+ websites** supported by DBase Downloader (YouTube, X/Twitter, TikTok, Instagram, Reddit, Twitch, SoundCloud, Vimeo, Facebook, Bluesky, Bandcamp, Rumble, Odysee, PeerTube, Mastodon, Telegram, Dailymotion, Bilibili, Mixcloud, and more).
  - **Video & Audio mode, format, and quality controls**:
    - **Video**: `MP4` / `WebM` / `Original`, quality selector (`Best`, `2160p (4K)`, `1440p`, `1080p`, `720p`, `480p`, `360p`) plus expandable exact-stream selector from probed formats, with automatic FFmpeg best-audio merging.
    - **Audio**: `MP3` / `M4A` / `Opus` / `Original`, quality selector (`Best`, `320 kbps`, `192 kbps`, `128 kbps`, `96 kbps`).
  - **Metadata preview**: thumbnail, title, uploader, duration, provider badge, and available resolutions before downloading.
  - **Android Share Sheet integration (`ACTION_SEND`)**: sharing any URL from YouTube, X, TikTok, Instagram, Reddit, browsers, or any other app to **T-Post** automatically switches to the **`MEDIA`** tab, opens **Download linked media**, pre-fills the URL, and fetches metadata immediately (still gated safely behind PIN / Notepad stealth lock when active).
  - **Immediate Blossom upload**: as soon as downloading/converting finishes, T-Post uploads the media straight to your selected Blossom server (with full failover pool), adds it to your Media Gallery, copies the Blossom link to your clipboard, and deletes temporary cache files.
  - **Privacy & Tor-aware**: zero third-party downloader proxies, zero trackers, routes `yt-dlp` traffic through T-Post's Tor/Orbot proxy when Tor mode is enabled, and includes one-tap on-device `yt-dlp` engine updates.

### Packaging & Release Notes (`v0.8.0`, `versionCode=10`)

- **Android per-ABI APKs** (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86` for both `direct` and `fdroid` FOSS flavors — same per-ABI layout as DBase Downloader so every APK bundles full yt-dlp + FFmpeg while staying ~68 MiB).
- **Direct real-filename NIP-5A nsite downloads** (`nsite.run` backed by `files.sovbit.host` + `blossom.primal.net` + `nostr.download`, HTTP 200, 0 redirects, zero `<hash>.bin` filenames).

## [0.7.5] — 2026-11-22

### Fixed — Real Filenames for GitWorkshop.dev / NIP-82 Release Downloads

- **Eliminated `<hash>.bin` browser downloads on GitWorkshop.dev**:
  - Previously, Blossom servers like `blossom.primal.net` 302-redirected downloads to `r2a.primal.net/.../<sha256>.bin`, causing browsers to save every package as `<hash>.bin` instead of its real filename.
  - All `v0.7.5` release packages are now mirrored to `files.sovbit.host` (direct HTTP 200, zero redirects), `blossom.primal.net`, and `nostr.download`, and published via a **NIP-5A `kind 15128` nsite manifest** under `https://npub1xs0fk7a2easnz3ky0wayz53tmlvqdk3uvmta42xxw5gxcguhul6qhv7ykz.nsite.run/releases/v0.7.5/<filename>`.
  - Every NIP-82 `kind 3063` software asset points its `url` directly to the nsite path (HTTP 200, no redirect, real filename + exact MIME type) so clicking any asset on GitWorkshop.dev downloads with the exact `.apk`, `.deb`, `.rpm`, `.apk.tar.gz`, or `.txt` filename.
- **Added `.ngit/release.yaml` manifest** for repeatable `ngit release publish` releases across Android, Debian/Ubuntu, Fedora/RHEL, and pure-musl Alpine Linux.

### Packages Included (`v0.7.5`, `versionCode=9`)

- **Android (signed v2+v3, cert SHA-256 `7b6945b78f744b976026fe9a680e39aa0d92a68fc41d06ca3a512f79974474f7`):**
  - `T-Post-0.7.5-direct-universal-release.apk` (all ABIs, `social.tpost`, vCode 90)
  - `T-Post-0.7.5-direct-arm64-v8a-release.apk` (`arm64-v8a`, vCode 92)
  - `T-Post-0.7.5-direct-armeabi-v7a-release.apk` (`armeabi-v7a`, vCode 91)
  - `T-Post-0.7.5-direct-x86_64-release.apk` (`x86_64`, vCode 94)
  - `T-Post-0.7.5-direct-x86-release.apk` (`x86`, vCode 93)
  - `T-Post-0.7.5-fdroid-universal-release.apk` (F-Droid FOSS, zero `REQUEST_INSTALL_PACKAGES`, vCode 90)
- **Linux Desktop (Compose Multiplatform):**
  - `tpost_0.7.5_amd64.deb` / `tpost_0.7.5_arm64.deb` (Debian / Ubuntu)
  - `tpost-0.7.5-1.x86_64.rpm` / `tpost-0.7.5-1.aarch64.rpm` (Fedora / RHEL / openSUSE)
- **Alpine Linux (pure-musl JVM, zero native `.so`/Skiko deps):**
  - `tpost-alpine-0.7.5-r0-x86_64.apk.tar.gz` / `tpost-alpine-0.7.5-r0-aarch64.apk.tar.gz` (install directly: `apk add --allow-untrusted ./tpost-alpine-0.7.5-r0-x86_64.apk.tar.gz`)
- **Checksums:** `SHA256SUMS.txt`

## [0.7.0] — 2026-11-21

### Verified Blossom Downloads & Checksums (`v0.7.0`, `versionCode=8`)

All Android APKs are signed with the T-Post release key (SHA-256 cert fingerprint `7b6945b78f744b976026fe9a680e39aa0d92a68fc41d06ca3a512f79974474f7`, v2 + v3 verified) and mirrored on two content-addressed Blossom servers (`blossom.primal.net` and `nostr.download`). Full install and verification instructions: [`docs/releases/v0.7.0.md`](docs/releases/v0.7.0.md).

- **`SHA256SUMS.txt`** (`8f2237270512ecdf411c5646ec6bbe1ebae78c0553b0bf7550cafded0473c12c`):
  - Primal: `https://blossom.primal.net/8f2237270512ecdf411c5646ec6bbe1ebae78c0553b0bf7550cafded0473c12c.txt`
  - Mirror: `https://nostr.download/8f2237270512ecdf411c5646ec6bbe1ebae78c0553b0bf7550cafded0473c12c.txt`

| Artifact | Platform | Primary (`blossom.primal.net`) | Mirror (`nostr.download`) |
| --- | --- | --- | --- |
| `T-Post-0.7.0-direct-universal-release.apk` | Android (Universal) | `https://blossom.primal.net/bbfa660c7765dcb888744fbe76e9c873dbb83cc6ca68ff7160f33cfd2a507b92` | `https://nostr.download/bbfa660c7765dcb888744fbe76e9c873dbb83cc6ca68ff7160f33cfd2a507b92.zip` |
| `T-Post-0.7.0-direct-arm64-v8a-release.apk` | Android (`arm64-v8a`) | `https://blossom.primal.net/809e29cdda47a71253ef37eed0e340cac8169bee86d6c01b831e6a07d8c67b50` | `https://nostr.download/809e29cdda47a71253ef37eed0e340cac8169bee86d6c01b831e6a07d8c67b50.zip` |
| `T-Post-0.7.0-direct-armeabi-v7a-release.apk` | Android (`armeabi-v7a`) | `https://blossom.primal.net/66b6f6750c51f4d4793216d7d92ce6ab29525d5131907cef10fe69d99172cd47` | `https://nostr.download/66b6f6750c51f4d4793216d7d92ce6ab29525d5131907cef10fe69d99172cd47.zip` |
| `T-Post-0.7.0-direct-x86_64-release.apk` | Android (`x86_64`) | `https://blossom.primal.net/47ab099644e820077a1998d7e005bbbabec9d05701bdc5b1bea63f644598cb4e` | `https://nostr.download/47ab099644e820077a1998d7e005bbbabec9d05701bdc5b1bea63f644598cb4e.zip` |
| `T-Post-0.7.0-direct-x86-release.apk` | Android (`x86`) | `https://blossom.primal.net/fdee2375654a6b54b779a19f72f451f11f1f5bc1eecd9d5293650cb109051c31` | `https://nostr.download/fdee2375654a6b54b779a19f72f451f11f1f5bc1eecd9d5293650cb109051c31.zip` |
| `T-Post-0.7.0-fdroid-universal-release.apk` | Android (F-Droid FOSS) | `https://blossom.primal.net/db6e5e88b9e3a86d396ac7cc1a4e1f70b34f4ccc3c69482762ce2d49aa9ec690` | `https://nostr.download/db6e5e88b9e3a86d396ac7cc1a4e1f70b34f4ccc3c69482762ce2d49aa9ec690.zip` |
| `T-Post-0.7.0-beta-universal.apk` | Android Beta (`social.tpost.beta`) | `https://blossom.primal.net/53ce909669b351025f6c74098cc7ed0f7979898d2c52d538a5137ee840877e96` | `https://nostr.download/53ce909669b351025f6c74098cc7ed0f7979898d2c52d538a5137ee840877e96.zip` |
| `tpost_0.7.0_amd64.deb` | Debian/Ubuntu (`amd64`) | `https://blossom.primal.net/e8e90b53ca91027a560788481c2b7ece28f5220b65944a50ca8292090761ed35` | `https://nostr.download/e8e90b53ca91027a560788481c2b7ece28f5220b65944a50ca8292090761ed35` |
| `tpost_0.7.0_arm64.deb` | Debian/Ubuntu (`arm64`) | `https://blossom.primal.net/16d99b1e66ea4192e8f600864d7f8f36bae6b6a07940dcd7388078d2761505b6` | `https://nostr.download/16d99b1e66ea4192e8f600864d7f8f36bae6b6a07940dcd7388078d2761505b6` |
| `tpost-0.7.0-1.x86_64.rpm` | Fedora/RHEL (`x86_64`) | `https://blossom.primal.net/4f314d0cc388f3469ddbdc947f42308aeb404f822e3c6e766265fb3387e75dda` | `https://nostr.download/4f314d0cc388f3469ddbdc947f42308aeb404f822e3c6e766265fb3387e75dda` |
| `tpost-0.7.0-1.aarch64.rpm` | Fedora/RHEL (`aarch64`) | `https://blossom.primal.net/10af39d74a4b810b9d83795b57f5712cb0280dd2d3f7cfbc3186b0e5e3249921` | `https://nostr.download/10af39d74a4b810b9d83795b57f5712cb0280dd2d3f7cfbc3186b0e5e3249921` |
| `tpost-alpine-0.7.0-r0.x86_64.apk` | Alpine Linux (`x86_64`, musl) | `https://blossom.primal.net/b361292cd1ac1b171fa40414fcfa19103b67570bf82e5d8f58d1dbde96ddcfb0` | `https://nostr.download/b361292cd1ac1b171fa40414fcfa19103b67570bf82e5d8f58d1dbde96ddcfb0.gz` |
| `tpost-alpine-0.7.0-r0.aarch64.apk` | Alpine Linux (`aarch64`, musl) | `https://blossom.primal.net/593727c58f4dc4532191491a4222cb0662c574d62395fd611f9034c68eb6747c` | `https://nostr.download/593727c58f4dc4532191491a4222cb0662c574d62395fd611f9034c68eb6747c.gz` |

### Added — Full Desktop & Alpine Feature Parity (Phase 4)

- **Unified Pure-JVM Parity Engine (`:shared-core` `DesktopStateStore`, `DesktopRelayPublisher`, `DesktopTPostEngine`)**:
  - Atomic crash-safe `state.json` persistence (`0600` permissions, zero native SQLite JNI so Alpine stays 100% pure-musl JVM) paired with AES-256-GCM `vault.enc`.
  - **MEDIA**: Local file upload to Blossom with BUD-11 `kind 24242` auth and `BlossomServerPool` failover, external Blossom link import, BUD-04 `/mirror`, BUD-02 `/list` sync, and local/remote BUD-02 `DELETE`.
  - **TOOLS — Social Bridges**: Live scraping (Facebook, Bluesky, Mastodon, Telegram) routed through Tor-aware `ImageClientProvider`, dedicated per-bridge secp256k1 identity, deduplication, Blossom image re-hosting, NIP-01 relay publishing, and Android-compatible `.tpost-bridge` encrypted backup export/import.
  - **TOOLS — Scheduled Notes & Dead Man's Switch**: Full composer (text, Blossom media `imeta` tags, NIP-36 Content Warning, `#hashtags`, NIP-88 single/multi-choice polls), 30-second background execution loop, Dead Man's Switch arm/disarm, check-in reset, stealth-hide, and automatic firing on expiration.
  - **SETTINGS & SECURITY**: Multi-account management (generate, `nsec1…`/hex import via `Nip19.nsecToHex`, `nsec1…` export, BIP-340 Schnorr self-check), Relay management, Blossom server pool + BUD-03 `kind 10063` server list publishing, Tor fail-closed kill-switch, PBKDF2 PIN Lock (120k iterations), Decoy Notes, and Duress Wipe.
- **Desktop GUI (`:desktopApp`) & Pure-musl Alpine App (`:alpineApp`)**:
  - Aligned both apps to T-Post's 3-tab toolbox (`MEDIA`, `TOOLS`, `SETTINGS`) with native file picker, clipboard helpers, PIN Lock / Decoy Notes gate on Desktop, full REST API + inline zero-CDN Web UI + live OpenRC daemon loop & CLI (`--upload`, `--run-due`, `--dms-checkin`) on Alpine.

### Added — Desktop Apps & Native Linux Packaging Pipeline (Phase 3)

- **Compose Multiplatform Desktop App (`:desktopApp`)**:
  - Material 3 Bony dark-mode desktop GUI powered by Compose Multiplatform
    `1.7.0` and `:shared-core` (Media/Add Blossom Link, Unified Social Bridges,
    Scheduled Notes & Dead Man's Switch timer, Encrypted Key Vault + Schnorr
    self-check + local Tor proxy probe + Duress Wipe).
  - Supports `-PdesktopArch=linux-x64` and `-PdesktopArch=linux-arm64` via
    `:desktopApp:stageLinuxDist` for cross-architecture Linux packaging.
- **Pure-musl Alpine Linux App & OpenRC Daemon (`:alpineApp`)**:
  - 100% pure-JVM, zero-glibc, zero-Skiko fat JAR (`:alpineApp:fatJar`)
    running natively on Alpine's musl `openjdk21-jre`.
  - Token-authenticated loopback Web UI (`127.0.0.1:8742`, inline zero-CDN
    HTML/CSS/JS), CLI utilities (`--check-tor`, `--parse-blossom`,
    `--inspect-bridge`), and OpenRC daemon mode (`--daemon`).
- **Native Linux Packaging Pipeline (`packaging/`, `scripts/package-linux.sh`, `scripts/build-flatpak.sh`, `.github/workflows/build-desktop.yml`)**:
  - `packaging/nfpm-desktop.yaml`: builds Debian/Ubuntu `.deb` (`amd64` +
    `arm64`) and Fedora/RHEL/openSUSE `.rpm` (`x86_64` + `aarch64`) with
    Freedesktop `.desktop`, AppStream `metainfo.xml`, 512px icon, and
    `systemd --user` service.
  - `packaging/nfpm-alpine.yaml` + `packaging/alpine/APKBUILD`: builds
    pure-musl Alpine `.apk` (`x86_64` + `aarch64`) with OpenRC init/conf
    scripts (`/etc/init.d/tpostd`, `/etc/conf.d/tpostd`).
  - `packaging/flatpak/social.tpost.TPost.yml`: Flatpak manifest
    (`org.freedesktop.Platform//24.08` + `openjdk21` SDK extension, Wayland/X11,
    DRI, Secret Service, zero `--filesystem=host`) for `x86_64` & `aarch64`.
  - `.github/workflows/build-desktop.yml`: end-to-end build + real container
    install tests on Debian Bookworm, Fedora 41, Alpine 3.21 musl, and Flatpak
    (`ubuntu-24.04` + `ubuntu-24.04-arm`).

### Added — Multi-Platform `:shared-core` Extraction & Desktop/Alpine Pipeline (Phase 2)

- **New Kotlin Multiplatform `:shared-core` module (`shared-core/`)**:
  - Extracted **61 pure-JVM core files** (Nostr BIP-340 Schnorr crypto/signing,
    NIP-01/19/44/88, relay WebSockets & `RelayPool`, Blossom BUD-01/02 client,
    auth, server pool & link parser, all 4 Social Bridge parsers & fetchers,
    encrypted `.tpost-bridge` backup crypto, `PinHasher`, list/relay formats,
    and `LinkCleaner`) into `:shared-core` with zero Android dependencies.
  - Decoupled `Event.kt` (`VerifiedEventCache` → synchronized bounded
    `LinkedHashMap`), `Nip44.kt` (`java.util.Base64`), and multiplatform
    `TLog` facade (bridged to `Timber` in Android's `BonyApp`).
  - Added shared `Crypto.generateKeyPair`, `Crypto.derivePublicKey`,
    `Crypto.schnorrSign`, and `Crypto.signEvent` for byte-for-byte Nostr
    cryptographic parity between Android and Desktop/Alpine.
- **Multi-Platform Adapter Contracts & Pure-JVM Desktop/Alpine Implementations**:
  - `social.tbone.platform.*` interfaces (`PlatformStoragePaths`,
    `PlatformKeyVault`, `PlatformScheduler`, `PlatformTorProxy`,
    `PlatformMediaTranscoder`).
  - Pure-JVM `social.tbone.platform.desktop.*` adapters (zero glibc/JNI):
    - `DesktopStoragePaths` (XDG Base Directory Spec on Linux/Alpine, macOS, Windows)
    - `DesktopKeyVault` (PBKDF2-HMAC-SHA256 + AES-256-GCM encrypted vault with `0600` POSIX permissions & duress wipe)
    - `DesktopLocalKeySigner` (full `NostrSigner` for Desktop & Alpine)
    - `DesktopBackgroundScheduler` (daemon-thread `ScheduledExecutorService`)
    - `DesktopMediaTranscoder` (ImageIO EXIF/GPS stripper + GIF preservation + `ffmpeg` detection)
    - `DesktopTorProxyProvider` (local Tor `9050`/`9150`/`8118` detection + fail-closed kill-switch)
- **Multi-Platform CI & Verification Pipeline**:
  - Added `.github/workflows/ci-multiplatform.yml` running `:shared-core:jvmTest`
    across Ubuntu `x86_64`, Ubuntu `arm64`, and **Alpine Linux `musl` (`alpine:3.21` + `openjdk21`)**, plus Android flavor unit tests.
  - Added `scripts/test-shared-core.sh` and extended `scripts/privacy-check.sh`
    and `scripts/no-webxdc-check.sh` to cover `:shared-core`.
  - Migrated 12 pure-core unit test suites + added `DesktopPlatformAdaptersTest`
    (`:shared-core:jvmTest`: 13 suites / 62 tests; `:app:testDirectDebugUnitTest`:
    6 suites / 30 tests; total 19 suites / 92 tests).

## [0.6.1] — 2026-11-21

### Added — Android Build Matrix & FOSS Store Readiness (Phase 1)

- **ABI-Split + Universal Release APKs**: Release builds now emit `universal`,
  `arm64-v8a`, `armeabi-v7a`, `x86_64`, and `x86` APKs with monotonic
  per-ABI `versionCode` offsets (`*10 + 0..4`) so Obtainium, Zapstore,
  Waydroid (`x86_64`), and 32-bit Android devices match their exact ABI with
  guaranteed forward upgrade compatibility.
- **F-Droid / IzzyOnDroid Reproducible Build Flavor (`fdroid`)**:
  - New `distribution` flavor dimension (`direct` default + `fdroid`).
  - `fdroid` removes `REQUEST_INSTALL_PACKAGES` via flavor manifest overlay.
  - Reproducible FOSS build hygiene: disables Google Play `dependenciesInfo`
    blocks, omits `vcsInfo`, and enforces deterministic archive ordering and
    timestamps.
  - Added `metadata/social.tpost.yml` and Fastlane metadata under
    `fastlane/metadata/android/en-US/`.
- **Optional R8 Minified Release (`-PminifyRelease=true`)**: Complete
  `app/proguard-rules.pro` keep rules for Nostr core, Room, Kotlinx
  Serialization, BouncyCastle, OkHttp, Media3, and Coil.
- **ChromeOS / Waydroid / Non-Touch Compatibility**: Declared
  `android.hardware.touchscreen` as `required="false"` in `AndroidManifest.xml`.
- **FOSS Distribution Configs & CI Matrix**:
  - Added `zapstore.yaml` (Zapstore Nostr app store manifest),
    `distribution/obtainium-tpost.json` (Obtainium import config), and
    `scripts/build-android-matrix.sh` (full local/CI build + verification).
  - Updated `.github/workflows/build-release.yml` and `build-beta.yml` to build,
    verify, and publish the complete Android build matrix (`direct` splits +
    universal, `fdroid` reproducible universal, and `beta` side-by-side).
  - Settings screen now displays the active distribution/variant badge alongside
    the app version.

## [0.6.0] — 2026-11-21

### Added — Scheduled Notes, Dead Man's Switch & Media Blossom Link Import

- **Scheduled Notes** (`Tools → scheduled notes`):
  - Full note writer modeled on upstream T-Bone's Write tab with Blossom server
    selector chips and all upload options (images, video, audio + original audio
    toggle, arbitrary files, media library insert, `#hashtags`, NIP-36 content
    warnings, NIP-88 polls, and note preview).
  - Native calendar date picker, clock time picker, and quick schedule presets
    (`+15m`, `+1h`, `+6h`, `tomorrow 9am`, `+7 days`).
  - Notes remain stored locally in Room (database v22, migration 21→22) until
    the exact scheduled timestamp arrives, then `AlarmManager` + foreground
    service signs and publishes them automatically over your account's relays
    (with Tor/Orbot support).
- **Dead Man's Switch** (`Tools → dead man's switch`):
  - Shares the same scheduled-note composer and `AlarmManager` publishing engine.
  - Configurable inactivity timeout (`12h`, `24h`, `3 days`, `7 days`,
    `14 days`, `30 days`, or custom hours). Every App Lock unlock automatically
    resets the countdown; failing to unlock before expiry publishes all armed
    notes automatically.
  - Requires an App Lock PIN — displays an explainer with a direct shortcut to
    PIN setup when App Lock is not yet enabled.
  - **Stealth mode with secondary PIN**: set a separate 4-digit stealth PIN
    (distinct from both unlock and duress PINs) and hide Dead Man's Switch
    completely from the Tools tab. Entering the stealth PIN on the App Lock
    keypad unlocks T-Post directly into Dead Man's Switch.
- **Media tab — Add Blossom Link**:
  - New **Add Blossom link** option inside the MEDIA `+` panel lets you paste
    any existing Blossom URL (with optional custom name and automatic HTTP HEAD
    metadata lookup for MIME type & file size) and track it directly in your
    MEDIA gallery without re-uploading bytes.

## [0.5.0] — 2026-11-21

### Added — Unified Social Bridges (Open Social Pack)

- Upgraded the Facebook Bridge tool into a unified **Social Bridges** hub
  supporting **4 platforms** with zero login, zero API keys, and Tor/Orbot
  routing through T-Post's network stack (Room v21, migration 20→21):
  - **Facebook** — public profiles and pages (existing engine preserved).
  - **Bluesky** — official unauthenticated AT Protocol AppView
    (`public.api.bsky.app` `getProfile` + `getAuthorFeed`), expanding rich-text
    link facets, multi-photo/external-card/quote embeds, and bridging author
    self-replies as NIP-10 replies.
  - **Mastodon / Fediverse** — public Mastodon REST API
    (`/api/v1/accounts/lookup` + `/statuses`) with automatic `.rss` XML fallback
    for Pleroma, Akkoma, GoToSocial, Pixelfed, and Fediverse-enabled Threads
    accounts; preserves NIP-36 `content-warning` tags and author self-replies.
  - **Telegram Public Channels** — static `https://t.me/s/<channel>` parser
    with sequential `data-post` deduplication, multi-photo albums, link
    previews, and forwarded-from attribution.
- **Smart Add Bridge UI**: platform selector chips with automatic platform
  detection when pasting a URL or Fediverse handle, platform badges (`FB`,
  `BSKY`, `FEDI`, `TG`), and a platform filter bar when bridging multiple
  networks.
- **Backwards-compatible `.tpost-bridge` backups**: encrypted exports now store
  the source platform and seamlessly import v0.4.0 Facebook backups as well as
  multi-platform v0.5.0 backups.

## [0.4.0] — 2026-11-21

### Added — Tools tab & Facebook Bridge

- **Tools tab (`MEDIA | TOOLS | SETTINGS`)** in the bottom navigation bar,
  matching upstream T-Bone's toolbox pattern.
- **Facebook Bridge** (`social.tbone.bridge`):
  - Automatically generates a dedicated local-key Nostr account mirroring the
    Facebook profile's name, bio, profile picture, and cover banner (re-hosted
    via Blossom) without switching away from the active account.
  - Periodic Android `AlarmManager` wakeup sync (`RTC_WAKEUP`, configurable
    interval down to 15 minutes, survives reboot and package updates, cleared on
    duress wipe).
  - Downloads post images (including albums and shared stories), strips EXIF via
    `MediaProcessor`, uploads to Blossom, and publishes kind-1 notes with NIP-92
    `imeta` and NIP-12 `#hashtag` tags.
  - **Pinned author comment bridging**: detects pinned/top comments authored by
    the same Facebook account (such as follow-up links or photos), unwraps
    `l.facebook.com` redirect shims, uploads comment photos to Blossom, and
    publishes them as NIP-10 kind-1 replies under the bridged post (Room v20,
    migration 19→20).
  - **Encrypted bridge export & import (`.tpost-bridge`)**: exports a complete
    bridge — Nostr private key, relay list, settings, and bridged-post
    deduplication history — encrypted with PBKDF2-HMAC-SHA256 (310,000
    iterations) + AES-256-GCM so a bridge account can be moved seamlessly to
    another phone.

### Fixed

- Enabled v1, v2, and v3 APK signing schemes on `debug` builds to match
  `release` compatibility on GrapheneOS and strict Android package installers.

## [0.3.0] — 2026-11-04

T-Post stops pretending to be a note client. The composer is gone; in its place
is a Blossom file manager with an upload button.

### Added — the MEDIA tab

- **Gallery of everything you uploaded**, indexed locally in Room (`blossom_blobs`,
  database v18, migration 17→18) and scoped per account.
- **Grid and list layouts**, sortable by **date added · name · size · type ·
  server** in either direction; the choice is remembered across launches.
- **File-manager glyphs** for images, video, audio, PDF, text, source code,
  archives, documents, spreadsheets, slides, APKs, fonts and JSON/SQLite data,
  with a fallback category for everything else (`FileKinds`, unit-tested).
- **3-dot menu per file**: copy link · copy sha256 · share link · open in browser
  · **request Blossom delete** (BUD-02 `DELETE` with a `t=delete` token, row
  dropped only on 2xx) · remove from this list.
- **Tap to preview** — images open the full-screen viewer, videos the player,
  everything else copies its link.
- **Upload panel on a floating + button**: IMAGE · VIDEO · AUDIO · **ANY FILE**,
  with a server picker (`AUTO` or a specific server) and automatic clipboard copy
  of the resulting link.
- **`ANY FILE` uploads**: any bytes at all, staged in cache, uploaded verbatim
  with a real MIME type (extension lookup, then `application/octet-stream`).
- **18 default Blossom servers** (see README) with a one-time pool migration
  (`BLOSSOM_POOL_VERSION`) so existing installs gain them without resurrecting a
  server the user removed.
- `docs/MEDIA.md`.

### Removed — the composer and everything that existed only to serve it

- `ui/compose/` in full: `ComposeScreen`, `ComposeViewModel`, `MentionTransformation`,
  `ComposeExitGate`.
- `ui/feed/` in full: `NoteContent`, `NoteBodyText`, `QuotePreview`.
- `ui/media/InlineAudioPlayer.kt` and `ui/media/InlineVideoPolicy.kt`.
- Note publishing, NIP-88 polls, drafts, content warnings, mention autocomplete,
  quote/reply/quote-folder support, and the `WRITE` tab itself.

### Changed

- Bottom bar is now **MEDIA | SETTINGS**; the active-tab **dot** is gone (the
  accent border and label already mark the selected tab, and the dot read as a
  notification badge).
- `ROUTE_WRITE` → `ROUTE_MEDIA`; the app now starts on the gallery.
- Blossom uploads no longer pass through a composer's queue: `BlossomLibrary`
  prepares, uploads, records and copies the link in one step.
- Gallery view state (sort key, direction, layout) lives in `AppSettings`.

### Branding

- **New launcher icon in the original T-Bone style**: a white line drawing (no
  fills, no gradients, round-capped strokes) of the bottom of a T-post with two
  barbed wire strands, on pure black. Generated by `scripts/make-icon.py`:
  adaptive vector layers, every legacy mipmap, 1024 px art.
- README rewritten around the MEDIA tab; `docs/BLOSSOM.md` updated for the new
  upload/delete path.
- Version 0.3.0 (versionCode 3).


## [0.2.0] — 2026-11-03

The fork that turns T-Bone XDC into a post-first client: webxdc out, the
privacy toolbox, Blossom and the composer back in.

### Added — the WRITE tab (from upstream T-Bone)

- The composer is now a **top-level tab** and the app's landing screen: text
  with `@mention` autocomplete, hashtags, image/video/audio attachments,
  NIP-88 polls, content warnings, drafts, quoted-note cards, and a full preview
  dialog before publishing.
- Note rendering that the composer needs: `NoteBodyText` (linkified notes with
  block/NSFW filtering), `NoteContent` (`parseNoteContent`, media strip, image
  and video viewers) and a new compact `QuotedNoteCard`.
- `ComposeViewModel.resetAfterPublish()` so the writer clears itself after a
  successful publish, since there is no feed to pop back to.

### Added — full Blossom server mechanism (from upstream T-Bone)

- Pooled uploader with BUD-01 signed auth, per-server enable + default server,
  custom servers, image/audio compression toggles, and a one-tap sync of the
  published BUD-03 (kind 10063) server list.
- **Settings → MEDIA → Blossom servers** screen (`BlossomSettingsScreen`), plus
  the composer's per-upload server picker.

### Added — every privacy feature from upstream T-Bone

- **App lock**: PIN with scrambled keypad, auto-lock timeout, background
  timeout that survives process death, lock screen drawn instead of the app.
- **Duress PIN**: wipes the Room database, DataStore, internal files, caches and
  Keystore entries, then restarts into onboarding.
- **Screenshot blocker**: app-wide `FLAG_SECURE`.
- **Screen time**: daily allowance, parental PIN, 30-minute grace unlock.
- **Content filters**: blocked authors, NIP-36 NSFW hiding, hidden words,
  bleeped words — behind an optional parental gate.
- **Stealth Notepad front**: launcher alias disguise (icon + label), a decoy
  notepad vault with notes, checklists and folders, and the secret tap sequence
  that unlocks the real app. Real notes are never composed while the front is on.
- **Tor / Orbot** routing with an opt-in kill-switch, and the external-link
  confirmation gate.
- Content-filter provider and brightness overlay wired at the activity level so
  every screen honours them.

### Removed — webxdc, completely

- All webxdc source: `social/tbone/webxdc/*` (9 files) and
  `social/tbone/ui/toolbox/webxdc/*` (6 files).
- All webxdc tests (7 files) and `docs/WEBXDC.md`.
- NIP-DC event kinds (`WEBXDC_UPDATE` 4932, `WEBXDC_REALTIME` 20932) and the
  NIP-DC wording in the relay filter docs.
- The `xdcCustomTools` preference, its codec, the `webxdc_share` FileProvider
  path, the `webxdc_share` cache sweep and the `xdcFixtures` / `xdcHarnessOut`
  Gradle test flags.
- The `WEBXDC` bottom-bar tab (replaced by `WRITE`) and the `webxdc` /
  `webxdc_player` navigation routes.
- `scripts/no-webxdc-check.sh` + CI job so none of it can come back unnoticed.

### Changed

- `applicationId` `social.tbone.xdc` → **`social.tpost`**; label **T-Post**
  (beta: T-Post Beta); package `social.tbone.fork`-style siblings still install
  side by side.
- Stealth launcher alias `.LauncherTBone` → **`.LauncherTPost`**; the manifest
  now declares the two launcher aliases the disguise needs (T-Bone XDC had
  removed them but kept the resource files).
- Bottom bar is now **WRITE | SETTINGS**.
- Settings screen rebuilt around T-Post's feature set: ACCOUNT, PROFILE,
  MEDIA (incl. Blossom), AVATARS, THEME ENGINE, APPEARANCE, CONTENT, POSTING,
  PRIVACY, STEALTH, DEBUG. Relay-management, follow-lists and note-action
  sections were dropped with the screens they linked to.
- Release artifacts from T-Bone XDC v0.1.0 removed from `releases/` (they are
  XDC builds, not T-Post builds).
- The app no longer ships the update manager, the notification inbox, the
  toolbox, calendar, geohash, wallet or feed screens that T-Bone XDC had already
  removed — those stay out by design.

### Added — branding

- New launcher icon: the bottom of a T-post with two strands of fence wire,
  generated from one SVG by `scripts/make-icon.py` (adaptive vector layers +
  every legacy mipmap + 1024 px artwork in `docs/icon/`).
- README, FORK, PRIVACY and the release/push docs rewritten for T-Post.

## [0.1.0] — 2026-11-02

T-Bone XDC, the fork T-Post starts from: a partial fork of T-Bone v0.5.3
(`social.tbone.xdc`) whose only feature was the webxdc mini-app tool, with the
sign-in flow, theme/UI settings and profile/accounts settings kept from
upstream. See the previous revision of this file in T-Bone XDC's history.

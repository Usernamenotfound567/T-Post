# T-Post

A privacy-first Nostr **media** app for Android. No feed, no algorithm, no Google
Play Services, no analytics, no tracking. You pick a file, it goes to your
Blossom servers, and you get a link you can paste into any Nostr client. MIT
licensed.

<img src="docs/icon/tpost-icon-1024.png" alt="T-Post icon" width="160" align="right" />

T-Post is a fork of [T-Bone XDC](FORK.md) (itself a fork of
[T-Bone](https://github.com/toddsmith456/T-Bone-)), rebuilt around one job:
**Blossom**. The webxdc feature that T-Bone XDC was built around is gone from the
app and from the code; the note composer that T-Post inherited has been reduced
to what it actually needed to do — upload a file. The privacy toolbox from
upstream T-Bone is intact. See [FORK.md](FORK.md) for the exact lineage and the
change list.

## Features

- **MEDIA tab — a file manager for your Blossom servers.** Every upload is
  indexed on the device and shown as a grid of thumbnails or a list, sortable by
  **date added, name, size, type or server** in either direction, with a layout
  toggle, per-file sizes, ages and server names. File types get real glyphs:
  images, video, audio, PDF, text, source code, zip/tar archives, Word/ODT
  documents, spreadsheets, slides, APKs, fonts, JSON/SQLite data — and a generic
  file for everything else. See [docs/MEDIA.md](docs/MEDIA.md).
- **The + button is the only composer.** IMAGE, VIDEO, AUDIO or **ANY FILE** —
  the last one uploads arbitrary bytes, verbatim, with its real MIME type. Pick a
  server or let `AUTO` fail over through the pool. **Nothing is published as a
  note**; the Blossom link is copied to your clipboard the moment the upload
  lands.
- **Copy or delete from the 3-dot menu on any file.** Copy link, copy SHA-256,
  share link, open in browser, **request Blossom delete** (BUD-02 `DELETE` signed
  with a `t=delete` token — the row only disappears when the server confirms), or
  remove the row locally.
- **18 default Blossom servers** seeded into the pool: `nostr.download`,
  `blossom.nostr.build`, `blossom.band`, `cdn.nostrcheck.me`, `nostrcheck.me`,
  `cdn.satellite.earth`, `blosstr.com`, `blossom.azzamo.media`, `nostrmedia.com`,
  `blossomservers.com`, `blossom.primal.net`, `void.cat`, `files.sovbit.host`,
  `image.nostr.build`, `media.nostr.band`, `nostpic.com`,
  `blossom.data.haus`, `blossom.ditto.pub`. **Remove any of them — defaults
  included** (an emptied pool stays empty), restore the defaults, add your own,
  set a default, or sync your published BUD-03 (kind 10063) list in
  Settings → Blossom. **Beaver Mode** makes uploads follow your published
  Blossom server list, re-read from your relays for every upload (falling back
  to the local servers when it cannot be read).
- **All of upstream's privacy toolbox:**
  - **App lock PIN** with an optional scrambled keypad and a configurable
    auto-lock timeout that survives process death.
  - **Duress PIN** — a second PIN that *wipes* the app (database, DataStore,
    internal files, Keystore entries) and restarts into onboarding.
  - **Screenshot blocker** — `FLAG_SECURE` across the whole app.
  - **Screen time** — a daily budget with a parental PIN and 30-minute grace
    unlock.
  - **Content filters** — blocked authors, NIP-36 NSFW hiding, hidden words and
    bleeped words, behind an optional parental gate.
  - **Tor / Orbot routing** with an opt-in kill-switch — uploads and thumbnail
    fetches use the same proxied client as everything else.
  - **Stealth Notepad front** — the launcher icon and label become "Notepad",
    and opening it shows only a decoy notepad vault; the real app is reachable
    only through the secret tap sequence described in Settings.
- **Accounts:** multiple accounts; Amber (NIP-55), nsecBunker (NIP-46) or a
  device-local key protected by the Android Keystore; hidden accounts behind a
  PIN; BIP-39 word fingerprints to tell identities apart at a glance. Each
  account has its own gallery.
- **Appearance:** Youniversal (light/dark/cream/auto, accent + Material You,
  adjustable corners, text scaling, two fonts) plus the classic T-Bone theme.
- **Relay management** (Settings → POSTING → relays): T-Post has no feed, so
  relays are only its publish targets — scheduled notes, Dead Man's Switch
  notes, outbox posts and social bridges. Add, remove, sync from your published
  NIP-65 list, import or export them.
- **Tabs:** **MEDIA**, **TOOLS** and **SETTINGS**.

There is no webxdc integration of any kind: no `.xdc` importer, no WebView
player, no NIP-DC kinds, no store, no tool promotion, no `webxdc` asset or
permission left in the tree. `scripts/no-webxdc-check.sh` enforces that.

## Install

Download `T-Post-<version>-release.apk` from Releases and install it on Android
8.0 (API 26) or newer. The application ID is `social.tpost`, so it installs
side-by-side with T-Bone (`social.tbone`), the T-Bone fork
(`social.tbone.fork`) and T-Bone XDC (`social.tbone.xdc`).

## Build from source

```bash
git clone <this repo>
cd t-post
./gradlew :app:assembleDebug
```

Requirements: JDK 17, Android SDK Platform 34, build-tools 34.0.0. The debug
variant is for local development and is not published. On a 2 GiB build host,
use the memory profile in [docs/RELEASE.md](docs/RELEASE.md).

The launcher icon is generated from one SVG source of truth — a white
line drawing of the bottom of a T-post with two barbed wire strands, in the
style of the original T-Bone mark:

```bash
python3 -m pip install cairosvg pillow
python3 scripts/make-icon.py
```

## Privacy

The binding rules live in [docs/PRIVACY.md](docs/PRIVACY.md) and are enforced
by `scripts/privacy-check.sh` in CI on every push. Uploads never publish to a
relay: the only signature in the path is the BUD-11 authorization token. With
Beaver Mode on, the account's published Blossom server list is first read (a
read-only subscription) from the user's own relays.

## Project links

- [Fork lineage and change list](FORK.md)
- [The MEDIA tab and the gallery](docs/MEDIA.md)
- [Blossom uploads](docs/BLOSSOM.md)
- [Privacy rules and enforcement](docs/PRIVACY.md)
- [Release process](docs/RELEASE.md)
- [Nostr git push guide](docs/PUSH-GUIDE.md)
- [Contributing](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)

## License

MIT — see [LICENSE](LICENSE). Upstream T-Bone and T-Bone XDC are MIT too; the
copyright notices are preserved.

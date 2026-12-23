# The MEDIA tab

T-Post has one job: put files on Blossom and hand you the link. There is no
composer and no note publishing anywhere in the app — the MEDIA tab is the whole
product, and the old compose screen survives only as the **+** button.

## The gallery

`ui/media/gallery/MediaGalleryScreen.kt` is a file manager for the blobs you
uploaded, backed by a local index (`blossom_blobs` in Room, entity
`BlossomBlobEntity`). Only metadata is stored locally; the bytes stay on the
Blossom servers.

| Control | Behaviour |
|---|---|
| **sort** | date added · name · size · type · server, with a direction arrow. Tapping the active key flips the direction. Remembered across launches. |
| **layout** | grid (adaptive tiles with thumbnails) or list (icon + name + size · kind · age · server). Remembered across launches. |
| **tap a file** | images and videos open in the full-screen viewer; anything else copies its link |
| **tap a row (list)** | same as tapping a tile |
| **3-dot menu** | copy link · copy sha256 · share link… · open in browser · **request blossom delete** · remove from this list |

### What the 3-dot menu items mean

- **copy link** — the blob URL, `<server>/<sha256>[.ext]`. This is the string you
  paste into any Nostr client's custom-emoji, avatar, banner or note field.
- **copy sha256** — the BUD-01 hash, for checking what a server actually holds.
- **request blossom delete** — signs a `kind 24242` token with `t=delete`,
  `x=<sha256>`, `size=<bytes>`, scoped to that one server, and sends
  `DELETE <blob-url>`. The row disappears **only** when the server answers 2xx;
  a refusal is shown verbatim (`x-reason`), because the blob really is still
  there. Servers are free to refuse (read-only mirrors, paywalls, already
  deleted).
- **remove from this list** — forgets the local row without contacting anyone.
  Use it when a server has gone away for good.

Deleting asks first: a dialog names the server and the file and warns that
copies other people already saved are unaffected.

## Uploading (the + button)

`MediaUploadPanel.kt` is the entire "compose" flow:

1. **server** — `AUTO` (the default server, then failover through the enabled
   pool), or any specific enabled server.
2. **type** — `IMAGE`, `VIDEO`, `AUDIO`, `ANY FILE`.
   - Images, video and audio go through `MediaProcessor`: EXIF stripped,
     optional compression per Settings → Blossom.
   - **HEIC/HEIF stays HEIC** — it never goes through the JPEG re-encode
     pipeline (`BitmapFactory` cannot decode HEIC below API 31). All metadata
     items (EXIF, XMP, `sefd`, …) are removed by the pure-Kotlin ISO-BMFF
     stripper in `shared-core` (`HeicMetadataStripper`) while the image data
     is kept byte-for-byte. If stripping fails, the upload is blocked with a
     clear error — the original bytes are never sent.
   - `ANY FILE` is the new escape hatch: any bytes at all, copied to
     `cacheDir/blossom-staging`, uploaded verbatim with the real MIME type
     (falling back to an extension lookup, then `application/octet-stream`).
     A HEIC picked here is stripped the same way before upload.
   - **Video quality (High/Mid/Low)** — a picker next to the video upload
     control runs a two-pass 720p H.264/AAC transcode (metadata and chapters
     stripped, faststart) using the ffmpeg already bundled for the Linked
     Media Downloader. The chosen ffmpeg binary is checked for `libx264`
     support first; if it's missing, or the transcode fails for any reason,
     the original file uploads unchanged instead of the upload failing.

When an upload finishes the link is copied to the clipboard automatically and a
banner says so — the point of uploading is having the link in your hand.

## File type glyphs

`FileKinds` classifies a blob from its MIME type, falling back to the extension
(servers may store `application/octet-stream`). Categories, each with its own
icon, tint and caps label in `MediaFileIcon.kt`:

| Category | Label | Examples |
|---|---|---|
| IMAGE | `IMG` | jpg · png · gif · webp · heic |
| VIDEO | `VID` | mp4 · webm · mov · mkv |
| AUDIO | `AUD` | mp3 · m4a · flac · opus |
| PDF | `PDF` | pdf |
| TEXT | `TXT` | txt · md · log · srt |
| CODE | `SRC` | kt · js · py · sh · json-ish source |
| ARCHIVE | `ZIP` | zip · tar.gz · 7z · rar · iso |
| DOCUMENT | `DOC` | docx · odt · rtf · epub |
| SPREADSHEET | `SHEET` | xlsx · csv · ods |
| PRESENTATION | `SLIDES` | pptx · odp · key |
| APK | `APK` | apk · aab · xapk |
| FONT | `FONT` | ttf · otf · woff2 |
| DATA | `DATA` | json · xml · sqlite |
| FILE | `FILE` | anything else |

Type sorting groups by these categories in that order, so images sit together
and archives sit together — the way a file manager's "kind" column behaves.

## Default server pool

Settings → Blossom seeds and manages the pool. The defaults are public servers
that accept open uploads:

```
https://nostr.download            https://blossom.nostr.build
https://blossom.band              https://cdn.nostrcheck.me
https://nostrcheck.me             https://cdn.satellite.earth
https://blosstr.com               https://blossom.azzamo.media
https://nostrmedia.com            https://blossomservers.com
https://blossom.primal.net        https://void.cat
https://files.sovbit.host         https://image.nostr.build
https://media.nostr.band          https://nostpic.com
https://blossom.data.haus         https://blossom.ditto.pub
```

A pool version (`BLOSSOM_POOL_VERSION` in `AppSettings`) merges newly added
defaults into an existing install exactly once, so upgrades never shadow the new
servers — and never resurrect one the user deliberately removed.

## Data model

```
BlossomBlobEntity (table blossom_blobs)
  id · accountPubkey · url · server · sha256
  name · mime · size · extension · createdAt
```

Indexed on `accountPubkey` and `sha256`. The gallery only ever shows the active
account's rows, so switching identities switches galleries. The duress PIN wipes
the table with the rest of the database.

## Privacy notes

- Uploading needs no relay connection and publishes no event. The only signature
  in the path is the BUD-11 `kind 24242` authorization token, which servers
  verify and discard.
- Filenames are sent as `Content-Disposition` metadata only; the bytes are
  stripped of EXIF before upload (images — including HEIC, which stays HEIC
  and loses its `sefd`/EXIF/XMP items — and re-containerised for video), so
  location data never leaves the device.
- The gallery index never leaves the device either — it is local Room data.

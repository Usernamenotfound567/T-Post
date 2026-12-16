# Releases

A pushed version tag (`v*`) triggers GitHub Actions to run the privacy check and tests, build the Android **release variant**, and publish one release APK with its SHA-256 checksum. Debug APKs are not built or attached to releases. Debug builds remain available locally for development.

> The workflows live under `.github/workflows/` and run where this repository is mirrored to GitHub. The canonical git host of this project is the ngit grasp server (`relay.ngit.dev`) — see [PUSH-GUIDE.md](PUSH-GUIDE.md).

## Version identity (single source of truth)

`version.properties` at the repository root holds the only release literals:

```properties
versionCode=1
versionName=0.1.0
```

`app/build.gradle.kts` reads those values into `versionCode`/`versionName`; Android generates `BuildConfig.VERSION_CODE` and `BuildConfig.VERSION_NAME` from them. No in-app screen hardcodes a separate release string. `scripts/verify-release-version.sh` runs on PRs and tagged builds; on `v*` tags it also requires `v<versionName>` to match exactly.

Use the helper for every release — it increments both values together:

```bash
./scripts/make-release.sh 0.2.0
```

## Publishing to Zapstore from GitHub (the short path)

Once the app has a claim, **attaching the APK to a GitHub release is the whole
publish step** — you do not have to run anything.

**Status: live.** `social.tpost` is claimed by the T-Post profile (claim `0e884102…`,
valid until 2028-11-27) and 0.8.4 is published — `zsp check` reports `listed: true`,
`published_version_code: 142`. The claim was created by
`.github/workflows/publish-zapstore.yml`, not by hand.

Zapstore's default catalog runs an indexer that follows public release sources,
GitHub among them ([zapstore.dev/help/security](https://zapstore.dev/help/security)).
So the flow is:

1. Publish a GitHub release on <https://github.com/toddsmith456/T-Post> with **one**
   asset: `T-Post-<version>-direct-arm64-v8a-release.apk` (the 64-bit ARM build —
   that is the only architecture the catalog accepts today). v0.8.4 is already done:
   <https://github.com/toddsmith456/T-Post/releases/tag/v0.8.4>.
2. That is it. The indexer reads the release, fetches the APK, and publishes the
   version under T-Post's listing, shown as developed by the profile that holds the
   claim. A few minutes to an hour later it appears in the app and on the site.

`zapstore.yaml` is written for exactly this: `repository` names the GitHub repo and
there is **no** `release_source`, so both zsp and the indexer read the newest release.

### Two things the indexer will not do

- **It cannot create the claim.** The claim (NIP-C1) binds the APK's signing
  certificate to the T-Post pubkey, and only a signature from the keystore can make
  it. One-time, see below.
- **It cannot renew the claim.** Claims last about two years. The wizard renews one
  when run within 30 days of expiry, and that also needs the keystore.

### Claiming and publishing from CI (the T-Bone way)

`.github/workflows/publish-zapstore.yml` does the whole job inside GitHub Actions,
with no wizard, no local keystore and no hotbox:

- the **release certificate and key** come from repository secrets, are written to
  `$RUNNER_TEMP`, and are checked against the pinned certificate SHA-256
  `7b6945b7…7474f7` before anything is signed;
- `scripts/zapstore-publish/main.go` (a small program over the zsp v2 Go library,
  shared with T-Bone) fetches the arm64 APK from the newest GitHub release and
  passes a proof signer built from that certificate+key, so the **NIP-C1 claim is
  created in the run**;
- the listing and the claim event are signed with **your** key, supplied as
  `ZAPSTORE_SIGN_WITH` (a `bunker://` URL is recommended, and a stable bunker client
  key is derived so an ephemeral runner is recognised);
- the temporary keystore and bunker client key are deleted at the end, always.

Repository secrets it needs, once:

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | `base64 -w0 tpost-release.jks` |
| `KEYSTORE_PASSWORD` | store password from `tpost-release-keystore-info.txt` |
| `KEY_ALIAS` | `tpost` |
| `KEY_PASSWORD` | key password (same string for this keystore) |
| `ZAPSTORE_SIGN_WITH` | `bunker://…` for the T-Post profile, or its `nsec1…` |

Trigger it with **Actions → Publish to Zapstore → Run workflow**, or automatically —
it runs after every successful *Release APK Matrix* build. `owner_pubkey`,
`overwrite_release` and `overwrite_app_event` are inputs on a manual run.

The claim lasts about two years. Re-running this workflow renews it, and it is also
what a certificate rotation needs.

## Publishing to Zapstore by hand (zapstore.dev)


**The T-Post profile signs the listing** — `npub13c0ralhk2zdealz98kp4jz2qkmn92uc86k9cn40hpa8c237vdcyszpe8s8`,
the repository owner. Not a build host, not CI with a borrowed key: the NIP-C1 claim
binds the APK certificate to one npub, and that npub is the app's developer identity
on Zapstore — its name, followers and zaps.

One-time, on a machine that holds the release keystore (`.jks`) and the T-Post key:

```bash
zsp        # wizard → "Prove it's yours" → pick the APK, give your keystore once
```

That publishes the claim (kind 30509, valid two years) and writes `zapstore.yaml`.
Afterwards every release is one command and **no keystore**:

```bash
SIGN_WITH='nsec1…' ./scripts/publish-zapstore.sh          # or bunker://…
```

The script checks package, `versionName`, the per-ABI `versionCode` and the release
certificate, then refuses to publish unless the claim exists and is owned by
`ZAPSTORE_OWNER_NPUB` (default: the T-Post profile above). Only then does it run
`zsp publish --quiet`. Zapstore answers `pending` while
its relay reads the APK itself (certificate, ABI, version code); the listing appears
a few minutes later at `zapstore.dev/apps/social.tpost`.

```bash
zsp check -s ./app/build/outputs/apk/direct/release/app-direct-arm64-v8a-release.apk
```

prints `listed`, `proof.owner` and the published version code. Always check it:
`zsp` exits 0 even when it published nothing.

`zapstore.yaml` must keep `repository` — without it the listing shows no source. It
points at <https://github.com/toddsmith456/T-Post>, the GitHub mirror of the Nostr
repository (ngit `relay.ngit.dev/T-Post`); the GitHub URL is what Zapstore can verify
over plain HTTPS and what a reader can open without a Nostr client. Renew the claim before it expires by running the wizard
again; no pipeline can do that step. Background and troubleshooting:
[reviews/2026-11-21-zapstore-publishing.md](reviews/2026-11-21-zapstore-publishing.md).

## One-time setup: release signing key

Configure a stable signing key so users can install updates over an existing release. Without it, CI can still build the release variant, but it falls back to the runner's debug signing key; that is not a debug APK, but it is not a stable release identity.

Generate a key and encode it for GitHub Actions:

```bash
keytool -genkeypair -alias tpost -keyalg RSA -keysize 4096 \
  -validity 9125 -keystore tpost-release.jks
base64 -w0 tpost-release.jks > tpost-release.jks.b64   # Linux
# macOS: base64 -i tpost-release.jks | tr -d '\n' > tpost-release.jks.b64
```

In **GitHub → repository → Settings → Secrets and variables → Actions**, add:

| Secret | Value |
|---|---|
| `KEYSTORE_BASE64` | Contents of `tpost-release.jks.b64` |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias, such as `tpost` |
| `KEY_PASSWORD` | Key password |

Then pin the signing certificate so CI rejects a release signed by anything else: set the repository **variable** `RELEASE_CERT_SHA256` to the SHA-256 digest printed by the "Verify production signing identity" step of the first release build (or from `keytool -list -v -keystore tpost-release.jks`).

Keep the keystore and passwords backed up in a secure place. Never commit them. Local builds can use the same values in `local.properties` (which is git-ignored).

## Publish a release

1. Bump `version.properties` and stage release notes:
   ```bash
   ./scripts/make-release.sh 0.2.0
   ./scripts/verify-release-version.sh
   ```
2. Edit `CHANGELOG.md`, then commit `version.properties`, Gradle wiring, and release notes.
3. Create the matching annotated tag and push:
   ```bash
   git tag -a v0.2.0 -m "Release v0.2.0"
   git push origin main --tags
   ```
4. Check the **Release APK** workflow in GitHub Actions. When it succeeds, the GitHub Release contains:
   - `T-Post-<version>-release.apk`
   - `SHA256SUMS.txt`

Verify the APK after downloading it:

```bash
sha256sum -c SHA256SUMS.txt
```

## Desktop-only release

When a change touches only the Desktop app and the shared module, release the
desktop packages on their own:

```bash
# Bump versionCode and versionName in version.properties, and add a
# "## [<version>]" section to CHANGELOG.md, then:
git commit -am "Release 0.8.16"
git tag -a desktop-v0.8.16 -m "Desktop release 0.8.16"
git push origin main --tags
```

The `desktop-v<version>` tag starts **Desktop Release**
(`.github/workflows/release-desktop.yml`), which runs the gates and the
shared-core, Alpine and desktop tests, builds the Linux `.deb` and `.rpm`
packages for x86_64 and arm64, and publishes a GitHub Release holding only
those packages and `SHA256SUMS.txt`. Nothing is built for Android, the Alpine
package is not published, and Zapstore is not updated: those follow the next
full `v<version>` release. The tag must match `versionName` in
`version.properties`.

## What the release workflow does

1. **Privacy gate** — `scripts/privacy-check.sh`; the release aborts on failure.
2. **Version/tag gate** — `scripts/verify-release-version.sh`; the release aborts on mismatch.
3. **Build** — `./gradlew :app:assembleRelease` with the release keystore (v1+v2+v3 signatures).
4. **Signing identity check** — the APK must verify and carry the pinned release certificate (if `RELEASE_CERT_SHA256` is set) and the `social.tpost` package name.
5. **Unit tests** — `./gradlew :app:testDebugUnitTest`; the release aborts on failure.
6. **Publish** — one release APK named `T-Post-<tag>-release.apk` plus `SHA256SUMS.txt`. No debug APK.

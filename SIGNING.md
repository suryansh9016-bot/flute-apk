# Flute APK signing — update in place, no more uninstalls

## The problem

Every GitHub Actions build so far used a fresh **debug keystore** generated
on the runner. Android treats an APK signed with a different key as a
different app, so installing a new build over the old one failed with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE` ("App not installed") and Suryansh had
to uninstall first — losing local app data each time.

## The fix

One **fixed release keystore** now signs every release APK, so Android
recognises each new build as the same app and updates it in place
(settings, playlists, downloads and Liked Songs stay).

- Keystore file: `keystore/flute-release.keystore` (local only, **never
  committed** — `keystore/` is in `.gitignore`)
- Type: PKCS12 (keytool's default since JDK 9)
- Alias: `flute`
- Key: RSA 2048, self-signed, SHA-256
- Valid: 2026-12-02 → 2051-11-27 (~25 years)
- SHA-256 of the keystore file:
  `6521709261958aae11c9c534be8dbbb38079ad723c46b5488b1997100b5f3abb`
- Passwords/alias: only in `keystore/README-PRIVATE.md` (local only, never
  pushed). The keystore password and the key password are the same value —
  PKCS12 uses one password for both.

**If this keystore is ever lost, no future APK can update over the
release-signed installs — a new keystore means another uninstall for
everyone. Back it up somewhere safe, separate from this repo.**

## How the build uses it

`app/build.gradle` reads the keystore from environment variables
(`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) or a
git-ignored `keystore.properties` file, and only applies the release
signing config when all four are present and the file exists. With no
keystore configured, the debug build works exactly as before and the
release build stays unsigned — nothing breaks locally.

`.github/workflows/build-apk.yml` decodes the keystore from the
`ANDROID_KEYSTORE_BASE64` secret into `release.keystore` on the runner,
builds `assembleRelease`, and uploads it as the `flute-apk` artifact.
The debug APK is still built and uploaded as `flute-apk-debug`.

## GitHub secrets (one-time setup, flute-apk repo → Settings → Secrets → Actions)

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | base64 of `keystore/flute-release.keystore` (3,520 chars — get it from `keystore/README-PRIVATE.md` / `base64 -w0 keystore/flute-release.keystore`) |
| `KEYSTORE_PASSWORD` | from `keystore/README-PRIVATE.md` |
| `KEY_ALIAS` | `flute` |
| `KEY_PASSWORD` | same value as `KEYSTORE_PASSWORD` |

The workflow file (`.github/workflows/build-apk.yml`) cannot be pushed
via the GitHub API (403) — upload it through the GitHub web UI, same as
the first time.

## The one-time catch — read this before installing

**The FIRST release-signed APK still cannot update over the existing
debug-signed install.** It is signed with a different key than every
debug APK so far, so Android will refuse it the same way as before.
Suryansh must uninstall Flute **one last time** and install the first
release APK fresh. After that, every future APK updates in place —
no uninstall, no data loss.

## Checking a build is release-signed

Download the artifact, then on a machine with Android tools:

```
apksigner verify --print-certs app-release.apk
```

The certificate SHA-256 must match the release keystore's certificate
(not any debug key). The build log also shows `assembleRelease` running
with the signing config applied.

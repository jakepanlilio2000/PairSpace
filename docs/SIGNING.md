# Release signing

The release keystore is **not** stored in this repository. It lives outside the
checkout and is referenced through environment variables that the Gradle build
already understands:

| Variable | Meaning |
|---|---|
| `PAIRSPACE_STORE_FILE` | absolute path to the `.jks` keystore |
| `PAIRSPACE_STORE_PASSWORD` | store password |
| `PAIRSPACE_KEY_ALIAS` | key alias (default `pairspace`) |
| `PAIRSPACE_KEY_PASSWORD` | key password |

If any variable is missing, `assembleRelease` produces an **unsigned** APK
instead of failing (the signing config is skipped).

## Local signing (current setup)

A release key was generated with the JDK `keytool`:

- keystore: `%USERPROFILE%\pairspace-signing\pairspace-release.jks`
- credentials: `%USERPROFILE%\pairspace-signing\keystore.properties` (plain text,
  outside the repository)
- key: RSA 4096, PKCS#12, alias `pairspace`, validity 10,000 days
- certificate: `CN=PairSpace, OU=Open Source, O=PairSpace Contributors, C=US`
- certificate SHA-256:
  `84CFD87A0040CAB986E79AF130EEA123FE0AF49A8F8BD03EBB163A2F54F4B082`

Build a signed APK:

```powershell
# load the four variables from the credentials file, then
cd src
.\gradlew --offline --console=plain assembleRelease
# app/build/outputs/apk/release/app-release.apk
```

## Rules

1. **Back up the keystore and its passwords** somewhere safe and offline. Losing
   them means future releases cannot update an installed app in place (users
   must uninstall first).
2. Never commit the keystore, the credentials file, or their passwords. The
   `.gitignore` covers `*.jks` and `*.keystore`; keep the credentials file out of
   the workspace as well.
3. Keep the same key for every published build. Rotating the key requires a new
   application identifier or an uninstall/reinstall migration for users.

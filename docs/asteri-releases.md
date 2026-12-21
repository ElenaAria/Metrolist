# Asteri releases

Asteri builds its own Android and Windows packages; Metrolist's release pipeline stays inactive in this fork. `release.yml`, `nightly.yml`, `ci.yml` and `build-ffmpeg-cache.yml` only start their first job in `MetrolistGroup`'s repository, because they need Metrolist's runners and secrets.

## Android

Phone (`Asteri.apk`) and watch (`Asteri-Watch.apk`) release APKs are signed with Asteri's own release key. The key and its password stay with the owner, never in the repository. Build with `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` set:

```bash
./gradlew :androidApp:assembleStandardRelease :wearApp:assembleRelease
```

Asteri ships the `standard` flavor: the updater and the watch bridge need it. The in-app updater reads releases from `ElenaAria/Metrolist` and installs the asset named `Asteri.apk`. Raise `appVersion` in `gradle.properties` and `versionCode` in `androidApp/build.gradle.kts` for every release.

## Windows

`asteri-windows.yml` builds the portable package on a GitHub-hosted Windows runner. Pushing a `vMAJOR.MINOR.PATCH` tag, which creating a release on GitHub does, attaches `Asteri-<version>-windows.zip` to that release; when no release exists yet it creates a draft. A manual run keeps the ZIP as a workflow artifact for 14 days. The first run builds FFmpeg with MSVC and takes longest; later runs restore it from the cache.

The desktop app is named Asteri: `Asteri.exe`, window and tray titles, the Windows app ID `Asteri.Desktop`, and the package metadata. Settings, logs, caches, the `metrolist-auth` URL scheme and the registry path keep their Metrolist names, so existing data and sign-in keep working. The desktop updater reads `ElenaAria/Metrolist` releases. Smart DJ is Android-only.

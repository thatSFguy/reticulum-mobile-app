# Reproducible build

This app is built reproducibly. Two clean builds of the same source tree, run on any machine with the same toolchain versions pinned below, produce **byte-identical APKs** (before signing). This lets anyone prove the released APK matches the source tagged on GitHub.

If you want to verify a release yourself:

```bash
git clone https://github.com/thatSFguy/reticulum-mobile-app
cd reticulum-mobile-app
git checkout android-vX.Y.Z

# Pin the toolchain via the values in build.gradle.kts (below).
# Release CI builds with JDK 17 (Temurin); use 17 to match.

./gradlew :androidApp:assembleRelease \
    -PversionName=X.Y.Z \
    -PversionCode=N

sha256sum androidApp/build/outputs/apk/release/androidApp-release-unsigned.apk
```

The released APK is signed, so its hash will not equal the hash of your unsigned build, and no checksum file is published with the release. Compare the two with a tool that sets the signature aside, as described under [Signing](#signing). If the contents match, the build is reproducible.

## Pinned toolchain

The versions below are the ones every released APK is built against. They live in the build files; updating them is a per-tag decision so a "what was this tag built with" answer is always available.

| Tool | Version | Source of truth |
|---|---|---|
| JDK | 17 in release CI; bytecode target pinned to 17 (no `jvmToolchain`, so a newer JDK also builds) | `.github/workflows/android-release.yml`, `androidApp/build.gradle.kts`, `shared/build.gradle.kts` |
| Gradle | 8.7 | `gradle/wrapper/gradle-wrapper.properties` (`distributionUrl`) |
| Android Gradle Plugin | 8.2.2 | `build.gradle.kts:4-5` |
| Kotlin | 2.0.21 | `build.gradle.kts:6-7,9` |
| Compose Gradle Plugin | 1.7.3 | `build.gradle.kts:8` |
| KSP | 2.0.21-1.0.25 | `build.gradle.kts:10` |
| Android compileSdk / targetSdk | 34 | `androidApp/build.gradle.kts` |
| Android minSdk | 26 | `androidApp/build.gradle.kts` |
| SQLDelight | 2.0.2 | `build.gradle.kts:14` |

App dependencies (Compose 1.7.6, Material3 1.3.1, Room 2.6.1, ZXing 4.3.0 / 3.5.3, Bouncy Castle 1.85.2, kotlinx-coroutines 1.8.1, kotlinx-datetime 0.6.1, Apache Commons Compress 1.28.0) are pinned exactly in `androidApp/build.gradle.kts` and `shared/build.gradle.kts` — no dynamic ranges.

## What was done to make this reproducible

Two settings turn off the non-deterministic bits AGP / Gradle would otherwise stamp into every APK:

1. **All archive tasks (JAR, AAR, APK) zero out file timestamps and sort entries:**
   ```kotlin
   // build.gradle.kts (root)
   allprojects {
       tasks.withType<AbstractArchiveTask>().configureEach {
           isPreserveFileTimestamps = false
           isReproducibleFileOrder = true
       }
   }
   ```

2. **AGP's `dependenciesInfo` block is disabled.** It otherwise stamps the APK with dependency metadata that includes build-environment info (toolchain versions, timestamps) and varies between developer machines and the F-Droid build server:
   ```kotlin
   // androidApp/build.gradle.kts
   android {
       dependenciesInfo {
           includeInApk = false
           includeInBundle = false
       }
   }
   ```

The information `dependenciesInfo` would have included is recoverable from `build.gradle.kts` and `gradle/verification-metadata.xml` checked into the repo, so this isn't a loss of audit data.

## Signing

Releases on GitHub are signed with a keystore held in GitHub Actions secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`). The signing certificate fingerprint (SHA-256) is:

```
4e0c8b7ac92534c5001f81d56498ce92073320876dac5447e35d6e393cd892d3
```

(Certificate `CN=Reticulum Mobile, O=thatSFguy, C=US`, read from the 1.2.139 release APK. Check it yourself with `apksigner verify --print-certs Reticulum-Android-X.Y.Z-release.apk`.)

Anyone verifying a build should:

1. Build the unsigned APK locally (steps above).
2. Pull the signed APK from the GitHub release.
3. Compare the two with [apksigcopier](https://github.com/obfusk/apksigcopier), which copies the release signature onto the local build and checks that the result verifies: `apksigcopier compare Reticulum-Android-X.Y.Z-release.apk --unsigned androidApp-release-unsigned.apk`. `apksigner` cannot strip a signature by itself.

## What can still break reproducibility

A short list of things to watch for if a future change causes the SHA-256 to drift between builds:

- **Timestamps in source files.** Generated source files (Compose `_$LiveLiterals$*.kt`, Room generated DAOs) should be deterministic in modern KSP / AGP, but a Kotlin compiler upgrade can change this. Re-pin the version if so.
- **Dependency version drift.** A `+` or open range in any `implementation(...)` line would let Maven Central serve different versions to different builders. Always pin exact versions.
- **Plugin output ordering.** Some Gradle plugins emit files in filesystem-discovery order rather than alphabetical. The `isReproducibleFileOrder = true` in the root build script covers archive tasks; if a new plugin lands that creates its own output directory directly, it may need its own ordering fix.
- **System locale.** Some text-comparison code paths sort by locale. We don't currently have any such code, but ProGuard/R8 mapping files when enabled in the future can be locale-sensitive — set `LC_ALL=C` in CI if you turn minification on.

Run `./gradlew :androidApp:clean :androidApp:assembleRelease ...` twice in a row on the same machine, sha256 the outputs, and confirm they match before tagging any release.

# Contributing to Kiroku

Before changing code, read your issue or task brief and the relevant sections of the [architecture](docs/ARCHITECTURE.md).
Use [GitHub Issues](https://github.com/kauri-off/kiroku/issues) to report problems or propose changes.
For service fixtures, follow the [recording rules](docs/ARCHITECTURE.md#111-tests-and-recorded-responses).
Agents also follow the [role and workspace rules](AGENTS.md).

## Commits and pull requests

Use Conventional Commits for commits and PR titles, which become squash commit messages. Write
`type(scope): subject` or `type: subject` with a lowercase imperative subject and no final full stop.

- Choose a type from `feat`, `fix`, `docs`, `refactor`, `test`, `build`, `ci` and `chore`.
- Use `core`, `data`, `app`, `list`, `title`, `search`, `profile`, `settings`, `notify`, `auth` or `design` when a scope fits.

Explain new dependencies in the PR and report the checks run and any gaps.

## Demo build

Set `JAVA_HOME` to your JDK 17 installation and `ANDROID_HOME` to your Android SDK directory, with the SDK
command-line tools in `cmdline-tools/latest`. The Gradle wrapper downloads Gradle.

```sh
git clone https://github.com/kauri-off/kiroku.git
cd kiroku
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --licenses
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --install "platforms;android-37.2"
./gradlew :app:assembleDebug
```

Gradle also accepts `sdk.dir` in the checkout's untracked `local.properties`. If you leave `ANDROID_HOME` unset,
set `sdk.dir` to the absolute SDK path and use that path in the `sdkmanager` commands.

Install `app/build/outputs/apk/debug/app-debug.apk` on Android 8.0 or later. A fresh Debug install built without a
MyAnimeList client ID opens in Demo mode without an account.

## Checks

From the repository root, run checks for the behaviour at risk. No client ID is needed. For docs alone, verify
links and commands, then run `git diff --cached --check` and `.github/scripts/check-recordings` after staging.
For code, check formatting and test affected modules and callers.
Include lint and relevant builds for Android, dependency or build changes. Run connected tests for device-specific
behaviour. For changes across modules, use `./gradlew ktlintCheck lint test assembleDebug assembleRelease assemblePreview`
when the risk warrants a full build.

| Purpose | Command |
| --- | --- |
| Formatting | `./gradlew ktlintCheck` or `./gradlew ktlintFormat` to fix |
| Domain, data or app tests | `./gradlew :core:test`, `./gradlew :data:testDebugUnitTest` or `./gradlew :app:testDebugUnitTest` |
| Android lint and Debug build | `./gradlew lint assembleDebug` |
| Instrumentation APKs | `./gradlew :app:assembleDebugAndroidTest :data:assembleDebugAndroidTest` |
| Device or emulator | `./gradlew :data:connectedDebugAndroidTest` or `./gradlew :app:connectedDebugAndroidTest` |
| Shrinking or variant changes | `./gradlew assembleRelease assemblePreview` |
| Changed screens | `./gradlew :app:testDebugUnitTest -Proborazzi.test.record=true --tests '*<Screen>Screenshots*'` |
| All screens | `./gradlew :app:recordRoborazziDebug` |

App unit tests normally skip screenshots. When rendering locally, save the base images and stamp separately
because each run clears earlier images. After the final UI commit, render all affected screens together,
repeating `--tests` per screen.
Follow the [visual review procedure](docs/ARCHITECTURE.md#9-how-the-interface-is-decided).

## CI

[CI](.github/workflows/ci.yml) checks tracked paths and reports the required `build` result on every PR and
push to `main`. Gradle can be skipped for Markdown at the root or under `docs/`, PNGs under `docs/assets/`
and `LICENSE` when the entire diff is known to contain only those paths.
Otherwise CI runs formatting, lint, tests, screenshot renders and Debug assembly. PRs also build Debug
instrumentation APKs for both `:app` and `:data`. CI never runs device tests. Pushes to `main` add Release and
Preview builds. [Tag signing](docs/ARCHITECTURE.md#12-build-platform-and-distribution) runs separately.

## MyAnimeList sign-in in a fork

1. Set your own base `applicationId` in [app/build.gradle.kts](app/build.gradle.kts). Keep the `.debug` and
   `.preview` suffixes so the three variants can install side by side.
2. Choose a distinct lowercase `scheme://oauth` URI for each build type. Use unique schemes so Android can route
   a callback to the intended app. An application ID can contain underscores; a URI scheme cannot. In the same
   Gradle file, update all three `oauthRedirect(...)` calls and the matching entries in `registeredRedirects`.
   The calls set the app's redirect and the manifest filter, and the table checks the merged manifests.
3. Update every `android:targetPackage` in the [Debug](app/src/debug/res/xml/debug_menu_shortcuts_debug.xml) and
   [Preview](app/src/debug/res/xml/debug_menu_shortcuts_preview.xml) shortcut XML to that variant's new application
   ID. Keep the existing Kotlin namespace and `android:targetClass` values.
4. Register your own MAL client of type Android and register the exact redirect URIs for the variants you intend
   to sign in with. Set the user-level Gradle property `kiroku.malClientId` or the environment variable
   `MAL_CLIENT_ID`. A nonblank property takes precedence. The APK embeds the ID. Keep it out of version control.

For an installable sign-in build, use `./gradlew :app:assembleDebug` or `./gradlew :app:assemblePreview`. Both
default to Account with a client ID and Demo without one, unless you previously chose a data source on that
install. `:app:assembleRelease` produces an unsigned APK. Sign it separately before installing it and provide
a client ID at build time to enable Release sign-in. See the
[sign-in design](docs/ARCHITECTURE.md#3-sign-in-with-mal) for the upstream configuration.

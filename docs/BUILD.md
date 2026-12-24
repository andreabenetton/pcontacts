<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# Build & signing

## Prerequisites

- JDK 17 (Temurin recommended)
- Android SDK with platform 37 (the build downloads it when the SDK
  licenses are accepted)
- Gradle 9.9.4 (the wrapper handles this); Android Gradle Plugin 9, which
  compiles Kotlin itself

## Debug build

```bash
./gradlew :app:assembleDebug
```

The debug APK is signed with the default Android debug key and installs
directly via `adb install`.

## Release build (local)

1. Generate a keystore (once):

   ```bash
   keytool -genkeypair -v -keystore release.keystore \
     -alias pcontacts -keyalg RSA -keysize 4096 \
     -validity 10000 -storepass <password> -keypass <password>
   ```

2. Create or edit `~/.gradle/gradle.properties` (NOT committed):

   ```properties
   RELEASE_STORE_FILE=/absolute/path/to/release.keystore
   RELEASE_STORE_PASSWORD=<password>
   RELEASE_KEY_ALIAS=pcontacts
   RELEASE_KEY_PASSWORD=<password>
   ```

   Alternatively, pass as command-line flags:

   ```bash
   ./gradlew :app:assembleRelease \
     -PRELEASE_STORE_FILE="$(pwd)/release.keystore" \
     -PRELEASE_STORE_PASSWORD=<password> \
     -PRELEASE_KEY_ALIAS=pcontacts \
     -PRELEASE_KEY_PASSWORD=<password>
   ```

   Flags on the command line show in the process list and in the shell history; prefer the
   properties file on a machine anyone else can log in to.

3. Keep the keystore and the passwords readable by you alone:

   ```bash
   chmod 600 release.keystore ~/.gradle/gradle.properties
   ```

   `keytool` and an editor both create them readable by every user of the machine. Keep an
   offline copy of the keystore: the signing key cannot be replaced, and without it no update
   installs over an existing one.

4. Build:

   ```bash
   ./gradlew :app:assembleRelease
   ```

5. The signed APK lands in `app/build/outputs/apk/release/`.

When no signing properties are set, `assembleRelease` still succeeds
and produces an unsigned APK. This is the expected path in CI for
reproducible-build verification (signing is a separate step).

## Release build (CI)

Tag a commit with `vX.Y.Z` and push. The `release.yml` workflow runs
in the protected `release` GitHub Environment (see below) and:

1. Waits for the environment's required reviewer to approve the run.
2. Validates the Gradle wrapper checksum, checks that the tag names
   `versionName` and that the tagged commit already passed every
   `build.yml` job, then repeats the fast gates — every module's unit
   tests, detekt, lint, the forbidden-dependency, no-server-export and
   license checks — before any secret is read. The emulator tests, the
   R8 build, the reproducible build and the vulnerability check are not
   repeated: the check on the tagged commit covers them. Both Gradle
   runs of this workflow retry a dependency download that Maven Central
   throttles (HTTP 429) for up to 8.5 minutes instead of failing after
   3 seconds; a tag run cannot save a Gradle cache of its own, so it
   always downloads some.
3. Decodes the release keystore from `RELEASE_KEYSTORE_BASE64` to a
   temporary file.
4. Exports `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`,
   `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` as environment
   variables; nothing is passed on the command line. The signing
   config in `app/build.gradle.kts` reads Gradle properties first,
   then falls back to environment variables.
5. Runs `assembleRelease` — produces a signed APK.
6. Computes SHA-256 checksums.
7. Shreds the decoded keystore from the runner.
8. Creates a GitHub Release with the APK and checksums attached.

Every action in every workflow is pinned to a full commit SHA with the
release tag as a trailing comment; Dependabot's `github-actions`
schedule bumps the SHA and the comment together. Never replace a SHA
with a tag.

### The `release` environment (owner-side, once)

The job declares `environment: release`. Until the environment exists
GitHub creates it on first use with no protection, so set it up before
the first tag of a release:

1. Settings → Environments → New environment → `release`.
2. Required reviewers: the owner.
3. Deployment branches and tags: tags matching `v*` only.
4. Environment secrets: the four `RELEASE_*` secrets below. Then delete
   the repository-level copies, so only this gated job can read them.

### Required secrets

| Secret | Description |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | `base64 -w0 release.keystore` |
| `RELEASE_STORE_PASSWORD` | Keystore password |
| `RELEASE_KEY_ALIAS` | Key alias (e.g. `pcontacts`) |
| `RELEASE_KEY_PASSWORD` | Key password |

The vulnerability check needs no secret: osv.dev answers without a key,
see [§Vulnerability scanning](#vulnerability-scanning). (The `NVD_API_KEY`
secret of the OWASP scan used until 2026-10-15 is no longer read.)
Nothing local needs a key.

The daily API canary (`.github/workflows/api-canary.yml`) signs in to
Proton with the repository secrets `PCONTACTS_USERNAME` and
`PCONTACTS_PASSWORD`. They belong to a dedicated test account that
holds only synthetic contacts — never a personal account. The canary
creates, edits and deletes its own throwaway contacts and deletes them
again even when an assertion fails (`LiveProtonWriteTest`). A password
change on that account must update `PCONTACTS_PASSWORD` too, or the
canary fails and blames the API.

### Repository rulesets (applied 2026-09-22)

`master` and the `v*` tags are what F-Droid and the release workflow
trust, so GitHub refuses what CI would refuse. Two rulesets exist
(Settings → Rules → Rulesets); the repository admin role bypasses both,
so the owner's direct pushes and tags keep working:

- **Branch ruleset on `master`**: require the `build` workflow's status
  checks (unit tests, lint, the three emulator legs, release build,
  reproducible build, dependency scan) to pass before merging; block
  force pushes and deletion. The owner may bypass for the release
  bump commit, which the build workflow still verifies before a tag
  can be pushed.
- **Tag ruleset on `v*`**: only the repository owner may create or
  delete release tags.

Neither touches anything F-Droid reads: it keys off the tag existing,
the version fields in `app/build.gradle.kts`, the fastlane folder at
the tagged commit and the published release APK.

## Running the test suites

```bash
# Unit tests of the pure-JVM modules (fast, no emulator needed):
./gradlew :core:crypto:test \
          :core:proton-api:test \
          :core:proton-contacts:test \
          :core:advisories:test \
          :core:logging:test \
          :tools:lint:test

# Unit tests of the Android modules, on the JVM via Robolectric (slower first run):
./gradlew :app:testDebugUnitTest \
          :core:storage:test \
          :core:contacts-writer:test \
          :core:sync:test \
          :feature:onboarding:test \
          :feature:settings:test

# Android lint on the debug build; it checks every module, the project's own rules included:
./gradlew :app:lintDebug

# ADR-0015 forbidden-dependency check:
./gradlew checkForbiddenDependencies

# ADR-0007 check that no source file names the server-side export endpoint:
./gradlew checkNoServerExport

# Instrumented tests (requires connected device or emulator):
./gradlew :core:contacts-writer:connectedDebugAndroidTest \
          :core:storage:connectedDebugAndroidTest \
          :core:sync:connectedDebugAndroidTest \
          :feature:onboarding:connectedDebugAndroidTest \
          :feature:settings:connectedDebugAndroidTest
```

GitHub Actions runs all of the above plus `detekt`, `:app:checkLicense`, the dependency-audit checks and `:app:assembleRelease` on every push / PR. Instrumented tests run on API 26, 33 and 35 emulators (minSdk, the long-standing lane, targetSdk).

## Vulnerability scanning

Three mechanisms, all on osv.dev, each with its own job:

| Mechanism | Source | When | Gate |
|---|---|---|---|
| Audit snapshot (ADR-0024) | one osv.dev batch query, committed file | regenerated by the owner before a release | CI fails on classpath drift |
| osv.dev vulnerability check | osv.dev, live | CI: every push and pull request (Dependabot's included), Mondays 09:00 UTC, on demand | fails on an open advisory the snapshot does not list, and on any open HIGH or CRITICAL advisory |
| Runtime check (ADR-0025) | osv.dev, from the device | daily, only when the user switches it on | none: it informs the user |

OWASP Dependency-Check (NVD) ran in CI until 2026-10-15. It needed an NVD
API key that GitHub does not give Dependabot's runs, so it failed on
every Dependabot pull request, and it matched artifacts to products by
CPE guesses; osv.dev matches exact Maven coordinates and needs no key
(ADR-0024, amendment of 2026-10-15).

### osv.dev vulnerability check

The `vulnerability-scan` job of `.github/workflows/build.yml` runs
`./gradlew :app:verifyDependencyAudit -PauditLive=true`.

- **What it checks.** The resolved `releaseRuntimeClasspath` of `:app`:
  the artifacts that reach the APK. Test, build, lint and
  annotation-processor classpaths are out of scope on purpose (they pull
  gRPC, Netty, protobuf and the Kotlin compiler with their own advisory
  histories, none of which ships).
- **What fails.** An open advisory (one the suppression file does not
  assess) that the shipped snapshot does not list; and any open advisory
  osv.dev rates HIGH or CRITICAL (the GitHub advisory severity), the
  threshold the NVD scan held at CVSS 7.0. Lower ratings are listed in
  the snapshot, not fatal.
- **Data.** One `querybatch` call to `api.osv.dev` for all artifacts, then
  one `vulns/{id}` call per advisory for its aliases, severity and
  summary. No key, no download, a few seconds.
- **Suppressions.** `config/dependency-check-suppressions.xml` (it keeps
  Dependency-Check's file format). An advisory is assessed when its id or
  one of its aliases (usually the CVE id) is listed, or when the artifact
  matches a `<packageUrl regex>`. Every `<suppress>` entry needs a
  `<notes>` block saying why the advisory does not apply and a
  re-evaluation date. Rules:
  - Pin the exact artifact version in a `<packageUrl>` wherever the
    reasoning depends on how a specific version bundles or uses the
    code. A later bump then re-opens the advisory by design, so it gets
    assessed again. The audit tasks read `<notes>`, `<cve>` and
    `<packageUrl>` only: a `<filePath>` pins nothing.
  - Open the notes with `False positive:` only when the advisory concerns
    a different product than the artifact, and list the advisory by id:
    never match a whole group or artifact with that label. osv.dev reports
    advisories filed against the Maven artifact itself, so a blanket match
    would show a future, genuine advisory as green. (The `androidx.sqlite`
    entry inherited from the CPE matching of the NVD scan did that and was
    removed on 2026-12-24.) The notes are shown in the app: a false
    positive leaves the artifact green; any other suppression is a real
    advisory assessed as not applicable and shows the artifact as amber
    with these notes.
  - A suppression is never a way to silence a real, reachable
    vulnerability; the fix is a bump.
- **Running it locally.** The same command as CI; it takes seconds:

  ```bash
  ./gradlew :app:verifyDependencyAudit -PauditLive=true
  ```

- **Reading a failure.** The log names the artifact and the advisory.
  Decide in this order: bump the dependency; if no fixed version exists
  and the code path is unreachable, write an assessed suppression with
  the reasoning; if the advisory concerns a different product, write a
  `False positive:` suppression. Then regenerate the audit snapshot.

## Dependency audit snapshot (ADR-0024)

The app shows a Dependencies screen with every shipped artifact, its
license and its known advisories, and (while the opt-in runtime check is
off) a snapshot of that state next to the version. The snapshot is
`app/src/main/assets/dependency-audit.json`, a committed file that
`:app:dependencyAudit` writes from the resolved release classpath, the POM
licenses, one batch query to osv.dev (the same source as the runtime
check of ADR-0025; no download, no key) and the `<notes>` of
`config/dependency-check-suppressions.xml` (the reason shown for an
assessed advisory, matched by CVE id or alias, or by package URL).

```bash
./gradlew :app:dependencyAudit          # a few seconds; needs network
git add app/src/main/assets/dependency-audit.json
```

`:app:verifyDependencyAudit` keeps the file honest: the CI unit-test job
fails when the classpath and the snapshot differ (a bump without a
regenerated snapshot); the CI vulnerability check runs it with
`-PauditLive=true`, which asks osv.dev again (see
[§osv.dev vulnerability check](#osvdev-vulnerability-check)).

### Runtime advisory check (ADR-0025)

Independent of the snapshot, the user can turn on a daily check of the
same artifact list against osv.dev under Privacy. It is off by default
and lives in `:core:advisories` behind its own host guard. While it is
on, the chip and the Dependencies screen show osv.dev's findings alone
(the snapshot is only the baseline they are compared with); while it is
off, the chip is a plain link and the screen shows the snapshot without
colours. A muted advisory counts as assessed until the artifact changes
version. Nothing in the release process changes because of it.

## Reproducible builds

ADR-0003 requires that two clean builds from the same commit produce
byte-identical unsigned APKs. This is verified in CI by the
`reproducible-build` job in `.github/workflows/build.yml`, which
assembles `:app:assembleRelease` twice with isolated Gradle caches and
compares the outputs with `diffoscope`.

### How the CI gate works

1. Two independent `assembleRelease` runs execute from the same
   checkout, each using a separate `--project-cache-dir` to prevent
   any shared state between runs.
2. `diffoscope` compares the two unsigned APKs. If it finds any
   differences, the job fails and uploads an HTML report as an
   artifact for diagnosis.
3. The job is separate from `assemble-release-r8` so a flaky
   diffoscope run does not block the canonical release-assemble.

### Local verification (without diffoscope)

```bash
# Build A
./gradlew --no-daemon --no-build-cache \
  --project-cache-dir=/tmp/repro-a/cache \
  clean :app:assembleRelease
cp app/build/outputs/apk/release/pcontacts-release-unsigned.apk /tmp/repro-a/

# Build B
./gradlew --no-daemon --no-build-cache \
  --project-cache-dir=/tmp/repro-b/cache \
  clean :app:assembleRelease
cp app/build/outputs/apk/release/pcontacts-release-unsigned.apk /tmp/repro-b/

# Compare
sha256sum /tmp/repro-a/pcontacts-release-unsigned.apk \
          /tmp/repro-b/pcontacts-release-unsigned.apk
```

If the two hashes match, the build is reproducible. If they differ,
install `diffoscope` (see below) to identify what changed.

### Installing diffoscope

**Linux (Debian/Ubuntu):**

```bash
sudo apt-get install diffoscope
```

**macOS (Homebrew):**

```bash
brew install diffoscope
```

**pip (any platform):**

```bash
pip install diffoscope
```

For full APK comparison (ZIP internals, DEX disassembly), diffoscope
benefits from having `apktool`, `enjarify` or `dex2jar`, and
`android-sdk-build-tools` available on `$PATH`. The CI job uses the
`apt` package, which pulls in most of these automatically.

### Known sources of non-determinism in Android builds

Android builds can break reproducibility through several mechanisms.
This project currently avoids all of them, but they are documented
here for diagnosis if reproducibility regresses:

1. **Timestamps in ZIP entries.** APK and JAR files are ZIP archives.
   Some build tools write the current wall-clock time into ZIP entry
   headers. AGP's `zipflinger` uses a fixed timestamp by default for
   unsigned APKs, which is why our builds are currently deterministic.

2. **File ordering in ZIP archives.** The order in which files are
   added to the APK can vary if the build tool iterates a filesystem
   directory (non-deterministic order on most filesystems). AGP
   sorts entries deterministically.

3. **R8/ProGuard mapping non-determinism.** R8 is generally
   deterministic for the same input, but different JDK patch versions
   can produce different optimisation decisions. Pin JDK version in
   CI (Temurin 17).

4. **Kotlin compiler non-determinism.** Rare, but the Kotlin compiler
   has had bugs where annotation processing order or inline function
   expansion produced different bytecode. Pinning the Kotlin version
   in `libs.versions.toml` (via the wrapper) mitigates this.

5. **Resource ordering.** AAPT2 processes resources in a
   deterministic order by default. Custom resource processors or
   generated resources that depend on filesystem iteration order can
   break this.

6. **Build tool version drift.** Different Gradle, AGP, or Kotlin
   versions produce different artifacts. The Gradle wrapper
   (`gradle-wrapper.properties`) and version catalog
   (`libs.versions.toml`) pin all three.

7. **Locale-sensitive sorting.** If any build step sorts strings
   using the JVM's default locale, results vary by machine.
   `SOURCE_DATE_EPOCH` does not fix this; the fix is to use
   locale-independent comparators. Not currently an issue.

8. **`SOURCE_DATE_EPOCH`.** Setting this environment variable forces
   compliant tools to use a fixed timestamp. Not currently needed
   (AGP already uses a fixed timestamp), but useful as a belt-and-
   suspenders measure if a new build step introduces wall-clock
   sensitivity.

## Release checklist

Follow this sequence exactly. Do not tag until the build is verified.

### 1. Prepare the version bump

- [ ] Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
      The tag will be `vX.Y.Z`; the release workflow refuses a tag whose
      version differs from `versionName`.
- [ ] Rename `## [Unreleased]` in `CHANGELOG.md` to
      `## [X.Y.Z] - YYYY-MM-DD` and add its `[X.Y.Z]:` link reference to
      the release tag. Update the "Latest release" line in `README.md`
      §Status (version, changelog anchor, date).
- [ ] Update `README.md` status section if the release changes the
      project's maturity level (e.g. pre-release → stable).
- [ ] Update `docs/ROADMAP.md` — remove the items this release ships
      (the roadmap lists only open items; shipped work is the changelog's).
- [ ] Nothing to do for F-Droid metadata. It is **not** stored in this
      repo — see [§F-Droid](#f-droid). F-Droid's `checkupdates` bot
      picks up the new signed tag on its own (`UpdateCheckMode: Tags` + `AutoUpdateMode: Version`).
- [ ] Create fastlane changelogs for the new `versionCode` in every
      locale directory under `fastlane/metadata/android/*/changelogs/<versionCode>.txt`
      (currently en-US, de-DE, es-ES, fr-FR, it-IT, ru-RU, zh-CN; 500 characters max each).
- [ ] If new user-facing strings were added, verify every locale's
      `strings.xml` has the same keys as the default `values/strings.xml`
      in every module.
- [ ] Regenerate the dependency audit snapshot (ADR-0024) so the release
      shows the current state: `./gradlew :app:dependencyAudit`, then
      commit `app/src/main/assets/dependency-audit.json`. If it reports an
      open advisory, bump the dependency or write an assessed suppression
      before tagging; shipping red is a deliberate decision.

### 2. Run the full test suite

```bash
./gradlew test
```

All modules must pass. Do not proceed with failures.

### 3. Build the release APK locally

```bash
./gradlew :app:assembleRelease
```

Verify the build succeeds and the APK exists at
`app/build/outputs/apk/release/pcontacts-release.apk`.

### 4. Commit, push, wait for the build workflow

```bash
git add -A
git commit -m "release: bump to vX.Y.Z"
git push
```

Wait until the `build` workflow is green on that commit — every job:
unit tests, lint, the three emulator legs, the R8 release build, the
reproducible build and the dependency scan. The release workflow
checks this and stops otherwise; it repeats only the fast gates.

- [ ] Organic verification check on the test account: provoke a
      Proton captcha (Code 9001) — a VPN or Tor exit usually does —
      and confirm the in-app WebView appears, the token is stored and
      the sync resumes (ADR-0019 §Validation). Proton's captcha may
      load resources from hosts outside `proton.me`; a blocked one
      shows as an `HV: blocked` warning in the log.

### 5. Tag

Only after steps 2–4 succeed:

```bash
git tag -s vX.Y.Z -m "vX.Y.Z"
git push origin vX.Y.Z
```

Pushing the tag triggers the `release.yml` CI workflow. It first waits
for the `release` environment's approval — approve it in the Actions
run — then checks that the tag names `versionName` and that the tagged
commit passed every `build` job, re-runs the fast gates (unit tests,
detekt, lint, dependency policy), builds a signed APK, computes SHA-256
checksums, and **publishes** the GitHub Release with the APK and
checksums attached (F-Droid's `Binaries:` verification downloads that
APK, so the release is not left as a draft).

### 6. Check the GitHub Release

CI publishes the release with generated notes; review them and edit
if needed. Only if CI failed after signing, create the release
manually:

```bash
gh release create vX.Y.Z --title "vX.Y.Z" --notes "$(cat <<'EOF'
<release notes>
EOF
)"
```

### 7. Verify the published release

```bash
gh release view vX.Y.Z --json assets --jq '.assets[] | "\(.name) \(.size)"'
```

Confirm the APK and SHA256SUMS.txt are attached and the APK size is
in the expected range.

### What NOT to do

- **Do not tag before building.** The tag is the release gate. If the
  build fails after tagging, you ship a broken release.
- **Do not skip the local build.** CI builds too, but the local build
  is the verification step that catches issues before they become a
  public tag.
- **Do not bundle unrelated changes into a release commit.** The
  release commit contains only version bumps, changelog, and metadata.

## F-Droid

The app is published on F-Droid (`io.pcontacts.app`, since 2026-08-01).
F-Droid builds each release from source; because the build reproduces,
it distributes the APK signed with the project's key, the same file as
the GitHub release (`Binaries:` + `AllowedAPKSigningKeys:` below). Its
`checkupdates` bot picks up each new signed tag on its own, so a
release needs no change in F-Droid's repository. The `fastlane/`
metadata directory structure is expected by the F-Droid build process.

### Where the metadata lives

The build recipe (`io.pcontacts.app.yml`) is **not** in this repo. It
lives in F-Droid's own metadata repository:

- Canonical: `metadata/io.pcontacts.app.yml` in
  [fdroiddata](https://gitlab.com/fdroid/fdroiddata)
- Inclusion request:
  [fdroiddata MR !39186](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/39186),
  opened 2026-05-27, merged 2026-08-01

A change to the recipe is a new merge request against fdroiddata, made
from the fork (`gitlab.com/andreabenetton/fdroiddata`). A copy previously lived at
`fdroid/io.pcontacts.app.yml`; it was read by nothing, drifted from the
reviewed version, and was removed. Do not reintroduce one.

Reviewer-imposed constraints settled on that MR — re-breaking any of
these fails fdroiddata's CI:

- `commit:` is a full hash, never a tag.
- `Builds:` holds only the latest version.
- `Binaries:` + `AllowedAPKSigningKeys:` enable reproducible-build
  verification against the GitHub release APK. `Binaries:` keeps a
  trailing space; `fdroid rewritemeta` insists on it.
- `Categories: [Contact]` and a `NonFreeNet` AntiFeature for the
  Proton dependency.

The `fdroid rewritemeta` CI job enforces byte-level formatting (~80
column wrapping, field order). It was the single cause of most
stalls on that MR — a red `rewritemeta` reads to the maintainer as
"waiting on submitter" and an MR can sit for weeks.

Never point a build entry at a version before 1.3.4: earlier releases
strip `ezvcard.parameter` / `ezvcard.util` under R8, so contact parsing
fails silently and sync yields zero contacts.

### Listing content (icon, description, screenshots)

Only the *build recipe* lives in fdroiddata. Everything shown on the
listing page comes from `fastlane/metadata/android/<locale>/` in this
repo — `full_description.txt`, `short_description.txt`, `title.txt`,
`images/icon.png`, `images/phoneScreenshots/`. F-Droid reads these from
the source checkout it builds.

So changing the icon or the description needs no fdroiddata edit. Do
**not** copy them into `<fdroiddata>/metadata/io.pcontacts.app/`;
[F-Droid's own docs][fd-desc] say that path is for self-hosted
repositories only, and screenshots there are rejected outright.

The catch is timing: F-Droid renders the metadata from the commit the
build entry pins, so listing changes appear only once a release
containing them is built — not when they land on `master`.

[fd-desc]: https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/

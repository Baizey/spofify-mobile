# Mobile release operations

Mobile publishes automatically to its public [GitHub Releases](https://github.com/Baizey/spofify-mobile/releases) after a PR merges to canonical `main`. **Build Mobile Release** resolves the version pair and tests and packages an unsigned APK. Its planner runs on canonical `main` outside the protected environment. It grants `GITHUB_TOKEN` `contents: write` solely to see drafts ([GitHub requires push access to list draft releases](https://docs.github.com/en/rest/releases/releases#list-releases)); it performs no writes. The package job is read-only, with no signing secrets or persisted checkout credentials. The separate **Publish Mobile Release** workflow signs and publishes from the protected `mobile-release` environment. Ordinary Mobile CI does not publish and needs no secrets.

Debug remains `dev.spofify.mobile` with its existing Android debug signing and data. Release is `dev.spofify.mobile.release` with its own signer and data. Nothing migrates or copies between the two apps.

## One-time bootstrap (operator only)

1. On the public `Baizey/spofify-mobile` repository, protect `main` with reviewed changes, including the workflows, scripts, build and certificate anchor. Complete device acceptance before enabling automatic rollout. Configure `mobile-release` **before adding secrets**: restrict it to `main`, keep admin bypass disabled and do not require a separate manual deployment approval. Merging reviewed changes is the rollout decision. The workflows cannot enforce environment settings by themselves. Do not use unprotected secrets.
2. Publish mobile updates only through these workflows. Protect `mobile-v…` tags and published releases against edits and deletion where available, without blocking the workflow token from creating releases. Do not edit the canonical release title, and never delete a release and its tag: GitHub would no longer report that the version code was used.
3. Privately generate and back up a dedicated, long-lived Android app-signing key in a PKCS#12 keystore. For example, in a private directory on a trusted workstation, use `keytool -genkeypair -storetype PKCS12 -keystore mobile-release.p12 -alias spofify-mobile-release -keyalg RSA -keysize 3072 -validity 10000` and enter an appropriate name and strong password interactively. Do not use the standard Android debug key, a disposable fixture key, or a server key. Maintain tested encrypted offline backups and accountable access. Use your keytool's PKCS#12 password conventions (typically the key password equals the store password).
4. Export **only the public certificate** and compute its SHA-256 over DER. Confirm it independently with the certificate exported from the standing keystore. Commit the 64 hex digits alone to [`scripts/mobile-release-cert.sha256`](../scripts/mobile-release-cert.sha256) in a reviewed change before enabling publication. `UNCONFIGURED` deliberately blocks official releases. Do not update the anchor to make a failed signing job pass; losing the standing key or changing signers requires a separate Android update-compatibility plan.

   ```sh
   keytool -exportcert -storetype PKCS12 -keystore mobile-release.p12 \
     -alias spofify-mobile-release -file mobile-release-cert.der
   sha256sum mobile-release-cert.der
   ```

5. In `mobile-release` only, provision secrets `MOBILE_KEYSTORE_B64` (single-line base64 of the PKCS#12 file), `MOBILE_KEYSTORE_PASSWORD`, `MOBILE_KEY_ALIAS` and `MOBILE_KEY_PASSWORD`. Do not print or commit the base64, keystore or passwords. Transfer them through the operator's approved secret-management channel. No separate GitHub credential is needed.

## How in-app updating works

The release app checks the anonymous latest release on foreground entry or return from Work offline, not on a background timer. A non-APK release such as `ci-broker-b6eb54f` is not an update. Completed checks are normally held for 30 minutes. A verified update stays ready without polling across foreground returns until the process restarts, Work offline fences it, or it fails revalidation. Installation requires a new explicit tap from Settings while the app is resumed and not playing locally, then Android's own confirmation. Debug has no update surface or installer permission.

Release records Work offline in its own versioned private policy file; it does not load or migrate the debug preference. Malformed or interrupted state starts offline, preserving local access; an explicit return online rewrites the policy. An unreadable policy fails closed. Test failure and recovery with synthetic app data only.

## Choose the release bump before merging

Put a `Release-Bump` Git trailer in the final paragraph of a commit message; for a squash merge, put it in the final **squash commit message**, not just the PR body. For example:

```text
Add playlist search

Release-Bump: minor
```

The key is case-insensitive. Use exactly `major`, `minor` or `patch` (lowercase); an invalid value blocks release. The strongest trailer across **all** commits reachable from the candidate since the last published stable Mobile tag wins: `major` > `minor` > `patch`, with `patch` when no trailer is present. Bumps do not add up, and a cancelled or failed build does not consume them. A major bump resets minor and patch; a minor bump resets patch.

## What the workflows do

1. A push to canonical `main` starts **Build Mobile Release** and cancels older planning or packaging. The planner selects the latest `main` tip and confirms GitHub associates that exact SHA with a PR merged into canonical `main`. If there is no such association, it does not package or publish. There is no separate PR CI status gate: the package job gates the exact selected SHA with Python release fixtures, core and both app-variant unit tests, both variant APK builds and disposable signing. The unsigned artifact is retained for one day.
2. The planner checks all pages of authenticated GitHub release and tag history. GitHub's `latest` endpoint is a consistency check, not the version baseline.
   - **`versionName`**: Bump the last published stable (`draft=false`, `prerelease=false`) Mobile release, ordered by `published_at` with the higher code breaking timestamp ties. Its `mobile-v<code>` tag must resolve to an ancestor of the candidate. The same SHA is already released and is a no-op; a non-ancestor or missing tag blocks release. The first stable release starts at `0.0.0` and considers all commits in the candidate's history. Stable titles must be exactly `Spofify Mobile X.Y.Z`, with canonical integer components from `0` to `4294967295` (`2^32−1`) and no leading zeroes. The new name must exceed all previous stable names.
   - **`versionCode`**: Use one more than the highest `mobile-v<code>` code in any tag or release, including drafts, prereleases and tags with no release. The first code is `1`; codes are canonical decimal integers in `1`–`2100000000`. Drafts and prereleases reserve codes but do not change the stable name baseline. Unrelated entries such as `ci-broker-b6eb54f` do not affect either value. Malformed reserved entries or an out-of-range next value block release. Gradle applies the pair only to the release variant.
3. **Publish Mobile Release** accepts only the original successful canonical `main` run of **Build Mobile Release** (`mobile-release.yml`, workflow ID `428568041`), triggered by a push or new manual dispatch, and only if its package job succeeded. The publisher runs code from its own canonical default-branch snapshot, not from the source run's SHA. It downloads the original run's artifact and verifies the APK digest. The source run SHA must be equal to or an ancestor of both the publisher snapshot and the packaged SHA. Before signing, the publisher independently checks that the packaged SHA is still canonical `main`, confirms its exact merged-PR association and recomputes the plan. Planning and protected publication share a non-cancelling history queue; new builds do not cancel active publication.
4. The protected job checks APK identity and versions and signs against the pinned public certificate. It rechecks the plan and `main` before creating a draft, checks `main` again before uploading the APK, verifies GitHub's asset size and digest, and rechecks history and `main` before creating the lightweight tag at the exact packaged SHA. Once the immutable tag exists, it finishes promoting that exact draft to stable latest even if `main` advances. The job accounts for its own draft and tag; later runs never reuse them. GitHub's source archives are not uploaded assets. Do not write `mobile-v…` tags or releases out of band: GitHub cannot atomically compare history and promote a draft, and post-publication checks cannot undo an out-of-band change.
5. The job checks `GET https://api.github.com/repos/Baizey/spofify-mobile/releases/latest` with the workflow token: `draft=false`, `prerelease=false`, tag `mobile-v<versionCode>`, exact title `Spofify Mobile <versionName>`, and exactly one uploaded asset `spofify-mobile-release.apk` with positive exact `size` ≤ 150 MiB, `digest` `sha256:<64 hex>`, and URL `https://github.com/Baizey/spofify-mobile/releases/download/<tag>/spofify-mobile-release.apk`. The workflow polls this endpoint with a 128 KiB response cap, verifies the tag SHA, then anonymously streams the canonical download and checks byte count and SHA-256 against the signed APK. It follows only bounded HTTPS redirects to the exact `release-assets.githubusercontent.com` host.

## Recover a failed run

Do not use **Re-run jobs** (including **Re-run failed jobs**). Planning, packaging and publication only run on the original attempt. After diagnosing and correcting the failure, use **Run workflow** on **Build Mobile Release** and select `main`. This starts a new run with the same merged-PR, version and freshness rules and no bump or version inputs. A new PR merge also starts a fresh run.

If a failed run reached publication, inspect the release, asset and tag before dispatching. A missing digest or a newer `main` before tagging can leave a draft that reserves its code; leave it untouched. A failure at or after tag creation may also have reserved a tag or made the release public. Do not promote drafts manually, overwrite assets, remove tags, reuse codes or change `latest` to roll back. If the SHA is already published but needs correction, merge a new PR and ship with a higher code.

## Offline checks and device acceptance

With Java 25, Android SDK platform `platforms;android-37.0` and build-tools 36.0.0 provisioned, CI and operators can verify the build without release credentials. The hosted build jobs use Temurin 25 to start Gradle and SDK tools; the Gradle daemon is pinned separately to JetBrains Runtime 25 by `gradle/gradle-daemon-jvm.properties`. A fresh build runner without matching JBR 25 must be able to reach Foojay and its JBR download destination. For offline builds, provision JBR 25 and the wrapper/dependencies before starting; having Temurin alone is not enough.

```sh
python3 -B -m unittest discover -s scripts -p 'test_*.py' -v
(
  export ANDROID_USER_HOME=$(mktemp -d)
  trap 'rm -rf -- "$ANDROID_USER_HOME"' EXIT
  ./gradlew --no-daemon -PmobileReleaseVersionCode=12345 -PmobileReleaseVersionName=0.0.0-ci \
    :core:test :app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleDebug :app:assembleRelease
  bash scripts/test-mobile-signing.sh
)
```

The signing test uses fresh disposable keys and asserts debug identity, release identity/version, APK verification and wrong-signer rejection. Publication fixtures use mocked responses and perform no GitHub operations. None of these checks proves the hosted runner, protected environment settings, real GitHub CDN routing or a real publication; use hosted CI and operator review to validate prerequisites. No emulator was available for pipeline verification; no installation was performed.

Before authorizing the first official release, on an isolated Android emulator/device profile, use two release builds signed with the **same disposable certificate** and increasing version codes, synthetic release metadata and synthetic local app data only. Confirm side-by-side debug and release, no copied data, and that the new release installs **over** the previous release without clearing app data. Verify version advances, the release's synthetic preferences/offline data remain, and the unrelated debug installation/data remain untouched. Confirm mismatched signer and downgrade are rejected. Check that switching to Work offline fences update work; if the persistence write fails it stays fenced until a successful offline→online transition or a subsequent app process successfully reads online state. For the installer handoff, verify the installer does not launch automatically, Android alone owns source approval and explicit install confirmation, and cancelling either prompt leaves the app/data unchanged. Do not use an existing user installation, standing key or live account for this acceptance gate.

References: [GitHub releases REST API](https://docs.github.com/en/rest/releases/releases), [release assets API](https://docs.github.com/en/rest/releases/assets), [deployment environments](https://docs.github.com/en/actions/deployment/targeting-different-environments/managing-environments-for-deployment), [Android versioning](https://developer.android.com/studio/publish/versioning), [APK signing and verification](https://developer.android.com/tools/apksigner).

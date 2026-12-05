# Releases: channels, and a first release without surprises

Status: **v2** (2026-12-01), after Gemini's review (decisions at the end). The founder: "make sure our first publish will be flawless; think about everything from CI/CD, GitHub, Cloudflare, Maven, versions."

## Channels (the founder, 2026-12-01: "have some preview/rc stage so from now on we work better and have proper workflow")

| Channel | Trigger | Maven Central | GitHub | Site | Who uses it |
|---|---|---|---|---|---|
| **main** | every push to `main` | nothing | CI | `preview.crow.build` (docs at the tip of `main`) | maintainers |
| **rc** | tag `vX.Y.Z-rc.N` | nothing: libraries go to Crow's own repository `https://maven.crow.build` | pre-release, not "latest" | `rc.crow.build` (since 2026-12-03; earlier rcs went to `preview.crow.build`) | founder dogfooding (Raven on the phone), early testers: `curl -fsSL https://rc.crow.build/install.sh \| CROW_VERSION=X.Y.Z-rc.N sh` |
| **stable** | tag `vX.Y.Z` | only a milestone the founder picks (`publish-central=true`, since 2026-12-05); libraries go to `https://maven.crow.build` | release, "latest" | `crow.build` | everyone |

- **The version comes from the tag.** `gradle.properties` and `Cargo.toml` hold the next version (`X.Y.Z`); the release job stamps the tag's version into one generated constant that the CLI, daemon, codegen defaults, LSP and MCP all read, so an rc and its stable release build from the same commit.
- **Stable is a promotion.** `vX.Y.Z` is refused unless the same commit already shipped as a `vX.Y.Z-rc.N` whose release finished and passed the public smoke test. Nothing changes between the rc and the stable build except the stamped version.
- **An rc publishes by itself** once its stranger test passes (environment `release-rc`, no reviewer); **a stable release waits for the founder's one approval click** (`release-publish`). Everything else is automated.
- **Every release goes rc → stable,** at least one rc. A fix after an rc is a new rc.
- **Every release goes to `maven.crow.build`; Maven Central is opt-in** (the founder, 2026-12-05, replacing the 2026-12-01 "only stable releases go to Central"). Central limits each organization per month by files, size and number of releases (the top 10% of publishers start near 1,167 files, 78 MB and 7 releases); one Crow release is 516 files and 14.3 MiB after trimming, Crow went past the free limits, and the paid plan ($1,200) isn't worth it. So rc and stable both go to `maven.crow.build`, a Cloudflare R2 bucket served as a plain Maven repository, and a milestone the founder picks is mirrored to Central (`workflow_dispatch` with `publish-central=true` on the stable tag). `crow-build` lists the repository by default and asks it only for `build.crow` groups; Gradle users add `maven("https://maven.crow.build") { content { includeGroupAndSubgroups("build.crow") } }`.
- **The first release is `0.1.0-rc.1`** (on `maven.crow.build`). The first Central upload is `0.1.0` itself, which stays safe: a Central dry run of the same bundle reached `VALIDATED` (2026-12-01), and stable keeps the held upload, the stranger test on the exact files, and the founder's approval.
- **Dry runs** (`workflow_dispatch`, `dry-run`) are for working on the pipeline itself: steps 1–5 with version `X.Y.Z-dryrun.N`, always dropped from Central, draft deleted.
- The changelog has one entry per stable version; rc release notes link to it plus the commits since the last rc.

## The one idea

Almost everything in a release can be redone: a workflow run, a GitHub release, a site deploy, a tag in a private repo. Only two things can't:

1. **Publishing to Maven Central.** A published version is permanent; a mistake means shipping `0.1.1`.
2. **Telling people.** Making the repo public and announcing it.

So every step before those two runs for real at least once in a dry run and an rc, against the real services with the real secrets, and the irreversible publish is a single button pressed by the founder only after the exact files that will be published have passed a stranger test.

## Release order (`release.yml`, on a `v*` tag)

1. **Verify:** tag = `crow.version` = `Cargo.toml` = `crow --version` = the `crow new` template version = a changelog entry with that version; full test suite, hygiene, ABI, `check-public-tree.sh`, the preflight below.
2. **Build everything** before anything leaves CI: daemon jars, CLI archives for every platform, `SHA256SUMS.txt`, and the signed Central bundle.
3. **Upload to Central as `USER_MANAGED`** and wait for `VALIDATED`. Nothing is public yet.
4. **Draft GitHub release** with the archives and checksums (drafts are invisible and deletable).
5. **Stranger test against the exact release files:** the CLI from the draft's archives (via `install.sh` pointed at a local copy), libraries and Gradle plugins from the validated Central deployment (Central serves a `VALIDATED` deployment as a Maven repository with the user token; a small localhost proxy in the CI job adds the `Authorization: Bearer` header, so neither `crow build` nor Gradle needs credentials support), a fresh `CROW_HOME`, no `mavenLocal`, on Linux and macOS. `crow new` → `crow build` → `crow test`, and a Gradle project applying `build.crow.app` by id.
6. **Founder approval:** steps 2–5 use environment `release-staging` (signing and upload secrets, no reviewer); the next job runs in `release-publish` with the founder as required reviewer.
7. **Publish** the deployment (`POST /api/v1/publisher/deployment/{id}`), then poll `repo1.maven.org` until every POM, BOM and plugin marker resolves (45 min cap; a `resume` dispatch runs steps 8–9 for an already published tag if Central is slow).
8. **Publish the GitHub release** (undraft; pre-release for an rc), then **deploy the site**: `crow.build` for stable, `rc.crow.build` for an rc. Pushes to `main` only ever deploy `preview.crow.build`.
9. **Post-release smoke:** the stranger test again, now against the public URLs only (`curl -fsSL https://crow.build/install.sh | sh`, Maven Central).

If any step before 7 fails: drop the Central deployment, delete the draft, fix, re-tag. After 7: fix forward with a patch version, never reuse a version.

## Dry run (`workflow_dispatch`, input `dry-run`)

Uploads to Central only when the release pipeline itself changes (dropped uploads may count toward Central's limits; Sonatype doesn't say). Runs steps 1–5 with version `X.Y.Z-dryrun.N` (the job rewrites `gradle.properties`, `Cargo.toml` and the built-in default versions in its own checkout, so every version check sees one version), then always (`if: always()`) drops the Central deployment and deletes the draft release. Run it in `crow-build/crow` (public but unannounced) until it is green twice in a row; then tag `v0.1.0-rc.1`. (Sonatype doesn't say whether a dropped version can be uploaded again, so dry runs use their own `-dryrun.N` versions.)

## Preflight (`scripts/release-preflight.sh`, also run locally)

- Versions agree everywhere (list above); no `-SNAPSHOT`; changelog dated.
- Every published POM has name, description, url, licenses, developers, scm; no `mavenLocal`, `project(...)` or unpublished dependency; every `build.crow` dependency is in this release; every other dependency resolves from Central or Google Maven.
- Every component has a non-empty main jar or AAR, sources and javadoc jars, `.asc` signatures made by the **primary** key, and `.md5`/`.sha1`.
- Gradle plugin markers are `build.crow.app` / `build.crow.routes` under the verified namespace; the BOM lists exactly the published modules.
- The signing public key is on `keyserver.ubuntu.com` and `keys.openpgp.org`.
- `install.sh` names match the archive names; `shellcheck` clean; it stops a running daemon before replacing `lib/`; served as `text/plain` with `Cache-Control: no-cache`.
- Every `.asc` verifies with `gpg --verify` against the primary key; the CI secret is a classic (non-AEAD) armored key that Gradle's in-memory signing can read (checked once locally before it goes into GitHub).
- Binaries: Linux CLI static (`*-linux-musl`, no glibc version floor), macOS built with `MACOSX_DEPLOYMENT_TARGET=12.0`; the CLI's daemon launch uses the same Java ≥ 17 lookup as `crow doctor` (no macOS `/usr/bin/java` stub).
- The export is `git archive` of the tagged tree (tracked files only); `.gitattributes` keeps `*.sh` and `gradlew` LF; executable bits are checked.

## Failure modes we close

| First-release failure | Closed by |
|---|---|
| Central rejects the bundle (POM fields, javadoc, signatures, subkey, key not on keyserver) | preflight + dry run against real Central |
| Half a release: Maven published but the CLI build failed | build everything before upload; publish is step 7 |
| Secrets missing or wrong names | dry runs use the same environment and secrets |
| CI never ran on GitHub's runners (JDK toolchains, Android SDK, macOS/arm runners, Rust targets) | the repo exists unannounced first; CI green before any tag |
| Artifacts published but not yet on `repo1`, so the announced install fails | step 7 waits; announce only after step 9 |
| `crow new` works here but not for a stranger (mavenLocal, cached jars, wrong group) | stranger test on the exact files, fresh `CROW_HOME` |
| Kotlin mismatch: the compiler plugin only works with Kotlin 2.4.21 | `build.crow.app` fails early with a clear message on another Kotlin version |
| Wrong version somewhere (template says 0.1.0-preview, CLI says 0.0.1) | preflight version check |
| Site deployed before artifacts exist | site deploy is step 8 |
| Monthly Central publishing limits | check the Usage Center once before tagging |

## The public repo starts from one commit (decided 2026-11-29, unchanged)

The private development history is never pushed to `crow-build/crow`. The export:

1. Wait until no branch is open (every lane merged or parked), so nothing from the old history is pending.
2. Make one orphan commit from the tracked tree of `main` (`git archive`, so ignored and untracked files can't slip in), authored with the GitHub no-reply identity: "Crow: initial public release". Push it as `main` of `crow-build/crow`.
3. Locally, the old `main` becomes `private-main` (still pushed to the private backup), and `main` tracks `crow-build/crow`. Development continues only on the new line.
4. A branch made from the old history is never merged into the new line, because a merge would publish the whole old history. Bring its changes over with `git cherry-pick` or a squash, or redo it from the new `main`.
5. CI guard `scripts/check-public-history.sh`: the repo has exactly one root commit, so a merge that drags in the private history (and its root) fails on the push or pull request that adds it. Contributors' own emails are fine; the export commit and Crow's own commits use the GitHub no-reply identity.

## Founder steps (once, in this order)

1. Create `crow-build/crow` **public, unannounced** (decided 2026-12-01: GitHub Free gives public repos the approval gate, tag rulesets and unlimited Actions; a private repo gets none of them); enable Actions, Discussions ("Docs feedback"), private vulnerability reporting.
2. Generate a GPG key (primary key signs, no expiry surprises: 2 years), upload the public key to both keyservers; create a Central user token.
3. Environments `release-staging` (secrets `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY`, `SIGNING_PASSWORD`) and `release-publish` (yourself as required reviewer; the Central secrets and `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID`). A tag ruleset so only you can push `v*`.
4. I push the export commit (above); CI must be green; dry-run until green twice.
5. Tag `v0.1.0-rc.1`; approve when the stranger test passes; use it (Raven on your phone). Then tag `v0.1.0` on the same commit, approve, and announce after step 9.

## Decisions after Gemini's review (2026-12-01)

All eleven findings accepted; the plan above includes them. The ones that changed it:

- **A private repo can't host this flow on GitHub Free** (checked: environments with required reviewers and tag rulesets need a public repo or a paid plan; private Actions get $12 of compute a month, about 190 macOS minutes; `install.sh` can't download from a private repo's releases). **The founder chose a public-but-unannounced repo** from the first push.
- **Two environments**, because staging needs the signing secrets before the approval.
- **Authenticated Central reads through a CI-only proxy**, not a credentials feature in `crow build`.
- **Static Linux binaries and a macOS 12 floor**; one Java lookup for `doctor` and the daemon launch.
- Polling capped at 45 minutes with a resume path, instead of holding a runner for 2 hours.

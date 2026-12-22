# Releasing Crow

Crow uses three channels ([docs/proposal/RELEASES.md](proposal/RELEASES.md)): **main** (`preview.crow.build`), **rc** (`vX.Y.Z-rc.N` → auto-published to `https://maven.crow.build` + GitHub pre-release + `rc.crow.build`), and **stable** (`vX.Y.Z` → founder approval → `https://maven.crow.build` + latest GitHub release + `crow.build`). Stable tags are refused unless the exact same commit already has a published `vX.Y.Z-rc.N` release.

All Crow releases (RCs, patches, and stable releases) publish by default to **`https://maven.crow.build`** (Cloudflare R2, included in `RepositorySpec.DEFAULTS` and `crow new --gradle`). Mirroring a stable milestone release to **Maven Central Portal** is **opt-in** (`publish-central=true`, intended for at most one monthly milestone release to stay within Sonatype's 1,000 files/month free tier).

After each upload the release rebuilds every artifact's `maven-metadata.xml` from the bucket's listing (`scripts/maven_metadata.py`), so Renovate, Dependabot and dynamic Gradle versions can find new versions. `<release>` stays on the newest stable version; `<latest>` may be an rc.

## GitHub environments and secrets

| Scope | Secrets | Policy |
|---|---|---|
| Environment `release-staging` | `SIGNING_KEY`, `SIGNING_PASSWORD`, `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | No reviewer (`v*`, `main`) |
| Environment `release-rc` | `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` (write access to the `crow-maven` R2 bucket only) | No reviewer (`v*-rc.*`) |
| Environment `release-publish` | `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`, `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | Founder required reviewer (`v*`) |
| Repository secrets | `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID` | Used by site deploys |

`SIGNING_KEY` must be a classic ASCII-armored **primary** GPG private key whose public key is published on both `keyserver.ubuntu.com` and `keys.openpgp.org`. Never commit keys or tokens.

## Cutting a release

1. Verify `main` is green in CI (tests, hygiene, ABI, `stranger-test`, site build).
2. Set base version `X.Y.Z` (no `-SNAPSHOT`) in **both** [gradle.properties](../gradle.properties) (`crow.version`) and [crow-cli/Cargo.toml](../crow-cli/Cargo.toml) (`version`), add a dated entry under `site/content/changelog/`, and update the versions the docs show (`site/content/docs`: install snippets, `crow.jsonc` examples, the BOM coordinates; preflight lists any it still finds, for Crow and for the Kotlin pin).
3. Run the local dry run, preflight, and stranger test:
   ```bash
   gradle cleanLocalStaging && gradle bundleCentralPortal
   ./scripts/release-preflight.sh
   ./scripts/stranger-test.sh
   ```
4. *(Only when the release pipeline itself changed)* Run **Actions → Release → Run workflow** with `dry-run: X.Y.Z-dryrun.1` (add `publish-central: true` only when testing the Central Portal upload/drop path).
5. Cut an RC on `main`:
   ```bash
   git tag -a vX.Y.Z-rc.1 -m "Crow X.Y.Z-rc.1"
   git push origin vX.Y.Z-rc.1
   ```
   Once the Ubuntu + macOS stranger tests pass against the built files, `release-rc` uploads them to `https://maven.crow.build` (refusing a version that is already there), undrafts the pre-release, deploys `rc.crow.build`, and runs the public smoke test (`CROW_VERSION=X.Y.Z-rc.1`).
6. Dogfood the RC (`curl -fsSL https://rc.crow.build/install.sh | CROW_VERSION=X.Y.Z-rc.1 sh`; `crow.build` serves the installer only once a stable release exists). If fixes are needed, commit and tag `vX.Y.Z-rc.2`.
7. Promote the passing RC commit to stable:
   ```bash
   git tag -a vX.Y.Z -m "Crow X.Y.Z"
   git push origin vX.Y.Z
   ```
   After the stranger tests pass against the built Maven repository, approve `release-publish` in GitHub Actions to publish to `https://maven.crow.build`, undraft as `latest`, deploy `crow.build`, and run the public smoke test.
8. *(Optional — monthly milestone mirror to Maven Central)* To also mirror an already-tagged stable release `vX.Y.Z` to Maven Central Portal:
   ```bash
   gh workflow run release.yml --ref vX.Y.Z -f publish-central=true
   ```
   This skips re-uploading to `maven.crow.build` if `X.Y.Z` is already live there, uploads the signed bundle `USER_MANAGED` to Central Portal, runs the stranger test against Central's `VALIDATED` deployment, and waits for founder approval on `release-publish` to publish to `repo1.maven.org`.
9. If `repo1.maven.org` sync exceeds the 45-minute cap after Central publishes (or a site deploy fails after `maven.crow.build` upload), run **Actions → Release → Run workflow** from that tag ref (`--ref vX.Y.Z` or `vX.Y.Z-rc.N`) with `resume: vX.Y.Z` (add `publish-central: true` if awaiting Central sync) to finish undrafting, site deploy, and public smoke.

## A failed release

A failed rc or stable run keeps its held Central deployment (only when `publish-central=true`) and its draft release; only a dry run is cleaned up.

- **Runner trouble** (a job "not acquired by Runner", a flaky download): **Re-run failed jobs** in the run. The rerun reuses the held deployment and the draft, and the stable publish still waits for approval.
- **Abandon it** (the stranger test found a real bug): drop any held Central deployment and delete the draft, then fix, tag the next rc, and promote that.
  ```bash
  # The deployment id is in the "Create draft GitHub Release (& optional Central Portal upload)" job's log.
  gradle dropCentralDeployment -Pcrow.deploymentId=<id> -Pcrow.version=X.Y.Z
  gh release delete vX.Y.Z --yes && git push origin :refs/tags/vX.Y.Z
  ```
- **A release whose libraries reached `maven.crow.build` but whose GitHub release didn't** can't be republished under the same version (published versions are never replaced): tag the next rc/patch or use `resume`. `crow upgrade` and `install.sh` read GitHub releases, so nobody installs an orphan.


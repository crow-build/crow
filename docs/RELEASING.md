# Releasing Crow

Crow uses three channels ([docs/proposal/RELEASES.md](proposal/RELEASES.md)): **main** (`preview.crow.build`), **rc** (`vX.Y.Z-rc.N` → auto-published to Crow's own repository `https://maven.crow.build` + GitHub pre-release + `preview.crow.build`; never Maven Central, whose monthly limits count every release), and **stable** (`vX.Y.Z` → founder approval → Maven Central + latest GitHub release + `crow.build`). Stable tags are refused unless the exact same commit already has a published `vX.Y.Z-rc.N` release.

## GitHub environments and secrets

| Scope | Secrets | Policy |
|---|---|---|
| Environment `release-staging` | `SIGNING_KEY`, `SIGNING_PASSWORD`, `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | No reviewer (`v*`, `main`) |
| Environment `release-rc` | `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` (write access to the `crow-maven` R2 bucket only) | No reviewer (`v*-rc.*`) |
| Environment `release-publish` | `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | Founder required reviewer (`v*`) |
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
4. *(Only when the release pipeline itself changed)* Run **Actions → Release → Run workflow** with `dry-run: X.Y.Z-dryrun.1` (builds, signs, uploads `USER_MANAGED` to Central, runs Ubuntu + macOS stranger tests against the validated deployment, then always drops Central and deletes the draft).
5. Cut an RC on `main`:
   ```bash
   git tag -a vX.Y.Z-rc.1 -m "Crow X.Y.Z-rc.1"
   git push origin vX.Y.Z-rc.1
   ```
   The rc is not uploaded to Central. Once the Ubuntu + macOS stranger tests pass against the built files, `release-rc` uploads them to `maven.crow.build` (refusing a version that is already there), undrafts the pre-release, deploys `preview.crow.build`, and runs the public smoke test (`CROW_VERSION=X.Y.Z-rc.1`; `crow new` from an rc CLI adds `https://maven.crow.build` to crow.jsonc).
6. Dogfood the RC (`curl -fsSL https://preview.crow.build/install.sh | CROW_VERSION=X.Y.Z-rc.1 sh`; `crow.build` serves the installer only once a stable release exists). If fixes are needed, commit and tag `vX.Y.Z-rc.2`.
7. Promote the passing RC commit to stable:
   ```bash
   git tag -a vX.Y.Z -m "Crow X.Y.Z"
   git push origin vX.Y.Z
   ```
   After the stranger tests pass, approve `release-publish` in GitHub Actions to publish to Central, undraft as `latest`, deploy `crow.build`, and run the public smoke test.
8. If `repo1.maven.org` sync exceeds the 45-minute cap after Central publishes, run **Actions → Release → Run workflow** from that tag ref (`--ref vX.Y.Z` or `vX.Y.Z-rc.N`) with `resume: vX.Y.Z` (or `vX.Y.Z-rc.N`) to finish undrafting, site deploy, and public smoke.

## A failed release

A failed rc or stable run keeps its held Central deployment (stable only) and its draft release; only a dry run is cleaned up.

- **Runner trouble** (a job "not acquired by Runner", a flaky download): **Re-run failed jobs** in the run. The rerun reuses the held deployment and the draft, and the stable publish still waits for approval.
- **Abandon it** (the stranger test found a real bug): drop the held deployment and delete the draft, then fix, tag the next rc, and promote that.
  ```bash
  # The deployment id is in the "Upload USER_MANAGED to Central" job's log.
  gradle dropCentralDeployment -Pcrow.deploymentId=<id> -Pcrow.version=X.Y.Z
  gh release delete vX.Y.Z --yes && git push origin :refs/tags/vX.Y.Z
  ```
- **An rc whose libraries reached `maven.crow.build` but whose release didn't** can't be republished (published versions are never replaced): tag the next rc. `crow upgrade` and `install.sh` read GitHub releases, so nobody installs the orphan.


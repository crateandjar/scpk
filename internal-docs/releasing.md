# Releasing scpk

A release is a `v*` tag on main plus a GitHub release with these assets:

| Asset | What it is |
| --- | --- |
| `scpk-vX.Y.Z-<target>.tar.gz` | the `scpk` binary (with `README.md`, `LICENSE-MIT`, `LICENSE-APACHE`, and `THIRD-PARTY-LICENSES`) for `x86_64-unknown-linux-musl`, `aarch64-unknown-linux-musl`, `aarch64-apple-darwin` and `x86_64-apple-darwin`. The Linux binaries are static. Each binary embeds `scpk`'s own 2 JVM helper JARs (`compile-worker`, `test-runner`). |
| `SHA256SUMS` | the sha256 of every tarball asset |

Every asset also has a [build provenance attestation](https://docs.github.com/en/actions/security-for-github-actions/using-artifact-attestations) tying it to the workflow run and commit that built it.

## Bootstrap releases

Publish the CLI archives on GitHub. Both JVM helpers travel inside each binary. Neither Maven Central nor crates.io requires a publishing account, token or upload for this release process. Maven repositories still supply third-party dependencies.

- [v0.0.1](https://github.com/crateandjar/scpk/issues/380) used sbt to build both helpers.
- [v0.0.2](https://github.com/crateandjar/scpk/issues/381) used the verified v0.0.1 executable to package the helpers from the locked worker workspace.

The current bootstrap pin is [v0.0.2](https://github.com/crateandjar/scpk/releases/tag/v0.0.2). The release job checks each JAR's implementation title, version and vendor against the helper name, CLI version and `dev.scpk`.

Keep the `v*` tag ruleset and immutable releases enabled. Check the [dry run](#dry-runs) for the exact release changes.

### Advancing the bootstrap version

The compiler for a release must already be published. Keep the bootstrap pin separate
from the version being prepared. To adopt a newer published release, download its
`SHA256SUMS`, verify its attestation and replace `worker/bootstrap/SHA256SUMS`.
Set `tag` in `worker/bootstrap/scpk` to the same release. Commit both changes together.
For example, to verify the current pin from the repository root, run

```bash
gh attestation verify worker/bootstrap/SHA256SUMS --repo crateandjar/scpk --source-ref refs/tags/v0.0.2 --signer-workflow crateandjar/scpk/.github/workflows/release.yml
mise run worker
mise run worker-test
mise run build-local
mise exec -- worker/bootstrap/verify "${SCPK_LOCAL_PREFIX:-$HOME/.local/share/scpk/local}/bin/scpk"
```

The last step copies only the worker manifests, lock, fixtures and sources into a
temporary workspace. The newly built CLI must reproduce both JARs byte-for-byte
with its embedded helpers. The Linux x86_64 release job performs this check too.

## Steps

1. **Prepare.** In a clean checkout of main, choose an unused version. These steps use 0.0.3 as an example.

   ```bash
   scripts/prepare-release.sh 0.0.3
   ```

   This sets the version in `Cargo.toml`, `Cargo.lock` and `worker/scpk-workspace.yaml`. Commit the result on a branch, open a PR, and merge it once CI is green.

2. **Tag** the verified merge commit. Set `merge_commit` to its full SHA before running these commands.

   ```bash
   git fetch origin
   git tag -a v0.0.3 -m "scpk v0.0.3" "${merge_commit:?Set merge_commit to the verified merge SHA}"
   git push origin v0.0.3
   ```

3. **The `release` workflow** (`.github/workflows/release.yml`) runs on the tag. It:
   - checks that the tag matches `Cargo.toml`'s version and that the tagged commit is on main;
   - builds `scpk`'s own 2 helper JARs (`worker/build.sh`), and uploads ONLY those 2 JARs as an internal workflow artifact (`embed-helpers`);
   - builds the binary for each target with `SCPK_EMBED_HELPERS_DIR` set and the Rust version `mise.toml` pins (`cargo build --release --locked`), and generates `THIRD-PARTY-LICENSES` for that target via `cargo-about` (`about.toml` / `about.hbs`);
   - smoke-tests the binaries for Linux x86_64, Linux arm64 and macOS arm64 (the Intel macOS binary is built on an arm64 runner and isn't run). Each binary, unpacked outside the checkout alongside `THIRD-PARTY-LICENSES`, extracts its 2 embedded helper JARs into `<cache>/scpk/helpers/` with zero network, fetches project/boot Maven requests through a local mirror (`mirrors:` in `config.yaml`) into `COURSIER_CACHE`, reuses cached entries on a subsequent install, and runs `init`, `install`, `ci`, `why`, and `run` with only a JDK installed (no coursier CLI);
   - writes `SHA256SUMS`, attests every asset, and attaches the platform tarballs and `SHA256SUMS` to a **draft** release with generated notes.

   The workflow never publishes. If the draft already exists (a rerun), it replaces that draft's assets. After uploading it checks that the draft holds exactly the assets this run built; don't publish a draft whose run failed or is still going. If the release is already published, the run fails, so release a new version instead.

4. **Publish.** Check the draft on GitHub (assets, notes, whether it's a pre-release), then publish it. Download the published archive and `SHA256SUMS`, [verify the download](#verifying-a-download) and run `scpk init`, `scpk run` and `scpk ci` in a fresh directory with a JDK.

## Dry runs

Pull requests that change the release workflow, preparation script or license configuration build and smoke-test Linux x86_64, Linux arm64 and macOS arm64. The Linux jobs run on GitHub-hosted runners. The Mac job uses Blacksmith's 6-vCPU macOS 15 runner.

To verify Intel macOS before tagging, run the workflow manually from the Actions tab on the branch. Manual runs and tag pushes build both Mac targets in one Cargo invocation on the same arm64 runner and package them separately.

Dry runs keep `scpk-dev-<target>.tar.gz` archives as workflow artifacts. Only a pushed tag creates a draft, even if you select a tag for a manual run.

## Between releases

Run `mise run build-local` for a host build with both helpers embedded. It runs the pinned scpk bootstrap, stages the two JARs with stable timestamps for unchanged contents, and sets `SCPK_EMBED_HELPERS_DIR` for `cargo build --profile local --locked`. The `local` profile inherits `release` and speeds up rebuilds by disabling LTO and using 16 codegen units.

The task replaces `$SCPK_LOCAL_PREFIX/bin/scpk` after the new binary passes `--version`. The default prefix is `~/.local/share/scpk/local`. See [local registration](../README.md#try-it-from-a-checkout) for `mise use scpk@local`. The task creates no tags, archives, attestations or GitHub releases.

Local development builds without `SCPK_EMBED_HELPERS_DIR` find `scpk`'s helper JARs in the checkout's `worker/target/embed-helpers` output.

## Verifying a download

```bash
sha256sum -c SHA256SUMS --ignore-missing      # macOS without coreutils: shasum -a 256 -c SHA256SUMS --ignore-missing
gh attestation verify scpk-v0.0.2-x86_64-unknown-linux-musl.tar.gz --repo crateandjar/scpk --source-ref refs/tags/v0.0.2
```

The macOS binaries aren't signed or notarized. macOS quarantines a file downloaded through a browser, so remove the quarantine attribute (`xattr -d com.apple.quarantine scpk`) or download with `curl`.

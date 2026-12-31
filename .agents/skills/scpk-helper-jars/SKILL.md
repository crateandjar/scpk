---
name: scpk-helper-jars
description: >-
  Use for any change under worker/ including build.sh, bootstrap/, module and workspace
  manifests, scpk-lock.yaml and deps/helpers.lock.json. Also use for changes to
  scripts/prepare-release.sh, .github/workflows/release.yml, crates/scpk-jvm/build.rs, or helper code
  (crates/scpk-jvm/src/helpers.rs). Covers embedded helper JARs and the release flow.
---

# Embedded Helper JARs

`scpk`'s own 2 helper JARs (`scpk-compile-worker.jar`, `scpk-test-runner.jar`) are built by `worker/build.sh` using the pinned scpk release and embedded into release binaries at build time (`SCPK_EMBED_HELPERS_DIR`). At runtime, release binaries materialize them atomically into `<cache>/scpk/helpers/<sha256>.jar` (zero network).

## Updating third-party helper dependencies
After changing `worker/deps/*.txt`, run `MISE_PROMPT=0 mise exec -- cargo run -p scpk --example lock_helpers` from the repository root. Review and commit the regenerated `worker/deps/helpers.lock.json` with the root lists. The executable embeds these classpaths and checksums. See [the worker guide](../../../worker/README.md#updating-the-helper-runtime).

## Building Helper JARs After `worker/` Changes
- `mise run worker` packages both helpers with the frozen build lock and stages them in `worker/target/embed-helpers/`. Run `mise run worker-test` for the JVM unit tests.
- Keep module dependencies and `worker/deps/*.txt` aligned. Update the build lock with `mise exec -- worker/bootstrap/scpk install`. The integration suite checks the runtime classpaths against the embedded lock.
- After `mise run build-local`, run `mise exec -- worker/bootstrap/verify "${SCPK_LOCAL_PREFIX:-$HOME/.local/share/scpk/local}/bin/scpk"` to check a clean rebuild.

## Release Flow (`internal-docs/releasing.md`)
- Run `scripts/prepare-release.sh X.Y.Z` on a clean checkout of `main`, commit on a branch, open a PR, and merge once CI is green.
- Never push a `v*` tag or publish a GitHub release without the user's explicit **yes**.
- Steps running on GitHub runners inherit `CI=true`, which makes installs frozen; use `CI=false scpk install` when a workflow step must generate a lockfile.

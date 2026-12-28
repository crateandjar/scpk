#!/usr/bin/env bash
# Build the release binary for this host and update the prefix linked as scpk@local.
set -euo pipefail
cd "$(dirname "$0")/.."

(cd worker && sbt --server -batch embedHelpers)

# embedHelpers recreates its output. Keep unchanged inputs stable so Cargo
# doesn't relink the release binary on every invocation.
export SCPK_EMBED_HELPERS_DIR="$PWD/worker/target/local-helpers"
mkdir -p "$SCPK_EMBED_HELPERS_DIR"
for jar in scpk-compile-worker.jar scpk-test-runner.jar; do
  src="worker/target/embed-helpers/$jar"
  dst="$SCPK_EMBED_HELPERS_DIR/$jar"
  if ! cmp -s "$src" "$dst"; then
    cp "$src" "$dst"
  fi
done

host=$(rustc --print host-tuple)
target_dir=${CARGO_TARGET_DIR:-target}
cargo build --release --locked -p scpk --target "$host" --target-dir "$target_dir"

# Stage on the same filesystem. A failed build or copy leaves the previous
# install usable, and the installed binary outlives this checkout.
bin="${SCPK_LOCAL_PREFIX:-$HOME/.local/share/scpk/local}/bin"
mkdir -p "$bin"
stage=$(mktemp "$bin/.scpk.XXXXXXXX")
trap 'rm -f "$stage"' EXIT
cp "$target_dir/$host/release/scpk" "$stage"
chmod 755 "$stage"
"$stage" --version
mv -f "$stage" "$bin/scpk"
echo "Installed $bin/scpk"

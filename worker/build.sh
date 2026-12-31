#!/usr/bin/env bash
# Stage plain JARs for Cargo and local checkout discovery. Keep unchanged
# files stable so an incremental build doesn't force Cargo to relink.
set -euo pipefail
cd "$(dirname "$0")"
out=target/embed-helpers
mkdir -p "$out"
# Invalidate checkout discovery until both JARs have staged successfully.
rm -f "$out/.worker-tree-sha" "$out/version.txt"
version=$(sed -n 's/^    version: //p' scpk-workspace.yaml)
[[ -n "$version" ]] || { echo "Missing helper version" >&2; exit 1; }
bootstrap/scpk package --frozen
stage=$(mktemp -d target/.helpers.XXXXXXXX)
trap 'rm -rf "$stage"' EXIT
cp ".scpk/out/scpk-compile-worker@jvm-3/package/scpk-compile-worker_3-$version.jar" "$stage/scpk-compile-worker.jar"
cp ".scpk/out/scpk-test-runner@jvm/package/scpk-test-runner-$version.jar" "$stage/scpk-test-runner.jar"
printf '%s\n' "$version" > "$stage/version.txt"
for file in scpk-compile-worker.jar scpk-test-runner.jar; do
  if ! cmp -s "$stage/$file" "$out/$file"; then
    mv -f "$stage/$file" "$out/$file"
  fi
done
mv "$stage/version.txt" "$out/version.txt"

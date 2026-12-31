#!/usr/bin/env bash
# Ensures worker/target/embed-helpers has valid helper JARs (compile-worker, test-runner),
# reusing dereferenced artifacts from the shared dev-helpers cache or a matching sibling git
# worktree when worker/ is clean, and falling back to the pinned scpk release.
#
# Usage:
#   scripts/ensure-helpers.sh [--rebuild] [--print-env]
set -euo pipefail

rebuild=0
print_env=0
for arg in "$@"; do
  case "$arg" in
    --rebuild) rebuild=1 ;;
    --print-env) print_env=1 ;;
    -h|--help)
      cat >&2 <<'EOF'
Usage: scripts/ensure-helpers.sh [--rebuild] [--print-env]

  --rebuild    Ignore cached/sibling helper JARs and rebuild with the pinned scpk release.
  --print-env  Print shell exports for SCPK_WORKER_JAR and SCPK_TEST_RUNNER_JAR
               to stdout (for eval).
EOF
      exit 0
      ;;
    *)
      echo "ensure-helpers: unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

script_dir=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$script_dir/.." && pwd)
jvm_dir="$root/worker/target/embed-helpers"
version=$(sed -n 's/^    version: //p' "$root/worker/scpk-workspace.yaml")

if [[ "$(uname -s)" == "Darwin" ]]; then
  default_cache="${HOME}/Library/Caches/scpk/dev-helpers"
else
  default_cache="${XDG_CACHE_HOME:-${HOME}/.cache}/scpk/dev-helpers"
fi
cache_base="${SCPK_DEV_HELPERS_CACHE:-$default_cache}"

shell_quote() {
  local escaped
  escaped=$(printf '%s' "$1" | sed "s/'/'\\\\''/g")
  printf "'%s'" "$escaped"
}

valid_helpers_dir() {
  local dir=$1
  [[ -s "$dir/scpk-compile-worker.jar" && -s "$dir/scpk-test-runner.jar" &&
     -n "$version" && -f "$dir/version.txt" && "$(<"$dir/version.txt")" == "$version" ]]
}

emit_env() {
  local dir=$1
  printf 'export SCPK_WORKER_JAR=%s\n' "$(shell_quote "$dir/scpk-compile-worker.jar")"
  printf 'export SCPK_TEST_RUNNER_JAR=%s\n' "$(shell_quote "$dir/scpk-test-runner.jar")"
}

worker_is_clean() {
  local repo=$1 status
  status=$(git -C "$repo" status --porcelain -- worker/ 2>/dev/null) || return 1
  [[ -z "$status" ]]
}

copy_dir_deref() {
  local src=$1 dst=$2
  if [[ "$(uname -s)" == "Darwin" ]]; then
    if cp -cRL "$src/." "$dst/" 2>/dev/null; then
      return 0
    fi
    find "$dst" -mindepth 1 -maxdepth 1 -exec rm -rf {} +
  fi
  cp -RL "$src/." "$dst/"
}

install_helpers_dir() {
  local src=$1 dst=$2 sha=$3
  local parent staging backup
  parent=$(dirname "$dst")
  mkdir -p "$parent"
  staging=$(mktemp -d "$parent/.jvm-staging.XXXXXX")
  if ! copy_dir_deref "$src" "$staging"; then
    rm -rf "$staging"
    return 1
  fi
  rm -f "$staging/.worker-tree-sha"
  printf '%s\n' "$sha" > "$staging/.worker-tree-sha"
  if [[ -e "$dst" ]]; then
    backup="$parent/.jvm-old.$$"
    rm -rf "$backup"
    mv "$dst" "$backup"
    if mv "$staging" "$dst"; then
      rm -rf "$backup"
    else
      mv "$backup" "$dst" || true
      rm -rf "$staging"
      return 1
    fi
  else
    mv "$staging" "$dst"
  fi
}

populate_cache() {
  local src=$1 sha=$2
  local cache_entry="$cache_base/$sha"
  if [[ -d "$cache_entry" ]] && valid_helpers_dir "$cache_entry"; then
    return 0
  fi
  mkdir -p "$cache_base" 2>/dev/null || return 0
  local staging
  staging=$(mktemp -d "$cache_base/.staging.XXXXXX" 2>/dev/null) || return 0
  if copy_dir_deref "$src" "$staging" 2>/dev/null; then
    rm -f "$staging/.worker-tree-sha"
    if [[ ! -e "$cache_entry" ]]; then
      mv "$staging" "$cache_entry" 2>/dev/null || rm -rf "$staging"
    else
      rm -rf "$staging"
    fi
  else
    rm -rf "$staging"
  fi
}

clean_worker=0
tree_sha=""
if (( rebuild == 0 )) && worker_is_clean "$root"; then
  if tree_sha=$(git -C "$root" rev-parse HEAD:worker 2>/dev/null); then
    clean_worker=1
  fi
fi

if (( clean_worker == 1 )); then
  # 1. Local checkout already matches HEAD:worker.
  if [[ -f "$jvm_dir/.worker-tree-sha" ]] && [[ "$(<"$jvm_dir/.worker-tree-sha")" == "$tree_sha" ]] && valid_helpers_dir "$jvm_dir"; then
    echo "ensure-helpers: up to date ($tree_sha)" >&2
    populate_cache "$jvm_dir" "$tree_sha"
    if (( print_env == 1 )); then
      emit_env "$jvm_dir"
    fi
    exit 0
  fi

  # 2. Shared dev-helpers cache hit.
  cache_entry="$cache_base/$tree_sha"
  if [[ -d "$cache_entry" ]] && valid_helpers_dir "$cache_entry"; then
    if (( print_env == 1 )); then
      echo "ensure-helpers: using cached helpers ($cache_entry)" >&2
      emit_env "$cache_entry"
      exit 0
    fi
    echo "ensure-helpers: copying cached helpers ($tree_sha) into worker/target/embed-helpers" >&2
    install_helpers_dir "$cache_entry" "$jvm_dir" "$tree_sha"
    exit 0
  fi

  # 3. Matching clean sibling git worktree.
  while IFS= read -r line; do
    case "$line" in
      "worktree "*)
        wt=${line#"worktree "}
        [[ "$wt" == "$root" ]] && continue
        [[ -d "$wt" ]] || continue
        wt_jvm="$wt/worker/target/embed-helpers"
        [[ -d "$wt_jvm" ]] || continue
        worker_is_clean "$wt" || continue
        wt_sha=$(git -C "$wt" rev-parse HEAD:worker 2>/dev/null || true)
        [[ "$wt_sha" == "$tree_sha" ]] || continue
        [[ -f "$wt_jvm/.worker-tree-sha" ]] && [[ "$(<"$wt_jvm/.worker-tree-sha")" == "$tree_sha" ]] || continue
        valid_helpers_dir "$wt_jvm" || continue

        if (( print_env == 1 )); then
          echo "ensure-helpers: using helpers from sibling worktree ($wt)" >&2
          populate_cache "$wt_jvm" "$tree_sha"
          emit_env "$wt_jvm"
          exit 0
        fi
        echo "ensure-helpers: reusing helpers from sibling worktree ($wt)" >&2
        install_helpers_dir "$wt_jvm" "$jvm_dir" "$tree_sha"
        populate_cache "$jvm_dir" "$tree_sha"
        exit 0
        ;;
    esac
  done < <(git -C "$root" worktree list --porcelain 2>/dev/null || true)
fi

# 4. Build with the pinned release. Keep stdout clean for --print-env.
# Use the repository JDK even when called directly with a different JAVA_HOME.
(cd "$root" && MISE_TRUSTED_CONFIG_PATHS="$root/mise.toml" mise exec -- worker/build.sh) >&2
valid_helpers_dir "$jvm_dir" || {
  echo "ensure-helpers: scpk build completed, but expected helper JARs are missing under $jvm_dir" >&2
  exit 1
}

if worker_is_clean "$root" && tree_sha=$(git -C "$root" rev-parse HEAD:worker 2>/dev/null); then
  printf '%s\n' "$tree_sha" > "$jvm_dir/.worker-tree-sha"
  populate_cache "$jvm_dir" "$tree_sha"
else
  rm -f "$jvm_dir/.worker-tree-sha"
fi

if (( print_env == 1 )); then
  emit_env "$jvm_dir"
fi

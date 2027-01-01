# `scpk cache`

Use `plan`, `restore` and `export` to transfer locked dependencies between builds. Use `dir`, `info`, `prune` and `clean` to manage machine-wide caches, even outside a workspace. These commands leave workspace build outputs alone.

```bash
scpk cache dir
scpk cache info --json
scpk cache prune --dry-run
scpk cache prune --aot --max-size 128m
scpk cache prune --helpers --daemons --older-than 14d
scpk cache clean --aot --dry-run
scpk cache clean --aot
```

## Transfer locked dependencies

Run these commands in a workspace with an up-to-date [lockfile](/guide/lockfile). They select the entire workspace using the same system projection as a frozen install. Module filters (`-F`) are unsupported. By default they select the host system. Pass `--system linux-x86_64`, for example, to select another target on all three commands.

```sh
set -e
scpk cache plan --json
scpk cache restore --from ./dependency-cache
scpk ci
scpk cache export --to ./dependency-cache
```

- **Plan** works before any downloads. Its `fingerprint` hashes the format version, target system and sorted artifact identities (coordinates, SHA-256 and size). Moving the workspace or changing the local cache path leaves it unchanged. You can also use a [CI-managed key](/guide/ci#transfer-only-locked-dependencies).
- **Restore** looks for matching files and checks their size and SHA-256 before writing them to the configured Coursier cache. A missing directory is a cold start. A fallback export can supply just the dependencies the two builds share. Missing or invalid files are skipped. The ordinary install during `scpk ci` fetches missing dependencies.
- **Export** requires verified copies of the selected files. Use `scpk install --frozen --verify` to repair the host cache. For another target, pass the same `--system` as the export, for example `scpk install --frozen --verify --system linux-x86_64`.

Use an empty directory or a previous export of the same format, separate from the Coursier cache. Export checks each existing payload against the current lock by size and SHA-256 and reuses matches even if Coursier is empty. After a successful export, obsolete files are gone from that directory and remain in Coursier. Give concurrent jobs separate export directories. A second export to a busy directory fails. Relative transfer paths honor `-C`.

The selection covers workspace classpaths and compiler boot dependencies in `scpk-lock.yaml`. It excludes the executable's separate helper lock, embedded helper JARs, AOT archives and compilation outputs. The transfer commands never download files or rewrite the lockfile. Keep exports containing private dependencies in storage with appropriate access controls.

With `--json`, all three commands report `formatVersion`, `system`, `fingerprint`, `files` and `bytes`. The totals count selected files for a plan, verified files in the finished export (including reused files) and newly restored files for a restore. Restore counts absent entries as `missing` and non-files or wrong sizes as `invalid` before checking the local cache. A verified local hit then counts as `present`. Otherwise, a failed digest check on the incoming file counts as `invalid`.

## Inspect usage

`dir` prints absolute paths without scanning the caches. `info` counts regular files and sums their lengths in bytes, including sidecars. The totals can differ from physical disk usage on compressed or copy-on-write filesystems. Missing directories count as empty. Neither command creates directories or starts a daemon.

| Category | Location and scope |
|---|---|
| `aot` | `SCPK_AOT_DIR` or `<scpk-cache>/aot`. Includes compiler, generator tool and old resolver archives. |
| `helpers` | `<scpk-cache>/helpers`. JARs materialized from release binaries. |
| `daemons` | `SCPK_DAEMON_DIR` or `<scpk-cache>/daemons`. Shows the actual fallback (normally `/tmp/scpk-<uid>` on Unix) when a socket path would be too long. |
| `artifacts` | Excluded from cleanup. Scans the shared Coursier v1 tree, including JARs, POMs, sources and verdicts. Honors `COURSIER_CACHE`, then an existing `~/.coursier/cache/v1`, then the platform default. |
| `legacyResolver` | Read-only. The retired JVM resolver kept a private home under `<cache>/scpm/resolver`. With `SCPK_CACHE_DIR` set, inspection stays under that root and checks its `resolver` directory. |

`<scpk-cache>` defaults to `<cache>/scpk`. The platform cache is normally `~/Library/Caches` on macOS, `$XDG_CACHE_HOME` or `~/.cache` on Linux, and `%LOCALAPPDATA%` on Windows. Set `SCPK_CACHE_DIR` to replace the scpk root. Relative overrides resolve from the process working directory.

## Reclaim space

`prune` covers all three managed categories by default. Pass one or more of `--aot`, `--helpers` and `--daemons` to narrow the selection. `clean` requires an explicit selection and removes eligible files regardless of age or size. The next build can recreate its helpers and retrain archives.

- **AOT** — Pruning evicts least recently used archives above eight per helper or 256 MiB in total. A cache hit updates the paired lock's timestamp. The same limits apply after training a compiler or generator archive, with the new archive retained even if it exceeds the budget. Automatic eviction also runs in a symlinked or project-local AOT directory you configured for training. Both commands allow a minute for abandoned training files and orphan locks.
- **Helpers** — Pruning removes SHA-256-named JARs and their sidecars when the whole group is older than 30 days. Using an embedded JAR refreshes its verification sidecar timestamp. Pruning keeps the versions embedded in the current binary, but still removes stale partial files and orphaned verification sidecars. Cleaning can remove those versions too.
- **Daemons** — Pruning removes logs, rotated logs, metadata and failure markers older than seven days for inactive daemon keys. Both commands leave sockets and lifetime lock files alone.

`--older-than` replaces the age threshold for each selected category. AOT size and count limits still apply. Use a whole number followed by `d`, `h`, `m` or `s`. `--max-size` overrides the AOT byte limit for one prune. Sizes are bytes or binary multiples with `k`, `m`, `g` or `t` suffixes.

Set [environment variables](/configuration/environment-variables) to change the AOT defaults across commands. `SCPK_AOT_MAX_SIZE` sets the byte limit, `SCPK_AOT_MAX_PER_HELPER` sets the count and `SCPK_AOT_MAX_AGE` enables age-based eviction (off by default). `cache info` and [`config explain`](/cli/config) show the effective values. Invalid settings disable automatic eviction. Inspection reports a warning, and pruning with AOT selected returns a configuration error unless you override the invalid settings on the command line. Cleaning and pruning other categories still work.

Use `--dry-run` to see what would be removed. Cleanup checks locks and skips busy files, so it can leave a cache above its limit. It only removes recognized regular files directly in a managed directory and refuses symlink roots. Manual cleanup also refuses roots inside a workspace `.scpk/` directory, the shared Coursier cache or the legacy resolver cache, even when set through an environment override. On filesystems without advisory reader locks, scpk can reuse archives and JARs and skips their eviction. Older scpk binaries may lack reader locks. Finish builds with those versions before cleaning.

With `--json`, `dir` maps category names to paths. `info` reports `caches` with `path`, `files`, `bytes` and `readOnly` per category, plus `aotLimits`. Maintenance reports `dryRun` and per-category `files`, `bytes` and `skipped` counts. File and byte counts refer to proposed removals in previews and actual removals otherwise.

## Reference

<!-- BEGIN:CLI:cache -->
### `scpk cache --help`

```text
Inspect and prune machine caches or transfer locked workspace dependencies

Usage: scpk cache [OPTIONS] <COMMAND>

Commands:
  dir      Print effective cache paths without scanning or creating directories
  info     Show file counts, byte totals and AOT retention limits
  plan     Show the fingerprint and totals for locked dependencies without fetching files
  export   Export verified workspace dependencies to a dedicated directory
  restore  Seed the Coursier cache from an export, verifying each file against the lock
  prune    Enforce AOT limits and remove stale files (all managed categories by default)
  clean    Remove unused files in explicitly selected categories, regardless of age
  help     Print this message or the help of the given subcommand(s)

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache dir --help`

```text
Print effective cache paths without scanning or creating directories

Usage: scpk cache dir [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache info --help`

```text
Show file counts, byte totals and AOT retention limits

Usage: scpk cache info [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache plan --help`

```text
Show the fingerprint and totals for locked dependencies without fetching files

Usage: scpk cache plan [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --system <SYSTEM>    Select one target system (default: host)
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache export --help`

```text
Export verified workspace dependencies to a dedicated directory

Usage: scpk cache export [OPTIONS] --to <DIR>

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --system <SYSTEM>    Select one target system (default: host)
      --json               Machine-readable JSON output (including errors)
      --to <DIR>           Empty directory or a previous scpk export
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache restore --help`

```text
Seed the Coursier cache from an export, verifying each file against the lock

Usage: scpk cache restore [OPTIONS] --from <DIR>

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --system <SYSTEM>    Select one target system (default: host)
      --from <DIR>         Export directory. A missing directory counts as a cold start
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk cache prune --help`

```text
Enforce AOT limits and remove stale files (all managed categories by default)

Usage: scpk cache prune [OPTIONS]

Options:
      --aot                Include Leyden archives and abandoned training files
  -C, --dir <DIR>          Run as if started in this directory
      --helpers            Include materialized helper JARs and sidecars
      --json               Machine-readable JSON output (including errors)
      --daemons            Include inactive daemon logs, metadata and failure markers
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
      --dry-run            Preview removal without changing any files
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --older-than <AGE>   Expire entries older than this age (e.g. 30d, 12h, 10m, 60s)
      --max-size <SIZE>    Override the AOT byte budget (bytes or k/m/g/t, e.g. 256m)
  -h, --help               Print help
```

### `scpk cache clean --help`

```text
Remove unused files in explicitly selected categories, regardless of age

Usage: scpk cache clean [OPTIONS]

Options:
      --aot                Include Leyden archives and abandoned training files
  -C, --dir <DIR>          Run as if started in this directory
      --helpers            Include materialized helper JARs and sidecars
      --json               Machine-readable JSON output (including errors)
      --daemons            Include inactive daemon logs, metadata and failure markers
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
      --dry-run            Preview removal without changing any files
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```
<!-- END:CLI:cache -->

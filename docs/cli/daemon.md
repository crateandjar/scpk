# `scpk daemon`

Inspect, tail logs from, or stop shared Unix compile daemons.

## Examples

```bash
scpk daemon ls
scpk daemon top
scpk daemon logs --tail 50
scpk daemon stop
scpk daemon stop --force
```

## Notes

- Shared compile daemons are Unix-only today (Windows runs foreground workers).
- `scpk daemon top` polls running daemons (use `--once` or `--json` for non-interactive snapshots).

## Read-only snapshot

Run `scpk daemon top --once --json` for one [v1 snapshot](https://github.com/crateandjar/scpk/blob/main/schema/api/daemon-top/v1.json). Sampling never starts or stops a daemon, cleans up stale files or resets the idle timer. `timestampEpochSecs` is the Unix time in seconds at the start of the sample. On Windows and other foreground-only platforms `sharedSupported` is false. On a supported host, an empty `daemons` array means no shared daemon was observed.

Each entry describes one shared worker. Treat missing or null measurements as unknown. Use the tuple `key`, `pid` (daemon) and `workerPid` (JVM) for history. Reset when any identifier changes, a process ID is unavailable, the entry disappears or `uptimeSeconds` decreases. The configuration key can survive a restart.

| Fields | Meaning |
| --- | --- |
| `state` | Running, starting, stopping or unresponsive |
| `cpuPercent` | Text from the system process monitor for the worker, falling back to the daemon when the worker PID is unavailable. Can exceed 100 on multiple cores. |
| `workerRssKb` | Worker resident memory in KiB |
| `heapUsedBytes`, `heapCommittedBytes`, `heapMaxBytes` | JVM heap measurements in bytes. Zero or the maximum signed 64-bit value indicates no usable maximum. |
| `activeRequests`, `requests` | In-flight and cumulative build requests |
| `clients`, `clientsTotal` | Connected clients excluding the observer, and lifetime connections including observers |
| `uptimeSeconds`, `idleSeconds` | Seconds since startup and seconds idle, with zero idle during work |
| `workspaces` | Recent workspace paths. A single worker can serve several worktrees and repositories. |

Examples cover [two workspaces](https://github.com/crateandjar/scpk/blob/main/schema/examples/daemon-shared.json), [missing measurements](https://github.com/crateandjar/scpk/blob/main/schema/examples/daemon-unknown.json) and [no daemons](https://github.com/crateandjar/scpk/blob/main/schema/examples/daemon-empty.json).

## Reference

<!-- BEGIN:CLI:daemon -->
### `scpk daemon --help`

```text
Manage the shared compile daemon

Usage: scpk daemon [OPTIONS] <COMMAND>

Commands:
  ls    List running daemons
  stop  Stop every running daemon (waiting up to 30 s for active compiles)
  logs  Print the log of the most recently active daemon
  top   Monitor running daemons (snapshot when piped or `--once`)
  help  Print this message or the help of the given subcommand(s)

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk daemon ls --help`

```text
List running daemons

Usage: scpk daemon ls [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk daemon top --help`

```text
Monitor running daemons (snapshot when piped or `--once`)

Usage: scpk daemon top [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --interval <SECS>    Refresh interval in seconds for the interactive view [default: 1]
      --json               Machine-readable JSON output (including errors)
      --once               Print one snapshot and exit
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk daemon stop --help`

```text
Stop every running daemon (waiting up to 30 s for active compiles)

Usage: scpk daemon stop [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --force              Cancel active compiles instead of waiting for them
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk daemon logs --help`

```text
Print the log of the most recently active daemon

Usage: scpk daemon logs [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --tail <N>           Only the last N lines
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```
<!-- END:CLI:daemon -->

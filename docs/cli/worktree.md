# `scpk worktree`

Manage git worktrees with copy-on-write seeding of `.scpk/out/` build outputs and portable Zinc analysis so the first compile in a new worktree can run incrementally when a sibling worktree has reusable outputs.

For `worktree add` with [application packages](/cli/package#runnable-applications), seeding copies the distribution and its `.scpk-app.json` inventory from the default `.scpk/out/<variant>/package/app/` directory. It skips the destination lock and temporary directories containing staged files or backups. Custom `--output-dir` destinations are outside the seeded tree.

## Existing checkouts

Both `ls` and `seed` operate on checkouts and reject module filters (`-F`).

Use `scpk worktree ls --json` to [list checkouts](https://github.com/crateandjar/scpk/blob/main/schema/api/worktree-ls/v1.json) including branches, detached commits, missing entries and available seed records. Seed metadata records the last known source for a path. It can be absent for worktrees created by Git or IDEA.

From a checkout created by Git or IDEA, run `scpk worktree seed` to reuse outputs from the closest built sibling by Git commit distance. Use `--from` with the root of another registered worktree of the same repository to choose a source. Both worktrees must contain the workspace at the same relative path. Only reuse builds from sources you trust. Clients can pass `--require-root` to refuse any enclosing workspace if the destination manifest disappears.

The command takes both workspace locks without waiting. The destination `.scpk/out` must be empty apart from its lock. The command stages compiler products, resources, fingerprints, cached compiler diagnostics and Zinc analysis, using copy-on-write when possible. It leaves packages, IDE markers, Git branches and other checkout state alone. It never creates or removes a worktree.

The [JSON result](https://github.com/crateandjar/scpk/blob/main/schema/api/worktree-seed/v1.json) includes the workspace, worktree and `seed` details. Check `outcome` before assuming files were reused. Only `seeded` transferred files and reports a `seed.source`. `alreadyBuilt` and `noOutputs` need no action. Retry `sourceBusy` or `destinationBusy` after the build finishes. You can always compile normally.

## Examples

```bash
scpk worktree add ../feat-branch -b feat
scpk worktree ls --json
scpk -C ../existing-checkout worktree seed --from "$PWD" --json
scpk worktree prune --dry-run
scpk worktree prune
```

## Reference

<!-- BEGIN:CLI:worktree -->
### `scpk worktree --help`

```text
Manage git worktrees with copy-on-write seeding of `.scpk/out/` build outputs

Usage: scpk worktree [OPTIONS] <COMMAND>

Commands:
  ls     List Git checkouts, including missing worktrees and recorded seed sources
  seed   Reuse portable compiler outputs in the current empty checkout
  add    Create a git worktree and copy-on-write seed `.scpk/out/` from the nearest sibling worktree
  prune  Prune stale git worktrees, scpk worktree metadata, and stale daemon workspace entries
  help   Print this message or the help of the given subcommand(s)

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk worktree add --help`

```text
Create a git worktree and copy-on-write seed `.scpk/out/` from the nearest sibling worktree

Usage: scpk worktree add [OPTIONS] <PATH> [BRANCH]

Arguments:
  <PATH>    Path where the new worktree will be created
  [BRANCH]  Existing branch or commit to check out

Options:
  -b <NEW_BRANCH>          Create a new branch at the starting point
  -C, --dir <DIR>          Run as if started in this directory
  -B <BRANCH>              Create or reset a branch at the starting point
      --json               Machine-readable JSON output (including errors)
      --detach             Detach HEAD in the new worktree
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --no-seed            Do not seed `.scpk/out/` from an existing worktree
      --from <WORKTREE>    Seed `.scpk/out/` from this worktree instead of auto-selecting the nearest one
  -h, --help               Print help
```

### `scpk worktree ls --help`

```text
List Git checkouts, including missing worktrees and recorded seed sources

Usage: scpk worktree ls [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk worktree seed --help`

```text
Reuse portable compiler outputs in the current empty checkout

Usage: scpk worktree seed [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --require-root       Refuse to walk up to an enclosing workspace when a client specifies the exact destination
      --from <WORKTREE>    Choose a sibling Git worktree root instead of the nearest build
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk worktree prune --help`

```text
Prune stale git worktrees, scpk worktree metadata, and stale daemon workspace entries

Usage: scpk worktree prune [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
  -n, --dry-run            Report what would be pruned without removing anything
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```
<!-- END:CLI:worktree -->

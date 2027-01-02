# `scpk repair`

Simulate changing one or more exact pins across the workspace. Start with the parent on the losing path in [`scpk conflicts`](/cli/conflicts), a direct test dependency or a managing BOM. Get its ID and current version from [`scpk deps --json`](/cli/deps).

```bash
scpk repair --id "$owner" --from 1.0.0 --to 2.0.0 --json
scpk repair --batch pins.json --json
```

The batch uses the [targeted update format](/cli/update#targeted-updates). Every entry must match the current version. Filters are unsupported because a shared pin can affect other consumers.

The preview resolves both current and proposed application classpaths and compiler plugins using the workspace repositories, systems and release-age rules. It can contact repositories and populate the artifact cache. It leaves manifests, locks, generated files and IDE metadata alone. The two resolutions share a two-minute budget. A timeout or unavailable resolution returns an error, so there is no confirmation to apply.

See the [test-only parent upgrade example](https://github.com/crateandjar/scpk/blob/main/schema/examples/repair.json) for one resolution context. Compare `removed`, `persistent` and `introduced` findings, ordered classpath differences, affected variants and pin consumers. The baseline can fail conflict policy. A successful simulation can still have `policyPassed: false`. A confirmation requires complete paths, a removed eviction, a passing proposed policy and no new incompatible or unknown evictions. Review all remaining risks and run affected tests.

After reviewing the result, repeat the same request with the returned confirmation.

```bash
scpk repair --id "$owner" --from 1.0.0 --to 2.0.0 --apply "$confirmation" --json
```

scpk recomputes both resolutions and rejects a changed preview. It uses the same guarded edit, install and rollback as [`update`](/cli/update). If rollback reports concurrent edits, inspect those files before retrying.

## Command reference

<!-- BEGIN:CLI:repair -->
```text
Simulate guarded dependency pins or apply a revalidated repair

Usage: scpk repair [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --id <ID>            Target one version owner from `scpk deps --json` (requires --from and --to)
      --from <FROM>        Expected current version of the targeted declaration
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
      --to <TO>            New exact version of the targeted declaration
      --batch <FILE>       Read a JSON array of {id, from, to} pins from a file relative to -C
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --apply <TOKEN>      Apply only if a fresh simulation matches this preview token
  -h, --help               Print help
```
<!-- END:CLI:repair -->

# `scpk conflicts`

Inspect evictions from a current v2 lock. This command is always offline. It never installs dependencies, starts Java, runs generators or writes workspace files. Use [`scpk install --lock-graphs`](/cli/install) to record graphs explicitly.

```bash
scpk conflicts --offline --json
scpk conflicts -F app@jvm-3
```

Check `status` before interpreting an empty `findings` array. Only `current` confirms evidence. A `missing` or `stale` lock or `unavailable` graph (v1) cannot answer the question. Invalid graph records fail validation. scpk never substitutes a graph from another system or fetches live data here.

## Reading a finding

For each variant, classpath (including `plugins`) and system, compare `request.requested` with `request.selected`. For instance, a test dependency may request version 1 while a direct dependency selects version 2. Separate compile and test selections alone are fine. An eviction occurs when a request within one resolution is unsatisfied.

- `request.declared` preserves the original version constraint. Management can supply a different effective version. Inspect `management` and `managedVersion` for a BOM or inherited override.
- `request` always identifies the losing edge. Match its `request.parent` and `request.index` to the last step of a route in `paths`. A null parent identifies a root. Node numbers are local to this graph. Repeated occurrences can select the same module. When `truncated` is true, a cycle or the path budget (32 paths, 4096 steps) made the routes incomplete. The losing edge may appear only in `request`.
- `owner` gives an editable declaration when known, including its consuming variant and scope. Use its opaque ID and current pin for a [repair preview](/cli/repair).
- The selected version’s nonempty scheme takes precedence over metadata for the requested version. Missing and unrecognized schemes give `unknown`. A verdict of `incompatible` indicates binary compatibility risk. It does not prove a linkage failure.
- `policy`, `severity` and `force` explain enforcement separately. Configured forces bypass enforcement. Relaxing policy or forcing a version cannot establish compatibility.

When installation or IntelliJ import resolves variants, successful JSON results can include `findings` for those variants. On a policy failure, read `error.findings` from the same failed attempt, including the first sync before a lock exists. These commands keep their usual exit codes. See the [versioned schemas](/cli/#versioned-json-contracts).

## Command reference

<!-- BEGIN:CLI:conflicts -->
```text
Explain dependency evictions from the current v2 lock without resolving

Usage: scpk conflicts [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --offline            Only read local evidence (the default and only mode)
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```
<!-- END:CLI:conflicts -->

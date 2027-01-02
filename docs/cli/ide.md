# `scpk ide`

Generate IDE project files and connection configurations (`.metals/mbt.json` for Metals v2, `.bsp/scpk.json` for BSP clients, or native `.idea/` files for IntelliJ IDEA).

See [Metals](/ide/metals), [Build Server Protocol (BSP)](/ide/bsp), and [IntelliJ IDEA](/ide/intellij) for ownership rules and details.

## IntelliJ plugin import

`scpk ide model --json` resolves the workspace and returns a versioned [import snapshot](/cli/#versioned-json-contracts) with all variants and the primary IDE classpaths. Each variant’s `hasBoms` flag reflects its effective BOM imports, including those inherited from presets. A workspace edge can include a `declaration` with the effective manifest `file` and ordered YAML `keys`, including any preset or variant selector. The import uses cached sources and skips generators and IDE file writers. Normal resolution can update the lock. Use `--frozen` to require a current lock.

After IDEA imports the model, the plugin runs `scpk ide link --json` from the workspace root. It returns `{"linked":true}` and records ownership in `.scpk/intellij-linked` without another install. This suspends generated IDEA XML only in this checkout. Scripts can run `scpk ide model --link --json` from the workspace root to combine resolution and marker creation. Both link commands reject nested directories before resolution. Plain `scpk ide model --json` also works from a member directory.

Use the plugin's **Unlink** action to resume XML generation. If the plugin is unavailable, run `scpk ide unlink --json` in the affected checkout. It removes only scpk's own marker and returns `{"linked":false}`, even if a branch switch removed the manifests while the marker was present.

## Read one target offline

From a workspace root, run `scpk ide snapshot app@jvm-3 --json` with an exact variant ID. Use `-C` to read another checkout. A global `-F` filter must include the requested variant. This command reads the saved manifests and lock without resolving dependencies, downloading artifacts, running generators, building or refreshing IDE files.

The response identifies the workspace root and variant. A missing variant returns `target: null`. Otherwise `target` includes effective build settings and their shared origins, workspace overrides and a [dependency inventory](/cli/deps) scoped to this variant. The inventory reports declarations even when the lock is missing or stale. Only a current lock supplies selected versions and ordered classpaths. Settings omit environment values, JVM arguments and generator commands.

## Preview affected tests

`scpk ide affected --changes changes.json --json` reads the saved workspace without installing dependencies, running generators or writing a lock. Use workspace-relative paths. Omit `before` for additions and `after` for deletions. Give both paths for a move.

```json
{
  "schemaVersion": 1,
  "changes": [
    { "before": "core/src/test/scala/Old.scala", "after": "api/src/test/scala/New.scala" },
    { "before": "api/scpk.yaml", "after": "api/scpk.yaml", "previous": "scala: 3.9.0\n" }
  ]
}
```

For an edited manifest, included YAML file or lockfile, supply its full previous text in `previous`. Keep this request private. Source edits need only the paths. scpk expands the old and current definitions, matches both sides of moves against source, resource and generator inputs, and follows reverse dependencies with their test scopes.

The result maps exact test variant IDs to reasons in `targets`. Nonempty `fallback` lists why all current test variants were selected, for example a deleted module, an unknown file or a generator with dynamic inputs. Review the selection before passing the keys to `scpk test`. Stop if the map is empty because bare `scpk test` runs the workspace.

## Examples

```bash
scpk ide metals-v2
scpk ide metals-v2 --no-sources
scpk ide metals-v2 --write-importer
scpk ide bsp
scpk ide bsp --force
scpk ide idea
scpk ide idea --force
```

## Reference

<!-- BEGIN:CLI:ide -->
### `scpk ide --help`

```text
Set up IDE integration (Metals v2, BSP, or native IntelliJ `.idea/` files). A non-frozen `scpk install` keeps generated files up to date

Usage: scpk ide [OPTIONS] <COMMAND>

Commands:
  model      Print the versioned project model for native IntelliJ import as JSON
  snapshot   Read one variant's effective settings, overrides and locked classpaths offline as JSON
  affected   Preview affected test variants from a JSON changelist without installing or building
  link       Suspend IDEA XML generation at the workspace root after a successful plugin import
  unlink     Allow IDEA XML generation again after unlinking the plugin in this checkout
  metals-v2  Write `.metals/mbt.json`, the build description Metals v2 reads
  bsp        Write `.bsp/scpk.json` (pointing at this scpk binary), so Metals v1, IntelliJ BSP, and other BSP clients find `scpk`. A non-frozen `scpk install` keeps it up to date afterwards
  idea       Write native IntelliJ project files in `.idea/`: one module per scpk module (its `ide.primary` variant), libraries, Scala SDKs and the project JDK
  help       Print this message or the help of the given subcommand(s)

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide metals-v2 --help`

```text
Write `.metals/mbt.json`, the build description Metals v2 reads

Usage: scpk ide metals-v2 [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --output <FILE>      Write the file here instead (e.g. `"$MBT_OUTPUT_FILE"` in a Metals `*.mbt.sh` importer script)
      --json               Machine-readable JSON output (including errors)
      --write-importer     Also generate an executable `scpk.mbt.sh` Metals v2 importer script at the workspace root
      --force              With --write-importer: replace an existing `scpk.mbt.sh` that scpk didn't generate
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --no-sources         Don't download missing sources jars; use only those already in the coursier cache
      --refresh-sources    Ask again for sources jars of modules recorded as publishing none
      --frozen             
  -h, --help               Print help
```

### `scpk ide bsp --help`

```text
Write `.bsp/scpk.json` (pointing at this scpk binary), so Metals v1, IntelliJ BSP, and other BSP clients find `scpk`. A non-frozen `scpk install` keeps it up to date afterwards

Usage: scpk ide bsp [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --force              Replace a `.bsp/scpk.json` that scpk didn't write
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide idea --help`

```text
Write native IntelliJ project files in `.idea/`: one module per scpk module (its `ide.primary` variant), libraries, Scala SDKs and the project JDK

Usage: scpk ide idea [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --no-sources         Don't download missing sources jars; use only those already in the coursier cache
      --json               Machine-readable JSON output (including errors)
      --refresh-sources    Ask again for sources jars of modules recorded as publishing none
      --force              Also replace IntelliJ files that scpk didn't generate (by default they are left alone)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --frozen             
  -h, --help               Print help
```

### `scpk ide model --help`

```text
Print the versioned project model for native IntelliJ import as JSON

Usage: scpk ide model [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --frozen             Require a current lock. Missing locked artifacts may still be downloaded
      --json               Machine-readable JSON output (including errors)
      --link               Link this checkout to the plugin after successful model preparation, suppressing IDEA XML generation
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide snapshot --help`

```text
Read one variant's effective settings, overrides and locked classpaths offline as JSON

Usage: scpk ide snapshot [OPTIONS] <VARIANT>

Arguments:
  <VARIANT>  Exact variant ID, e.g. `app@jvm-3`. Run from the workspace root

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide affected --help`

```text
Preview affected test variants from a JSON changelist without installing or building

Usage: scpk ide affected [OPTIONS] --changes <FILE>

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --changes <FILE>     JSON file with workspace-relative paths and previous build definitions
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide link --help`

```text
Suspend IDEA XML generation at the workspace root after a successful plugin import

Usage: scpk ide link [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```

### `scpk ide unlink --help`

```text
Allow IDEA XML generation again after unlinking the plugin in this checkout

Usage: scpk ide unlink [OPTIONS]

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --json               Machine-readable JSON output (including errors)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
  -h, --help               Print help
```
<!-- END:CLI:ide -->

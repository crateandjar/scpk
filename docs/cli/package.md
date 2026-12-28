# `scpk package`

Build a thin JAR for each selected JVM variant. scpk compiles upstream dependencies and runs generators first. Only selected variants produce JARs. With no selectors, scpk packages the whole workspace.

```bash
scpk package
scpk package core app --sources --output-dir dist
scpk package core@jvm-3 -o dist/core.jar
scpk package -F 'app...' --frozen --json
```

## What goes into each JAR

- The binary JAR contains the variant's main classes, TASTy files and main resources, including generated outputs. Tests, SemanticDB metadata and dependency contents stay out.
- `--sources` adds a separate JAR containing the main Scala and Java sources, including generated files. Paths are relative to their source roots. Two different files at the same archive path cause an error.
- scpk writes `META-INF/MANIFEST.MF`. The binary JAR gets a `Main-Class` entry from `mainClass` in `scpk.yaml` or from `--main`, which takes precedence.

A thin JAR needs its dependencies on the runtime classpath, including the Scala library for Scala programs. Use [`scpk run`](/cli/run) to run an application in the workspace. A self-contained Java program with a main class and no external dependencies can run with `java -jar`.

## Output paths

By default, artifacts go to `.scpk/out/<variant>/package/`. For a module named `core` at version `1.2.0`, `scpk package core --sources` can produce these files.

```text
.scpk/out/core@jvm-3/package/core_3-1.2.0.jar
.scpk/out/core@jvm-3/package/core_3-1.2.0-sources.jar
.scpk/out/core@jvm-2.13/package/core_2.13-1.2.0.jar
.scpk/out/core@jvm-2.13/package/core_2.13-1.2.0-sources.jar
```

Java-only modules omit the Scala suffix. Modules without a `version` omit the version suffix. Use `--output-dir` to collect artifacts in one directory or `-o` to name a single binary JAR. Relative paths resolve from `-C` or the current directory. If multiple artifacts would share an output path, scpk fails before compiling.

After writing all requested JARs for a variant, scpk removes obsolete scpk-generated JARs from its default package directory. This includes older versions and source JARs when you omit `--sources`.

For custom destinations, scpk checks for its archive marker before replacing a file and leaves other artifacts in place. Choose a directory outside `.scpk/out/` and the workspace's resource directories so the output cannot become an input on the next build.

## Incremental builds and CI

Packaging follows [compile](/cli/compile) selection and lockfile rules. A stale lock fails under `--frozen` or `CI=true`. scpk writes entries in a stable order with fixed timestamps and replaces each JAR atomically. It checks the contents of the inputs and the existing JAR before skipping a write.

With `--json`, the build summary includes an `artifacts` array. Each record contains `variant`, `kind` (`jar` or `sources`), `path`, `size` in bytes and `sha256`. Check `ok` before using the artifacts.

## Reference

<!-- BEGIN:CLI:package -->
```text
Build a thin JAR for each selected JVM variant, compiling dependencies first

Usage: scpk package [OPTIONS] [TARGETS]...

Arguments:
  [TARGETS]...  Module names or variant ids (shorthand for `-F`). Defaults to all variants

Options:
  -C, --dir <DIR>          Run as if started in this directory
      --sources            Also package main Scala and Java sources, including generated sources
      --json               Machine-readable JSON output (including errors)
      --main <CLASS>       Override the manifest Main-Class (defaults to the module's mainClass)
      --no-daemon          Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -o, --output <FILE>      Write a single JAR to this file (one variant without --sources)
  -F, --filter <SELECTOR>  Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --output-dir <DIR>   Collect all JARs in this directory instead of each variant's package directory
      --frozen             Fail if the lockfile is stale (default when CI=true)
  -h, --help               Print help
```
<!-- END:CLI:package -->

# `scpk package`

Build thin JARs for selected JVM variants. Use [`--app`](#runnable-applications) for a runnable directory, [`--app --archive`](#application-archives) for a ZIP or tar.gz distribution, or [`--assembly`](#fat-jars) for a single JAR with runtime dependencies. scpk compiles upstream dependencies and runs generators first. Only selected variants produce JARs. In thin JAR mode, omitting selectors packages the whole workspace.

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

Every JAR that scpk creates gets `Implementation-Title` from the module name, `Implementation-Version` from `version` and `Implementation-Vendor` from `organization` (including the workspace default). Unset version and vendor fields are omitted. The title stays the same across Scala versions. Assemblies use the selected module's metadata. Each workspace JAR in an application keeps its own metadata, and external JARs are copied unchanged.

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

## Runnable applications

Use `--app` to build a directory you can copy to a machine or container with a compatible Java runtime.

```bash
scpk package server --app --output-dir dist
dist/bin/server --port 8080
java -jar dist/app.jar --port 8080
```

Select a single JVM variant as you would with [`scpk run`](/cli/run). For a cross-built module, specify a variant such as `server@jvm-3`. Set `mainClass` in `scpk.yaml` or pass `--main com.example.Server` to override it. Use `--output-dir` for the application root, which defaults to `.scpk/out/<variant>/package/app/`. The `-o` flag requires a single output file and `--sources` is available only for thin JARs.

```text
dist/
  app.jar
  lib/
    0000-core_3.jar
    0001-scala3-library_3-3.3.6.jar
    ...
  bin/
    server
    server.bat
  jvm.options
  .scpk-app.json
  .scpk-app.lock
```

The manifest in `app.jar` lists relative paths to workspace JARs and locked dependencies in runtime classpath order. Numbered names keep dependencies with identical filenames separate. Runtime-only dependencies are included. Test and provided dependencies stay out.

Both directory and archive builds use the module name for the launchers. Choose a portable name without a trailing dot and avoid Windows device names such as `con` and `nul`.

From the application directory, run `bin/server` on Unix or `bin\server.bat` on Windows. Both launchers require Java 9 or later to read the module's `jvmOptions` from `@jvm.options`. They forward your arguments and use Java from `JAVA_HOME` if set or from `PATH` otherwise. Supply environment variables at deployment time.

Running `java -jar app.jar` skips `jvm.options`. This also works on Java 8 if your application and its dependencies support it. Pass any required JVM options before `-jar`.

By default scpk packages the host runtime. To build for a different OS or architecture, choose a system in `lock.systems`. For example, run `scpk package server --app --system linux-x86_64 --frozen --output-dir dist` and copy the entire `dist/` directory into a Linux x86-64 image. scpk compiles on the host and restores the target system's runtime JARs from the lockfile.

Keep `.scpk-app.json` in the build directory. scpk uses its file hashes to remove obsolete dependencies and protect local edits when rebuilding. Unrelated files are preserved. If an output conflicts with an existing file, choose a different directory or move that file first.

You can use a writable mount point directly as `--output-dir`. scpk stages files and backups beside the application when possible. If the parent is read-only or the filesystem prevents renames across the mount, scpk stages inside the application directory.

If packaging is interrupted, rerun the command before deploying. After a successful build, scpk tries to remove marked `.scpk-app-txn-*` directories for this destination. If files are still in use, check for leftover directories before deploying. A failed recovery leaves earlier backups in place.

The empty `.scpk-app.lock` file coordinates builds that share a destination and stays in place between runs. If another build holds the lock, scpk prints the destination once on stderr and waits for the lock to become available.

## Application archives

Use `--app --archive zip` or `--app --archive tar.gz` to produce one downloadable file. The recipient needs a compatible Java runtime. The same target selection, `--system`, `--main` and launcher behavior apply as for an application directory.

```bash
scpk package server --app --archive zip -o dist/server.zip
scpk package server --app --archive tar.gz --system linux-x86_64 --output-dir dist --frozen
```

By default, scpk writes `<module>[-<version>]-<system>.<format>` under `.scpk/out/<variant>/package/`. The filename includes the system even when you build for the host. Use `--output-dir` to collect archives for multiple systems, or `-o` to choose a filename. The format comes from `--archive` regardless of the filename.

For a module named `server` at version `1.2.0`, extract and run the Linux archive on a compatible host with these commands.

```bash
tar -xzf dist/server-1.2.0-linux-x86_64.tar.gz
./server-1.2.0/bin/server --port 8080
```

Each archive has one top-level directory named `<module>[-<version>]`. It contains `app.jar`, `lib/`, both launchers in `bin/` and `jvm.options`.

Archive names omit the Scala binary suffix. When cross-building a module at the same version for one system, use separate `--output-dir` directories or distinct `-o` filenames so one Scala variant cannot replace another.

scpk streams runtime dependencies into the archive and verifies their locked hashes as it reads them. It uses temporary space beside the output for the new archive and one workspace JAR at a time. Existing application directories stay untouched. The archive excludes build metadata, locks, backups and unrelated files.

Both formats use stable ordering, timestamps and permissions, including the executable bit on the Unix launcher. scpk checks the existing file's ownership marker before replacement, writes atomically and verifies the output digest before reusing an unchanged archive.

## Fat JARs

Use `--assembly` when a job runner or deployment target takes a single JAR. Select one JVM variant as for `--app`. The assembly includes its classes and resources, workspace dependencies and locked runtime JARs, including the Scala library for Scala projects. Test and provided dependencies stay out.

```bash
scpk package app --assembly --main example.Main -o dist/app.jar
java -jar dist/app.jar
scpk package jobs@jvm-3 --assembly --system linux-x86_64 --frozen --output-dir dist
```

The manifest uses `--main` or the module's `mainClass`. Leave both unset for a library assembly. Pass JVM options directly to Java before `-jar`. Use `--system` for a locked target system or omit it for the host. External runtime dependencies must be JARs. Other artifact types such as Android AARs cause an error.

The default output is `.scpk/out/<variant>/package/assembly/<stem>-assembly.jar`. The stem follows the thin JAR naming rules. Use `--output-dir` to keep that filename in another directory or `-o` to choose a file. Run separate commands for `--assembly`, `--app` and `--sources`.

### Resolving duplicate entries

scpk reads the selected module first, then dependencies in runtime classpath order. It collapses identical copies of an entry. By default it merges Java service providers in `META-INF/services/` and concatenates root `reference.conf` files. Other conflicting entries stop the build with the path and both origins. The last successful JAR stays in place.

```bash
scpk package app --assembly -o dist/app.jar \
  --merge 'application.conf=first' \
  --merge 'settings/*.properties=concat' \
  --exclude 'debug/**'
```

Quote paths and globs so the shell passes them through. Patterns match the full JAR entry path. `*` matches within one path segment and `**` spans directories. Exclusions take precedence, then the first matching `--merge` rule wins.

| Strategy | Behavior |
| --- | --- |
| `first` or `last` | Keep the first or last copy in classpath order. |
| `concat` | Join distinct files in order, adding a newline between them when needed. |
| `services` | Read UTF-8 provider names, remove comments and blanks, and list each provider once in first-seen order. |
| `deduplicate` | Require byte-identical copies. |

scpk protects conventional license and notice files at the JAR root, directly under `META-INF/` and in `META-INF/licenses/` even when a rule matches them. The first copy keeps its path and distinct additional copies go under `META-INF/scpk-notices/<classpath-index>/`. The assembly gets a fresh manifest. Obsolete signature files, JAR indexes and module descriptors are discarded. This produces a classpath JAR without relocating or shading classes.

Versioned entries from multi-release dependencies retain their paths and enable `Multi-Release: true` in the output. When identical copies collapse, scpk remembers all their sources. If a base entry exists, at least one source must supply both the base and the override. This lets a dependency keep its versioned entry even when an earlier JAR supplied an identical base. An explicit `first` or `last` rule selects only that copy's source.

scpk rejects inactive or invalid versioned entries. Review conflicts before excluding a specific override. Unsafe archive paths and symlinks are rejected even when excluded.

## Incremental builds and CI

Packaging follows [compile](/cli/compile) selection and lockfile rules. A stale lock fails under `--frozen` or `CI=true`. scpk writes entries in a stable order with fixed timestamps and replaces each JAR atomically.

For `--assembly`, scpk checks workspace contents, packaging options, the ordered runtime classpath and the hashes in the lockfile. If these match, it verifies the existing output JAR before reusing it without rehashing every dependency. On a rebuild, scpk verifies each dependency JAR against its locked hash before reading its entries. Use `scpk install --verify` to check the dependency cache independently.

With `--json`, the build summary includes an `artifacts` array. Each record contains `variant`, `kind` (`jar`, `sources`, `app`, `archive` or `assembly`), `path`, `size` in bytes and `sha256`. For `app`, these fields describe `app.jar`. The additional `distribution` object reports `directory`, `mainClass`, `system`, `launchers` and the ordered `classpath` relative to that directory. For `archive`, the path, size and digest describe the downloadable file. The `archive` object reports `format`, `system` and the top-level directory name in `root`. Check `ok` before using the artifacts.

## Application distribution JSON v1

See [Delivering JVM applications](/guide/delivery) for tested Jib, jpackage and nFPM examples.

Use the successful output of `package --app --json` to stage files for an external tool. This example lists the files to install.

```sh
scpk package server --app --output-dir "build output" --json > package.json &&
  jq -e 'select(.ok and .command == "package") | .artifacts[] |
    select(.kind == "app" and .distribution.schemaVersion == 1) |
    .distribution | {module, version, system, mainClass, directory, files}' package.json
```

Check the command exit status and `ok` first. A config query or a plan cannot certify a build. Both freshly written and verified up-to-date directories produce the same contract. A failed compilation or publication can leave an older directory in place. Discard failed results and rerun packaging before using it. Archives, assemblies and thin JARs retain their own artifact shapes.

The artifact's `variant` identifies the exact cross-build. Its `distribution` object has the following fields.

| Field | Meaning |
| --- | --- |
| `schemaVersion` | Integer `1`. Require a supported version, ignore unknown object fields and reject unknown file roles. Older reports without this field lack the verified file list. Incompatible changes require a new version. |
| `module`, `version` | Module name and declared version string, or `null` for an unversioned module. Check tool-specific version rules before using it. |
| `system`, `mainClass` | Selected runtime system and effective entry point, including overrides. |
| `directory`, `launchers` | Original absolute paths on the build host. The launcher array is in Unix, Windows order. |
| `classpath` | Ordered library paths relative to the directory. The application JAR precedes them and lists them in its manifest. |
| `files` | Complete payload in order. Each record has a relative `path`, `role`, octal string `mode` and lowercase hex `sha256` of the file bytes. |

The first role is `application` for `app.jar`. Next come `workspace` and `dependency` JARs interleaved in classpath order. The final roles are `jvmOptions`, `unixLauncher` and `windowsLauncher`. The Unix launcher has mode `0755`, all other files `0644`. These are installation modes independent of host permissions.

Resolve each slash-separated path under `directory` or an explicitly supplied relocated root. Copy regular files to the same relative paths in a fresh staging directory, rejecting symlinks, duplicate paths and paths outside the root. Check each staged hash before invoking the tool. If a file is missing or changed, rebuild. The digest of `app.jar` alone misses dependency and option changes. Never copy the entire directory, which can include recovery state and unrelated files.

The verified `jvm.options` file carries effective JVM options. Pass it to Java as a single `@path` argument before `-jar`. For tools requiring separate options, read UTF-8 lines delimited by LF. Each line contains one double-quoted value with escapes for backslash, double quote, LF and CR (`\\`, `\"`, `\n`, `\r`). An empty file means no options. Never evaluate the contents in a shell. Option values stay out of the distribution JSON but ship in the application. Supply secrets at runtime.

## Reference

<!-- BEGIN:CLI:package -->
```text
Build thin JVM JARs, an application distribution (--app) or a fat JAR (--assembly)

Usage: scpk package [OPTIONS] [TARGETS]...

Arguments:
  [TARGETS]...  Module names or variant ids. With --app or --assembly, select one as for run

Options:
      --app                    Package one runnable application with dependencies and launchers
  -C, --dir <DIR>              Run as if started in this directory
      --archive <FORMAT>       Write an application archive (requires --app) [possible values: zip, tar.gz]
      --json                   Machine-readable JSON output (including errors)
      --assembly               Combine a single JVM variant and its runtime dependencies into one JAR
      --no-daemon              Don't use the shared compile daemon; run a worker for this command only (also `SCPK_NO_DAEMON=1`; always the case in CI)
  -F, --filter <SELECTOR>      Select modules/variants with pnpm-style selectors (repeatable): `core`, `core...`, `...core`, `core@jvm-3`, `./modules/**`, `[origin/main]`, `!core`
      --merge <GLOB=STRATEGY>  Resolve matching entries in --assembly (first, last, concat, services or deduplicate). Repeatable
      --exclude <GLOB>         Omit matching entries from --assembly. Repeatable
      --system <SYSTEM>        Use this locked system's runtime dependencies with --app or --assembly (default: host)
      --sources                Also package main Scala and Java sources, including generated sources
      --main <CLASS>           Override the manifest Main-Class (defaults to the module's mainClass)
  -o, --output <FILE>          Write a single JAR or application archive to this file
      --output-dir <DIR>       Collect JARs or archives here, or use as the application root with plain --app
      --frozen                 Fail if the lockfile is stale (default when CI=true)
  -h, --help                   Print help
```
<!-- END:CLI:package -->

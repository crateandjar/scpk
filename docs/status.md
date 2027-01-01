# Current Status & Roadmap

scpk is in early development. The features below describe `main`. [GitHub milestones](https://github.com/crateandjar/scpk/milestones) track work in progress and planned features.

[v0.0.2](https://github.com/crateandjar/scpk/releases/tag/v0.0.2) is the first release to use scpk to build its own Scala compile worker and Java test runner. Both JARs are embedded in the [Linux and macOS binaries](/getting-started).

## What works today

### Workspaces & Configuration
- Single-module `scpk.yaml` and multi-module `scpk-workspace.yaml` + `modules/*/scpk.yaml`
- `scpk init` (single-module, `--workspace`, or add module inside existing workspace), `scpk convert workspace`, and `scpk import sbt` (importing sbt 1.x/2.x multi-module builds, cross-Scala variants, dependencies/scopes, `scalacOptions`, compiler plugins, and plugin mappings)
- Presets (`extends:` with depth-first merging and cycle detection) and `variants:` overlays
- YAML `!replace` tag to override/reset merged lists or maps
- Default `catalog:` and named `catalogs:`, workspace and module `boms:`, and exact `overrides:`
- `workspace:*` inter-module dependencies
- Four dependency scopes: `dependencies`, `providedDependencies`, `runtimeDependencies`, `testDependencies`, plus `compilerPlugins`
- Declarative per-module code and resource generators (`generators:`) supporting both external `run:` commands and locked Maven/Coursier `tool:` JARs (pinned in `scpk-lock.yaml` `boot:`, JDK 25+ Leyden AOT cached), Rust SHA-256 input fingerprinting, optional `cache: false` / `.d` & JSON depfiles, `.scpk/gen/` staging/pruning, and automatic source/resource registration in Metals, IntelliJ, and BSP
- JSON Schema generation via `scpk schema <workspace|module|single-module|user-config>`

### Dependency Locking & Restore
- Pure-Rust dependency resolution (`rustier`, Coursier-compatible semantics) with no JVM needed to resolve or restore dependencies
- Universal `scpk-lock.yaml` (v1 by default, v2 with `scpk install --lock-graphs`) covering 5 default systems (`linux-aarch64`, `linux-x86_64`, `macos-aarch64`, `macos-x86_64`, `windows-x86_64`)
- Built-in native classifier mappings (Netty epoll/kqueue/io_uring, LWJGL 3.3+) with hints when hand-declared classifiers are covered, plus per-dependency `natives:` and `lock.nativeClassifiers` overrides
- Exclusive repository `exclusiveGroups:` and non-exclusive `alsoServes:` routing
- Pure-Rust HTTP/2 lock restore into the shared Coursier cache (interoperable `.part` + file locks, with cached fallback SHA-256 verdicts), needing no JVM or `cs`
- Machine-local user config (`credentials`, `mirrors`, `proxy`) and `scpk config explain` (including reporting ignored `~/.m2/settings.xml`, Coursier mirrors, and Scala CLI configs)
- `scpk why` (`--offline` with v2 locks, eviction display, and chain/step truncation reporting) and `scpk classpath` (with `--system` cross-system inspection)
- [Minimum release age](/configuration/workspace#minimum-release-age) for updates and new lock resolutions, including expiring exact-version exemptions.
- Dependency maintenance ([`scpk deps`](/cli/deps), `scpk add`, `scpk remove`, `scpk update`, `scpk outdated`, `scpk dedupe`) with offline inventory, [targeted batch updates](/cli/update#targeted-updates), comment-preserving, rollback-safe YAML edits, POM `info.versionScheme` eviction checks (`policy.versionConflicts`), Renovate JSONata preset, and lock fix-up GitHub Action
- In-process `rustier` resolver shared across `scpk bsp` and `scpk mcp` sessions with shared HTTP host throttling

### Compilation, Testing & Runtime
- JVM builds for **Scala 3**, **Scala 2.13**, **Scala 2.12** (in workspace configs), and **Java-only** (`scala: none`)
- Cross-building across multiple Scala versions on the JVM
- [`scpk package`](/cli/package) builds thin JARs and optional source JARs for JVM variants ([#274](https://github.com/crateandjar/scpk/issues/274)), runnable distributions with [`--app`](https://github.com/crateandjar/scpk/issues/275) and an optional [ZIP or tar.gz archive](https://github.com/crateandjar/scpk/issues/370), and fat JARs with [`--assembly`](https://github.com/crateandjar/scpk/issues/276).
- `toolchain.jdk` enforcement: warns locally and fails under `--frozen` / `scpk ci` (with GitHub annotations) when the active JDK major version does not match
- Rust SHA-256 input fingerprinting (skips unchanged variants with zero JVM launches)
- Incremental compilation via Zinc `2.1.0` (`compile-worker`)
- Forked plain-Java test runner auto-detecting MUnit, ScalaTest, Weaver, ZIO Test, uTest, Specs2, ScalaCheck, and JUnit 4 (`junit-interface`)
- `scpk test` filters (`--suite`, `-t/--test`), per-variant timeouts, and JUnit XML output
- `scpk run` and `scpk console` (interactive Scala 3/2 REPL) inheriting the caller's actual CWD, `--jvm-opt` / `--debug[=PORT]` on `run`, `test`, and `console`, and `scpk ci` (frozen install + compile + test, foreground worker only, with GitHub annotations for run-level errors)

### Performance, Reporting & Tooling
- Shared Unix compile daemon (`scpk daemon ls|top|stop|logs`) with 1-hour idle shutdown and ZGC heap cap
- Worktrees (`scpk worktree add|prune`): Copy-on-write seeding of `.scpk/out/` and portable Zinc analysis (`#45`)
- JDK 25+ Project Leyden AOT caching for `compile-worker`
- Persisted `(path, size, mtime)` SHA-256 verdict caching for pinned helper JARs (`--verify` and metadata mismatches still re-hash in full)
- `scpk doctor` read-only environment & workspace health diagnostics (`--json` supported)
- Structured `.scpk/runs/*.ndjson` run logs, `--json` output mode, and automatic GitHub Actions annotations + step summaries
- IDE integration: `scpk ide metals-v2` (`.metals/mbt.json` with discovered `mainClasses`/`testClasses` and opt-in `--write-importer`), `scpk run --print-command` / `scpk test --print-command` (launch command specs for editors & tooling), `scpk ide idea` (native `.idea/` with per-module `javacOptions` & bytecode target), `scpk ide bsp` / `scpk bsp` (BSP `2.1.0` with cached workspace stamp, `ide.semanticdb`, and `debugSession/start` via `scala-debug-adapter`)
- MCP server (`scpk mcp`) with 13 read/build/dependency-write tools and 2 workspace/run resources

---

## Roadmap & open gaps

Each milestone has its own scope. The order below does not imply a release sequence.

| Milestone | What remains |
| --- | --- |
| [Initial Release](https://github.com/crateandjar/scpk/milestone/7) | Ship [v0.1.0](https://github.com/crateandjar/scpk/issues/55), sign and notarize macOS binaries, then publish scpk in the mise/Aqua registry. |
| [Windows Support](https://github.com/crateandjar/scpk/milestone/8) | Add a named-pipe daemon, Windows CI and release binaries. Windows currently uses foreground workers. |
| [Java and Kotlin/JVM](https://github.com/crateandjar/scpk/milestone/10) | Add JUnit Platform and a Java starter, then preview [mixed Java/Kotlin builds](https://github.com/crateandjar/scpk/issues/331). Follow with incremental builds, processors and editor support. Verify [JVM frameworks](https://github.com/crateandjar/scpk/issues/385) in parallel. |
| [Scala.js & Scala Native](https://github.com/crateandjar/scpk/milestone/14) | Lock, link, run and test non-JVM targets. Only `jvm` builds work today. |
| [Reusable JVM compilation engine](https://github.com/crateandjar/scpk/milestone/11) | Let other tools compile a resolved target incrementally without a scpk workspace. |
| [Build performance & caching](https://github.com/crateandjar/scpk/milestone/15) | Reuse compiled classes and Zinc analysis across checkouts and CI jobs. [Dependency cache transfer](/cli/cache) already handles downloaded artifacts. |
| [Metadata-first IDE integration](https://github.com/crateandjar/scpk/milestone/12) | Refresh editor metadata and generated sources while builds run. Verify real IntelliJ, Metals and BSP sessions. |
| [IntelliJ IDEA Plugin](https://github.com/crateandjar/scpk/milestone/9) | Add native import, automatic reload, YAML assistance and target actions alongside the existing BSP and XML options. |
| [Scala ecosystem tooling and sbt migration](https://github.com/crateandjar/scpk/milestone/13) | Verify [sbt plugin replacements](/guide/sbt-plugins) on real projects and report dependency usage. |
| [CI & dependency automation](https://github.com/crateandjar/scpk/milestone/16) | Balance test shards, report retries, export Checks and SARIF, submit dependencies and automate updates. |
| [Supply chain security & reproducibility](https://github.com/crateandjar/scpk/milestone/17) | Audit and fix vulnerable dependencies, verify publisher identities and honor a workspace scpk version pin. |
| [Library publishing & release management](https://github.com/crateandjar/scpk/milestone/5) | Add changesets, compatibility checks, versioning and signed publishing. [JVM packaging](/cli/package) already works. |

The [web UI proposal](https://github.com/crateandjar/scpk/issues/29) is an unscheduled idea.

---

## Intentionally delegated outside `scpk`

Following the **"Cargo for Scala" paired with `mise`** model, these areas are deliberately left to `mise` and standalone tools rather than built into `scpk`:

- **JDK & `scpk` installation**: Delegated to `mise` (`#39`, `#42`)—`toolchain.jdk` checks the active JDK version.
- **Repo-wide shell tasks & CI orchestration (`tasks:`, `pipelines:`, `pipelineBase:`, `scpk pipeline`)**: Delegated to `mise` (`#51`, `#52`); legacy keys point users to `mise` / `generators:`.
- **Formatting & linting (`scalafmt`, `scalafix`)**: Delegated to `mise` and standalone tools consuming `scpk`'s SemanticDB and `--json` metadata (`#47`).
- **Bespoke `setup-scpk` GitHub Action**: Replaced by `jdx/mise-action` + `actions/cache` once `scpk` lands in the `mise` / Aqua registry (`#42`).

For the full historical design notes and milestone log, see [`internal-docs/design.md`](https://github.com/crateandjar/scpk/blob/main/internal-docs/design.md) and [`internal-docs/roadmap.md`](https://github.com/crateandjar/scpk/blob/main/internal-docs/roadmap.md) in the repository.

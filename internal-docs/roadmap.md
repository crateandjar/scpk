# scpk roadmap

[GitHub milestones](https://github.com/crateandjar/scpk/milestones) and their issues are the source of truth for scope, progress and dependencies. The milestones below can advance independently. For commands available on `main`, see [current status](../docs/status.md).

scpk owns the workspace graph, dependency locks, compilation, tests, module generators, packaging and editor interfaces. Use mise, Nix or repository scripts to provision tools and orchestrate workflows. See the [design](design.md) for the architecture and the [worker protocol](worker-protocol.md) for the JVM boundary.

## Distribution

- [Initial Release](https://github.com/crateandjar/scpk/milestone/7) covers [v0.1.0 (#55)](https://github.com/crateandjar/scpk/issues/55), [macOS signing and notarization (#59)](https://github.com/crateandjar/scpk/issues/59) and [mise/Aqua packaging (#42)](https://github.com/crateandjar/scpk/issues/42) after release. The [community build check (#56)](https://github.com/crateandjar/scpk/issues/56) is complete.
- [Windows Support](https://github.com/crateandjar/scpk/milestone/8) covers [daemon transport, CI and Windows release artifacts (#40)](https://github.com/crateandjar/scpk/issues/40). Windows is already a lock system.

## Languages and platforms

- [First-class Java and Kotlin/JVM support](https://github.com/crateandjar/scpk/milestone/10) starts with [Java interoperability, JUnit Platform and a Java starter (#321)](https://github.com/crateandjar/scpk/issues/321). The planned Kotlin/JVM preview will support [mixed Java/Kotlin modules (#331)](https://github.com/crateandjar/scpk/issues/331). Incremental builds, processors and editor support follow. [Framework compatibility (#385)](https://github.com/crateandjar/scpk/issues/385) starts with a Spring Boot service and keeps framework tools outside the daemon.
- [Scala.js & Scala Native](https://github.com/crateandjar/scpk/milestone/14) tracks [cross-building (#46)](https://github.com/crateandjar/scpk/issues/46). Start with shared variant and lock support, then verify linking, execution and tests separately for JS and Native. Keep JVM as the default platform.

## Build infrastructure

- [Reusable JVM compilation engine](https://github.com/crateandjar/scpk/milestone/11) separates [single-target compilation (#347)](https://github.com/crateandjar/scpk/issues/347) from workspace conventions. Prove incremental compilation with an independent caller while scpk retains graph scheduling.
- [Build performance & caching](https://github.com/crateandjar/scpk/milestone/15) covers [local compilation caching (#421)](https://github.com/crateandjar/scpk/issues/421), [signed remote entries (#422)](https://github.com/crateandjar/scpk/issues/422), [automatic worktree seeding (#107)](https://github.com/crateandjar/scpk/issues/107) and [warm test latency (#252)](https://github.com/crateandjar/scpk/issues/252). Compare restored classes and incremental analysis with clean builds. The [existing cache commands](../docs/cli/cache.md) already transfer locked dependencies.

## Editors

- [Metadata-first IDE integration](https://github.com/crateandjar/scpk/milestone/12) keeps [Metals, BSP and IntelliJ metadata (#355)](https://github.com/crateandjar/scpk/issues/355) usable on a fresh checkout and during a build. Verify generated sources, reloads, navigation, diagnostics and cancellation in real editor sessions.
- [IntelliJ IDEA Plugin](https://github.com/crateandjar/scpk/milestone/9) has a [local preview](../intellij/README.md) and a [design plan](intellij.md) for [native import and target actions (#284)](https://github.com/crateandjar/scpk/issues/284) using the shared project model. Release the plugin independently of the CLI. Retain generated XML and BSP for existing users.

## Migration and CI

- [Scala ecosystem tooling and sbt migration](https://github.com/crateandjar/scpk/milestone/13) verifies [external Scala tools and a Typelevel migration (#368)](https://github.com/crateandjar/scpk/issues/368) against the original sbt jobs. See the [integration plan](scala-tooling.md) and [migration guide](../docs/guide/sbt-plugins.md).
- [CI & dependency automation](https://github.com/crateandjar/scpk/milestone/16) covers [test sharding, retries, GitHub Checks and SARIF (#52)](https://github.com/crateandjar/scpk/issues/52) and [dependency submission, update PRs and Dependabot (#257)](https://github.com/crateandjar/scpk/issues/257). See the [dependency automation plan](dependency-automation.md). CI reporting can ship independently of compilation caching.

## Security and library releases

- [Supply chain security & reproducibility](https://github.com/crateandjar/scpk/milestone/17) covers [dependency audits (#427)](https://github.com/crateandjar/scpk/issues/427), [fixes and exemptions (#428)](https://github.com/crateandjar/scpk/issues/428), [CLI self-bootstrap (#429)](https://github.com/crateandjar/scpk/issues/429) and [publisher verification (#430)](https://github.com/crateandjar/scpk/issues/430). Keep frozen installs independent of advisory lookups. Minimum release age and expiring exclusions already work.
- [Library publishing & release management](https://github.com/crateandjar/scpk/milestone/5) tracks [changesets, MiMa and TASTy-MiMa, version propagation and publishing (#54)](https://github.com/crateandjar/scpk/issues/54). Prove local Maven consumption before remote publication. Use keyless Sigstore by default and PGP where required. Verify a clean consumer after a signed multi-module release.

## Unscheduled ideas

The [web UI (#29)](https://github.com/crateandjar/scpk/issues/29), published presets and catalogs, Scala Steward integration, SBOM output and a combined strict policy remain ideas without delivery dates.

## Delivery history

The original phases described a sequence from initial experiments to ecosystem support. The [closed milestones](https://github.com/crateandjar/scpk/milestones?state=closed) and [original roadmap](https://github.com/crateandjar/scpk/blob/064034c12527f9a171d6a115bed596afead044a2/internal-docs/roadmap.md) preserve that history. The [daily driver (#43)](https://github.com/crateandjar/scpk/issues/43) and [cache, supply chain and release (#50)](https://github.com/crateandjar/scpk/issues/50) trackers are retired. Remaining work moved to the feature milestones above.

### Building scpk with scpk

- [x] [v0.0.1 · Bootstrap release](https://github.com/crateandjar/scpk/issues/380). We built the Scala compile worker and Java test runner with sbt and embedded both in the CLI. [Published on GitHub](https://github.com/crateandjar/scpk/releases/tag/v0.0.1).
- [x] [v0.0.2 · First self-hosted release](https://github.com/crateandjar/scpk/issues/381). The pinned v0.0.1 binary built both helpers. The resulting CLI reproduced both JARs byte-for-byte from clean sources. [Published on GitHub](https://github.com/crateandjar/scpk/releases/tag/v0.0.2).

Local builds and CI now use the [checksum-pinned v0.0.2 binary](../worker/README.md#build) to build the helpers. See the [release procedure](releasing.md). The [v0.1.0 release](https://github.com/crateandjar/scpk/issues/55) follows these bootstrap releases.

Workspace configuration ownership was tracked in [#195](https://github.com/crateandjar/scpk/issues/195). [Root file delegation](../docs/configuration/workspace.md#include) covers #197. [Named settings](../docs/configuration/workspace.md#settings) and [explicit module and variant selections](../docs/configuration/module.md#use) cover #198.

For performance comparisons with sbt and Bleep, follow the [JVM benchmark methodology](../benchmarks/README.md) tracked in [#111](https://github.com/crateandjar/scpk/issues/111).

### Phase 0 — Experiments

- [x] **Config.** Rust loader for `scpk-workspace.yaml` + `scpk.yaml` with JSON Schema validation, presets, catalogs and variants, following the resolution order in design §4.4. Target: under 20 ms for 500 modules. (Loader done; the 500-module timing target is not measured yet.)
- [x] **Resolve.** Check which parts of the resolution context (JDK, OS, arch) the native `cs` CLI can apply. Drive native `cs fetch -j` from Rust and turn the report into a draft `scpk-lock.yaml`, computing sha256 values. (Superseded by the interim JVM resolver sidecar and subsequently by in-process pure-Rust `rustier` resolution.)
- [x] **Lock restore.** Rust fetches locked artifacts into a coursier-layout cache, run concurrently with `cs` against the same cache. This proves the lock and `.part` files interoperate, and seeds the Phase 1 compatibility suite.
- [x] **Worker.** A minimal Scala JVM worker embedding Zinc 2.1, compiling one module over JSON lines on stdio (internal-docs/worker-protocol.md) and streaming diagnostics.
- [x] **Startup economics, JDK 25 AOT caching & helper verdict caching (`#41`):** Project Leyden AOT caching shipped for `resolver` and `compile-worker` (PR #79: 35–38% faster ARM64 CI shards, ~21% faster local `resolver`, ~46% faster local `compile-worker` init; CI caches AOT archives per OS/arch/JDK release hash; `resolver` AOT was subsequently retired when resolution moved in-process to `rustier` in PR #127, leaving Leyden AOT for `compile-worker`), and pinned helper JARs cache persisted `(path, size, mtime)` SHA-256 verdicts outside `--verify`.
- [x] **Portable analysis.** Compile in worktree A, clone the outputs copy-on-write into worktree B, and confirm the next compile in B is incremental.
- [x] **Metals v2.** Hand-write an `.metals/mbt.json` for a two-module project, one Scala 2.13 and one Scala 3.8.4+, and confirm v2.0.0-RC1 gives full navigation in both. (Implemented in `scpk ide metals-v2`; editor checks continue in #355.)
- [x] **Pick a name**: `scpk`.

### Phase 1 — JVM builds and CI

**Config and dependencies**
- [x] The full v1 schema (design §4) is accepted. Keys for features not built yet are an error, "the `js` platform is not supported yet (#46)", whenever they would change behaviour; never silently ignored.
- [x] Workspace + module config: catalogs (default and named), BOMs, overrides, the `workspace:*` protocol, presets with the normative resolution order (§4.4), and four dependency scopes.
- [x] Exact-only versions in dependencies, catalogs, BOMs, and overrides (manifest semver ranges rejected at load time; `VersionSource` provenance tracked in resolved config, §5.5).
- [x] [Scala JVM pipelining (#456)](https://github.com/crateandjar/scpk/issues/456) overlaps compatible Scala 3.9.0 main compiles by default. Set `SCPK_PIPELINING=0` to disable it. [Java producer investigation (#457)](https://github.com/crateandjar/scpk/issues/457) and [backend dispatch (#328)](https://github.com/crateandjar/scpk/issues/328) remain separate.
- [x] [Java-only Zinc compilation (#453)](https://github.com/crateandjar/scpk/issues/453) uses javac for `scala: none` without resolving a project Scala toolchain.
- [x] Module settings: sbt/Maven source layout plus `sources`/`resources`/`testSources`/`testResources`, `scala: none` (Java-only), `compilerPlugins`, `javacOptions`, `release`, `mainClass`, `jvmOptions`, `env`.
- [x] `scpk install` / `--frozen` and `scpk-lock.yaml` (§5.4): variant ids even for single-variant modules, four classpaths per variant, joint resolution over the workspace closure, per-variant `inputsHash`, a fixed resolution context, the boot section, sha256 values.
- [x] Stale lock: locally `compile`/`test`/`run` install first and print what changed; with `CI=true` or `--frozen` it is an error.
- [x] `scpk ci` = `scpk install --frozen`, then `compile` and `test` over the whole workspace (or the `-F` selection), as one run with one summary. With an up-to-date lock it restores in pure Rust (no resolution) and needs only a JDK to compile and test.
- [x] Opt-in v2 dependency graphs across variants, classpaths and systems, with incremental updates and `scpk why --offline` ([#244](https://github.com/crateandjar/scpk/issues/244)).
- [x] Pure-Rust in-process resolution via `rustier` (universal multi-system locking, `why` graph, `sources` fetching, `exclusiveGroups`/`alsoServes` routing, and version listing with zero JVM required); replaced both the legacy `cs` CLI (`#37`) and the interim JVM resolver sidecar (`#127`).
- [x] **Toolchain enforcement (`#39`):** validate the active project JDK major version against configured `toolchain.jdk` (warning locally, erroring under `--frozen` / `scpk ci` with a hint pointing to `mise` / `SCPK_JAVA_HOME`). JDK provisioning itself is delegated to `mise`.
- [x] Rust lock-restore fetcher: direct jar downloads into the coursier cache layout, no POMs, with workspace/user-config `credentials`. Ships behind a compatibility suite that runs `cs` and Rust concurrently on one cache. (Legacy ambient `COURSIER_CREDENTIALS` / `credentials.properties` support was subsequently dropped and surfaced as ignored foreign settings in `#125`.)

**Build commands**
- [x] `scpk compile|test|run` on JVM Scala 3, Scala 2.13 and Java, compiling for the project JDK's release target on the worker JDK (§6.3).
- [x] Cross-building: Scala 2.13 × 3 variants on the JVM.
- [x] Rust input fingerprinting and no-op compile detection: a no-op `compile` starts no JVM.
- [x] The worker runs in the foreground (or on the shared daemon outside CI); tests run in forked JVMs with sbt test-interface.

**Reporting**
- [x] Event stream; reporters for `tty`, `plain`, `--json` and `github` (annotations ranked within the cap, including run-level `::error` annotations, plus step summary).
- [x] JUnit output.

**Inspection, agents and CI**
- [x] `scpk graph`, `scpk why`, `scpk config` (and `scpk config explain`).
- [x] `scpk mcp` with the read-only and build tools (`compile`, `test`, `diagnostics`, `ls`, `graph`, `why`, `config`, `install`, `classpath`). It falls out of `--json` almost for free, and uses the shared daemon when available, falling back to a warm foreground worker.

### Phase 2 — Daily driver

**JVM packaging** shipped independently of publishing (#54).
- [x] [Thin JARs and sources](https://github.com/crateandjar/scpk/issues/274) with `scpk package`, per-variant manifests, deterministic archives and JSON artifact reports.
- [x] [Application distributions](https://github.com/crateandjar/scpk/issues/275) with `--app`, launchers and separate runtime dependencies for the target system.
- [x] [Fat JARs](https://github.com/crateandjar/scpk/issues/276) with `--assembly`, resource merge rules and conflict diagnostics.
- [x] [Application archives](https://github.com/crateandjar/scpk/issues/370) with `--app --archive zip` or `--app --archive tar.gz`, reproducible metadata, executable launchers and per-system release filenames.
- [x] [Internal library](https://github.com/crateandjar/scpk/issues/373) isolates JVM artifact generation in the internal [`scpk-package` crate](../crates/scpk-package/README.md). The build supplies resolved inputs and manages incremental builds.
- [x] [Application and distribution contract](https://github.com/crateandjar/scpk/issues/374) adds a [versioned application file list](../docs/cli/package.md#application-distribution-json-v1) to successful directory builds, based on [Jib and jpackage prototypes](packaging.md).
- [x] [Delivery integrations](https://github.com/crateandjar/scpk/issues/375) use the application contract for [tested Jib CLI, jpackage and nFPM examples](../docs/guide/delivery.md), with provisioning and orchestration in CI.

- [x] **M6:** Shared compile daemon with idle timeout and heap cap; `scpk daemon ls|top|stop|logs`. `scpk mcp` and `scpk bsp` use it. (Unix sockets only; Windows transport still to do.)
- [x] **`scpk cache` (#116)** — machine cache paths and usage, selective dry-run, prune and clean for AOT, embedded helpers and inactive daemon files. Compiler and generator archives share configurable eviction limits. Cleanup leaves the shared Coursier and legacy resolver trees alone.
- [x] **Locked dependency transfer (#404)** — `scpk cache plan`, `restore` and `export` share the frozen workspace projection. A directory of verified payloads works with shell scripts and provider-managed CI caches. The caller handles remote transfer and key policy.
- [x] **`scpk doctor` (`#42`):** environment and config checks (JDKs, Leyden AOT availability, cache health, credentials, stale daemons, Scala 3 versions below the Metals v2 floor). Remaining in `#42`: `mise`/Aqua registry packaging once `v0.1.0` releases (`#55`).
- IDE: `.metals/mbt.json` generation, a narrow BSP server (`scpk bsp`) with solid run/test environments and source jars, and `scpk ide idea` to generate native IntelliJ project files.
  - [x] **M8:** `scpk ide metals-v2` writes `.metals/mbt.json` (Metals v2 format as of v2.0.0-RC1), and `scpk ide idea` writes native IntelliJ project files. Sources jars are fetched on demand and are not locked. A non-frozen `scpk install` keeps both up to date when scpk owns them (an importer-owned `mbt.json` and IntelliJ files scpk didn't write are left alone; design §10).
  - [x] **M9:** `scpk bsp` is a narrow BSP 2.1 server, with `.bsp/scpk.json` written by `scpk ide bsp` (originally `scpk bsp --setup`). It covers targets, sources, options, dependency sources and modules, JVM run and test environments, main and test classes, compile/test/run on the shared daemon with diagnostics and cancellation, and `debugSession/start` via `scala-debug-adapter` (design §10.3).
  - [x] **#49 tooling & protocol polish:** `scpk daemon top`, `.idea/compiler.xml` per-module `javacOptions` & bytecode target, Metals v2 `mainClasses`/`testClasses` + opt-in `--write-importer` + `scpk run --print-command` / `scpk test --print-command` + `--jvm-opt`/`--debug`, `scpk ide` rework (`metals-v2`, `bsp`, `idea`), and BSP `debugSession/start` (`scala-main-class`, `scala-test-suites`, `scala-test-suites-selection`, `scala-attach-remote`), verified by automated DAP socket and CLI E2E tests. (`--watch` split to `#93`.)
- **Declarative per-module `generators:` (`#51`):**
  - Any module (pure schema or hybrid, since `src/main/scala` is optional) declares out-of-process `generators:` in `scpk.yaml`; downstream modules simply declare `workspace:*`.
  - [x] Stage 1 supports a generic `run:` command or locked Maven `tool:` (resolved in-process via `rustier` into `scpk-lock.yaml` `boot:` for sha256 restore + JDK 25 Leyden AOT), Rust-owned input hashing over `inputs` globs/config/tool sha256/upstream schemas (`cache: false` and depfile escape hatches), `scpk`-owned `.scpk/gen/` directory with atomic staging/sync, module-scoped by default with opt-in per-variant scoping, and automatic generated source-root registration in `.metals/mbt.json`, `.idea`, and BSP.
- [x] **M7:** `scpk worktree add|prune` with copy-on-write seeding of outputs and analysis (`#45`).
- [x] `scpk console [target]` (`#47`): interactive Scala REPL on a variant's compile/runtime classpath (with `--tests` for test classpath). (Formatting and linting are delegated to `mise` + native `scalafmt` / external `scalafix` consuming `scpk` SemanticDB and JSON metadata.)
- [x] Dependency maintenance (`#44`): `scpk add|remove|update|outdated|dedupe` and `versionScheme` conflict checks (`policy.versionConflicts`).
- [x] [Compatibility evidence](../docs/cli/conflicts.md) and [guarded repair previews](../docs/cli/repair.md) (#300–304) connect failed imports and v2 lock graphs to the IntelliJ Compatibility tab.
- [x] [Offline inventory](../docs/cli/deps.md) (`#243`) and [targeted updates](../docs/cli/update.md#targeted-updates) (`#245`). Stable IDs connect declarations, outdated suggestions and guarded edits. The v1 lock supplies selected artifacts without resolving.
- [x] MCP write tools (`#44`): `add_dependency`, `remove_dependency`, `update`, `outdated`.
- [x] `scpk import sbt` (`#48`): imports sbt 1.x/2.x multi-module layouts, cross-Scala variants, dependencies/scopes, `scalacOptions`/`javacOptions`, compiler plugins, repositories, overrides, catalogs, and common sbt plugin mappings, with warnings for unsupported custom settings/tasks.
- [x] Renovate preset (`renovate/default.json` JSONata manager) plus lock fix-up GitHub Action (`#44`, design §5.8).

### Phases 3–5 — Caching, security, publishing and ecosystem work

The in-process resolver, embedded helpers, universal lock and minimum release age shipped. The remaining work now spans feature milestones, including independent plans for Windows, Kotlin/JVM and the IntelliJ plugin.

## Outside the current scope

- In-process plugins.
- sbt-style scoped settings.
- Diverging from Maven/Coursier resolution semantics (resolution is delegated to the standalone Coursier-compatible `rustier` crate rather than inventing incompatible semantics inside `scpk`).
- General repo-wide task orchestration (`tasks:` / `scpk pipeline`), JDK/tool provisioning, and wrapping standalone formatters/linters (`scalafmt` / `scalafix`) inside `scpk` — delegated to `mise` (or `just` / `Makefile`), while `scpk` handles Scala module DAGs, compilation, tests, and declarative per-module `generators:`.
- Multi-language beyond the JVM, e.g. pnpm 12's Cargo/PyPI experiments.

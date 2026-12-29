# Scala tooling after sbt

The [migration guide](../docs/guide/sbt-plugins.md) covers commands that work now. Follow [milestone 13](https://github.com/crateandjar/scpk/milestone/13) and [tracker #368](https://github.com/crateandjar/scpk/issues/368) for the remaining work.

| Priority | Deliverables |
| --- | --- |
| P0 | [Compiled target inputs](https://github.com/crateandjar/scpk/issues/356), [semantic Scalafix](https://github.com/crateandjar/scpk/issues/357), [dependency reports](https://github.com/crateandjar/scpk/issues/358) and [import guidance](https://github.com/crateandjar/scpk/issues/359) |
| P1 | [Code generators](https://github.com/crateandjar/scpk/issues/360), [aggregate API docs](https://github.com/crateandjar/scpk/issues/361), [Typelevel sites](https://github.com/crateandjar/scpk/issues/362), [doctests](https://github.com/crateandjar/scpk/issues/363), [JMH](https://github.com/crateandjar/scpk/issues/364) and [coverage](https://github.com/crateandjar/scpk/issues/365) |
| P2 | [JVM startup measurements](https://github.com/crateandjar/scpk/issues/366) and [Typelevel migration pilot](https://github.com/crateandjar/scpk/issues/367) |

Keep the existing division of work. Let mise or Nix supply the JDK and tools, let the repository decide when to run them, and have scpk supply the same build facts it gives Zinc and IDEs. Use an external Scalafix driver and a documentation build to test the planned shared project model. For unused and undeclared dependencies, **start with Zinc’s existing analysis** and join it to the locked graph in Rust.

## What Typelevel projects would lose

[sbt-typelevel](https://typelevel.org/sbt-typelevel/customization.html) combines compiler settings, Git metadata, versioning, MiMa, CI generation, release jobs, headers, formatting and optional checks. Counting plugins understates the work. Look at the project definitions, CI matrix, release tags and generated workflows too.

| Build sampled | What to preserve beyond compile and test |
| --- | --- |
| [Cats plugins](https://github.com/typelevel/cats/blob/main/project/plugins.sbt) and [build](https://github.com/typelevel/cats/blob/main/build.sbt) | Custom boilerplate generators, doctest exclusions by Scala line, extra MiMa baselines, a separate Scalafix build, unidoc, the Typelevel site and JMH. |
| [Cats Effect](https://github.com/typelevel/cats-effect/blob/series/3.x/project/plugins.sbt) | Standalone mdoc, Java formatting, Scalafix, BuildInfo, benchmarks and GraalVM native-image. |
| [FS2 plugins](https://github.com/typelevel/fs2/blob/main/project/plugins.sbt) and [build](https://github.com/typelevel/fs2/blob/main/build.sbt) | Platform-specific tests, filtered MiMa problems, site, doctest, unidoc and benchmarks. |
| [http4s 0.23](https://github.com/http4s/http4s/blob/series/0.23/project/plugins.sbt) | An organization plugin, web packaging, application restart, doctests and benchmarks. Inspect the extra defaults supplied by the organization plugin. |

All four declare Scala.js and Native plugins. Keep their existing platform builds, tests and publishing until [#46](https://github.com/crateandjar/scpk/issues/46) and the project's actual linker, browser and native requirements are satisfied. A JVM pilot covers only one slice of these builds.

## Tool choices

**CLI** means a pinned executable can do the job with ordinary arguments. **Adapter** means someone still has to translate build data, run a JVM library or preserve plugin policy. **Keep** means retain the existing check until a replacement demonstrates parity. **Built in** refers to today's scpk. These judgments cover the specified jobs, not every feature of each plugin.

| Job | Route | Inputs and remaining work |
| --- | --- | --- |
| [Scalafmt](https://scalameta.org/scalafmt/docs/installation.html), [Java formatting](https://github.com/google/google-java-format), [headers](https://github.com/apache/skywalking-eyes) | CLI | Prefer a native formatter where available. Keep the pinned version, generated-file exclusions, dialect overrides and license template. Compare the file list with the old checks on a clean checkout. |
| [Scalafix](https://scalacenter.github.io/scalafix/docs/users/installation), [Typelevel rules](https://github.com/typelevel/typelevel-scalafix) | CLI for syntax, adapter for semantics | Resolve the CLI and rules independently of application dependencies. Group files by variant and main/test target. Supply exact Scala version, source root, SemanticDB root, options and classpath. Check rule support by Scala line. |
| Typelevel settings, tpolecat, WartRemover, kind-projector | Built in for declared flags and compiler plugins | Inspect imported settings per compiler version. Preserve CI-only warning modes, compiler plugin cross-version suffixes and options. A snapshot cannot reproduce a plugin's decisions on the next Scala upgrade. |
| BuildInfo, Cats boilerplate, [ScalaPB](https://scalapb.github.io/docs/scalapbc/), [Smithy4s](https://disneystreaming.github.io/smithy4s/docs/overview/cli/), [FS2 gRPC](https://github.com/typelevel/fs2-grpc) | Built in scheduling, CLI or adapter for generation | Declare `generators:` inputs and outputs. Port custom Scala code to a main, supply version and Git inputs explicitly, pass schema import paths and generator plugins. Check generated API and runtime dependencies, including imports from upstream schemas. |
| [sbt-doctest](https://github.com/sbt-doctest/sbt-doctest) | Adapter or keep | Extract examples from comments, generate test sources for the chosen framework and declare test dependencies. mdoc handles Markdown fences. It won't discover Scaladoc examples. Compare generated test counts. |
| [mdoc](https://scalameta.org/mdoc/docs/installation.html) | CLI | Pin a matching compiler, provide the example classpath, input/output pairs, variables, resources and custom modifiers. Keep example-only dependencies off library classpaths. Code fences execute project code. |
| [Scaladoc](https://docs.scala-lang.org/overviews/scaladoc/generate.html), Javadoc, [unidoc](https://github.com/sbt/sbt-unidoc) | CLI per module, adapter for aggregation | Scala 2 and Java need source files. Scala 3 can consume compiled TASTy. Keep source links, external mappings and public module selection. Prefer separate trees with links for incompatible classpaths. |
| [Typelevel site](https://typelevel.org/sbt-typelevel/site.html), [Laika](https://github.com/typelevel/Laika), [Paradox](https://github.com/lightbend/paradox), sbt-site | Adapter or keep | See the site pipeline below. A different renderer is an option for plain Markdown. Preserve directives, theme and URLs for existing sites. |
| dependencyTree, evictions, sbt-updates, Scala Steward | Built in for inspection and updates | `graph` covers workspace edges, `deps --locked --json` covers requested and selected artifacts, `why` explains paths, `outdated` and `update` handle versions. Bot policy and PRs stay external. See [dependency automation](dependency-automation.md). |
| [Explicit and unused dependencies](https://github.com/cb372/sbt-explicit-dependencies) | Keep the existing checks | [#345](https://github.com/crateandjar/scpk/issues/345) tracks compilation evidence. An advisory report in `scpk deps` is a separate proposal. Unused imports are a different problem. |
| [MissingLink](https://github.com/spotify/missinglink), sbt-dependency-check, license reports | Adapter or keep | Linkage needs actual runtime bytecode and classpath order. Vulnerability and license checks need selected components and advisory or license data. Verify coverage separately. [#53](https://github.com/crateandjar/scpk/issues/53) tracks audit. |
| [MiMa](https://github.com/scala-garden/mima#cli), [TASTy-MiMa](https://github.com/scalacenter/tasty-mima) | CLI for simple binary comparisons, adapter for release policy | Reuse the upstream engines. The TASTy project exposes a library. Keep filtered release checks until [#54](https://github.com/crateandjar/scpk/issues/54) covers them. |
| [sbt-jmh](https://github.com/sbt/sbt-jmh/blob/main/plugin/src/main/scala/pl/project13/scala/sbt/JmhPlugin.scala) | Adapter | Compile benchmark classes first. Run the JMH bytecode generator on them, compile generated Java, include generated resources and run JMH in its own forks. Split benchmarks and harness into separate modules or use an external script to avoid a generator depending on its own compile. Verify benchmark discovery. |
| [scoverage](https://github.com/scoverage/sbt-scoverage) | Adapter or keep | Use an isolated build for Scala 2 plugin or Scala 3 compiler instrumentation, matching runtime and measurement paths. Run tests, then aggregate with [upstream libraries](https://github.com/scoverage/scalac-scoverage-plugin) and enforce thresholds. Never ship instrumented JARs. |
| sbt-assembly, native-packager, revolver, [native-image](https://github.com/scalameta/sbt-native-image) | Built in for [JVM packaging](../docs/cli/package.md), external otherwise | Use thin, app or assembly output. Keep relocation, installers, containers, service restart and GraalVM configuration outside scpk. GraalVM consumes JVM artifacts. Scala Native needs its own toolchain. |
| [Typelevel CI](https://typelevel.org/sbt-typelevel/gha.html), Mergify, dynver, ci-release, PGP and Sonatype | External workflows, keep release job | Preserve the matrix, tag/history requirements, fork conditions, check names, dependency submission and release permissions. Replace JVM build steps with `scpk ci`. Continue publishing from one job only. |

## What to expose

Start with the cheapest interface that works for the consumer.

- **Scripts today.** `scpk config --json` gives per-variant Scala versions, declared roots, generator output directories, merged options and `outDir`. `compile --tests --frozen` produces classes and optional SemanticDB. `classpath --kind … --json` returns ordered dependency paths for one variant. It does no compilation and omits the variant's own outputs. Test compilation additionally needs main classes. A runtime-only sibling might still need building. Use `run --print-command --json` for an actual application launch or `package --json` for artifact paths and hashes.
- **Existing clients.** [BSP](../docs/ide/bsp.md) already exposes targets, generated sources, compiler options, class directories and JVM environments. Prefer it for live clients. Ordinary scripts should not have to implement a server session, read Metals files or parse Zinc's private analysis.

### Share project metadata with editors

[Metadata-first IDE integration](https://github.com/crateandjar/scpk/milestone/12) ([#355](https://github.com/crateandjar/scpk/issues/355)) prioritizes accurate reads on a clean checkout, during a busy build and after compilation fails. Use the [typed model #286](https://github.com/crateandjar/scpk/issues/286) and proposed [`scpk ide model --json` contract #287](https://github.com/crateandjar/scpk/issues/287) for target discovery. Keep metadata reads free of project-code execution. Show generated roots even when absent. [#351](https://github.com/crateandjar/scpk/issues/351) evaluates explicit preparation such as `scpk generate`. Keep the workspace lock while measuring contention.

Check what a tool still needs after reading that model. For semantic Scalafix, compile first and supply the actual source root, SemanticDB target root, class directory, effective compiler options and ordered compile entries for each main/test target. IntelliJ can omit SemanticDB flags and write to separate outputs. An IDE snapshot alone cannot establish that analysis matches the current sources.

Only consider an additional versioned build result if real clients lack these facts. Reuse [project queries](../crates/scpk-api/src/project/targets.rs), [compile planning](../crates/scpk-build/src/compile/mod.rs) and locked artifact identities. Preserve default JSON and one document on stdout. Test cold and no-op compilations, custom source roots, generated files, Java-compatible paths with spaces, cross-builds and `workspace:test`. Never present failed or stale outputs as current.

### Keep the compilation engine narrow

[Reusable JVM compilation engine](https://github.com/crateandjar/scpk/milestone/11) ([#347](https://github.com/crateandjar/scpk/issues/347)) starts in this monorepo. The worker gets one resolved target and owns compiler loading, incremental state, rollback and diagnostics. A Rust client manages transport and process lifetime. scpk retains resolution, the graph, scheduling, generators, fingerprints, BSP and policy. Stabilize the protocol and prove an independent caller can compile without scpk manifests before considering separate daemon distribution. External tools can consume the results without running inside the worker.

## Unused and undeclared dependencies

### Tracked evidence in [#345](https://github.com/crateandjar/scpk/issues/345)

The [sbt plugin’s debug output](https://github.com/cb372/sbt-explicit-dependencies#debugging) shows source-to-library relations. [Zinc 2.1.0](https://github.com/sbt/zinc/blob/v2.1.0/internal/zinc-core/src/main/scala/sbt/internal/inc/Relations.scala) already persists these in `Analysis.relations`.

1. **Project the full successful analysis.** Use `libraryDeps(source)` for library files. `usesLibrary` provides the reverse lookup and `allLibraryDeps` inventories libraries. For workspace edges, follow the source’s classes through `externalDeps` and identify the provider using upstream analyses. Export an optional, versioned result. Library class names are representative and cannot prove which individual symbol a source used.
2. **Preserve freshness.** Include unchanged sources, drop deleted sources and distinguish incomplete or unavailable evidence from a known empty set. Cache the projection with the successful compilation so a no-op needs no JVM. Test incremental edits, failures, cancellation, cache hits and worktree relocation. Never present the previous build’s evidence as current after a failed build.
3. **Match owners in Rust.** Use the resolved classpath for the exact variant, system and main/test target. Map file references to locked artifact keys or workspace outputs, then join [scoped declarations](../docs/cli/deps.md) and their provenance. Keep ambiguous mappings explicit. No second resolution or change to rustier is needed. Defer bytecode analysis and JAR indexing until a fixture demonstrates a gap.

### Proposed advisory report

[#358](https://github.com/crateandjar/scpk/issues/358) proposes exposing evidence through `scpk deps --usage` with `--json` for other consumers. Possible `--unused` and `--undeclared` filters are proposals only. #345 covers the evidence, leaving policy and enforcement separate.

- **Possibly undeclared** means the source uses a provider reachable only transitively in its scope. For example, an app that declares FS2 and directly uses Cats Effect through FS2 should get the source, provider and dependency path.
- **Possibly unused** requires complete evidence across applicable consumers of a declaration. A main dependency used only in tests is a scope suggestion. Avoid recommending removal of a shared catalog pin based on one consumer.
- **Verify** Scala 2, Scala 3 and Java with known direct, transitive, provided, test-only, generated and workspace references. Include macros, implicits, inline constants, erased types and separately reconciled versions. Exclude compiler plugins, toolchains, BOMs and runtime-only providers from unused compile checks. Reflection, service loading and intentional re-exports warrant suppressions. Never remove a dependency automatically.

## Release checks and documentation

**Compatibility.** Preserve `tlBaseVersion`, `tlVersionIntroduced`, `tlMimaPreviousVersions`, per-module filters, direction and intentional exclusions. The last tag alone can miss supported baselines. For each published coordinate, fetch the actual old thin JAR and its dependency closure, and package the new variant. Require an explicit first-release decision for a missing baseline. Use MiMa for binary checks and pass both classpaths and both compared entries to the [TASTy-MiMa interface](https://github.com/scalacenter/tasty-mima/blob/main/tasty-mima-interface/src/main/java/tastymima/intf/TastyMiMa.java) for Scala 3. Keep a separate Java API check where promised because [MiMa documents Java blind spots](https://github.com/scala-garden/mima). Let #54 own baseline selection, filters and bump validation. Keep compatibility semantics in the upstream libraries.

**Sites.** Run mdoc into a staging directory. Generate API docs from a coherent set of public modules. Render staged pages using a small Laika main with the project's Helium settings, Typelevel branding, API redirect, version switcher and source links. Deploy from CI only after checking links, expected symbols and a previous-version URL. Keep the current renderer for custom Paradox directives until converted. Reuse the same script in preview mode with mdoc's watcher. For new plain Markdown sites, an existing static-site CLI such as VitePress can take over rendering.

## Cost and rollout

1. **Recipes first.** Start with the [existing Typelevel case-insensitive port](../benchmarks/README.md) and a cross-built fixture with tests and a generator. Compare file selection and diagnostics with sbt. Extend importer guidance for detected plugins where users still have to reconstruct the next step.
2. **Batch before adding infrastructure.** Run one JVM per compatible tool and Scala line per batch where its API allows, preserving distinct target classpaths. Measure cold start, repeat check and one-file edit separately. Use native Scalafmt, mdoc watch and the existing generator cache where applicable. A locked JVM tool can be a regular workspace module with a main class.
3. **Only if startup dominates**, prototype an opt-in external process for the slow tool. Key reuse by workspace, JDK, tool and rule classpaths and JVM options. Invalidate target state on classpath changes, bound idle lifetime and memory, and use one-shot CI execution. Keep arbitrary rules and executable docs out of the shared Zinc daemon.
4. **Make the cutover measurable.** Require the same failing fixtures, exclusions and artifacts on both builds before retiring a job. Verify the shared model and Zinc evidence independently. Avoid rewriting Scalafmt, Scalafix, Scala compilers, Laika or MiMa in Rust. Rust can reuse the locked graph for selection, comparison and reporting.

### Local smoke checks

On a temporary JVM fixture with JDK 25 and Scala 3.9.0, Scalafmt 3.11.5 passed. Scalafix 0.14.10 rejected an unused import and passed after a rewrite and recompile. TypelevelAs 0.6.0 loaded against test SemanticDB. MiMa CLI 1.2.1 passed identical JARs and reported removed classes against an empty JAR. mdoc 2.10.0 evaluated a call into the workspace with the matching compiler and an explicit classpath. Scaladoc 3.9.0 generated a symbol page from the classes directory. A JAR-only invocation exited successfully with assets but no API pages. Full migrations of the sampled projects remain unverified.

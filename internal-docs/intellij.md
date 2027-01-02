# scpk for IntelliJ IDEA

Follow [milestone 9](https://github.com/crateandjar/scpk/milestone/9) and [tracker #284](https://github.com/crateandjar/scpk/issues/284) for implementation status and dependencies. The [first preview checklist](https://github.com/crateandjar/scpk/issues/295) covers stages 0–2.

**Local preview.** The [plugin](../intellij/README.md) builds from this repository. It includes a native project importer, variant selection, settings, command configurations, workspace and artifact trees, classpath comparisons, guarded updates, daemon sampling and YAML assistance with optional local Maven completion. The sections below describe the broader design. The preview includes guarded compatibility repairs and the Runtime view. Marketplace releases remain future work.

**Goal.** A developer should be able to open a checkout, find the target behind a source file, change a dependency and run the affected tests without leaving IDEA.

The most valuable interaction is **following a setting or dependency both ways**. From a module, jump to the file that controls its effective value. From that file, see which variants a change would affect. Reuse that selection in the graph, editor, run configurations and update preview.

## What the user sees

Use one [tool window](https://plugins.jetbrains.com/docs/intellij/tool-windows.html) with three views. Keep build output, test results and debugging in IDEA's standard windows. Open a large graph in an editor tab so it has room.

```text
scpk                                  Reload   Run…
Workspace    Dependencies    Runtime
────────────────────────────────────────────────────
▾ shop                                  Lock current
  ▾ app
    ▾ jvm-3                    Indexed    Scala 3
      Main                     Compile    Run
      Test                     Compile    Test
  ▾ core
    ▸ jvm-3                    Indexed
    ▸ jvm-2.13
────────────────────────────────────────────────────
app@jvm-3 / Main                 Open scpk.yaml
Settings    Classpath    Depends on    Used by
release      17       common → base → settings.yaml
scalacOptions         -deprecation  -Werror
```

- **Workspace.** Search by module, variant or command. Follow the active editor file, pin a target or compare two variants. Show the indexed variant, JDK, Scala version, source and generated roots, compiler options, direct dependencies and last build result. Click a setting to follow its source chain. Show the scope of an action before running it. Offer Copy CLI Command and Save Run Configuration.
- **Dependencies.** Toggle between workspace modules and external artifacts. Start at the selection with one hop expanded. Filter by variant, classpath and system. Follow both outgoing and incoming edges, search for paths, jump to declarations and compare requested versus selected versions. Open **Compatibility** to investigate evictions and preview fixes. Offer a keyboard-accessible tree alongside the diagram. Keep large graphs usable by expanding on demand.
- **Runtime.** Show shared daemons, how many live checkouts this repository has and which ones the worker has seen. Link to IDEA's Git Worktrees tab for switching and management. Keep build output reuse and lock comparisons here. Poll only while visible, share samples across windows and stop on disposal.
- **Editor.** Complete YAML keys, values, references and dependency coordinates. Give references Go to Declaration, Find Usages and quick documentation. Show diagnostics and upgrade suggestions at the owning declaration. Use the same actions in context menus, the tool window and Find Action.

**Example.** In `app/scpk.yaml`, navigate from `org.typelevel::cats-core: catalog` to the pin in an included catalog. See which Scala 2.13 and Scala 3 consumers share it, inspect the resolved test classpath and preview a compatible update. Apply once, reload once, then test all affected variants, including the ones IDEA doesn't index. If a test fails, rerun that selection from the test tree.

## Delivery order

Each row is a usable increment. The first public preview ends at **2**. The dependency and runtime work can proceed independently once the CLI adapter exists.

| Stage | IntelliJ work | scpk work | Acceptance check |
| --- | --- | --- | --- |
| 0 · Prove the integration | Bootstrap Kotlin, Gradle and a sandbox IDE. Import one fixture through External System. Probe Scala SDK setup, YAML schema mapping and Maven index access independently. | Capture a real workspace fixture and expected model from existing project and IDEA logic. | Resolve a Scala 3 symbol from a sibling and a library. Record which APIs pass Plugin Verifier and what works without Maven. |
| 1 · Native sync | Link a workspace, reload automatically, show errors and navigate to their source. Start with Java and JVM Scala. | Add the versioned import query and project ownership rules below. Share the projection with the XML generator. | Open a fresh checkout, edit an included pin, add and remove a module, break YAML and repair it. Navigation recovers without restarting or losing user settings. |
| 2 · Daily workflow | Workspace tree, effective settings, Compile, Test, Run, cancellation, clickable errors, saved command configurations, basic schema completion and reference navigation. | Use existing commands. Fill gaps in setting provenance only where needed. | From a source file, find its target, jump to a shared setting and run tests on a different Scala variant. Compare with the same CLI invocation. |
| 3 · Dependency explorer | Add both graphs, classpath comparison, contextual Maven completion, outdated inspections and guarded upgrades. | Reuse the v1 dependency APIs. Add lookup for new coordinates only if local suggestions prove insufficient. | Trace a transitive JAR offline, preview a shared upgrade, reject a stale preview and update only the intended pin. |
| 3a · Compatibility | Focus conflicting paths, compare candidate changes and rerun affected tests. Open the same view from failed sync. | Return structured eviction evidence on success and failure. Add a read-only resolution preview. | Diagnose a test-only conflict before a lock exists, find a parent upgrade and confirm the main classpath stays unchanged. |
| 4 · Runtime | Daemon history while visible, Git Worktrees integration, build reuse and diagnostics from `doctor`. | Stabilize daemon fields. Expose seed metadata as needed. | Two checkouts sharing one worker show one set of resource totals. Switch using IDEA and verify that the active root and model change. |
| 5 · Deeper execution | Gutter run/debug, structured test tree, rerun failed, build delegation, optional JPS builds. Explore JS and Native workflows separately. | Reuse existing execution and debug support. Add structured events only for verified gaps. | Break in a forked test, cancel one build without disrupting another checkout and match CLI test selection and exit status. |

## The import boundary

Use the [External System API](https://plugins.jetbrains.com/docs/intellij/external-system-integration.html) for project linking, import, tasks and reload. IntelliJ owns the IDE model. Rust owns workspace discovery, variant selection, resolution, classpaths and build semantics. The plugin invokes the selected scpk executable with argument arrays and an explicit working directory. Show its path and version, allow a user override and diagnose GUI versus shell PATH or JDK differences. Keep the existing BSP and generated XML workflows available.

### `scpk ide model --json`

[`scpk config --json`](../docs/cli/config.md) describes merged declarations. Import also needs actual JARs, SDKs, scopes, outputs and reload inputs from the same workspace revision. Avoid stitching together one process per target. Return a single snapshot with a light inventory of **all** variants and complete IDE data for each module's primary variant.

| Data | Design target (see the [current contract](../schema/api/ide-model/v1.json)) |
| --- | --- |
| Envelope | `schemaVersion`, CLI version, workspace root, host system, snapshot identifier, capabilities and warnings |
| Reload inputs | Root and module manifests, delegated includes, membership globs and exclusions, lock revision, directory existence checks relevant to target discovery |
| Inventory | Stable module and variant IDs, display names, directories, platform, Scala version or Java only, primary selection, main/test targets, scoped sibling edges including `targetTest`, supported actions |
| IDE roots | Content, main/test source and resource roots, generated roots, exclusions, distinct IDE outputs and scpk outputs |
| Toolchain | JDK requirements and detected home, release, Scala SDK compiler classpath, Scala 3 bridge, compiler plugins and IDEA-safe scalac/javac options |
| Classpaths | Ordered main/test compile and runtime entries with module references or artifact IDs, a deduplicated library table with local JARs and optional cached sources, plus projection warnings |

- Factor the guarded load and install in [`scpk-api::project`](../crates/scpk-api/src/project/mod.rs) so the new call skips **all** IDE refresh. Today's BSP import can refresh Metals and BSP files. Reuse target discovery, [queries](../crates/scpk-api/src/project/targets.rs) and [IDEA generation](../crates/scpk-ide/src/ide/idea.rs) through shared typed helpers. Keep XML rendering and file ownership checks in the writer. Avoid passing BSP-specific SemanticDB output flags into JPS.
- Make the normal trusted sync able to install a missing or stale lock and restore artifacts. Explain this on first link. Support `--frozen` for a lock that must stay unchanged. Frozen installs can still download artifacts. Keep source downloads explicit, register generated roots without executing generators and leave builds to user actions. Browsing declarations and typing must never trigger an install.
- Maintain `schema/api/ide-model/v1.json` through [the contract registry](../crates/scpk-api/src/contracts.rs) and `mise run schemas`. Follow the [versioned contract rules](../docs/cli/index.md#versioned-json-contracts). Ignore new fields, reject unsupported major versions with upgrade guidance and handle an older CLI with no model command. Preserve error kinds, file/key/line information and exactly one stdout JSON document. Handle process and argument failures separately.
- Keep credentials and run environments out of the snapshot. Treat compiler arguments and local paths as sensitive in logs. Preserve the opened root for symlinks, compare canonical paths for identity and use JVM-compatible Windows paths. Give each worktree its own model and cache.

### Reload and ownership

1. Detect `scpk-workspace.yaml` or a standalone `scpk.yaml`. Resolve a nested module to its owning workspace. Respect [IDEA project trust](https://plugins.jetbrains.com/docs/intellij/trusted-projects.html). In safe mode offer bundled schema help only. Start processes and repository access only in trusted projects.
2. Before linking, detect existing BSP linkage, generated IDEA files and `ide.idea: true`. Offer to stay in the current mode or explicitly migrate. Preserve hand-edited files, unrelated modules and run configurations. Never wipe `.idea/` or invoke `--force` automatically.
3. Add a per-checkout native import marker under `.scpk/` on explicit link. Teach [automatic refresh](../crates/scpk-ide/src/ide/mod.rs) to skip IDEA XML while linked, including installs from a terminal and dependency updates. Guard explicit XML generation with a clear conflict message. Provide unlink and recovery from a stale marker without requiring the plugin. Test link, restart, terminal build and unlink with previously generated files.
4. Use IDEA's reload tracking for known inputs and observe creation/deletion under module globs. Coalesce edits, run one cancellable sync per root off the UI thread and discard superseded results. Compare the returned lock revision to avoid reloading on the sync's own writes. Ignore build output churn. On failure retain the last good model, mark it stale and let the user navigate to the error or retry.
5. Import one module per content root using `ide.primary`. Keep other variants runnable and inspectable. Show which variant supplies editor analysis. Warn when a sibling requires a different variant or main and test select different versions that one IDEA module cannot represent. Default plugin actions to scpk for classpath fidelity. Keep JPS output in `.scpk/idea-out/`, separate from `.scpk/out/`.

## Features that can reuse the CLI

Only the [documented v1 contracts](../docs/cli/index.md#versioned-json-contracts) are versioned today. Isolate other JSON readers behind tested adapters. Promote fields to stable contracts as features ship. Load details lazily and invalidate them when their inputs change.

### Settings and command execution

- [`config --json`](../docs/cli/config.md) supplies effective settings and `settingSources` for named selections. Navigate through `use` and `include`. If an inherited value lacks an origin, show the value alone until Rust can return its file and key path. Keep environment values masked. Compare variants side by side and show only differences by default.
- Run [compile](../docs/cli/compile.md), [test](../docs/cli/test.md) and [run](../docs/cli/run.md) directly. Preserve working directory, filters, arguments after `--`, JVM options, timeouts, debug settings and environment. Distinguish main/test targets from variant IDs. Map Test to the variant and Compile Tests to `compile --tests`. Gate actions by platform and selection. A console command can use IDEA's terminal.
### Invocation events and debugger ownership

The plugin uses the CLI with a private event file per invocation. A BSP client without import could use task notifications, origin IDs and cancellation. Its server serializes operations and accepts a different request model. Reconstructing CLI filters, test JVM options and timeouts would require another mapping, and the BSP test reports omit suite boundaries. The CLI and [server executor](../crates/scpk-api/src/execution.rs) already share BuildSession, worker cancellation, test callbacks and a single Reporter. Reuse those through [Execution](../crates/scpk-api/src/build.rs) and keep the program's original stdin, stdout and stderr.

The `events-v1` model capability enables the following private protocol for matching clients.

- IDEA passes `--ide-events-v1 PATH` in argv, outside the child environment. PATH must be absent in a new private directory. The CLI creates it exclusively. Append UTF-8 JSON lines using the [reporter event types](../crates/scpk-build/src/report.rs). The listener attaches after `run.start`. Accept unknown fields and tags. Buffer incomplete lines through the next read. Each file is independent of the workspace's latest log. Never parse console text as test events.
- The private [`jvm.classpath`](../crates/scpk-build/src/launch_trace.rs) record describes a main or forked test JVM. It includes the workspace root, lock digest, variant, system, scope and ordered launch paths. Locked entries carry artifact keys and expected SHA-256 digests. Bootstrap, resource and output paths have no key. Exclude arguments and environment variables. Keep this event out of the shared log, JSON responses and BSP. A main's record may follow `run.end`.
- Match test failures by task and structured case within one invocation (up to 50). For a main, look for the first recognized stack trace in the last 64 Ki characters of stderr. Discard the buffer on termination. Without a matching launch record the graph action stays hidden. Verify the current lock, ordered artifact keys and file digests off the UI thread before attributing a class. The model can change during inspection, so invalidate evidence on reload.
- Task IDs include the variant and phase. `task.end` may arrive without a start for a cached result. Suite identity includes the task. Separate numeric test IDs allow repeated names. Failure paths are workspace relative, and diagnostic positions are one-based. Task output belongs to the task, since a log record can lack a suite. `run.end` finalizes the build including on a failed compile or successful preview. Selection errors can precede the build. A main can exit after the build completes. Use process exit for the invocation result and drain complete records before releasing the console. The CLI's JSON result remains a single document.
- Stop creates `PATH.cancel`. The CLI cancels that invocation's queue wait, worker request and registered test JVMs. IDEA can kill the build process tree after a grace period. After the build ends, IDEA uses its normal soft termination for the launched main so JVM shutdown hooks can run. A hard kill may truncate the stream. IDEA owns cleanup. Never stop the shared daemon.
- The hidden `test --ide-case TARGET SUITE NAME` narrows the original selected variants to one and replaces prior case and suite filters. Reject absent targets, wildcard suites and blank selections. One CLI per failed case avoids a cross product. Use the normal runner's no-match failure. No second compile or retry.
- `--ide-debug-connect PORT` selects the reverse direction of `--debug`. IDEA opens an ephemeral loopback listener before starting scpk. The JVM connects suspended with JDWP. This avoids guessing a free port or accepting a port advertised by arbitrary process output. CLI launch preparation, stdin protocol, lock release and watchdog remain in place. Multi-variant test debugging, previews and a second debug option are rejected.

The optional [`reasons` array](build-decisions.md) on `task.end` carries the CLI's cache decision (#319). Double-click **Build decision** for the recorded causes and related tasks in that invocation. Missing evidence stays unknown. The diagnostic digests are separate from the cache key. Raw source contents, environment values and compiler arguments stay out of reasons.

IDEA delegates incremental module builds only for modules owned by SCPK. JPS could compile a simple Java project into the preconfigured `.scpk/idea-out/` directories. It cannot reliably reproduce generators, variant-specific sibling edges and independently resolved test libraries for the general case. Keep it out of linked builds and never point its outputs at `.scpk/out/`. The [support matrix](../docs/ide/intellij.md#build-test-and-debug) gates JS and Native until those launch paths support the requested options.

### YAML and dependency completion

- Bundle the four [configuration schemas](../schema/) for [YAML support](https://www.jetbrains.com/help/idea/yaml.html). Distinguish a standalone manifest from a member with the same filename. Scope delegated files to the keys they own and recognize the actual user config path. Avoid claiming arbitrary YAML files.
- Add [reference and contributor completion](https://plugins.jetbrains.com/docs/intellij/code-completion.html) over the current editor document and cached workspace data. Suggest presets, named settings and their available keys, bundles, catalogs, sibling modules, `ide.primary` selectors, platforms and systems in the right context. Offer `workspace:test` only under `testDependencies`. Keep completion useful while YAML is incomplete or IDEA is indexing.
- Rank existing workspace coordinates and pins first, then locked artifacts and optional local Maven index matches. IDEA 2026.3.2 includes `MavenIndicesManager.getCommonGavIndex()` and `MavenGAVIndex` group, artifact and version queries. Verify API status, latency and results in a project without a POM. Isolate the Maven dependency so disabling it costs only those suggestions. Do not initiate a repository index download while typing. JetBrains [retired Package Search](https://plugins.jetbrains.com/plugin/12507--deprecated-package-search/).
- **Class lookup (#316).** The bundled IDEA 2026.3.2 `MavenGAVIndex` exposes group, artifact and version queries only. For a plain unresolved import use `JavaPsiFacade.findClasses` in project scope for sibling definitions. Use `FilenameIndex` to narrow the search to imported `scpk: <key>` JARs with matching class entries. Verify the binary name, nested class metadata and Scala module shape with the JDK reader before offering an edit. This avoids starting Maven, scanning arbitrary caches or inferring coordinates from package names. Ignore unsupported publications and ambiguous source roots. Reuse catalog pins only when both the selected Maven module and version match. A local match cannot guarantee that the class is accessible or that the new graph will resolve.
- Confirm the CLI's single-edit dry run, including the exact variant, scope and version. Recheck the selected provider, source revision, saved build inputs, CLI and plan before writing. The existing CLI handles validation, installation and rollback. Suppress intermediate VFS events and schedule one reload when the writer finishes.
- Offer explicit Java, Scala binary and full Scala forms (`:`, `::`, `:::`). Show the concrete artifact for each consumer before accepting ambiguous suffix conversion. Suggest exact versions, catalog references or BOM management where valid. An index hit is a hint. Only scpk can check all consumers, routing, mirrors and release policy. For brand-new coordinates, consider an explicit lookup through scpk's resolver. Never send private prefixes to a public search service automatically.

### Graphs and safe upgrades

- [`graph --json`](../docs/cli/graph.md) provides scoped workspace edges. Use those or the equivalent import edges for dependencies, reverse dependencies and affected tests. Follow test-to-test edges and handle cycles. Show the exact target list before running a broad selection.
- [`deps --json`](../docs/cli/deps.md) works offline and reports declarations, owner IDs, source chains and consumers. A current lock adds ordered classpaths. A current v2 lock adds graph topology by variant, classpath and system. Preserve distinct occurrences and guard cycles. Never infer edges from classpath order. With a stale or missing lock show declarations only. With v1 show the available lists and explain how to enable graphs. [`why --offline`](../docs/cli/why.md) can explain supported test-runtime paths.
- Run [`outdated --json`](../docs/cli/outdated.md) on demand, with optional scheduled refresh. Cache by workspace revision, show check time and distinguish unavailable metadata, compatible upgrades and latest releases. Highlight the owning version once, with hints on references. For a BOM-managed member navigate to the BOM declarations. Avoid guessing a unique owner where evidence is absent.
- Offer [`candidates ID --json`](../docs/cli/candidates.md) for alternative compatible versions of an existing pin. Preview [`update --id ID --from OLD --to NEW --dry-run --json`](../docs/cli/update.md#targeted-updates) with all affected consumers. Require saved files, recheck the revision and apply the same guarded request without `--dry-run` after confirmation. Use `--batch` for multiple owners. Let scpk handle installation and rollback. Refresh the IDE once. Never run a second install as an update step.

### Compatibility in the artifact graph

Start with **Show conflicts** from a sync failure, an editor inspection or the graph toolbar. Group findings by concrete Maven module and requested → selected version pair. Expand a group to see affected variants, classpaths and systems. Default to policy violations. Let users include unknown schemes, forced selections and other evictions. Keep an available upgrade separate from a compatibility problem.

For example, selecting a test-runtime conflict might focus these two paths. The names and versions are illustrative.

```text
app@jvm-3  /  test-runtime  /  linux-x86_64
├─ client_3 4.0  →  codec_3 1.8  →  2.1 selected
└─ testkit_3 3.0 →  codec_3 2.1

Risk      1.8 → 2.1 crosses the major boundary under early-semver
Next      Inspect client releases   Jump to testkit pin   Compare classpaths
```

**Explain the evidence.** Annotate the edge where a request lost, trace each path to the editable root or shared catalog pin and show any BOM management or override. A version difference across disjoint classpaths alone is fine. An eviction within one classpath can be compatible under the declared scheme. A scheme violation signals risk. Missing or unrecognized metadata leaves compatibility unknown. Show policy severity and forced selection separately from that assessment.

**Find and verify a repair.** Prefer changing the roots that introduce the mismatch. Try a release of `client_3` that requests the selected codec line, a testkit version aligned with the current client, or a common BOM or catalog update. Show only hypotheses until resolved. Preview the smallest change first, including every consumer of a shared pin. Show conflicts removed or introduced, classpath changes and affected tests. Apply through a guarded update, resync and offer to run those tests. Put overrides behind an explicit warning. Changing policy to `warn` or `off` only changes enforcement.

**Work required in Rust**

1. Factor a structured finding out of [resolver evictions](../crates/scpk-resolve/src/resolver/engine.rs) and [install policy](../crates/scpk-resolve/src/install/mod.rs). Keep the requester, effective request, selection, scheme and its source, force reason, context and links to graph occurrences. Preserve system attribution before results are merged. Today the resolver prefers the selected scheme and falls back to the requested scheme. Its `compatible` boolean also accepts missing or unrecognized schemes. Expose a separate unknown verdict without changing install policy.
2. Include findings and the relevant paths in structured sync errors even when `policy.versionConflicts: error` prevents a lock write. Preserve error kinds and the previous imported model. Mark the failed attempt separately so the graph never explains it with stale edges. For a current v2 lock expose the same evidence offline through a proposed `scpk conflicts --offline --json`. Reuse [locked edges](../crates/scpk-resolve/src/lock_graph/records.rs) and [why paths](../crates/scpk-api/src/query/why.rs) across classpaths. The current `deps` graph exposes topology alone. Report missing evidence for v1 or incomplete contexts and offer an explicit live analysis.
3. Support simulated owner changes using the same ID and expected version guards as targeted updates. Re-resolve in memory with normal repository and policy checks, without editing manifests, the lock or IDE files. A manifest-only dry run cannot tell whether a transitive conflict disappears. Limit candidate searches and make network work cancellable.
4. Use **Show in Dependency Graph** to inspect the class owner and the first caller for JVM linkage errors. Keep local declaration comparison explicit. The [MiMa experiment](../benchmarks/linkage/README.md) records measurements, fixtures, a proposed result and the decision to keep whole-library analysis outside routine resolution.

Test compatible evictions, missing schemes, explicit overrides, separate main/test pins, system-specific paths, shared pins and an unsuccessful repair. Verify that previews leave the workspace unchanged.

### Daemons and native Git worktrees

- [`daemon top --once --json`](../docs/cli/daemon.md) already has worker CPU when available, RSS, heap, active requests, clients, uptime, idle time and recent workspaces. Display unavailable metrics as unknown. Label samples as shared worker totals. On Windows explain foreground workers. Keep the first view read-only because `daemon stop` affects every daemon and `daemon logs` selects the most recent one. Add per-daemon targeting before offering row actions.
- Delegate creation, switching, locking, deletion and pruning to [IDEA's Git Worktrees UI](https://www.jetbrains.com/help/idea/use-git-worktrees.html) where available. IDEA can open externally created worktrees in a new or existing window. Count checkouts by repository and path, including those the daemon has never seen. Show the current branch or detached HEAD, path, known seed source and worker association. Do not assign shared CPU or RSS to a checkout.

**Integration baseline.** Exercise the native and disabled-Git sandbox tests and Plugin Verifier on each supported IDE version, starting with IDEA 2026.3.2 build 263.9005.84.

The optional `dev.scpk.idea.git` content module registers the creation checkbox via `Git4Idea.worktreeSettingsPanelProvider` and discovers Git roots from project content roots. The sandbox exposed the working tree holder, but Plugin Verifier could not resolve its repository superclass. Use the CLI inventory across those roots to include seed records and externally created worktrees. The public `Git.Show.WorkingTrees` toolbar action delegates switching and management to IDEA. The CLI supplies seed metadata and remains usable without Git4Idea. Both the native checkbox and the trusted existing-checkout action call `scpk worktree seed` once per confirmation. See [Runtime and worktrees](../docs/ide/intellij.md#runtime-and-worktrees).

## Exploratory workflows

| User action | Implementation |
| --- | --- |
| **Add missing dependency** on an unresolved import | Use local class evidence to [choose and preview a dependency](../docs/ide/intellij.md#add-a-dependency-for-an-unresolved-import). Scope follows the source root. Restrict cross-build edits to the indexed JVM variant. |
| **Test changelist…** (#317) | IDEA supplies paths and before revisions. The import snapshot lacks historical edges and generator input patterns, so [`scpk ide affected`](../docs/cli/ide.md#preview-affected-tests) expands both graphs and returns exact variant IDs with reasons. Unknown ownership or an unavailable baseline selects the full suite for confirmation. |
| **Compare target…** (#318) | Recheck the selected Git worktree and trust before reading [`scpk ide snapshot`](../docs/cli/ide.md) in either checkout. Reuse the settings comparison and ordered classpath view. A missing variant stops the comparison. A stale lock leaves only settings and requests available. |
| **Why did this rebuild?** on a completed task | Have Rust report which [fingerprint inputs](../docs/guide/build-and-test.md) changed, which upstream task triggered the rebuild or which output was missing. Link to the source, dependency or generator. Measure the storage cost before retaining detailed history. |
| **Extract shared test helpers…** (#320) | On a `workspace:test` edge, [preview the conversion](../docs/cli/convert.md#confirm-a-testkit-plan) for all consumers. Match declarations against the imported graph. Confirm the CLI plan digest again under the install lock before writing. Report any rollback conflicts and reload. |

## Verification and first changes

1. **Fixture and sandbox.** Start with IDEA 2026.3.2 and Scala plugin 2026.3.845 as a local test pair. Verify Scala SDK and compiler profile integration before promising a support range. Use a two-module cross-build with an included catalog, named settings, generated roots and distinct test dependencies. Exercise the [existing live reload scenario](../benchmarks/idea-libraries.md) and record navigation, reload latency and memory.
2. **Rust contract.** Test the same fixture through the new query and XML projection. Cover Java only, Scala 2 and 3, no root module, symlinks, missing/stale locks, frozen installs and protected IDE files. Check that import runs no project generators and leaves all IDE files untouched. Include golden success and error responses for Kotlin tests.
3. **End-to-end import.** Run the plugin against a locally built scpk and a supported released version when available. Test cancellation, recovery, old CLIs, optional Maven disabled and a terminal install during an open session. Use a private `SCPK_DAEMON_DIR` in tests. Track real IDE checks with [#49](https://github.com/crateandjar/scpk/issues/49) and the comparison in [#57](https://github.com/crateandjar/scpk/issues/57).
4. **Release independently.** Run plugin tests and Plugin Verifier on plugin, contract, schema and relevant Rust changes. Keep ordinary Rust checks free of Gradle and IDE downloads. Publish a tested IDEA, Scala plugin and CLI compatibility table with setup, migration and recovery instructions before the first preview.

The first implementation should prove **open → resolve a Scala symbol → change a shared pin → resolve the new symbol → test the consumer**. That exercises the hardest integration points before investing in a graph renderer or a long-lived plugin protocol.

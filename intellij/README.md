# scpk for IntelliJ IDEA

This local preview pairs the plugin with the scpk binary from the same checkout. It targets IntelliJ IDEA 2026.3 (build 263). The tested pair is IDEA 2026.3.2 with the Scala plugin 2026.3.845. Enable Java, Scala, the bundled Test Runner, YAML and JSON support. Maven and Git integrations are optional.

## Build and test

Use a JDK 25 environment. From the repository root, prepare the JVM helpers and build the Rust binary before running the Gradle tests.

```sh
scripts/ensure-helpers.sh
mise exec -- cargo build --locked -p scpk
cd intellij
./gradlew test buildPlugin verifyPluginProjectConfiguration verifyPlugin
./gradlew test -PwithoutGit --tests '*Runtime*'
```

Gradle downloads IDEA 2026.3.2 and the Marketplace Scala plugin 2026.3.34 by default. To reuse local installations, set these variables before starting Gradle. Adjust both paths to your installation.

```sh
export IDEA_HOME="$HOME/Applications/IntelliJ IDEA.app/Contents"
export SCALA_PLUGIN="$HOME/Library/Application Support/JetBrains/IntelliJIdea2026.3/plugins/Scala"
```

Use `./gradlew runIde` for a sandbox. The platform test imports a temporary copy of the [cross-build fixture](../crates/scpk/tests/fixtures/idea) with `../target/debug/scpk`, changes a shared version, checks the updated module classpath, breaks and repairs YAML, and checks navigation and saved run configurations. It uses an isolated daemon directory. Initial dependency resolution and verification can require network access.

## Try the plugin

1. In IDEA, open **Settings → Plugins → ⚙ → Install Plugin from Disk** and select the ZIP in `intellij/build/distributions/`. Leave it zipped.
2. Open a trusted checkout containing `scpk-workspace.yaml` or a standalone `scpk.yaml`. Start with a fresh project to avoid overlapping BSP or generated XML imports.
3. Open **View → Tool Windows → scpk**. Use **CLI…** to choose the absolute path to the matching executable, for example `/path/to/scpk/target/debug/scpk`. The default is `scpk` on IDEA's PATH. The executable and **Frozen lock** setting belong to this IDEA project. A GUI launch can inherit a different PATH from a terminal.
4. Choose **Link project**. Select **Frozen lock** first to reject missing or stale locks. The initial sync can update the lock and download dependencies. If IDEA cannot match the JDK, choose a configured project SDK in Project Structure.
5. Select a variant, then **Settings** to inspect its configuration. Select a setting to follow its source chain or use **Compare** to show two variants side by side. **Follow editor** tracks the indexed variant for the active file. Turn it off to pin the current selection. Choose a command and **Execute**, **Save** or **Copy**. Find Action and the editor context menu offer the same compile, test and run actions for the indexed variant. Saved configurations accept custom CLI arguments, environment variables and a project-relative working directory. Keep credentials out of shared run configurations.

See [Build, test and debug](../docs/ide/intellij.md#build-test-and-debug) for source actions and delegated builds. `LaunchTest` imports a mixed Java and Scala project, builds a module through IDEA and hits a Java breakpoint from both a main and a forked MUnit case. It needs the matching worker JARs and local loopback sockets.

In the **Build** window, double-click **Build decision** under a compile or generator task to see the cache decision and any upstream causes scpk recorded for that invocation. A missing history entry leaves the cause unknown.

In **Dependencies**, choose **Open graph** to browse scoped workspace paths and locked artifacts. The graph also opens from the editor's scpk menu. Select **Updates** for on-demand checks and shared-pin previews. See [dependency workflows](../docs/ide/intellij.md#explore-dependencies). Open **Runtime** for [shared worker history and Git worktrees](../docs/ide/intellij.md#runtime-and-worktrees). The optional Git module registers a build reuse checkbox in IDEA's creation dialog. **Reuse outputs…** also works after opening an existing trusted checkout.

The plugin watches saved manifests, includes, module membership, version-specific source directories, test directories and the lock through IDEA’s virtual file system. Use **Reload** to retry an import or after external edits that IDEA has yet to detect. A failed resolution retains the last successful snapshot. Only the primary variant is indexed per module. Run other variants with scpk. Import uses cached source JARs and does not run generators.

Use **Unlink** before returning to generated XML. If the plugin is unavailable, disable it and run `scpk ide unlink` in the affected checkout. This removes the scpk link marker and leaves existing IDE files in place. See [IntelliJ integration](../docs/ide/intellij.md) and [the roadmap](../internal-docs/intellij.md) for scope and ownership.

## Compare worktrees

Select a trusted sibling under **Runtime** and choose **Compare target…** to inspect the same variant in both checkouts. The matching CLI reads saved settings and dependency requests offline. Both locks must be current to compare selected versions and ordered classpaths.

## Compatibility

Open **Compatibility** from a selected artifact, an editor risk hint or **Diagnose conflicts** after a failed import. The failed attempt supplies its own evidence even when no lock exists. A previous model is stale until the next successful reload. For offline investigation use a current v2 lock created with `scpk install --lock-graphs`. A v1 lock only supplies findings for variants actually resolved during sync.

Filter by scheme violations, unknown metadata or forced selections. Select a requested and selected pair, then a variant, classpath and system. Follow the losing and competing paths, select an editable parent or BOM and use **Open pin**. Enter a candidate or use **Versions…**. **Simulate…** compares the actual resolutions before offering **Recheck and apply**. After reload use **Run affected tests…**. Keep the project trusted and build inputs saved. Frozen mode disables repairs.

## Troubleshooting

- **Unknown command or schema**. The stock 0.0.3 CLI predates this import contract. Select the executable built from this branch. The CLI version alone cannot distinguish a development build. Confirm that `scpk ide model --help` and `scpk ide link --help` work.
- **Failed sync**. Use **Open error** for a located YAML diagnostic. Fix and save the file. The last successful model stays visible while commands are disabled. Inspect the Build window for failures without a location.
- **Overlapping imports**. Decline the link prompt to keep the existing setup. To migrate, unlink BSP first, back up hand-maintained IDEA files, then link scpk. Linking pauses automatic XML generation even with `ide.idea: true`. External installers must also use a CLI that honors the marker.
- **Memory and indexing**. The Dependencies tab reports the exact four scpk classpaths for the indexed variant. A module can only have one IDEA analysis classpath. For independent main/test versions or non-primary siblings, use scpk commands for execution.
- **Upgrade or rollback**. Unlink before switching importer or CLI. Install a different ZIP from disk or disable the plugin, then restore your chosen importer. Use `scpk ide idea` for a generated XML project. No plugin action deletes the project directory.

## Shared test helpers

Choose a `workspace:test` dependency in the workspace graph to [preview a testkit extraction](../docs/ide/intellij.md#extract-shared-test-helpers). Check the move list and downstream declarations before confirming. The CLI rejects an outdated plan and attempts rollback if installation fails.

## Changelist tests

With Version Control enabled, choose **Dependencies → Test changelist…** to [preview affected tests](../docs/ide/intellij.md#test-a-changelist). Use a matching CLI with `ide affected`. The plugin sends paths and before revisions of changed manifests and locks through a temporary file. It checks the confirmed selection again before launching explicit variants in the current checkout.

## Unresolved imports

Use [Add missing dependency with scpk](../docs/ide/intellij.md#add-a-dependency-for-an-unresolved-import) on an unresolved JVM import. `MissingDependencyTest` exercises duplicate source classes, a catalog-backed test dependency, cancellation, stale input and rollback with Maven disabled.

## Linkage diagnostics

Use the [local eviction demo](../benchmarks/linkage/README.md#reproduce-in-idea) to check **Show in Dependency Graph** and a class initialization failure. The [workflow](../docs/ide/intellij.md#investigate-a-jvm-linkage-error) needs a matching CLI. The plugin reads bytecode with the JDK and does not bundle MiMa.

## Preview release checklist

- Run the separate IntelliJ workflow on the proposed commit. Retain its verified ZIP. The CLI release workflow does not publish this plugin.
- Open a fresh copy of the fixture. Verify Scala SDK and bridge, sibling and Cats symbol navigation, **Compare**, and navigation from `release` through `shared` to `pins.yaml`.
- Edit the Cats version in `pins.yaml`, verify automatic reindexing, break and repair the YAML, add and remove a module, switch branches, run a terminal install and reopen the project. Check for repeated syncs and preserved user configurations.
- Run `util@jvm-2.13` tests. Cancel a long-running invocation while another checkout is active. Check safe mode, a missing executable, Maven disabled and an older CLI.
- Record exact platform, Scala plugin and CLI builds, used heap and reload latency. Review the verifier report before widening the supported range. Publishing requires a separate release decision.

## Verification record

The local macOS ARM64 run used JDK 25, IDEA 2026.3.2 (IU-263.9005.84), Scala 2026.3.845 and the development CLI built from this branch. In a separate graphical IDEA sandbox, a temporary startup check opened the fixture, showed the tool window, resolved `util.Greeting` and `cats.Functor`, saved an included pin change from 2.13.0 to 2.12.0, and resolved the same symbols against the changed JAR. The saved edit to reindexed symbol check took 2.87 seconds with 895 MiB of used IDE heap at the end. This is a single observation with a warm artifact cache, not a performance threshold. The scpk run configuration then passed the non-indexed Scala 2.13 test suite.

The sandbox had no POM. A read-only probe of `MavenIndicesManager.getCommonGavIndex().getVersions("org.typelevel", "cats-core_3")` returned an empty set even though the JAR was already available to scpk. The optional Maven adapter reads an already initialized local GAV index. It cannot guarantee completion for a new coordinate without local evidence. Group suggestions start at two characters. Version suggestions are local hints, with repository and compatibility checks left to scpk. No search request or index download runs on a keystroke. The automated IDEA tests run with Maven disabled. See the [XML importer comparison](../benchmarks/idea-libraries.md) for the earlier baseline.

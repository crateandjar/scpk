# IntelliJ IDEA

Choose the scpk plugin preview, generated project files or [BSP](/ide/bsp). Use one importer per checkout.

## Plugin preview

Build the plugin and CLI from the same checkout using the [plugin build instructions](https://github.com/crateandjar/scpk/blob/main/intellij/README.md). The preview has been tested with IDEA 2026.3.2 and Scala plugins 2026.3.34 and 2026.3.845.

1. Choose **Settings → Plugins → ⚙ → Install Plugin from Disk** and select the ZIP from `intellij/build/distributions/`.
2. Open a trusted workspace root. For the first import, use a fresh checkout or unlink an existing BSP project.
3. Open **View → Tool Windows → scpk**, choose **CLI…** and enter the absolute path to your matching scpk binary. Choose **Link project**. This can update the lock and download dependencies.

IDEA indexes each module's [primary variant](#cross-built-modules-ide-primary). In **Workspace**, use **Locate file** to select its module or select a different variant to compile, run, test or package. Use **Settings** to trace shared values and **Compare** to inspect variant differences. Use **Save** for an editable run configuration. **Dependencies** shows incoming and outgoing workspace dependencies and indexed libraries. **Runtime** monitors shared workers while visible.

Use Go to Declaration on `workspace:*` and catalog values in linked YAML files. Changes to known manifests, includes and the lock participate in IDEA's reload tracking. Saved catalog changes and module additions trigger another sync. Use **Reload** to retry manually. **Frozen lock** prevents sync from updating the lock.

Linking writes `.scpk/intellij-linked` after successful IDEA import. While the marker is present, terminal installs skip IDEA XML refresh and `scpk ide idea` refuses to generate files, even with `--force`. Existing XML files remain on disk. Choose **Unlink** before switching back to XML generation. If the plugin is unavailable, disable it and run `scpk ide unlink` in that checkout.

### Build, test and debug

In a linked project, **Build Project** and **Build Module** use incremental scpk compilation of the indexed JVM variants. IDEA's request determines whether to include tests. For explicit control use **Compile** or **Compile tests** in the scpk window. Open **Build** to follow tasks, jump to compiler diagnostics or stop the invocation. Rebuild, file-only compilation and mixed main-only and test requests are unsupported. Use `scpk clean` followed by a build if you need a clean compilation.

Use the scpk gutter icon beside a main method, test class, JUnit 4 method or literal Scala `test("…")` to choose **Run** or **Debug** and a JVM variant that includes that source. A shared source can offer several variants even though IDEA indexes one. For other entry points, save a run configuration and edit its arguments, for example `run app@jvm-3 --main app.Main -- hello` or `test app@jvm-3 --suite app.MainSuite --test greets --timeout 120`. Debug one variant at a time. IDEA opens a loopback debugger connection. Leave `--debug` off when using the Debug button.

The test console groups cases by target and suite. Double-click a failure with a known source location to jump to the assertion. **Rerun Failed scpk Cases** starts one invocation per failed target, suite and case, keeping the original filters, environment, JVM options and framework arguments. Case selection relies on the framework's support for test selectors. A missing match fails without retrying the entire suite. The CLI owns test working directories and locked classpaths. An explicit timeout includes time spent at breakpoints. The default test timeout is disabled while debugging.

| Operation | JVM | Scala.js and Scala Native |
| --- | --- | --- |
| Load projects and inspect targets | Yes | Rejected at manifest load pending [#46](https://github.com/crateandjar/scpk/issues/46) |
| Compile, test, debug, run and package through the plugin | Yes | Disabled |
| Index sources | Primary variant | No dedicated JS or Native toolchain |

Use the matching CLI for live events. Older models retain plain Run consoles. Update the CLI and reload before debugging or using delegated builds. Generated XML projects keep IDEA's own build settings.

### Runtime and worktrees

Open **Runtime** in a trusted project. The top pane shows [shared daemon totals](/cli/daemon#read-only-snapshot) and the last 30 CPU, RSS and heap samples. Each line scales to its own peak. Sampling runs every five seconds while visible, shares a stream across windows using the same CLI and daemon environment, and backs off on errors. Closing the last visible tab drops its history. Worker totals can include other projects on this machine.

Use **Refresh** to read the checkout inventory and [doctor](/cli/doctor) diagnostics. Select a worktree to see its path, recorded seed source and recent workers. A checkout with no visits still appears. **Reveal** opens it in your file manager. With Git enabled, use the native Git Worktrees action in the toolbar for switching and management.

### Compare a target across worktrees

In **Runtime**, select a sibling worktree and choose **Compare target…**. Pick an exact variant, including one IDEA doesn’t index. Both checkouts must be trusted in IDEA. A detached checkout is identified by its commit. For a workspace in a subdirectory, the plugin looks for the same relative directory in the sibling.

**Settings and requests** compares saved build settings, dependency requests and workspace-wide overrides. Check **Differences only** to narrow the list. **Selected versions and ordered classpath** shows the locked entries for the chosen scope and system. A minus marks the opened checkout and a plus marks its sibling. The numbers are classpath positions.

The plugin reads [offline snapshots](/cli/ide#read-one-target-offline) using the CLI from the opened project. It leaves both checkouts untouched. A missing variant stops comparison. Missing or stale locks still allow settings and request comparisons, and a system missing from either lock has no classpath comparison. Refresh the worktree inventory if a sibling moved or changed branches.

### Reuse compiler outputs

In IDEA’s native worktree creation dialog, select **Reuse scpk build outputs** to copy portable outputs from the source checkout. This is off by default. The new location must already be trusted. If the checkbox is unavailable or you used another Git client, open and trust the destination, select the source sibling in **Runtime** and choose **Reuse outputs…**. Review the source and destination paths before confirming. IDEA must trust the source checkout too. The destination is always the opened workspace.

Both routes use [worktree seed](/cli/worktree#existing-checkouts). Only reuse builds from trusted siblings. A busy or already-built checkout can still compile normally. Linking, the import marker and the IDE model belong to each checkout. If copied settings still point to the original checkout, use **Link project** in the new window.

### Explain a build decision

In **Build**, expand a compile or generator task and double-click **Build decision**. The explanation follows upstream and generator tasks from that invocation and shows how many source files Zinc compiled when that count is available. For example, edit a library source, build a consuming module and open its decision. You can see which library fingerprint changed even when Zinc compiled zero files in the consumer.

The plugin uses the [reasons recorded by scpk](/guide/build-and-test#why-did-this-compile-run). It can distinguish a cache hit from a missing output directory, a change in inputs or a skipped task after an upstream failure. Older event streams without reasons keep their usual task status.

## Explore dependencies

Select a variant and choose **Dependencies → Open graph**, or invoke **scpk Dependency Graph** from the source editor. Expand the tree with the arrow keys, search by name or choose **Used by** to follow reverse paths. Press Enter to open the declaration. **Affected tests** lists testable variants in the reverse dependency closure before you start a run.

Choose **Artifacts** for the selected variant, classpath and system. The [offline inventory](/cli/deps) keeps separate occurrences of a dependency because their children can differ. A missing publication can represent an ambiguous or POM-only node. **Why offline?** explains supported test runtime paths. Use **Ordered classpath** and **Compare** to see differences in order and membership.

A current v1 lock provides lists only. To record graph edges, run `scpk install --lock-graphs` and reload. A missing or stale lock provides declarations only. **Read lock** refreshes this view offline. Normal project sync can still restore dependencies.

### Investigate a JVM linkage error

After a JVM run or forked test reports `NoSuchMethodError` or `NoClassDefFoundError`, choose **Show in Dependency Graph** in the run console. If several test cases failed, choose one. The matching CLI records the launch classpath privately for that invocation. JAR inspection starts when you choose the action.

The graph selects the class owner on the ordered classpath for that variant and system. Compare the reported error with the selected method declarations and direct calls in the first stack frame. **Compare JAR…** checks which declarations from a local copy of the requested JAR are absent in the selected class. You supply the baseline. IDEA does not verify its provenance or download an evicted dependency.

Check the requesting paths separately. A version warning alone cannot establish which code failed. For a recorded eviction, open **Compatibility**, select an owner, then use **Open pin** or **Simulate…** to preview a change. Rerun the failure to verify a fix.

A changed lock, missing files or multiple definitions prevent reliable attribution. Reload and reproduce with the same classpath. For a class that failed to initialize, look for the original initializer exception. A scan can miss inherited methods, reflective calls or changes in class loading.

### Extract shared test helpers

Save all files. In **Dependencies → Open graph → Workspace**, select a dependency marked **→ tests** (`workspace:test`) and choose **Extract shared test helpers…**. The action also works in the **Used by** view. It extracts from the module that provides the helpers and rewrites its consumers across the workspace.

Review the new module, file moves, files kept in place, downstream YAML changes and warnings. [`scpk convert testkit`](/cli/convert#confirm-a-testkit-plan) uses naming and framework heuristics to keep concrete suites in their original module. Custom test frameworks can escape detection. Cancel if the selection looks wrong. Use the CLI's `--file` option for a manual selection.

Choose **Move files and install** to confirm. The plugin rechecks the preview, then scpk verifies the plan under the install lock before moving files. IDEA reloads the workspace after the attempt. If validation or installation fails, scpk attempts to undo the edits. Review any [rollback conflicts](/guide/dependencies#rollback) before retrying. Extraction requires a current lock, Frozen lock turned off and directly editable test dependencies.

### Test a changelist

Save your files and open **scpk → Dependencies → Test changelist…**. Pick an IDEA changelist or **Unversioned files**. The preview shows the exact command, the changed paths and a reason for each test target. It labels variants IDEA doesn't index. For example, editing a cross-built library's tests includes its other Scala versions and consumers of its test outputs (`workspace:test`). Ordinary library consumers are unaffected by that edit.

The [affected-target query](/cli/ide#preview-affected-tests) compares saved files with the selected before revisions. If ownership or the previous graph is uncertain, review the reason before choosing **Test full workspace**. An empty selection runs nothing. The plugin checks the selection again after confirmation.

Tests run against the saved checkout, including changes from other lists. A file split across lists is considered as a whole. The action requires IDEA's Version Control plugin.

### Add a dependency for an unresolved import

In a linked JVM project, place the caret on a simple Java or Scala import such as `import munit.FunSuite`. Open **Show Context Actions** (Alt+Enter) and choose **Add missing dependency with scpk…**. Wait for indexing to finish if the action is unavailable.

1. Choose a provider to preview. IDEA looks for the exact class in indexed sibling sources and imported JARs. Siblings and matching catalog or workspace declarations appear first. If two modules define the class, check which one you intend to depend on.
2. Check the file, coordinate, resolved version, scope and command in the preview. A test source uses `--test`. In a cross-build the fix targets the indexed JVM variant only. For example, the command may be `scpk add -F app --test --variant jvm-3 org.scalameta::munit:catalog --json`.
3. Choose **Add and install** to let [scpk add](/cli/add) edit the manifest and update the lock. The plugin rechecks the preview and reloads after the command finishes. It reports installation and rollback errors from scpk. Save modified build files before previewing and turn off **Frozen lock** to make changes.

The search works with Maven disabled and does not query remote repositories. If no local class matches, use the CLI with a known dependency. Wildcards, grouped imports, aliases and Java static imports are outside this preview.

### Complete and update versions

In a linked manifest, invoke completion on a dependency key or its version. Suggestions come from the workspace, catalogs, locked artifacts and, if available, IDEA's existing local Maven index. Completion never starts a repository search. A local suggestion can be unavailable for another consumer or system.

1. Choose **Updates → Check now** to query configured repositories. **Daily** repeats the check every 24 hours while the project stays open. Open a version owner to see the inspection in YAML.
2. Select a pin. **Versions** requests compatible alternatives from scpk. The latest version can fall outside the compatibility policy. For a managed dependency, inspect the consuming variants' BOM imports.
3. Save your build files. Select one or more owners and choose **Preview** to review exact versions and all consumers. Turn off **Frozen lock** to enable updates.
4. Choose **Apply and install** to revalidate the preview and run one [guarded update](/cli/update#targeted-updates). scpk owns installation and rollback. If your workspace changed, reload and preview again.

## Native `.idea/` generation (`scpk ide idea`)

```bash
scpk ide idea
```

This writes:
- `.idea/modules.xml` (preserving any non-scpk modules already listed)
- `.idea/modules/<module>.iml` (one IntelliJ module per scpk module)
- `.idea/libraries/scpk__*.xml` (Scala SDKs and shared project libraries)
- `.idea/scala_compiler.xml` (compiler profiles, stripping scpk's SemanticDB flags)
- `.idea/compiler.xml` (per-module `javacOptions` and bytecode target level when configured, removing obsolete `.idea/compiler.xml` if none remain)
- `.idea/misc.xml` (project JDK, only when missing, marked as scpk-owned, or `--force` is passed)

When scpk manages the module list and all IntelliJ modules, it writes each dependency's JAR paths and scope into every `.iml` that uses it. For example, if `app` depends on `util`, adding a compile dependency to `util` updates both module files. IntelliJ can reload the changed files while the project stays open. The modules share the same cached JARs.

Scala SDKs remain project libraries. If the project includes an unmanaged module or module list, scpk also keeps dependencies as project libraries so existing references continue to work.

IntelliJ compiles into `.scpk/idea-out/<variant>/`, isolated from CLI builds in `.scpk/out/`.

## Cross-built modules (`ide.primary`)

IntelliJ IDEA modules cannot share the same content root across multiple Scala versions at once. By default, `scpk ide idea` picks each module's **first variant** (the first Scala version listed). Override this per module with `ide.primary`:

```yaml
# modules/core/scpk.yaml
scala: ['3.9.0', '2.13.18']

ide:
  primary: '2.13'
```

## Ownership & auto-refresh

`scpk` marks every file it creates with an XML marker and records the generated file list in `.scpk/idea-out/generated`:
- Existing `.idea/` files not created by `scpk` are left untouched with a warning unless you pass `--force`.
- Obsolete `.iml` and `libraries/scpk__*.xml` files from removed modules or dependencies are cleaned up automatically.

After you run `scpk ide idea` once, each non-frozen `scpk install` refreshes the generated files using cached source JARs. To enable generation from the first install, set `ide.idea: true` in `scpk.yaml` for a single-module project or `scpk-workspace.yaml` for a workspace.

IntelliJ detects these changes through its filesystem refresh. If a new dependency doesn't appear in import completion, try **File → Reload All from Disk** and wait for indexing to finish. If the dependency is still missing, reopen the project.

::: info Current Limitations
- Native IntelliJ modules share a dependency list between main and test sources. If the locked classpaths select different versions of a library, IntelliJ tests can see both and load the main version first. Use `scpk test` or run tests through [BSP](/ide/bsp) to use the locked test classpath.
- Non-primary upstream variants fall back to module libraries pointing at `.scpk/out/<id>/classes`.
- Interactive verification inside a live IntelliJ IDEA GUI session remains manual (`#49`).
:::

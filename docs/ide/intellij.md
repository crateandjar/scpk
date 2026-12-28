# IntelliJ IDEA

`scpk` can populate native IntelliJ IDEA project files directly into `.idea/`—or integrate over [BSP](/ide/bsp).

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

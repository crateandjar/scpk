# Compiling, Testing & Running

## Compiling (`scpk compile`)

`scpk compile` ensures `scpk-lock.yaml` is installed (updating it if stale unless `--frozen` or `CI=true`), then compiles variants in topological dependency order:

```bash
scpk compile                 # compile all main sources
scpk compile --tests         # also compile test sources
scpk compile core@jvm-3      # compile a specific variant (and its upstream deps)
```

### Java-only modules

Set `scala: none` in `scpk.yaml` to compile main and test sources with javac and Zinc's incremental analysis.

```yaml
name: app
scala: none
release: 17
javacOptions: [-Xlint:all]
```

The worker uses its own Zinc and Scala libraries. They stay off your project's compile, runtime and package classpaths. Java code that uses Scala APIs needs the corresponding library as a direct or transitive dependency.

A Java-only module accepts `.java` sources. For a mixed Java and Scala module, select a Scala version. That module keeps its Scala toolchain even when all its current sources are Java. Changing an unrelated module's Scala version leaves Java outputs up to date.

### Zero-JVM no-op detection

Before touching a JVM, scpk computes a SHA-256 fingerprint for each main or test compile from the toolchain, compiler options and their workspace inputs, source paths and contents, ordered classpath and upstream fingerprints.

If the fingerprint matches the previous successful compile and the classes directory exists, scpk skips the worker. It still synchronizes resources. The main key lives at `.scpk/out/<variant>/fingerprint` and the test key at `test-fingerprint` in the same directory.

### Why did this compile run?

Run `scpk compile --json` and inspect `tasks[].reasons`. For a completed run, look at the `task.end` events in `.scpk/runs/latest.ndjson` before the next command replaces it.

```json
{
  "task": "app@jvm-3#compile",
  "status": "ok",
  "durationMs": 17,
  "compiledSources": 0,
  "reasons": [{ "kind": "upstreamChanged", "task": "core@jvm-3#compile" }]
}
```

Here an upstream fingerprint changed. Look up the named task in the same run for its own reasons. Zinc can still decide that no source files need recompiling. A `cacheHit` skips that compiler check entirely. An `upstreamFailed` task prevented the dependent task from running.

- `sourcesChanged`, `optionsChanged`, `classpathChanged` and `toolchainChanged` identify groups of inputs. A `generatedSourcesChanged` reason names the producing generator. A generator can run and produce identical sources, leaving compilation up to date.
- `missingOutput` means the output directory was absent. The compile check does not inspect individual class files.
- `noFingerprint` means scpk could not read a previous successful key. With `historyUnavailable`, scpk lacks reliable details, for example after switching from an older CLI. Neither identifies a changed input.

After a successful compile, scpk saves one set of group digests and related task IDs beside the key in `fingerprint.inputs.json` or `test-fingerprint.inputs.json`. These files contain no source text, compiler arguments or environment values. They are optional and only used to explain misses.

### Incremental compilation with Zinc

Changed variants compile via Zinc `2.1.0` inside `compile-worker` (running on the shared daemon outside CI, or in a foreground worker with `--no-daemon` / `CI=true`). Outputs go to:

- `.scpk/out/<variant>/classes`
- `.scpk/out/<variant>/test-classes`
- `.scpk/out/<variant>/analysis.zip`

For Scala 3, scpk sets `-sourceroot` to the workspace root so source paths stay consistent across directories and worker modes. To choose a different root, set `scalacOptions: [-sourceroot, src]`. Relative paths for this option resolve from the workspace root. The same setting controls the paths recorded in SemanticDB when enabled.

### Scala JVM pipelining

For a chain of Scala modules, try a build with pipelining enabled:

```bash
SCPK_PIPELINING=1 scpk compile
```

A dependent Scala compiler can start as soon as Zinc produces the upstream API, while the upstream compiler finishes generating bytecode. The build still waits for all required compiles to succeed before it runs tests, packages code or marks dependent outputs reusable. A late error can cancel work that has already started.

This opt-in applies to Scala-only JVM main sources on both sides of an edge, with Scala **3.9.0**, at least two compile slots, and no main generators, compiler plugins or custom pickle options on those targets. Other tasks use completed outputs, including Java, mixed Scala/Java, test compilation and bytecode-consuming generators. Zinc can also decline early output, for example when a macro needs bytecode. Partial recompiles and cache hits use the normal completed classes.

On a six-module chain, clean foreground builds averaged 3.89 s with pipelining and 5.03 s without. Peak memory rose about 15%. Small edits saw little change and unchanged builds took about 1 ms longer. Leave the variable unset to disable pipelining. Changing it alone leaves the no-op check intact.

### Packaging JVM artifacts

Run [`scpk package`](/cli/package) to compile and package each selected JVM variant. For example, `scpk package core --sources --output-dir dist` writes the binary and source JARs for every Scala version of `core` into `dist/`.

For one self-contained JAR, use [`scpk package app --assembly -o dist/app.jar`](/cli/package#fat-jars) and run `java -jar dist/app.jar` with a compatible Java runtime.

To deploy one application as a directory, run `scpk package app --app --output-dir dist`. Copy the directory to a machine with Java and run `dist/bin/app` or `dist/bin/app.bat`. See [runnable applications](/cli/package#runnable-applications) for targeting a different system.

### Code & resource generators (`generators:`)

Declare [generators](/configuration/module#generators-generatordef) in `scpk.yaml` to produce sources or resources before compilation. Use `run` for an external command or `tool` for a Maven tool. scpk locks tool dependencies under `boot` and can reuse a Leyden AOT cache on JDK 25 and later.

When a module or its dependents compile, scpk checks the generator configuration, inputs, locked artifacts and upstream resources in Rust. A cache hit skips the command and its JVM. Set `cache: false` for a generator that must run on every build.

The generator writes a complete tree to `${outDir}`. On success, scpk replaces each changed file atomically, preserves unchanged files and removes stale outputs. The generated directories appear in Metals, IntelliJ and BSP.

## Testing (`scpk test`)

`scpk test` compiles main and test sources and runs each selected variant's tests in a **forked JVM** with the module directory as its working directory by default (set `testWorkingDir: workspace` in `scpk-workspace.yaml` or `scpk.yaml` to run in the workspace root, matching sbt's `Test / fork := false` default):

```bash
scpk test                              # run all tests across the workspace
scpk test core -t "parses semver"      # run tests with a specific test name
scpk test --suite "*LockfileSuite"     # filter suites by glob (repeatable)
scpk test --suite-parallelism 4        # run up to 4 suites concurrently inside each test JVM
scpk test -- -o "*integration*"        # pass arguments through to the test framework
scpk test --timeout 120                # kill a variant's test JVM after 120s (default: 1800s; 0 disables)
```

### Suite parallelism and framework arguments

By default, suites inside a variant's test JVM run sequentially (`testParallelism: 1`). To run suites concurrently inside one JVM (for example, Weaver integration suites sharing a `GlobalResource`), set `testParallelism` in `scpk.yaml` (or override it per run with `--suite-parallelism <N>`, forced to `1` under `--debug`):

```yaml
testParallelism: 4
```

When multiple suites run concurrently in one JVM, `scpk` buffers each suite's framework logs and task-thread `System.out`/`System.err` output until the suite finishes (or times out) so concurrent output does not interleave; output from framework-owned background threads streams line-by-line without merging partial lines across threads. Extra arguments after `--` are passed to each matched `sbt.testing.Framework` runner (e.g. Weaver's `-o` filter or custom `weaver.Arguments` flags; use `--suite` to target a single framework if a module mixes frameworks).

### Supported test frameworks

The plain-Java `test-runner` discovers and runs any `sbt.testing.Framework` on the test classpath without dragging a Scala version onto it. Auto-detected frameworks:

- MUnit (`munit.Framework`)
- ScalaTest (`org.scalatest.tools.Framework`)
- Weaver (`weaver.framework.CatsEffect`) — preserves `GlobalResource` objects when `--suite` selects at least one Weaver suite, translates `-t/--test` to `-o *.<name>` when `-o`/`--only` is not passed, and extracts `SourceLocation` from failed expectations
- ZIO Test (`zio.test.sbt.ZTestFramework`)
- uTest (`utest.runner.Framework`)
- Specs2 (`org.specs2.runner.Specs2Framework`)
- ScalaCheck (`org.scalacheck.ScalaCheckFramework`)
- JUnit 4 via `junit-interface` (`com.novocode.junit.JUnitFramework`)

JUnit XML reports are written to `.scpk/out/<variant>/test-reports/junit.xml`. If `--suite` or `-t/--test` is specified and matches zero executed tests, `scpk test` exits with a failure.

## Running (`scpk run`)

`scpk run` compiles the target variant and its runtime dependencies, shuts down any foreground compile worker handle, and executes `java` (via `exec` on Unix) in **your current working directory** (not the module directory and not `-C`'s directory), passing stdout/stderr/exit code directly through:

```bash
scpk run app -- --port 8080
scpk run app@jvm-2.13 --main com.example.Worker -- --once
```

In a single-module project (or a workspace with one module and one variant), `<target>` may be omitted:

```bash
scpk run -- arg1 arg2
```

JVM flags (`jvmOptions:`) and environment variables (`env:`) configured on the module or variant apply to `scpk run`, `scpk test`, and `scpk console`.

## Interactive REPL (`scpk console`)

`scpk console` compiles a JVM Scala variant (and its upstream workspace dependencies), shuts down any foreground compile worker handle, and launches an interactive Scala REPL (`dotty.tools.repl.Main` for Scala 3, `scala.tools.nsc.MainGenericRunner` for Scala 2) in **your current working directory** with the variant's `scalacOptions`, compiler plugins, and release target:

```bash
scpk console                      # single-module, single-variant project
scpk console app                  # multi-module workspace
scpk console util@jvm-2.13        # specific cross-built variant
scpk console app --tests          # include test classes, test resources, and testDependencies
scpk console app -- -color:never  # pass extra arguments to the Scala REPL
```

Java-only variants (`scala: none`) cannot start a Scala REPL.

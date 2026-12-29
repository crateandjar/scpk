# Migrating sbt plugins

Start with the checks your CI runs. [Importing sbt](/cli/import) captures evaluated settings, but an imported compiler flag tells you little about what `tlCi*`, a command alias or a custom task did before a release.

1. Run `scpk import sbt --dry-run`. Compare its warnings with `project/plugins.sbt`, enabled plugins, custom tasks and the checked-in workflows. Record which modules, Scala versions and platforms each check covers.
2. Move compiler flags and plugins into the manifests. Use [generators](/guide/build-and-test#code-resource-generators-generators) for files needed **before** compilation. Keep formatting, checks on compiled outputs and site builds in scripts run by mise or a Nix development shell.
3. Run the old and new checks on the same commit. Introduce a failing example for each required check. Keep the old job until the new one catches it. In particular, scpk currently builds JVM variants only. Keep Scala.js and Native jobs for cross-platform libraries.

## What can move today?

| sbt task or plugin | Migration path |
| --- | --- |
| sbt-native-packager | Compare [app directories, Jib, jpackage and nFPM](/guide/delivery#migrating-from-sbt-native-packager) with the existing archive, image and installer jobs. |
| sbt-scalafmt, sbt-java-formatter, sbt-header | Use [Scalafmt](https://scalameta.org/scalafmt/docs/installation.html), [google-java-format](https://github.com/google/google-java-format) or the formatter your build used, and a header checker such as [SkyWalking Eyes](https://github.com/apache/skywalking-eyes). Compare file selection, dialects and header templates. |
| sbt-tpolecat, Typelevel settings, WartRemover | Review imported flags and `compilerPlugins` per Scala version. Preserve CI-only fatal warnings explicitly. |
| sbt-scalafix, typelevel-scalafix | Run syntax-only rules directly. For semantic rules use [compiled outputs](#semantic-scalafix) and supply custom rule JARs separately. |
| sbt-buildinfo, ScalaPB, Smithy4s, custom boilerplate | Use a script or JVM main under `generators:`. Declare inputs, outputs and version-specific differences. Port any code that reads sbt settings. |
| sbt-updates, dependencyTree, evicted | Use [outdated](/cli/outdated), [update](/cli/update), [deps](/cli/deps), [why](/cli/why) and `policy.versionConflicts`. Compare eviction policies. |
| sbt-explicit-dependencies | Keep the existing unused and undeclared checks for now. `scpk deps --locked --json` shows requests and selected dependencies. It cannot tell which dependencies the code used. [#345](https://github.com/crateandjar/scpk/issues/345) tracks Zinc evidence and [#358](https://github.com/crateandjar/scpk/issues/358) tracks advisory reports. |
| sbt-mdoc, sbt-typelevel-site, unidoc | [Run mdoc and Scaladoc](#documentation). Port site rendering, API aggregation and deployment separately. |
| sbt-mima, sbt-tasty-mima, sbt-ci-release | [Compare thin JARs](#binary-compatibility) with the MiMa CLI. Retain release jobs for filters, baseline selection, TASTy checks, signing and publishing until you have replacements. |
| sbt-jmh, sbt-scoverage, sbt-doctest | Keep the jobs or port the harness generation, instrumentation and test generation respectively. Running the standard test suite alone skips those steps. |

## Running external tools

Pin the JDK and command-line tools in your development environment. Put the same commands in CI and local scripts. For example, with `scalafmt` and `scpk` on PATH, a project with sources under `core` can use this `mise.toml` fragment.

```toml
[tasks.format]
run = "scalafmt core"

[tasks.check]
run = """
scalafmt --test core
scpk ci
"""
```

With Nix, expose the tools in a dev shell and run the same commands there. For JVM tools, the examples below use Coursier (`cs`) with exact versions. Those downloads use Coursier's repository settings and **aren't covered by scpk-lock.yaml**. For a tool you want locked with the workspace, see the mdoc module below. The [shared daemon](/guide/daemon) keeps Zinc warm. External tools run in their own processes.

Run the shell examples from the workspace root on macOS or Linux with a JDK, `scpk`, `cs` and `jq` on PATH. They assume a Scala 3.9.0 module named `core` and a current lockfile. Run `scpk install` after changing manifests. Use `set -eu` in scripts so a failed build or classpath lookup stops the check.

## Semantic Scalafix

Set `ide: {semanticdb: true}` in `scpk-workspace.yaml` (single-module projects use `scpk.yaml`). For [RemoveUnused](https://scalacenter.github.io/scalafix/docs/rules/RemoveUnused.html), enable unused warnings in the module, for example `scalacOptions: [-Wunused:imports]` on Scala 3.9.0.

```bash
set -eu
v=core@jvm-3
scpk compile "$v" --tests --frozen
out=$(scpk config "$v" --json | jq -er '.[0].outDir')
classes="$PWD/$out/classes"
cp=$(scpk classpath "$v" --kind compile --frozen)

cs launch ch.epfl.scala:scalafix-cli_3.9.0:0.14.10 -M scalafix.cli.Cli -- \
  --check --rules RemoveUnused --scala-version 3.9.0 \
  --scalac-options=-Wunused:imports --sourceroot "$PWD" \
  --semanticdb-targetroots "$classes" --classpath "$classes:$cp" \
  core/src/main/scala
```

[Scalafix](https://scalacenter.github.io/scalafix/docs/users/installation) looks for `META-INF/semanticdb` under the target root. Pass the classes directory because packaging excludes SemanticDB. Match the actual compiler options and source root, including any Scala 3 `-sourceroot` override. Omit `--check` to rewrite files locally, then recompile before running another semantic check.

- **Tests** need a second invocation. Use `core/src/test/scala`, target root `$PWD/$out/test-classes` and classpath `$PWD/$out/test-classes:$classes:$test_cp` where `test_cp=$(scpk classpath "$v" --kind test-compile --frozen)`.
- **Custom rules** belong on `--tool-classpath`. For example, set `rules=$(cs fetch --classpath org.typelevel:typelevel-scalafix_2.13:0.6.0)` and replace `--rules RemoveUnused` with `--tool-classpath "$rules" --rules TypelevelAs`. The rule artifact targets the rule engine. Check [which rules support Scala 3](https://github.com/typelevel/typelevel-scalafix#scala-compatibility).
- **Cross-builds** need a compatible CLI for each Scala line. Read `scala.full`, `sources`, `testSources` and `outDir` from [config](/cli/config). Select existing, hand-written Scala files for that variant. Check shared sources on each supported line, but choose one writer for rewrites. Exclude generated files.

## Documentation

### Executable Markdown

For a multi-module build, add `manual` to the workspace's `modules` and create `manual/scpk.yaml`. This [mdoc](https://scalameta.org/mdoc/docs/installation.html) runner needs no wrapper source. Pin the Scala compiler used by mdoc to match the project. In this example the default compiler from mdoc 2.10.0 was 3.3.9 and failed to load the 3.9.0 library.

```yaml
scala: 3.9.0
mainClass: mdoc.Main
dependencies:
  core: workspace:*
  org.scalameta::mdoc: 2.10.0
  org.scala-lang::scala3-compiler: 3.9.0
```

Put a Markdown file with a `scala mdoc` fence referencing a public member of `core` in `guide/`. Pass the example classpath explicitly. Here it includes the runner's libraries as well as `core`. For strict examples, use a separate module containing only the dependencies readers should need and pass its compiled classpath instead.

```bash
set -eu
scpk install
cp=$(scpk classpath manual --kind runtime --frozen)
scpk run manual --frozen -- --in guide --out rendered --classpath "$cp"
```

Add `--watch` after the separator for repeated Markdown edits. Rebuild and restart when the compiled library or classpath changes. Feed `rendered/` to your site generator. For [sbt-typelevel-site](https://typelevel.org/sbt-typelevel/site.html), reproduce the Laika theme, substitutions, API links, redirects and Pages workflow. A JVM module calling [Laika](https://typelevel.org/Laika/latest/01-about-laika/01-features.html) can preserve Laika-specific markup.

### API docs

Use the matching [Scaladoc](https://docs.scala-lang.org/overviews/scaladoc/generate.html) for each Scala line. For Scala 3, point it at the compiled directory containing TASTy files. This example creates a fresh directory under `build/` on each run so an earlier build cannot mask a failure. Verify an expected public symbol appears in the generated HTML.

```bash
set -eu
v=core@jvm-3
scpk compile "$v" --frozen
out=$(scpk config "$v" --json | jq -er '.[0].outDir')
cp=$(scpk classpath "$v" --kind compile --frozen)
mkdir -p build
api=$(mktemp -d "$PWD/build/api.XXXXXX")
cs launch org.scala-lang:scaladoc_3:3.9.0 -M dotty.tools.scaladoc.Main -- \
  -d "$api" -classpath "$cp" "$PWD/$out/classes"
test -s "$api/index.html"
echo "API docs written to $api"
```

Scala 2 Scaladoc takes source files instead. For unidoc, select public modules on one compatible Scala line and verify cross-module links. Publishing a documentation artifact is a separate step.

## Binary compatibility

For a simple backward check, supply the actual previous release as `previous.jar`. Match the organization, published artifact name, Scala binary suffix and platform. Compare the published surface using a [thin JAR](/cli/package).

```bash
set -eu
v=core@jvm-3
scpk package "$v" --frozen -o current.jar
cp=$(scpk classpath "$v" --kind compile --frozen)
cs launch com.typesafe:mima-cli_3:1.2.1 -- -b -cp "$cp" previous.jar current.jar
```

[MiMa](https://github.com/scala-garden/mima#cli) returns a failure for binary breaks. This example assumes the same dependency classpath suffices for both releases. Compare every baseline required by your release policy. The CLI won't apply sbt's Scala problem filters. Scala 3 libraries also need [TASTy-MiMa](https://github.com/scalacenter/tasty-mima). Automatic release checks are [planned in #54](https://github.com/crateandjar/scpk/issues/54).

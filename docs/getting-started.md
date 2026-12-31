# Getting Started

::: warning Experimental release
For Linux or macOS, [install the v0.0.1 bootstrap binary](https://github.com/crateandjar/scpk#install-a-release) and skip to step 2. To try the latest changes, build from source below.
:::

## Prerequisites

- **JDK 17 or newer (JDK 25+ _strongly_ recommended)** scpk uses AOT caching on java 25+ to speed things up significantly. See [configuring Java](/guide/java).

## 1. Build and install locally

On macOS or Linux, run these commands from the scpk checkout with mise 2026.12.13 or newer.

```bash
mise install
mise run build-local
export PATH="$HOME/.local/share/scpk/local/bin:$PATH"
```

The optimized binary includes the compile worker and test runner. You can use it outside the checkout. To enable it per project, follow the [one-time mise link instructions](https://github.com/crateandjar/scpk#try-it-from-a-checkout). Rebuild with `mise run build-local` whenever you want to try newer code.

Change to the directory where you want to create your project.

## 2. Start a new project

Initialize a project with `scpk init` (even works offline):

```bash
scpk init hello && cd hello
```

Instead of a `project/` directory or a Scala meta-build to compile, `scpk` gives you one small, static `scpk.yaml` alongside standard `src/main/scala` and `src/test/scala` directories:

```yaml
scala: 3.9.0
mainClass: hello.Main

# dependencies:
#   org.typelevel::cats-core: 2.13.0   # `::` adds the Scala suffix (cats-core_3)

testDependencies:
  org.scalameta::munit: 1.2.1
```

Now run the app and its tests:

```bash
scpk run -- you
scpk test
```

A few things happen here that are different from traditional Scala build tools:

- **Universal `scpk-lock.yaml`**: On the first run, `scpk` resolves the entire dependency graph across Linux, macOS, and Windows at once, writing exact coordinates and SHA-256 digests to `scpk-lock.yaml`. Your full transitive classpath is visible in git diffs, and `scpk ci` restores those JARs in pure Rust without needing a resolver.
- **No-op compiles touch zero JVMs**: Before waking up Zinc, the Rust CLI hashes your inputs. If nothing changed, `scpk compile` returns immediately without starting or messaging a JVM.
- **One shared compiler daemon**: Instead of leaving a heavy per-project server running for every repo or git worktree, `scpk` shares a single idle-reaping Zinc daemon per toolchain across checkouts (see `scpk daemon ls`)—and `scpk ci` runs completely foreground-only.

## 3. Inspect your build right from the CLI

Because configuration and lock state are static data, inspecting dependencies and resolved settings takes milliseconds:

```bash
# See why a library landed on your classpath
scpk why munit

# Print the exact compile or test-runtime classpath
scpk classpath hello@jvm-3 --kind test-runtime

# Print the fully resolved YAML configuration
scpk config
```

## 4. Grow into a multi-module workspace when ready

Starting with a single `scpk.yaml` doesn't lock you in. When you need another module, convert the project in place:

```bash
scpk convert workspace
```

This moves `scpk.yaml` and `src/` into `modules/hello/` and extracts workspace settings into `scpk-workspace.yaml`—while keeping your variant IDs (`hello@jvm-3`) and `scpk-lock.yaml` valid.

Add a library module and wire them together with `workspace:*`:

```bash
scpk init modules/core --scala 3.9.0
```

```yaml
# modules/hello/scpk.yaml
dependencies:
  core: workspace:*
```

```bash
scpk ls
scpk graph
```

## Next steps

- Understand [Workspaces & Modules](/guide/workspaces) and [Dependencies, Catalogs & BOMs](/guide/dependencies)
- Set up your editor in [IDE Overview](/ide/) (Metals, IntelliJ IDEA, or BSP) or [AI Agents & MCP](/ide/mcp)
- Check [Current Status & Roadmap](/status) to see what is implemented vs. still on the roadmap

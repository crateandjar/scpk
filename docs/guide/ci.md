# CI & Reporting

`scpk ci` is the single-command entrypoint for continuous integration.

## What `scpk ci` does

```bash
scpk ci
```

1. **Always runs `--frozen`**: fails immediately if `scpk-lock.yaml` is missing or out of date (naming the stale variants).
2. **Never uses the shared daemon**: runs a foreground worker so no background JVM outlives the job.
3. **Never touches IDE files**: leaves `.metals/`, `.idea/`, and `.bsp/` untouched.
4. **Compiles and tests**: builds every selected variant with `--tests` and runs its tests in one consolidated run.
5. **Zero resolver / `cs` needed**: when `scpk-lock.yaml` is up to date, CI only needs a JDK 17+ and the `scpk` binary.

You can narrow a CI run with `-F` (for example `-F '...[origin/main]'`) or adjust the per-variant test timeout with `--timeout <SECS>` (`0` disables the timeout).

## Output modes & reporters

Each build writes an event log to `.scpk/runs/<run-id>.ndjson`. This includes `compile`, `test`, `ci` and the compile phase of `run`, `console` and `--print-command` previews. Once the build finishes, scpk atomically replaces `.scpk/runs/latest.ndjson` with the completed log, including failed builds. For launched programs and REPLs the log records compilation only. The child owns stdout and supplies its own exit status.

| Mode | When active | Behavior |
|---|---|---|
| `Text` | Default | Interactive/plain progress summary on stderr |
| `Github` | `GITHUB_ACTIONS=true` (without `--json`) | Emits `::group::`, up to 10 `::error` and 10 `::warning` annotations, and a Markdown summary table to `$GITHUB_STEP_SUMMARY` |
| `Json` | `--json` global flag | Emits exactly one JSON summary document on stdout; errors use a structured JSON envelope |

JUnit XML test reports are written to `.scpk/out/<variant>/test-reports/junit.xml` for every tested variant.

## Caching dependencies and CLI tools

[`jdx/mise-action`](https://github.com/jdx/mise-action) installs and caches tools such as the JDK, `scpk` and the Coursier CLI (`cs`). A tool can download more JARs when it runs. For example, `cs launch` downloads Scalafmt and its dependencies into the same [Coursier cache](https://get-coursier.io/docs/cache) that `scpk` uses for application dependencies by default.

- **Locally**, keep the shared cache so projects and tools can reuse the same JARs.
- **In a single CI job**, start with one shared JAR cache. On Linux the usual location is `~/.cache/coursier/v1`.
- **In separate jobs**, give each job its own `COURSIER_CACHE` directory and cache key. A formatting job can then skip downloading the application's dependency archive. If a standalone formatter already bundles everything it needs, skip the formatter's JAR cache entirely.

The [lockfile](/guide/lockfile) tells `scpk` which artifacts the application needs. **Never delete files from a shared cache just because they're absent from one project's lockfile.** Another project or CLI tool may still need them.

## Transfer only locked dependencies

A cache key determines which archive the runner retrieves. If an older archive contains several versions of a library, saving the whole directory can carry unused versions into the next build. [`scpk cache export`](/cli/cache#transfer-locked-dependencies) selects just the workspace's locked dependencies, including compiler boot files, for the target system.

This GitLab CI job assumes the runner already provides scpk and a compatible JDK. GitLab restores the directory before running the script and saves it after the job succeeds. Its own lockfile-based key works without a planning step.

```yaml
test:
  cache:
    key:
      prefix: scpk-deps-v1-linux-x86_64
      files:
        - scpk-lock.yaml
    paths:
      - dependency-cache/
  script:
    - scpk cache restore --from dependency-cache
    - scpk ci
    - scpk cache export --to dependency-cache
```

Adjust the prefix for your runner's system. If your CI service lets you compute the key before downloading the cache, you can use the `fingerprint` field from `scpk cache plan --json`. The service handles transfer, compression, fallback policy and storage.

## Example GitHub Actions workflow

This Linux example runs a JVM-based Scalafmt check and `scpk ci` independently. For a build-only workflow, omit the `format` job and the `coursier` tool. The build uses [mise's GitHub backend](https://mise.jdx.dev/dev-tools/backends/github.html) to install the static Linux release of `scpk`.

```toml
# mise.toml
[tools]
java = "25"
coursier = { version = "2.1.27", matching = "-sdk.zip" }
"github:crateandjar/scpk" = { version = "0.0.2", libc = "musl" }
```

The [`matching` filter](https://mise.jdx.dev/dev-tools/backends/github.html#matching) selects the native `cs` launcher on Linux and macOS (x64 and ARM64). On Linux x64 this avoids downloading a second JVM. The Scalafmt command below still uses the JDK.

Coursier 2.1.27's native x64 builds require CPU features including AVX2. On Apple Silicon, run mise as ARM64 so it selects the native ARM64 build.

Run `mise lock --platform linux-x64` (include any other systems you use) and commit `mise.lock` and `scpk-lock.yaml`. Match `SCALAFMT_VERSION` to the version in your `.scalafmt.conf`.

```yaml
# .github/workflows/ci.yml
name: ci
on: [pull_request, push]
permissions:
  contents: read

jobs:
  format:
    runs-on: ubuntu-24.04
    env:
      SCALAFMT_VERSION: '3.11.5'
    steps:
      - uses: actions/checkout@v7
      - uses: coursier/cache-action@v9
        with:
          path: ${{ runner.temp }}/coursier-format
          extraFiles: .scalafmt.conf
          extraKey: ${{ env.SCALAFMT_VERSION }}
          disableFallback: true
      - uses: jdx/mise-action@v5
        with:
          install_args: java coursier
      - run: cs launch "org.scalameta:scalafmt-cli_2.13:$SCALAFMT_VERSION" -- --test

  test:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v7
        with:
          fetch-depth: 0 # needed if using -F '...[origin/main]'
      - uses: jdx/mise-action@v5
        with:
          install_args: java github:crateandjar/scpk
      - id: scpk
        run: |
          version=$(scpk --version)
          echo "version=${version#scpk }" >> "$GITHUB_OUTPUT"
      - uses: actions/cache@v6
        with:
          path: ${{ runner.temp }}/coursier-app
          key: scpk-app-v1-${{ runner.os }}-${{ runner.arch }}-${{ steps.scpk.outputs.version }}-${{ hashFiles('scpk-lock.yaml') }}
          restore-keys: |
            scpk-app-v1-${{ runner.os }}-${{ runner.arch }}-
      - run: scpk ci
        env:
          COURSIER_CACHE: ${{ runner.temp }}/coursier-app
```

### Choosing a restore policy

Each job lists only its own tools in `install_args` and invokes them directly. By default, `mise run` can install other missing tools from the same configuration.

**Formatting.** [`coursier/cache-action`](https://github.com/coursier/cache-action#how-cache-keys-work) sets `COURSIER_CACHE` from `path` for subsequent steps. Running it before mise also covers tools that fetch JARs during installation. The key includes the job ID, formatter version and configuration. With fallback disabled, a version change starts with an empty directory on a fresh runner. `extraFiles` hashes file contents for the key. It doesn't select which JARs to save.

**Application.** The key includes the application lockfile and the scpk version, which pins [helper dependencies](/guide/lockfile#what-belongs-in-the-lockfile). Changing a formatter pin alone leaves this key intact. The `scpk-app-v1-` prefix limits fallback to earlier application caches for the same OS and architecture. After a lockfile change, `scpk ci` can reuse unchanged JARs and fetch missing ones. The next archive may still contain old versions. If restore time grows, bump the prefix in both `key` and `restore-keys` to start fresh, or remove `restore-keys` for exact matches only.

Measure restore and save time against a cold build. If you also cache `~/.cache/scpk/aot` and `~/.cache/scpk/helpers`, keep them in the build job and key them by OS, architecture, JDK build and scpk version.

# scpk for IntelliJ IDEA

This local preview pairs the plugin with the scpk binary from the same checkout. It targets IntelliJ IDEA 2026.3 (build 263). The tested pair is IDEA 2026.3.2 with the Scala plugin 2026.3.845. Enable Java, Scala, YAML and JSON support. Maven integration is optional.

## Build and test

Use a JDK 25 environment. From the repository root, prepare the JVM helpers and build the Rust binary before running the Gradle tests.

```sh
scripts/ensure-helpers.sh
mise exec -- cargo build --locked -p scpk
cd intellij
./gradlew test buildPlugin verifyPluginProjectConfiguration verifyPlugin
```

Gradle downloads the platform and Scala plugin by default. To reuse local installations, set these variables before starting Gradle. Adjust both paths to your installation.

```sh
export IDEA_HOME="$HOME/Applications/IntelliJ IDEA.app/Contents"
export SCALA_PLUGIN="$HOME/Library/Application Support/JetBrains/IntelliJIdea2026.3/plugins/Scala"
```

Use `./gradlew runIde` for a sandbox. The platform test imports a temporary copy of the app fixture with `../target/debug/scpk`, changes a shared version, checks the updated module classpath, breaks and repairs YAML, and checks navigation and saved run configurations. It uses an isolated daemon directory. Initial dependency resolution and verification can require network access.

## Try the plugin

1. In IDEA, open **Settings → Plugins → ⚙ → Install Plugin from Disk** and select the ZIP in `intellij/build/distributions/`. Leave it zipped.
2. Open a trusted checkout containing `scpk-workspace.yaml` or a standalone `scpk.yaml`. Start with a fresh project to avoid overlapping BSP or generated XML imports.
3. Open **View → Tool Windows → scpk**. Use **CLI…** to choose the absolute path to the matching executable, for example `target/debug/scpk` under this repository. The default is `scpk` on IDEA's PATH. This setting applies across projects.
4. Choose **Link project**. The initial sync can update the lock and download dependencies. If IDEA cannot match the JDK, choose a configured project SDK in Project Structure.
5. Select a variant, then **Settings** to inspect its configuration. Use **Locate file** to select the indexed variant for the active file. Choose a command and **Execute**, **Save** or **Copy**. Saved configurations accept custom CLI arguments and a project-relative working directory.

The Dependencies tab shows direct upstream and downstream variants and the indexed libraries. Runtime shows shared worker metrics on demand and opens IDEA's worktree UI when its action is present. Worker history can include other repositories. It is not a Git worktree inventory.

The plugin registers manifests, includes and the lock with IDEA's external project reload tracker. Use **Reload** after changing membership, after repairing an error or if auto-reload is disabled. A failed resolution retains the last successful snapshot. Only the primary variant is indexed per module. Run other variants with scpk. Import uses cached source JARs and does not run generators.

Use **Unlink** before returning to generated XML. If the plugin is unavailable, disable it and run `scpk ide unlink` in the affected checkout. This removes the scpk link marker and leaves existing IDE files in place. See [IntelliJ integration](../docs/ide/intellij.md) and [the roadmap](../internal-docs/intellij.md) for scope and ownership.

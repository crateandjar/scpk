# scpk-package

Internal Rust library for JVM artifacts. Its only workspace dependency is
`scpk-fs`. A caller can package ordinary files without a project, lockfile,
resolver, compiler, JDK or build reporter.

The [build adapter](../scpk-build/src/package.rs) handles workspace selection,
compilation, Scala naming, runtime projection, managed destinations, cache
stamps and reporting. It supplies stable inputs for the duration of a write.

## Using the library

Use `Implementation::new` to supply the title, optional version and optional vendor
for each generated JAR. The manifest contributes to the artifact fingerprint.

- Create a thin JAR with `Jar::from_classes`, or select source files with
  `Jar::sources` and `add_file`. Each source root determines its relative paths.
- For an assembly, pass the output JAR's `Implementation` as the first argument
  to `assembly::Rules::plan`, followed by the main class, target system and
  ordered inputs. Put the program's classes first. For each `RuntimeEntry::Classes`,
  `dir` supplies the files and `name` identifies their origin in conflict diagnostics.
  Assembly ignores the per-entry `implementation`, so reuse the output's metadata.
- For a distribution, call `Application::plan` with a launcher name, the app's
  `Implementation`, main class, JVM options, program classes and ordered runtime
  dependencies. Each workspace library gets its own entry's `implementation`.
  For `RuntimeEntry::Classes`, the writer sanitizes the supplied `name` and
  prefixes it with its classpath position to form a library filename.
  External JARs carry an identifier, path and expected SHA-256. Use
  `write_directory` with a stable owner ID, or use `Archive::write` for ZIP
  or tar.gz.

Keep input files stable between fingerprinting and writing. A caller reusing a
cached JAR or archive must check both the input fingerprint and the output
digest. Writes verify dependency bytes and report `DigestMismatch` through
`io::Error`. JAR writers atomically replace the specified file. Use `owned_jar`
to check ownership first for user-selected paths. Archive writers enforce
ownership, and directory publication locks the destination and checks the
existing inventory before replacing files. That inventory is private recovery
state.

See [the standalone fixture](tests/standalone.rs) for a complete example.
Run it with `mise exec -- cargo nextest run -p scpk-package`.

# JVM linkage experiment

Can a library difference explain a particular caller's failure? Compare the **requested** JAR as the old API with the **selected** JAR as its replacement. The caller was compiled once against the old API. Reversing the comparison answers a different question.

## Reproduce

Use JDK 25, Python 3 and scpk from this checkout. From the repository root run

```sh
CP=$(target/debug/scpk -C benchmarks/linkage/tool classpath linkage-benchmark --frozen --kind runtime)
python3 -B benchmarks/linkage/probe.py --classpath "$CP"
```

The first command can restore the locked tool through scpk's configured repositories and cache. Keep the resulting classpath to repeat the second command offline. The probe has no downloader. A missing tool JAR exits with an unavailable message before compilation. A frozen lock alone does not populate an empty cache. The benchmark generates the libraries and caller in a temporary directory, runs [MiMa](https://github.com/scala-garden/mima), matches method descriptors against direct invoke instructions, and runs each replacement in a separate JVM. It fails if any of the three signals differs from the expected result.

| Selected replacement | MiMa difference | Caller invokes changed method | JVM result | Median |
| --- | --- | --- | --- | --- |
| Adds a method | None | No | Success | 305 ms |
| Removes unused() | Removed | No | Success | 321 ms |
| Changes greet(int) to greet(long) | Descriptor changed | Yes | NoSuchMethodError | 323 ms |

These are three fresh Java processes per row on macOS arm64 with JDK 25 and cached files. Timings include startup, MiMa and bytecode inspection. They exclude javac, downloads and running the caller. The runtime tool classpath (MiMa 1.2.1 and Scala 2.12.21) occupied 6,089,496 bytes, excluding the JDK and scpk bootstrap cache. The five tiny fixture JARs occupied 2,422 bytes. This measures startup cost on a small example. Large library comparisons need separate measurements.

## Reproduce in IDEA

```sh
python3 -B benchmarks/linkage/probe.py --demo /tmp/scpk-linkage
```

Choose a new directory and keep the loopback fixture repository running. In a second shell, run `target/debug/scpk -C /tmp/scpk-linkage install --lock-graphs`. Link the workspace to the matching CLI in IDEA.

1. Execute `run`. The client requests lib 1.0.0 and the workspace selects 2.0.0. Use **Show in Dependency Graph** and **Compare JAR…** with the generated `requested.jar`. Check the caller's descriptor, the selected declaration and the requesting paths. **Compatibility** opens the pin and simulation controls.
2. Execute `run --main Init` in the same workspace. An earlier initializer threw a number format exception. The second access fails with `NoClassDefFoundError`. The same eviction exists, but the inspection points to initialization and attributes no dependency.
3. Stop the fixture server with Ctrl+C. The workspace refers to that ephemeral server. Generate a fresh workspace to repeat the demo.

## Proposed result

A future comparison could return the following record per context. This is a proposal, separate from the benchmark's JSON lines and the private IDEA event stream.

```json
{
  "schemaVersion": 1,
  "context": {"variant": "linkage@jvm", "scope": "runtime", "system": "macos-aarch64"},
  "requested": "example:lib:1.0.0",
  "selected": "example:lib:2.0.0",
  "scheme": {"name": "semver-spec", "verdict": "incompatible"},
  "differences": [{"kind": "changed", "owner": "example.Api", "old": "greet(I)Ljava/lang/String;", "new": "greet(J)Ljava/lang/String;"}],
  "references": [{"caller": "example.Caller.main([Ljava/lang/String;)V", "owner": "example.Api", "method": "greet(I)Ljava/lang/String;"}],
  "observation": {"kind": "NoSuchMethodError", "entry": "example.Caller.main"},
  "unavailable": []
}
```

Include the lock digest, both artifact hashes, tool version, invocation identifier and graph occurrence IDs when recording real results. Use null plus a reason in `unavailable` for any stage that could not run. Empty lists mean a completed search found no matches.

**Recommendation.** Keep MiMa opt-in and outside normal resolution. Its unused-method finding is useful for a publisher's API audit, but insufficient to diagnose this application's failure. For [#54](https://github.com/crateandjar/scpk/issues/54), reuse the isolated, locked comparison tool with the previous published API as baseline. Any future automatic restoration should use the workspace's repository routing, credential and digest policies.

The plugin ships only the JDK class-file reader. It inspects the named owner and first caller on request and can compare declarations against a local, user-supplied baseline of unverified provenance. It never loads the inspected classes. A direct instruction can be unreachable or one of several overloads. Inheritance, reflection, invokedynamic, inlining, custom class loaders and changes to local outputs can obscure the actual target. Version-dependent classes are rejected. Output can also be fabricated. Neither a clean scan nor a matching call proves runtime behavior.

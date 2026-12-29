# JVM packaging consumer experiments

For [#374](https://github.com/crateandjar/scpk/issues/374), we tried two consumers of the directory produced by `scpk package demo --app --output-dir "build output" --json` on macOS arm64. The Java demo used version `1.2.3`, main class `Main`, `-Ddemo=two words` and two runtime modules providing the same class. Its manifest selected `alpha` before `zeta`.

| Consumer | Existing facts used | Missing facts |
| --- | --- | --- |
| [Jib CLI 0.14.0](https://github.com/GoogleContainerTools/jib/blob/v0.14.0-cli/jib-cli/README.md) | Directory, target system, application JAR, ordered relative classpath and launcher paths | A complete allowlist of files, integrity and mode for each, explicit role of each library, module and version for naming |
| [JDK 25 jpackage](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jpackage.html) | Directory, main class, system, JAR and relative libraries | Clean input directory, name, version, verified JVM options and a way to detect stale dependencies |

### Prototypes

We staged `app.jar`, `lib/` and `jvm.options` manually for the experiment. With `jib build --target=tar://proto.tar --name=demo:1.2.3`, a `jib/v1alpha1` build file with `format: OCI`, a scratch base and a layer at `/opt/demo` produced an OCI index and content-addressed blobs. The entry point was `["java","@/opt/demo/jvm.options","-jar","/opt/demo/app.jar"]`. This checked the layout only. A runnable image needs a matching Linux runtime.

```sh
jpackage --name Demo --app-version 1.2.3 --input payload --type app-image \
  --main-jar app.jar --main-class Main --java-options '"-Ddemo=two words"' \
  --add-modules java.base --dest native
native/Demo.app/Contents/MacOS/Demo "hello world"
```

The launcher printed `alpha`, `two words` and `[hello world]` on separate lines. The option needed to be a single value, and the classpath needed its original order.

### Decision

Extend the successful directory artifact in place. The [v1 contract](../docs/cli/package.md#application-distribution-json-v1) exposes logical paths and digests from publication, with no separate on-disk manifest to go stale. The existing argument file conveys options without repeating potentially sensitive values in reports. A caller still chooses the destination layout, acceptable versions and runtime. The CLI neither predicts outputs nor starts external tools.

The package integration suite checks both Scala variants, custom paths, relocation, alternate systems, failure, missing files and a changed runtime resource with an unchanged main JAR. Rerun with `mise exec -- cargo nextest run -E 'test(/compile::package/)'`.

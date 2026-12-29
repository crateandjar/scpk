# Delivering JVM applications

Use [`scpk package --app --json`](/cli/package#application-distribution-json-v1) once for each target system. Then give the successful report to an external delivery tool. The [example adapter](https://github.com/crateandjar/scpk/blob/main/examples/packaging/deliver.py) builds a local artifact in a **new directory**. It never installs, signs or publishes anything.

| Output | Tool | Where to build |
| --- | --- | --- |
| App image with a Java runtime | [jpackage](https://docs.oracle.com/en/java/javase/25/docs/specs/man/jpackage.html) | On the target host. This example supports macOS and Linux on arm64 and x86-64. |
| OCI archive | [Jib CLI](https://github.com/GoogleContainerTools/jib/blob/v0.14.0-cli/jib-cli/README.md) | Build a Linux application and choose a matching Java base. Docker is optional. |
| Debian package | [nFPM](https://nfpm.goreleaser.com/configuration/) | Build a Linux application. nFPM can assemble the package on either supported host OS. |

## Try the example

Run from a checkout of [scpk](https://github.com/crateandjar/scpk). Put `scpk`, Python 3.11 or later, a full JDK 25 including `jpackage`, [Jib CLI 0.14.0](https://github.com/GoogleContainerTools/jib/releases/tag/v0.14.0-cli) and [nFPM 2.49.2](https://github.com/goreleaser/nfpm/releases/tag/v2.49.2) on `PATH`. You only need the delivery tools you use. The [CI workflow](https://github.com/crateandjar/scpk/blob/main/.github/workflows/ci.yml) shows pinned downloads with checksum verification for Linux arm64. Use mise or CI to provision them.

The [Scala demo](https://github.com/crateandjar/scpk/tree/main/examples/packaging/demo) has two runtime libraries providing the same resource. Its output shows their classpath order, two JVM properties and each argument. Use a fresh working directory for delivery artifacts.

```sh
example=examples/packaging
out=$(mktemp -d)
scpk -C "$example/demo" package demo --app --frozen --json \
  --output-dir "$out/host app" > "$out/host.json" &&
  python3 "$example/deliver.py" jpackage "$out/host.json" "$out/native"
```

Run `"$out/native/demo/bin/demo" "first arg" last` on Linux or `"$out/native/demo.app/Contents/MacOS/demo" "first arg" last` on macOS. Expect these six lines.

```text
alpha
zeta
hello world
2
[first arg]
[last]
```

The JDK receives just the application and library JARs in its input directory. The adapter supplies each verified JVM option separately and keeps the manifest classpath intact. It rejects quotes, backslashes, dollar substitutions and multiline JVM options because jpackage has its own argument parsing rules. Test your application's options on the target JDK. An installer needs additional platform-specific metadata and testing.

## Linux delivery

Use a separate directory so a Linux build cannot invalidate a host report. This example selects x86-64. For arm64 use `linux-aarch64` and a compatible Java base.

```sh
scpk -C "$example/demo" package demo --app --frozen --json \
  --system linux-x86_64 --output-dir "$out/linux app" > "$out/linux.json" &&
  python3 "$example/deliver.py" deb "$out/linux.json" "$out/debian"
```

Inspect `"$out/debian/demo.deb"` with `dpkg-deb --info` and `dpkg-deb --contents` on Linux. It installs the JARs, JVM options and executable Unix launcher under `/opt/demo` and links `/usr/bin/demo` to the launcher. The sample declares `openjdk-25-jre-headless`. Check its availability and the active Java on your target distribution. Replace the example maintainer and description before shipping.

For an OCI archive, choose a Linux base with Java on `PATH`. This example pins the tested Temurin 25 base. Review and refresh that digest with your other runtime dependencies.

```sh
python3 "$example/deliver.py" jib "$out/linux.json" "$out/oci" \
  --base eclipse-temurin@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
tar tf "$out/oci/image.tar"
```

The OCI entry point runs `java @/opt/demo/jvm.options -jar /opt/demo/app.jar`. The manifest preserves library order, and container arguments reach the application. Pulling a base can require registry access. Use `--base scratch` only to inspect the application layer offline. It has no JVM.

## Adapt the example

Use only reports and builds you trust. The adapter checks version, system, file roles, paths, modes and hashes. It copies the selected files into an empty staging area. A missing file or stale hash stops delivery. After moving a whole application directory, pass `--root "/new/path"` alongside its original report. Supply secrets at runtime. JVM options ship with the application.

Use at least two characters for the module name. Start with a lowercase letter and end with a lowercase letter or digit. Lowercase letters, digits and hyphens are allowed in between. Use a three-part numeric version with a positive major component such as `1.2.3`. These are example restrictions. Map other names and versions to each tool's rules explicitly. Review base image defaults, runtime modules, JVM options and package metadata for your application.

### Migrating from sbt-native-packager

| Existing task or setting | Replacement to compare |
| --- | --- |
| `Universal / stage`, `Universal / packageBin` | Compare the [app directory or ZIP](/cli/package#runnable-applications), entry point, classpath order and executable bits. Port extra mappings explicitly. |
| `Docker / publishLocal` | Compare the Jib image's target architecture, base runtime, entry point, arguments, environment and user. Keep registry publication in CI. |
| `Debian / packageBin` | Compare nFPM dependencies, paths, symlinks, ownership and modes. Port service units, configuration files and lifecycle scripts individually. |
| Custom launcher templates or runtime bundling | Compare jpackage on each target OS. Check JVM flags, argument quoting, native libraries, icons and installer behavior. |

Keep the old job until representative outputs and failure cases match. Repeated tool-specific rules across applications may justify a dedicated adapter. Deployment, signing and target-specific release policies remain separate jobs.

## Verify all three tools

With the prerequisites above and `ar` installed, run `python3 -B examples/packaging/smoke.py`. Set `SCPK` to an absolute path to test a local binary. The test runs the relocated native image, verifies the Debian control record, symlink and payload, and runs the extracted Debian launcher. It checks the OCI index, architecture, entry point, exact layer files and hashes, then runs those files on the host JVM. This smoke test uses the portable demo and a scratch base. Also run your actual container on its target architecture before release.

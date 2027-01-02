"""Opt-in binary compatibility experiment. All inputs except the pinned tool are generated here."""
import argparse
import functools
import http.server
import json
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
import time
import zipfile

HERE = Path(__file__).resolve().parent
PROBE = HERE.parents[1] / "intellij/src/main/java/dev/scpk/idea/LinkageProbe.java"


def compile_jar(root, name, source, cp=None):
    target = root / name
    target.mkdir()
    path = target / (source.split("public class ")[1].split()[0] + ".java")
    path.write_text("package example;\n" + source)
    args = ["javac", "-d", target]
    if cp:
        args += ["-cp", cp]
    subprocess.run([*args, path], check=True)
    with zipfile.ZipFile(root / (name + ".jar"), "w") as jar:
        for file in sorted(target.rglob("*.class")):
            jar.write(file, file.relative_to(target))
    return Path(jar.filename)


def fixtures(root):
    used = 'public String greet(int number) { return "hello"; }'
    unused = 'public void unused() {}'
    versions = {
        "requested": used + unused,
        "compatible": used + unused + 'public void added() {}',
        "unused": used,
        "missing": 'public String greet(long number) { return "hello"; }' + unused,
    }
    jars = {k: compile_jar(root, k, "public class Api { " + v + " }") for k, v in versions.items()}
    jars["caller"] = compile_jar(root, "caller", """
public class Caller {
    public static void main(String[] args) { System.out.println(new Api().greet(1)); }
}""", jars["requested"])
    return jars


def benchmark(root, tools):
    paths = [Path(p) for p in tools.split(os.pathsep)]
    if not paths or not all(p.is_file() for p in paths):
        raise SystemExit("MiMa unavailable. Prepare its frozen classpath first.")
    jars = fixtures(root)
    subprocess.run(["javac", "-cp", tools, "-d", root, PROBE, HERE / "Compare.java"], check=True)
    print(json.dumps({"toolBytes": sum(p.stat().st_size for p in paths),
                      "fixtureBytes": sum(p.stat().st_size for p in jars.values())}))
    for scenario, expected in (("compatible", (False, False, False)), ("unused", (True, False, False)),
                               ("missing", (True, True, True))):
        selected = jars[scenario]
        timings = []
        for _ in range(3):
            start = time.monotonic()
            output = subprocess.check_output(["java", "-cp", str(root) + os.pathsep + tools, "Compare",
                                              jars["requested"], selected, jars["caller"], "example.Caller"], text=True)
            timings.append(round((time.monotonic() - start) * 1000))
        run = subprocess.run(["java", "-cp", os.pathsep.join(map(str, [jars["caller"], selected])),
                              "example.Caller"], text=True, capture_output=True)
        rows = [s.split("\t", 1) for s in output.splitlines() if "\t" in s]
        changes = [s for label, s in rows if label == "difference"]
        calls = [s for label, s in rows if label == "reference"]
        missing = "java.lang.NoSuchMethodError:" in run.stderr
        print(json.dumps(dict(scenario=scenario, differences=changes, references=calls,
                              runtimeFailure=run.stderr.splitlines()[:1], medianMs=statistics.median(timings))))
        if (bool(changes), bool(calls), missing) != expected or bool(run.returncode) != missing:
            raise SystemExit("Unexpected result for " + scenario)


def demo(root, jars, workspace):
    repo = root / "repo"
    for artifact, version, file in (("client", "1.0.0", "caller"), ("lib", "1.0.0", "requested"),
                                    ("lib", "2.0.0", "missing")):
        directory = repo / "example" / artifact / version
        directory.mkdir(parents=True)
        base = directory / (artifact + "-" + version)
        dependency = ""
        if artifact == "client":
            dependency = """<dependencies><dependency><groupId>example</groupId><artifactId>lib</artifactId>
<version>1.0.0</version></dependency></dependencies>"""
        Path(str(base) + ".jar").write_bytes(jars[file].read_bytes())
        Path(str(base) + ".pom").write_text(f"""<project><modelVersion>4.0.0</modelVersion>
<groupId>example</groupId><artifactId>{artifact}</artifactId><version>{version}</version>
<properties><info.versionScheme>semver-spec</info.versionScheme></properties>{dependency}</project>""")
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(repo))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        workspace.mkdir()
        (workspace / "requested.jar").write_bytes(jars["requested"].read_bytes())
        (workspace / "scpk.yaml").write_text(f"""name: linkage
scala: none
mainClass: example.Caller
policy:
  versionConflicts: warn
repositories:
  - id: demo
    url: 'http://127.0.0.1:{server.server_port}'
    exclusiveGroups: [example]
  - central
dependencies:
  example:client: 1.0.0
  example:lib: 2.0.0
""")
        sources = workspace / "src/main/java"
        sources.mkdir(parents=True)
        (sources / "Init.java").write_text("""public class Init {
    static class Broken { static int n = Integer.parseInt("bad"); }
    public static void main(String[] args) {
        try { System.out.println(Broken.n); } catch (ExceptionInInitializerError ignored) {}
        System.out.println(Broken.n);
    }
}
""")
        print("Open", workspace, "and leave the local repository running.", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--classpath", help="Frozen MiMa classpath from scpk")
    group.add_argument("--demo", type=Path, help="Create a new workspace and serve its local Maven fixture")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as scratch:
        tmp = Path(scratch)
        if args.demo:
            demo(tmp, fixtures(tmp), args.demo.absolute())
        else:
            benchmark(tmp, args.classpath)

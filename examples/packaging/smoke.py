"""Exercise all three delivery tools without installing a package or publishing an image."""

import hashlib
import io
import json
import os
import stat
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
EXPECTED = ["alpha", "zeta", "hello world", "2", "[first arg]", "[last]"]


def run_app(*command):
    lines = subprocess.check_output([*command, "first arg", "last"], text=True).splitlines()
    assert lines == EXPECTED, lines


def package(work, name, *args):
    dist = work / f"{name} input"
    report = work / f"{name}.json"
    report.write_bytes(subprocess.check_output([
        os.environ.get("SCPK", "scpk"), "-C", HERE / "demo", "package", "demo",
        "--app", "--no-daemon", "--frozen", "--json", "--output-dir", dist, *args,
    ]))
    (dist / "private.txt").write_text("unrelated")
    return report, dist


def deliver(tool, report, output, *args, failure=None):
    command = [sys.executable, HERE / "deliver.py", tool, report, output, *args]
    if failure is None:
        subprocess.run(command, check=True)
    else:
        result = subprocess.run(command, stderr=subprocess.PIPE, text=True)
        assert result.returncode and failure in result.stderr and not output.exists(), result.stderr
        assert "Traceback" not in result.stderr, result.stderr


def check_payload(archive, root, app, launcher):
    # Check the exact file set before reading members. Never extract tool-supplied paths.
    expected = {"opt/demo/" + f["path"]: f for f in app["files"]
                if f["role"] != "windowsLauncher" and (launcher or f["role"] != "unixLauncher")}
    members = {m.name.removeprefix("./"): m for m in archive if not m.isdir()}
    if launcher:
        link = members.pop("usr/bin/demo")
        assert link.issym() and link.linkname == "/opt/demo/bin/demo"
    assert members.keys() == expected.keys(), members.keys()
    for name, entry in expected.items():
        member = members[name]
        assert member.isfile() and stat.S_IMODE(member.mode) == int(entry["mode"], 8), member
        data = archive.extractfile(member).read()
        assert hashlib.sha256(data).hexdigest() == entry["sha256"]
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        path.chmod(stat.S_IMODE(member.mode))


def check_jib(work, report, app):
    output = work / "oci"
    deliver("jib", report, output, "--base", "scratch")
    with tarfile.open(output / "image.tar") as image:
        def blob(descriptor):
            return image.extractfile("blobs/" + descriptor["digest"].replace(":", "/"))

        index = json.load(image.extractfile("index.json"))
        assert index["mediaType"] == "application/vnd.oci.image.index.v1+json"
        [descriptor] = index["manifests"]
        manifest = json.load(blob(descriptor))
        config = json.load(blob(manifest["config"]))
        assert (config["os"], config["architecture"]) == ("linux", "amd64")
        assert config["config"]["Entrypoint"] == ["java", "@/opt/demo/jvm.options", "-jar", "/opt/demo/app.jar"]
        [layer] = manifest["layers"]
        with tarfile.open(fileobj=blob(layer)) as archive:
            check_payload(archive, output, app, False)
    # The scratch image contains no JVM. Rebase its entry point onto the host JDK.
    run_app("java", f"@{output}/opt/demo/jvm.options", "-jar", output / "opt/demo/app.jar")


def check_deb(work, report, app):
    output = work / "debian"
    deliver("deb", report, output)

    def member(name):
        data = subprocess.check_output(["ar", "p", output / "demo.deb", name])
        return tarfile.open(fileobj=io.BytesIO(data))

    with member("control.tar.gz") as archive:
        control = archive.extractfile("./control").read().decode().splitlines()
        assert {"Package: demo", "Version: 1.2.3", "Architecture: amd64",
                "Depends: openjdk-25-jre-headless"}.issubset(control)
    with member("data.tar.gz") as archive:
        check_payload(archive, output, app, True)
    run_app(output / "opt/demo/bin/demo")


def check_native(work, report, dist):
    output = work / "native"
    moved = work / "relocated input"
    dist.rename(moved)
    deliver("jpackage", report, output, "--root", moved)
    if sys.platform == "darwin":
        binary = output / "demo.app/Contents/MacOS/demo"
        payload = output / "demo.app/Contents/app"
    else:
        binary = output / "demo/bin/demo"
        payload = output / "demo/lib/app"
    run_app(binary)
    expected = {"app.jar", *json.loads(report.read_bytes())["artifacts"][0]["distribution"]["classpath"]}
    files = {str(p.relative_to(payload)) for p in payload.rglob("*") if p.is_file()}
    assert files - {"demo.cfg", ".jpackage.xml"} == expected, files
    (moved / "jvm.options").unlink()
    deliver("jpackage", report, work / "missing", "--root", moved, failure="missing jvm.options")


def main(work):
    host, dist = package(work, "host")
    check_native(work, host, dist)
    report, dist = package(work, "linux", "--system", "linux-x86_64")
    doc = json.loads(report.read_bytes())
    app = doc["artifacts"][0]["distribution"]
    check_jib(work, report, app)
    check_deb(work, report, app)

    wrong = work / "wrong.json"
    for value in ["null", "[]"]:
        wrong.write_text(value)
        deliver("deb", wrong, work / "invalid", failure="expected a package report JSON object")
    app["module"] = "demo-"
    wrong.write_text(json.dumps(doc))
    deliver("jib", wrong, work / "bad-name", "--base", "scratch", failure="ending with a letter or digit")
    app["module"] = "demo"
    app["system"] = "windows-x86_64"
    wrong.write_text(json.dumps(doc))
    deliver("jib", wrong, work / "bad-oci", "--base", "scratch", failure="select a Linux system")
    (dist / app["classpath"][0]).write_bytes(b"changed")
    deliver("deb", report, work / "bad-deb", failure="stale lib/")
    print("Verified jpackage, OCI and Debian payloads and rejection cases.")


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Run with Python assertions enabled")
    with tempfile.TemporaryDirectory(prefix="packaging smoke ") as tmp:
        main(Path(tmp))

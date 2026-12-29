"""Build a local delivery artifact from a trusted scpk package --app --json report."""

import argparse
import hashlib
import json
import platform
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


def require(condition, message):
    if not condition:
        raise ValueError(message)


def load_report(report):
    doc = json.loads(report.read_bytes())
    require(isinstance(doc, dict), "expected a package report JSON object")
    require(doc.get("ok") is True and doc.get("command") == "package", "package did not succeed")
    [artifact] = doc["artifacts"]
    require(artifact["kind"] == "app", "expected one application directory")
    app = artifact["distribution"]
    require(type(app["schemaVersion"]) is int and app["schemaVersion"] == 1, "unsupported distribution version")
    # Deliberately small intersection of the naming rules for the three examples.
    require(re.fullmatch(r"[a-z][a-z0-9-]*[a-z0-9]", app["module"]),
            "use a simple lowercase module name ending with a letter or digit")
    require(re.fullmatch(r"[1-9]\d*\.\d+\.\d+", app["version"] or "", re.ASCII), "expected version like 1.2.3")
    return app


def stage(app, root, dest, roles):
    """Check every file while copying only the selected roles into an empty input tree."""
    require(root.is_dir() and not root.is_symlink(), "expected a real distribution directory")
    module = app["module"]
    expected = [("app.jar", {"application"})]
    for path in app["classpath"]:
        require(re.fullmatch(r"lib/[0-9]{4,}-[A-Za-z0-9._-]+", path), "invalid library path")
        expected.append((path, {"workspace", "dependency"}))
    expected.extend([
        ("jvm.options", {"jvmOptions"}),
        (f"bin/{module}", {"unixLauncher"}),
        (f"bin/{module}.bat", {"windowsLauncher"}),
    ])
    require(len({p for p, _ in expected}) == len(expected), "duplicate path")
    for file, (path, allowed) in zip(app["files"], expected, strict=True):
        role = file["role"]
        require(file["path"] == path and role in allowed, "unexpected payload path or role")
        mode = "0755" if role == "unixLauncher" else "0644"
        require(file["mode"] == mode, f"unexpected mode for {path}")
        src = root / path
        require(not src.parent.is_symlink() and not src.is_symlink() and src.is_file(), f"unsafe or missing {path}")
        checked = src
        if role in roles:
            checked = dest / path
            checked.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(src, checked)
            checked.chmod(int(mode, 8))
        with checked.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        require(digest == file["sha256"], f"stale {path}")


def host_system():
    os_name = {"Darwin": "macos", "Linux": "linux"}.get(platform.system())
    arch = {"arm64": "aarch64", "aarch64": "aarch64", "x86_64": "x86_64"}.get(platform.machine())
    require(os_name and arch, f"unsupported jpackage host {platform.system()} {platform.machine()}, "
                             "use macOS or Linux on arm64 or x86-64")
    return f"{os_name}-{arch}"


def jpackage(app, work, output):
    require(app["system"] == host_system(), "jpackage requires a host build")
    # jpackage copies its entire input. Keep its option source out of that directory.
    options = work / "input/jvm.options"
    args = ["jpackage", "--type", "app-image", "--input", "input", "--dest", str(output),
            "--name", app["module"], "--app-version", app["version"], "--main-jar", "app.jar",
            "--main-class", app["mainClass"]]
    for line in options.read_bytes().decode().split("\n"):
        if not line:
            continue
        # The generated outer quotes group a spaced value for jpackage. Reject
        # jpackage substitutions and escaping outside this example's subset.
        require(re.fullmatch(r'"-[^"\\$\'\r\n]+"', line), "unsupported jpackage option syntax")
        args.extend(["--java-options", line])
    options.unlink()
    subprocess.run(args, cwd=work, check=True)


def jib(app, work, output, arch, base):
    module = app["module"]
    prefix = f"/opt/{module}"
    config = {
        "apiVersion": "jib/v1alpha1", "kind": "BuildFile", "format": "OCI",
        "from": {"image": base, "platforms": [{"os": "linux", "architecture": arch}]},
        "entrypoint": ["java", f"@{prefix}/jvm.options", "-jar", f"{prefix}/app.jar"],
        "layers": {"entries": [{"name": "app", "files": [{"src": "input/", "dest": f"{prefix}/"}]}]},
    }
    (work / "jib.yaml").write_text(json.dumps(config))
    subprocess.run(["jib", "build", "--target=tar://image.tar", f"--name={module}:{app['version']}"],
                   cwd=work, check=True)
    shutil.move(work / "image.tar", output / "image.tar")


def deb(app, work, output, arch):
    module = app["module"]
    contents = [
        {"src": f"input/{f['path']}", "dst": f"/opt/{module}/{f['path']}",
         "file_info": {"mode": int(f["mode"], 8)}}
        for f in app["files"] if f["role"] != "windowsLauncher"
    ]
    contents.append({"type": "symlink", "src": f"/opt/{module}/bin/{module}", "dst": f"/usr/bin/{module}"})
    config = {
        "name": module, "version": app["version"], "arch": arch, "platform": "linux",
        "maintainer": "Example Maintainer <maintainer@example.org>",
        "description": "scpk delivery example", "depends": ["openjdk-25-jre-headless"],
        "contents": contents, "deb": {"compression": "gzip"},
    }
    (work / "nfpm.yaml").write_text(json.dumps(config))
    subprocess.run(["nfpm", "package", "--packager", "deb", "--target", str(output / f"{module}.deb")],
                   cwd=work, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tool", choices=["jpackage", "jib", "deb"])
    parser.add_argument("report", type=Path)
    parser.add_argument("output", type=Path, help="new directory for this delivery")
    parser.add_argument("--root", type=Path, help="relocated application directory")
    parser.add_argument("--base", help="Jib base image with Java on PATH, or scratch for layout testing")
    args = parser.parse_args()
    if args.tool == "jib" and not args.base:
        parser.error("jib requires --base")
    if args.tool != "jib" and args.base is not None:
        parser.error("--base applies only to jib")
    app = load_report(args.report)
    roles = {"application", "dependency", "workspace", "jvmOptions"}
    if args.tool == "deb":
        roles.add("unixLauncher")
    destination = args.output.absolute()
    require(not destination.exists() and not destination.is_symlink(), "choose a new output directory")
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as tmp:
        work = Path(tmp)
        stage(app, args.root or Path(app["directory"]), work / "input", roles)
        if args.tool != "jpackage":
            arch = {"linux-x86_64": "amd64", "linux-aarch64": "arm64"}.get(app["system"])
            require(arch, "select a Linux system for this tool")
        output = work / "result"
        output.mkdir()
        if args.tool == "jpackage":
            jpackage(app, work, output)
        elif args.tool == "jib":
            jib(app, work, output, arch, args.base)
        else:
            deb(app, work, output, arch)
        output.rename(destination)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(f"{error.cmd[0]} failed with status {error.returncode}")
    except (ValueError, TypeError, KeyError, OSError) as error:
        sys.exit(f"delivery failed: {error}")

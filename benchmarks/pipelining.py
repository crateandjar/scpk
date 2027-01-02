"""Compare Scala JVM pipelining on a dependent chain. Run after mise run worker
and mise exec -- cargo build --release -p scpk. Requires hyperfine on PATH.
"""

import os
from pathlib import Path
import shlex
import subprocess
import tempfile


def chain(root):
    names = [f"m{i}" for i in range(6)]
    (root / "scpk-workspace.yaml").write_text(
        f"modules: [{', '.join(names)}]\ntoolchain:\n  scala: 3.9.0\n"
    )
    for i, name in enumerate(names):
        module = root / name
        src = module / "src/main/scala"
        src.mkdir(parents=True)
        dep = f"dependencies:\n  m{i-1}: workspace:*\n" if i else ""
        (module / "scpk.yaml").write_text(f"name: {name}\n{dep}")
        body = f"M{i-1}.value + 1" if i else "1"
        (src / "Main.scala").write_text(
            f"object M{i} {{ def value: Int = {body} }}\n"
            + "".join(
                f"case class Record{i}_{j}(x: Int, y: String, z: Double)\n"
                for j in range(12)
            )
        )


def measure(root):
    repo = Path(__file__).resolve().parents[1]
    cli = repo / "target/release/scpk"
    env = dict(os.environ, SCPK_DAEMON_DIR=str(root / "daemon"),
               SCPK_DAEMON_FALLBACK_DIR=str(root / "daemon"),
               SCPK_WORKER_JAR=str(repo / "worker/target/embed-helpers/scpk-compile-worker.jar"))
    for key in ("CI", "GITHUB_ACTIONS", "SCPK_NO_DAEMON"):
        env.pop(key, None)

    def run(*args):
        subprocess.run(args, cwd=root, env=env, check=True)

    chain(root)
    run(cli, "install")
    compile_cmd = shlex.join([str(cli), "compile", "--frozen"])
    clean = """python3 -c 'import shutil; shutil.rmtree(".scpk/out", ignore_errors=True)'"""
    edit = """python3 -c 'from pathlib import Path
p = Path("m0/src/main/scala/Main.scala")
s = p.read_text()
p.write_text(s.replace("Int = 1", "Int = 2") if "Int = 1" in s else s.replace("Int = 2", "Int = 1"))'"""
    try:
        for title, flags, prepare in [
            ("clean, fresh worker", " --no-daemon", clean),
            ("clean, warm daemon", "", clean),
            ("implementation edit", "", edit),
            ("unchanged", "", "true"),
        ]:
            print(title, flush=True)
            run("hyperfine", "--warmup", "2", "--runs", "5", "--prepare", prepare,
                *(f"env SCPK_PIPELINING={setting} {compile_cmd}{flags}" for setting in [0, 1]))
    finally:
        run(cli, "daemon", "stop")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="scpk-pipe-") as scratch:
        measure(Path(scratch))

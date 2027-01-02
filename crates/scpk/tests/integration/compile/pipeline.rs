//! Zinc pipelining across real JVM modules, including ordinary bytecode readers.
use super::*;

fn diamond(root: &Path) {
    fs::write(
        root.join("scpk-workspace.yaml"),
        "modules: [base, left, right, join, independent, java, mixed]\ntoolchain:\n  scala: 3.9.0\n",
    )
    .unwrap();
    for (name, settings, code) in [
        ("base", "", "object Base { def n: Int = 1 }"),
        ("left", "dependencies:\n  base: workspace:*", "object LeftSide { def n = Base.n }"),
        ("right", "dependencies:\n  base: workspace:*", "object RightSide { def n = Base.n }"),
        (
            "join",
            "dependencies:\n  left: workspace:*\n  right: workspace:*",
            "object Join { def n: Int = LeftSide.n + RightSide.n + Base.n }",
        ),
        ("independent", "", "object Independent"),
        ("java", "scala: none", ""),
        ("mixed", "dependencies:\n  base: workspace:*", "object Mixed { def n = Base.n }"),
    ] {
        let module = root.join(name);
        let src = module.join("src/main/scala");
        fs::create_dir_all(&src).unwrap();
        fs::write(module.join("scpk.yaml"), format!("name: {name}\n{settings}\n")).unwrap();
        if !code.is_empty() {
            fs::write(src.join("Main.scala"), code).unwrap();
        }
        if matches!(name, "java" | "mixed") {
            let dir = module.join("src/main/java");
            fs::create_dir_all(&dir).unwrap();
            fs::write(
                dir.join("Reader.java"),
                if name == "java" { "class Reader {}" } else { "class Reader { int n() { return Base.n(); } }" },
            )
            .unwrap();
        }
    }
    let tests = root.join("base/src/test/scala");
    fs::create_dir_all(&tests).unwrap();
    fs::write(tests.join("Check.scala"), "object Check { val n = Base.n }").unwrap();
}

fn default_pipeline(mut cmd: Command) -> (bool, Value) {
    cmd.env_remove("SCPK_PIPELINING");
    json_doc(cmd, &["--tests"])
}

#[cfg(unix)]
#[test]
fn real_early_output_allows_a_diamond_but_late_failure_or_cancel_discards_it() {
    use std::os::unix::fs::PermissionsExt;
    if !daemon_prerequisites() {
        return;
    }
    if std::thread::available_parallelism().is_ok_and(|n| n.get() < 2) {
        support::skip("overlap needs two compile slots");
        return;
    }
    let home = tempfile::tempdir().unwrap();
    let bin = home.path().join("bin");
    fs::create_dir_all(&bin).unwrap();
    let real = scpk_jvm::worker::java().unwrap();
    fs::write(home.path().join("release"), format!("JAVA_VERSION=\"{}\"\n", real.version)).unwrap();
    let java = bin.join("java");
    fs::write(bin.join("PipelineWorker.java"), include_str!("PipelineWorker.java")).unwrap();
    fs::write(
        &java,
        format!(
            r#"#!/bin/bash
args=("$@")
if [[ "${{!#}}" == scpk.worker.Main ]]; then
    args[$#-1]="$(dirname "$0")/PipelineWorker.java"
fi
exec '{}' "${{args[@]}}"
"#,
            real.path.display()
        ),
    )
    .unwrap();
    fs::set_permissions(&java, fs::Permissions::from_mode(0o755)).unwrap();
    let daemons = Daemons::new();
    for scenario in ["success", "failure", "cancel", "disconnect"] {
        let ws = tempfile::tempdir().unwrap();
        let root = ws.path();
        diamond(root);
        fs::write(root.join("hold"), scenario).unwrap();
        let base = root.join("base/src/main/scala/Main.scala");
        if scenario == "failure" {
            // This passes pickling and fails later in refchecks.
            fs::write(&base, "object Base { def n: Int = 1 }\nclass Broken extends Runnable").unwrap();
        }
        let run = || {
            let mut cmd = if scenario == "disconnect" { cold_scpk(root) } else { daemons.scpk(root) };
            cmd.env("SCPK_JAVA", &java).env("SCPK_NO_AOT", "1");
            default_pipeline(cmd)
        };
        let (ok, doc) = run();
        assert!(
            root.join("overlap").exists(),
            "{scenario}: {doc} {:?}",
            fs::read_to_string(root.join(".scpk/logs/worker.log"))
        );
        assert_eq!(ok, scenario == "success", "{scenario}: {doc}");
        let out = root.join(".scpk/out");
        let log = fs::read_to_string(root.join(".scpk/runs/latest.ndjson")).unwrap();
        let events: Vec<Value> = log.lines().map(|l| serde_json::from_str(l).unwrap()).collect();
        let position = |kind: &str, task: &str| events.iter().position(|e| e["t"] == kind && e["task"] == task);
        let end = position("task.end", "base@jvm-3#compile").unwrap();
        assert!(position("task.start", "join@jvm-3#compile").unwrap() < end, "{log}");
        for task in ["mixed@jvm-3#compile", "base@jvm-3#test-compile"] {
            let start = position("task.start", task);
            if ok {
                assert!(start.unwrap() > end, "{log}");
            } else {
                assert!(start.is_none(), "{log}");
            }
        }
        if !ok {
            for name in ["left", "right", "join"] {
                let dir = out.join(format!("{name}@jvm-3"));
                assert!(!dir.join("fingerprint").exists() && !dir.join("analysis.zip").exists(), "{doc}");
                assert!(statuses(&doc).contains(&(format!("{name}@jvm-3#compile"), "cancelled".into())), "{doc}");
            }
            if scenario == "failure" {
                assert!(doc["diagnostics"].to_string().contains("Runnable"), "{doc}");
            }
            if scenario == "cancel" {
                assert!(statuses(&doc).contains(&("base@jvm-3#compile".into(), "cancelled".into())), "{doc}");
            }
            fs::remove_file(root.join("hold")).unwrap();
            fs::write(&base, "object Base { def n: Int = 2 }").unwrap();
            let (ok, fixed) = run();
            assert!(ok, "{fixed}");
        }
        for product in [
            "join@jvm-3/classes/Join.class",
            "base@jvm-3/test-classes/Check.class",
            "independent@jvm-3/classes/Independent.class",
            "java@jvm/classes/Reader.class",
            "mixed@jvm-3/classes/Mixed.class",
            "mixed@jvm-3/classes/Reader.class",
        ] {
            assert!(out.join(product).is_file(), "{scenario} {product}");
        }
        // Keep the identical JDK release and executable path, but make a
        // foreground JVM launch fail (a warm daemon could hide the launch).
        let mut repeat = cold_scpk(root);
        repeat.env("SCPK_JAVA", &java).env("SCPK_WORKER_HEAP", "invalid");
        let (ok, repeat) = default_pipeline(repeat);
        assert!(ok && statuses(&repeat).iter().all(|(_, s)| s == "upToDate"), "{repeat}");
    }
    assert!(!daemons.ls().as_array().unwrap().is_empty());
}

#[test]
fn pipelining_preserves_incremental_analysis_and_falls_back_for_partial_rounds_and_macros() {
    if !prerequisites() {
        return;
    }
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    diamond(root);
    let compile = |root: &Path| {
        let mut cmd = scpk(root);
        cmd.env("SCPK_PIPELINING", "1");
        json_doc(cmd, &["join"])
    };
    let base = Path::new("base/src/main/scala/Main.scala");
    let extra = Path::new("base/src/main/scala/Extra.scala");
    fs::write(root.join(extra), "object Extra { val number = 3 }").unwrap();
    fs::write(root.join("left/src/main/scala/Main.scala"), "object LeftSide { def n = Base.n + Extra.number }")
        .unwrap();
    let (ok, first) = compile(root);
    assert!(ok, "{first}");
    let copy = tempfile::tempdir().unwrap();
    let moved = copy.path();
    for module in ["base", "left", "right", "join", "independent", "java", "mixed"] {
        fs::create_dir_all(moved.join(module)).unwrap();
        copy_dir(&root.join(module), &moved.join(module));
    }
    for file in ["scpk-workspace.yaml", "scpk-lock.yaml"] {
        fs::copy(root.join(file), moved.join(file)).unwrap();
    }
    scpk_build::worktree::seed_out_dir(&root.join(".scpk/out"), &moved.join(".scpk/out")).unwrap();
    let (ok, hit) = compile(moved);
    assert!(ok && statuses(&hit).iter().all(|(_, s)| s == "upToDate"), "{hit}");
    // Bypass the Rust cache after relocation and switch off pipelining in a
    // fresh worker. Losing the producer role must not invalidate Zinc setup.
    for name in ["base", "left", "right", "join"] {
        fs::remove_file(moved.join(format!(".scpk/out/{name}@jvm-3/fingerprint"))).unwrap();
    }
    let mut cold = cold_scpk(moved);
    cold.env("SCPK_PIPELINING", "0");
    let (ok, check) = json_doc(cold, &["join"]);
    assert!(ok && check["tasks"].as_array().unwrap().iter().all(|t| t["compiledSources"] == 0), "{check}");
    fs::write(moved.join(base), "object Base { def n: Int = 2 }").unwrap();
    let (ok, body) = compile(moved);
    assert!(ok, "{body}");
    for t in body["tasks"].as_array().unwrap() {
        assert_eq!(t["compiledSources"], u64::from(t["task"] == "base@jvm-3#compile"), "{body}");
    }
    fs::remove_file(moved.join(extra)).unwrap();
    let (ok, removed) = compile(moved);
    assert!(!ok && removed["diagnostics"].to_string().contains("Extra"), "{removed}");
    assert!(!moved.join(".scpk/out/base@jvm-3/classes/Extra.class").exists());
    fs::write(moved.join("left/src/main/scala/Main.scala"), "object LeftSide { def n = Base.n }").unwrap();
    fs::write(moved.join(base), "object Base { def n: String = \"bad\" }").unwrap();
    let (ok, api) = compile(moved);
    assert!(!ok && api["diagnostics"].to_string().contains("Int"), "{api}");
    // Macro expansion must have real bytecode, even in a clean build.
    fs::write(
        moved.join(base),
        r#"import scala.quoted.*
object Base {
  inline def n: Int = ${ impl }
  def impl(using Quotes): Expr[Int] = Expr(42)
}"#,
    )
    .unwrap();
    let out = moved.join(".scpk/out");
    fs::remove_dir_all(&out).unwrap();
    let (ok, macros) = compile(moved);
    assert!(ok, "{macros}");
    let product = out.join("join@jvm-3/classes/Join.class");
    let pipelined = fs::read(&product).unwrap();
    fs::remove_dir_all(&out).unwrap();
    let mut ordinary = scpk(moved);
    ordinary.env("SCPK_PIPELINING", "0");
    let (ok, baseline) = json_doc(ordinary, &["join"]);
    assert!(ok, "{baseline}");
    assert_eq!(fs::read(product).unwrap(), pipelined);
}

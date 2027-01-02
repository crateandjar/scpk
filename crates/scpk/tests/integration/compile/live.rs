use super::*;

fn events(path: &Path) -> Vec<Value> {
    fs::read_to_string(path).unwrap().lines().map(|line| serde_json::from_str(line).unwrap()).collect()
}

#[test]
fn live_builds_and_failed_case_reruns() {
    if !prerequisites() {
        return;
    }
    let ws = compiled_app();
    let root = ws.path();
    let run = |name: &str, args: &[&str], ok: bool| {
        let file = root.join(name);
        let result = scpk(root).arg("--ide-events-v1").arg(&file).arg("--json").args(args).output().unwrap();
        let doc: Value = serde_json::from_slice(&result.stdout).unwrap_or_else(|_| panic!("{result:?}"));
        assert_eq!(result.status.success(), ok, "{doc}");
        let stream = events(&file);
        let ends: Vec<_> = stream.iter().filter(|e| e["t"] == "run.end").collect();
        assert_eq!(ends.len(), 1, "{stream:?}");
        assert_eq!(ends[0]["ok"], ok);
        (doc, stream)
    };
    let unsupported = root.join("unsupported");
    scpk(root).arg("--ide-events-v1").arg(&unsupported).arg("ci").assert().code(2);
    assert!(!unsupported.exists());
    let (summary, build) = run("build", &["compile", "--tests", "app"], true);
    let hit = build.iter().find(|e| e["t"] == "task.end" && e["status"] == "upToDate").unwrap();
    assert_eq!(hit["reasons"], serde_json::json!([{"kind":"cacheHit"}]));
    assert_eq!(&hit["reasons"], reasons(&summary, hit["task"].as_str().unwrap()));
    let (_, preview) = run("preview", &["run", "app", "--print-command"], true);
    assert!(!preview.iter().any(|e| e["t"] == "jvm.classpath"));
    let main = root.join("main.events");
    scpk(root).arg("--ide-events-v1").arg(&main).args(["run", "app", "--", "private-argument"]).assert().success();
    let stream = events(&main);
    let launch = stream.iter().find(|e| e["t"] == "jvm.classpath").unwrap();
    assert_eq!(launch["scope"], "runtime");
    assert_eq!(launch["variant"], "app@jvm-3");
    assert_eq!(launch["lockDigest"].as_str().unwrap().len(), 64);
    assert!(!launch.to_string().contains("private-argument"));
    assert!(!fs::read_to_string(root.join(".scpk/runs/latest.ndjson")).unwrap().contains("jvm.classpath"));
    // Close an ephemeral loopback listener so a suspended test cannot connect.
    let addr = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap().local_addr().unwrap();
    run("attach-failed", &["test", "app", "--ide-debug-connect", &addr.port().to_string(), "--timeout", "10"], false);
    let path = root.join("modules/app/src/test/scala/app/Other.scala");
    fs::write(&path, "package app\nclass Other extends munit.FunSuite:\n  test(\"greets\") { assert(false) }\n  test(\"other\") { assert(true) }\n").unwrap();
    let (doc, all) = run("all", &["test", "app"], false);
    let launch = all.iter().find(|e| e["t"] == "jvm.classpath").unwrap();
    assert_eq!(launch["scope"], "test-runtime");
    let entries = launch["entries"].as_array().unwrap();
    assert!(entries.iter().any(|e| e["key"].is_null() && e["path"].as_str().unwrap().ends_with(".jar")));
    assert!(entries.iter().any(|e| e["key"].is_string() && e["sha256"].as_str().unwrap().len() == 64));
    assert!(!doc.to_string().contains("jvm.classpath"));
    assert_eq!(doc["tests"]["passed"], 3);
    assert_eq!(all.iter().filter(|e| e["t"] == "test.case" && e["name"] == "greets").count(), 2);
    for tag in ["test.suite.start", "test.suite.end"] {
        assert!(all.iter().any(|e| e["t"] == tag && e["suite"] == "app.Other"));
    }
    for (file, name, count) in [("one", "greets", 1), ("none", "absent", 0)] {
        let (doc, cases) = run(file, &["-F", "app", "test", "--ide-case", "app@jvm-3", "app.Other", name], false);
        assert_eq!(doc["tests"]["passed"], 0, "{doc}");
        assert_eq!(
            cases.iter().filter(|e| e["t"] == "test.case" && e["status"] != "ignored").count(),
            count,
            "{cases:?}"
        );
    }
    scpk(root).args(["-F", "util", "test", "--ide-case", "app@jvm-3", "app.Other", "greets"]).assert().code(2);
    scpk(root).arg("--ide-events-v1").arg(root.join("all")).arg("compile").assert().failure();
    assert_eq!(all, events(&root.join("all")));
    fs::write(path, "class Broken extends {").unwrap();
    let (_, errors) = run("errors", &["compile", "--tests", "app"], false);
    assert!(errors.iter().any(|e| e["t"] == "diagnostic" && e["severity"] == "error"));
}

#[test]
fn live_cancellation_is_private_and_timeout_finishes() {
    if !prerequisites() {
        return;
    }
    let first = compiled_app();
    let second = compiled_app();
    let root = first.path();
    let stream = root.join("events");
    let mut cmd = StdCommand::new(env!("CARGO_BIN_EXE_scpk"));
    let mut child = cmd
        .current_dir(root)
        .envs(shared_daemon::env())
        .env("COURSIER_CACHE", test_cache::coursier_cache())
        .env_remove("CI")
        .arg("--ide-events-v1")
        .arg(&stream)
        .args(["test", "app", "--debug=0", "--timeout", "60"])
        .stderr(std::process::Stdio::piped())
        .spawn()
        .unwrap();
    use std::io::{BufRead, Read};
    let mut stderr = std::io::BufReader::new(child.stderr.take().unwrap());
    assert!(stderr.by_ref().lines().map_while(Result::ok).any(|s| s.contains("Listening for transport dt_socket")));
    std::thread::scope(|scope| {
        let sibling = scope.spawn(|| {
            scpk(second.path())
                .args(["--ide-events-v1", second.path().join("events").to_str().unwrap(), "test", "app"])
                .assert()
                .success();
        });
        fs::write(root.join("events.cancel"), "").unwrap();
        assert!(!child.wait().unwrap().success());
        sibling.join().unwrap();
    });
    assert_eq!(events(&stream).last().unwrap()["ok"], false);
    assert_eq!(events(&second.path().join("events")).last().unwrap()["ok"], true);
    let timed = root.join("timed");
    scpk(root)
        .arg("--ide-events-v1")
        .arg(&timed)
        .args(["test", "app", "--debug=0", "--timeout", "1"])
        .assert()
        .failure();
    let stream = events(&timed);
    assert!(stream.iter().any(|e| e["message"].as_str().is_some_and(|s| s.contains("timed out"))));
    assert_eq!(stream.last().unwrap()["ok"], false);
}

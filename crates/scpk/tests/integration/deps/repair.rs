use super::*;
use crate::support::cli_contract;

fn fixture(extra: &str) -> (Server, tempfile::TempDir, tempfile::TempDir) {
    let mut repo = Repo::default();
    repo.module("org.fix:leaf:1.0.0", &[], Some("always"))
        .module("org.fix:leaf:2.0.0", &[], Some("early-semver"))
        .module("org.fix:leaf:2.1.0", &[], Some("early-semver"))
        .module("org.fix:leaf:3.0.0", &[], Some("strict"))
        .module("org.fix:parent:1.0.0", &["org.fix:leaf:1.0.0"], None)
        .module("org.fix:parent:2.0.0", &["org.fix:leaf:2.0.0"], None)
        .module("org.fix:parent:3.0.0", &["org.fix:leaf:3.0.0"], None);
    let server = Server::maven(repo.files, None);
    let ws = tempfile::tempdir().unwrap();
    fs::write(ws.path().join("scpk.yaml"),format!("name: app\nscala: none\nrepositories: [{{id: local, url: '{}'}}]\ncatalog: {{org.fix:parent: 1.0.0}}\ndependencies: {{org.fix:leaf: 2.0.0}}\ntestDependencies: {{org.fix:parent: catalog}}\n{extra}",server.url("/maven"))).unwrap();
    (server, ws, tempfile::tempdir().unwrap())
}

fn failed(root: &Path, cache: &Path, args: &[&str], code: i32) -> Value {
    let output = scpk_cmd(root, cache).arg("--json").args(args).assert().code(code);
    let json = serde_json::from_slice(&output.get_output().stdout).unwrap();
    cli_contract("error/v1.json").validate(&json).unwrap();
    json
}

#[test]
fn failed_import_and_guarded_test_only_repair() {
    let (_server, ws, cache) = fixture("");
    let (root, cache) = (ws.path(), cache.path());
    let manifest = root.join("scpk.yaml");
    let original = fs::read_to_string(&manifest).unwrap();
    let error = failed(root, cache, &["ide", "model"], 1);
    let conflict = &error["error"]["findings"][0];
    assert_eq!(conflict["verdict"], "incompatible", "{error}");
    assert_eq!(conflict["severity"], "error");
    assert_eq!(conflict["schemeSource"], "selected");
    assert_eq!(conflict["request"]["requested"], "1.0.0");
    assert_eq!(conflict["request"]["selected"], "2.0.0");
    let paths = conflict["paths"].as_array().unwrap();
    assert_eq!(paths.len(), 2);
    let owner = &paths.iter().find(|p| p.as_array().unwrap().len() == 2).unwrap()[0]["owner"];
    assert_eq!(owner["scope"], "testDependencies");
    assert_eq!(owner["path"][0], "catalog");
    let id = owner["id"].as_str().unwrap();
    let args = ["repair", "--id", id, "--from", "1.0.0", "--to", "2.0.0"];
    let preview = run(root, cache, &args);
    cli_contract("repair/v1.json").validate(&preview).unwrap();
    assert_eq!(preview["removed"], error["error"]["findings"]);
    let text = scpk_cmd(root, cache).args(args).assert().success();
    assert!(String::from_utf8_lossy(&text.get_output().stdout).contains("--json"));
    assert!(
        preview["classpaths"]
            .as_array()
            .unwrap()
            .iter()
            .all(|cp| cp["classpath"].as_str().unwrap().starts_with("test-"))
    );
    // The IDE tests and CLI reference share this single-context example.
    let mut example = preview.clone();
    for key in ["removed", "classpaths"] {
        example[key].as_array_mut().unwrap().truncate(1);
    }
    example["confirmation"] = "example-only".into();
    let expected: Value = serde_json::from_str(include_str!("../../../../../schema/examples/repair.json")).unwrap();
    assert_eq!(example, expected);
    let token = preview["confirmation"].as_str().unwrap();
    let mut new_risk = args;
    new_risk[6] = "3.0.0";
    let risk = run(root, cache, &new_risk);
    assert_eq!(risk["policyPassed"], false);
    assert!(risk["confirmation"].is_null() && !risk["introduced"].as_array().unwrap().is_empty());
    new_risk[6] = "4.0.0";
    failed(root, cache, &new_risk, 1);
    let cancel = std::sync::atomic::AtomicBool::new(true);
    assert!(scpk_api::deps::repair(root, &[], None, Some(&cancel)).unwrap_err().to_string().contains("cancel"));
    assert_eq!(fs::read_to_string(&manifest).unwrap(), original);
    for name in ["scpk-lock.yaml", ".idea", ".scpk/intellij-linked", ".bsp"] {
        assert!(!root.join(name).exists());
    }
    let mut apply = args.to_vec();
    apply.extend(["--apply", token]);
    fs::write(&manifest, original.replace("parent: 1.0.0", "parent: 3.0.0")).unwrap();
    failed(root, cache, &apply, 2);
    fs::write(&manifest, format!("{original}# changed\n")).unwrap();
    failed(root, cache, &apply, 2);
    assert!(!root.join("scpk-lock.yaml").exists());
    fs::write(&manifest, &original).unwrap();
    let applied = run(root, cache, &apply);
    assert!(applied["install"].is_object());
    assert!(fs::read_to_string(&manifest).unwrap().contains("parent: 2.0.0"));
}

#[test]
fn offline_is_identical_to_live_without_cache() {
    let (server, ws, cache) = fixture("policy: {versionConflicts: warn}\n");
    let (root, cache) = (ws.path(), cache.path());
    let read = || run(root, &root.join("absent"), &["conflicts", "--offline"]);
    assert_eq!(read()["status"], "missing");
    let v1 = run(root, cache, &["install"]);
    assert_eq!(v1["findings"][0]["severity"], "warning");
    assert_eq!(read()["status"], "unavailable");
    let v2 = run(root, cache, &["install", "--lock-graphs"]);
    drop(server);
    let lock = fs::read(root.join("scpk-lock.yaml")).unwrap();
    let offline = read();
    cli_contract("conflicts/v1.json").validate(&offline).unwrap();
    let mut invalid = offline.clone();
    invalid["status"] = "typo".into();
    assert!(!cli_contract("conflicts/v1.json").is_valid(&invalid));
    assert_eq!(offline["findings"], v2["findings"]);
    assert_eq!(offline["findings"], v1["findings"]);
    let findings = offline["findings"].as_array().unwrap();
    assert!(findings.iter().all(|f| f["classpath"].as_str().unwrap().starts_with("test-")));
    assert!(findings.iter().any(|f| f["system"] != findings[0]["system"]));
    let manifest = root.join("scpk.yaml");
    fs::write(&manifest, fs::read_to_string(&manifest).unwrap().replace("parent: 1.0.0", "parent: 2.0.0")).unwrap();
    assert_eq!(read()["status"], "stale");
    assert!(!root.join("absent").exists());
    assert_eq!(lock, fs::read(root.join("scpk-lock.yaml")).unwrap());
}

#[test]
fn forced_evictions_remain_visible() {
    let (_server, ws, cache) = fixture("overrides: {org.fix:leaf: 2.0.0}\n");
    let live = run(ws.path(), cache.path(), &["install", "--lock-graphs"]);
    let f = &live["findings"][0];
    assert_eq!(f["force"], "override");
    assert_eq!(f["severity"], "info");
    assert_eq!(f["verdict"], "incompatible");
    assert_eq!(live["findings"], run(ws.path(), cache.path(), &["conflicts", "--offline"])["findings"]);
}

#[test]
fn plugin_evictions_keep_unknown_and_compatible_schemes_distinct() {
    let mut repo = Repo::default();
    repo.module("org.scala-lang:scala-library:2.13.16", &[], None)
        .module("org.fix:plugin:1", &["org.fix:x:1.0.0", "org.fix:y:1.0.0", "org.fix:z:1.0.0"], None)
        .module("org.fix:plugin2:1", &["org.fix:x:1.1.0", "org.fix:y:1.1.0", "org.fix:z:1.1.0"], None);
    for version in ["1.0.0", "1.1.0"] {
        repo.module(&format!("org.fix:x:{version}"), &[], None)
            .module(&format!("org.fix:y:{version}"), &[], Some("early-semver"))
            .module(
                &format!("org.fix:z:{version}"),
                &[],
                Some(if version == "1.0.0" { "strict" } else { "unrecognized" }),
            );
    }
    let server = Server::maven(repo.files, None);
    let ws = tempfile::tempdir().unwrap();
    let cache = tempfile::tempdir().unwrap();
    fs::write(ws.path().join("scpk.yaml"),format!("name: app\nscala: 2.13.16\nrepositories: [{{id: local, url: '{}'}}]\ncompilerPlugins: {{org.fix:plugin: 1, org.fix:plugin2: 1}}\n",server.url("/maven"))).unwrap();
    let live = run(ws.path(), cache.path(), &["install", "--lock-graphs"]);
    let offline = run(ws.path(), cache.path(), &["conflicts", "--offline"]);
    assert_eq!(offline["findings"], live["findings"]);
    let findings = offline["findings"].as_array().unwrap();
    assert!(findings.iter().all(|f| f["classpath"] == "plugins"));
    for (module, verdict) in [("org.fix:x", "unknown"), ("org.fix:y", "compatible"), ("org.fix:z", "unknown")] {
        let f = findings.iter().find(|f| f["request"]["module"] == module).unwrap();
        assert_eq!(f["verdict"], verdict);
        assert_eq!(f["paths"][0][0]["owner"]["scope"], "compilerPlugins");
    }
}

#[test]
fn bom_repair_includes_all_consumers_and_preserves_members() {
    let server = crate::support::managed_hello_repository();
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let cache = tempfile::tempdir().unwrap();
    fs::write(
        root.join("scpk-workspace.yaml"),
        format!(
            "modules: [app, lib]\nrepositories: [{{id: local, url: '{}'}}]\nboms: {{com.example:platform: 1}}\n",
            server.url("/maven")
        ),
    )
    .unwrap();
    for name in ["app", "lib"] {
        fs::create_dir(root.join(name)).unwrap();
        fs::write(
            root.join(name).join("scpk.yaml"),
            "scala: none\ndependencies: {com.example:hello: bom}\ntestDependencies: {com.example:hello: '2.0'}\n",
        )
        .unwrap();
    }
    let out = run(root, cache.path(), &["install", "--lock-graphs"]);
    let f = &out["findings"][0];
    assert_eq!(f["request"]["management"], "BOM com.example:platform:1");
    let owner = &f["request"]["owner"];
    assert_eq!(owner["scope"], "boms");
    let preview =
        run(root, cache.path(), &["repair", "--id", owner["id"].as_str().unwrap(), "--from", "1", "--to", "2"]);
    assert_eq!(preview["affectedVariants"], serde_json::json!(["app@jvm", "lib@jvm"]));
    assert!(preview["confirmation"].is_string());
    assert_eq!(preview["removed"], out["findings"]);
    assert!(fs::read_to_string(root.join("scpk-workspace.yaml")).unwrap().contains("platform: 1"));
}

#[test]
fn cancellation_during_resolution_never_publishes_edits() {
    use std::sync::atomic::{AtomicBool, Ordering};
    let cancelled = Arc::new(AtomicBool::new(false));
    let signal = cancelled.clone();
    let server = Server::start(move |_, _| {
        signal.store(true, Ordering::Release);
        std::thread::sleep(std::time::Duration::from_millis(500));
        Reply::Status(404, vec![])
    });
    let ws = tempfile::tempdir().unwrap();
    let root = ws.path();
    let manifest = root.join("scpk.yaml");
    let contents = format!(
        "name: app\nscala: none\nrepositories: [{{id: local, url: '{}'}}]\ndependencies: {{org.fix:parent: 1.0.0}}\n",
        server.url("/maven")
    );
    fs::write(&manifest, &contents).unwrap();
    let id = scpk_api::deps::inventory(root, &[], false).unwrap().dependencies.remove(0).id.unwrap();
    let pins = [scpk_api::deps::TargetedPin { id, from: "1.0.0".into(), to: "2.0.0".into() }];
    let err = scpk_api::deps::repair(root, &pins, None, Some(&cancelled)).unwrap_err();
    assert!(err.to_string().contains("cancelled"), "{err}");
    assert_eq!(fs::read_to_string(&manifest).unwrap(), contents);
    assert!(!root.join("scpk-lock.yaml").exists());
    assert!(!root.join(".scpk").exists());
}

#[test]
fn activation_keeps_windows_only_evictions_out_of_other_systems() {
    let mut repo = Repo::default();
    repo.module("org.fix:parent:1", &[], None).module("org.fix:leaf:1.0.0", &[], None).module(
        "org.fix:leaf:2.0.0",
        &[],
        None,
    );
    let pom = repo.files.get_mut("/maven/org/fix/parent/1/parent-1.pom").unwrap();
    *pom = String::from_utf8(pom.clone())
        .unwrap()
        .replace(
            "</project>",
            r#"
        <profiles><profile><id>win</id><activation><os><family>windows</family></os></activation>
        <dependencies><dependency><groupId>org.fix</groupId><artifactId>leaf</artifactId>
        <version>1.0.0</version></dependency></dependencies></profile></profiles></project>"#,
        )
        .into_bytes();
    let server = Server::maven(repo.files, None);
    let ws = tempfile::tempdir().unwrap();
    let cache = tempfile::tempdir().unwrap();
    fs::write(
        ws.path().join("scpk.yaml"),
        format!(
            "name: app\nscala: none\nrepositories: [{{id: local, url: '{}'}}]\npolicy: {{versionConflicts: warn}}\n\
         dependencies: {{org.fix:leaf: 2.0.0, org.fix:parent: 1}}\n",
            server.url("/maven")
        ),
    )
    .unwrap();
    let live = run(ws.path(), cache.path(), &["install", "--lock-graphs"]);
    let offline = run(ws.path(), cache.path(), &["conflicts", "--offline"]);
    assert_eq!(offline["findings"], live["findings"]);
    let rows = offline["findings"].as_array().unwrap();
    assert!(!rows.is_empty());
    for f in rows {
        assert!(f["system"].as_str().unwrap().starts_with("windows-"));
        assert_eq!(f["schemeSource"], "unknown");
        assert_eq!(f["verdict"], "unknown");
        assert_eq!(f["severity"], "info");
    }
}

#[test]
fn changing_the_origin_of_an_unknown_eviction_requires_a_new_review() {
    let mut repo = Repo::default();
    repo.module("org.fix:leaf:1.0.0", &[], None)
        .module("org.fix:leaf:2.0.0", &[], None)
        .module("org.fix:other:1.0.0", &[], None)
        .module("org.fix:other:2.0.0", &[], None)
        .module("org.fix:parent:1", &["org.fix:other:1.0.0", "org.fix:leaf:1.0.0"], None)
        .module("org.fix:parent:2", &["org.fix:leaf:1.0.0"], None)
        .module("org.fix:parent:3", &["org.fix:bridge:1"], None)
        .module("org.fix:bridge:1", &["org.fix:leaf:1.0.0"], None);
    let server = Server::maven(repo.files, None);
    let ws = tempfile::tempdir().unwrap();
    let cache = tempfile::tempdir().unwrap();
    let root = ws.path();
    fs::write(
        root.join("scpk.yaml"),
        format!(
            "name: app\nscala: none\nrepositories: [{{id: local, url: '{}'}}]\npolicy: {{versionConflicts: warn}}\n\
         dependencies: {{org.fix:parent: 1, org.fix:leaf: 2.0.0, org.fix:other: 2.0.0}}\n",
            server.url("/maven")
        ),
    )
    .unwrap();
    let id = scpk_api::deps::inventory(root, &[], false)
        .unwrap()
        .dependencies
        .into_iter()
        .find(|dep| dep.coord == "org.fix:parent")
        .unwrap()
        .id
        .unwrap();
    let preview = |version: &str| run(root, cache.path(), &["repair", "--id", &id, "--from", "1", "--to", version]);
    // Updating the parent drops 'other' and renumbers edges without moving 'leaf'.
    let stable = preview("2");
    assert!(stable["confirmation"].is_string(), "{stable}");
    assert!(!stable["persistent"].as_array().unwrap().is_empty());
    assert!(stable["introduced"].as_array().unwrap().is_empty());

    // The same losing and winning versions now come through a different dependency.
    let moved = preview("3");
    assert_eq!(moved["policyPassed"], true);
    assert!(moved["confirmation"].is_null());
    assert!(moved["persistent"].as_array().unwrap().is_empty());
    let new = moved["introduced"].as_array().unwrap();
    assert!(!new.is_empty());
    assert!(new.iter().all(|f| f["request"]["module"] == "org.fix:leaf" && f["verdict"] == "unknown"));
    assert!(!root.join("scpk-lock.yaml").exists());
}
